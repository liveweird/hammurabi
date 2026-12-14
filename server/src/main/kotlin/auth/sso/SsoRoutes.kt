package ch.nokillswit.auth.sso

import ch.nokillswit.audit.audit
import ch.nokillswit.auth.authResponse
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.auth.auditDigest
import ch.nokillswit.authz.UnauthorizedException
import ch.nokillswit.infra.clientAddressKey
import ch.nokillswit.infra.catchingFailures
import ch.nokillswit.infra.db.nowMillis
import ch.nokillswit.infra.time.MILLIS_PER_SECOND
import ch.nokillswit.plugins.JwtConfig
import ch.nokillswit.plugins.JwtConfigKey
import ch.nokillswit.plugins.RateLimits
import ch.nokillswit.users.UserService
import ch.nokillswit.users.UserServiceKey
import ch.nokillswit.users.ssoIdentityRoutes
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.application.log
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import java.time.Clock

/** The login page: where HEAD, which must not run the flow, is sent (`ssoErrorLocation` is the same page with an error). */
private const val LOGIN_PATH = "/login"

/** Exactly what [randomSsoToken] mints: 43 base64url characters, so anything else is not a hand-off code and never reaches the store. */
private val HANDOFF_CODE = Regex("[A-Za-z0-9_-]{$MAX_SSO_HANDOFF_CODE_LENGTH}")

/**
 * The optional Okta sign-in (`.claude/docs/security.md` "SSO login (OIDC)"), registered in `application.yaml` with the auth routes. It
 * ALWAYS mounts `GET /login/options` (`{"sso":null}` while off) and the ADMIN identity routes (`ssoIdentityRoutes`: unlinking works
 * with the sign-in off); the three flow routes answer a plain `404` while it is off and, on, ride the per-IP `sso` bucket. Lockout is
 * neither consulted nor counted nor cleared: the password is not involved, and the provider has already authenticated the user.
 */
fun Application.configureSso() {
    val config = ssoConfig()
    val users = attributes[UserServiceKey]
    // The keyed digest that names a subject in an audit line (`users/` cannot import `auth/`, so the identity routes take the function).
    val digest = auditDigest()
    routing {
        get(LOGIN_OPTIONS_PATH) { call.respond(LoginOptionsResponse(config?.let { SsoOption(it.label) })) }
        // Mounted in both modes so the assignment answers `sso-disabled` (not a 404) and an identity can always be removed.
        authenticate { ssoIdentityRoutes(users, config?.issuer, digest::ofExact) }
    }
    if (config == null) {
        routing {
            get(SSO_START_PATH) { throw NotFoundException("Single sign-on is unavailable") }
            get(SSO_CALLBACK_PATH) { throw NotFoundException("Single sign-on is unavailable") }
            post(SSO_EXCHANGE_PATH) { throw NotFoundException("Single sign-on is unavailable") }
        }
        return
    }
    val jwt = attributes[JwtConfigKey]
    // Read at the first request, not here: the client is published by `configureSsoConfig` and a test swaps it for a fake provider.
    val http by lazy { attributes[SsoHttpKey] }
    val discovery = SsoDiscovery(config, { http })
    val flow = SsoFlow(
        config,
        { http },
        discovery,
        // The session limit in seconds is also the `max_age` asked of the provider; the session itself stays anchored at the exchange.
        IdTokenVerifier(config, discovery, { http }, jwt.ssoSessionMaxMillis / MILLIS_PER_SECOND),
        SsoStateCookie(jwt.secret, Clock.systemUTC()),
        SsoStores(),
        SsoAccounts(users),
        SsoTokenBudget.of(config),
        digest::ofExact,
        onUnexpected = { log.warn("Okta sign-in failed unexpectedly ({})", it.javaClass.name) },
    )
    val cookie = AttemptCookie(production = !config.development)
    val refusals = RefusalAudit()
    routing {
        rateLimit(RateLimitName(RateLimits.SSO)) {
            ssoStart(flow, cookie, refusals)
            ssoCallback(flow, cookie, refusals)
            ssoExchange(flow, cookie, users, jwt, config.issuer, refusals)
        }
    }
}

/**
 * A refused step: the audited line (a reason and, for a failed provider call, its host), then the browser goes back to the login page.
 * [cookie] is null for the start, which has set none yet and must not end an attempt the browser has under way.
 */
private suspend fun ApplicationCall.redirectFailure(failure: SsoFlowException, cookie: AttemptCookie?, refusals: RefusalAudit) {
    refusals.refused(failure)
    if (failure.clearCookie) cookie?.clear(this)
    respondNoStoreRedirect(ssoErrorLocation(failure.error))
}

/**
 * The callback's query, decoded INSIDE the guarded block: a malformed escape (`?code=%zz`) throws while the parameters are read, and
 * that is the sender's mistake or attack, not a server fault, so it is its own refusal that KEEPS the cookie (a request that could be
 * someone else's must not end the owner's attempt) instead of a logged 500 or `internal_error`.
 */
private fun ApplicationCall.callbackQuery(): Parameters = guardedQuery { request.queryParameters }

/**
 * [read] is the lazy decode of the request's query; a failure of it (the sender's malformed escape) is the refusal described above. Its
 * own function so a test can drive it: on the real Netty engine Ktor answers a lone `%` with its own fixed 400 before any handler, and a
 * test client never sends one, so this guard is the SECOND line (`security.md` "SSO login (OIDC)").
 */
internal fun guardedQuery(read: () -> Parameters): Parameters = catchingFailures(read) {
    throw SsoFlowException("callback_query_malformed", SSO_ERROR_FAILED, clearCookie = false)
}

private fun Route.ssoStart(flow: SsoFlow, cookie: AttemptCookie, refusals: RefusalAudit) {
    get(SSO_START_PATH) {
        if (call.isHead()) return@get call.respondNoStoreRedirect(LOGIN_PATH)
        // A cross-site GET of this URL replaces the browser's attempt cookie (an attempt needs no session, so nothing can tell a
        // foreign request from the owner's): the callback's promise not to end an attempt covers the callback only.
        val attempt = flow.newAttempt()
        try {
            val location = flow.authorizationUrl(attempt)
            cookie.set(call, flow.seal(attempt))
            call.respondNoStoreRedirect(location)
        } catch (failure: SsoFlowException) {
            call.redirectFailure(failure, cookie = null, refusals)
        }
    }
}

private fun Route.ssoCallback(flow: SsoFlow, cookie: AttemptCookie, refusals: RefusalAudit) {
    get(SSO_CALLBACK_PATH) {
        if (call.isHead()) return@get call.respondNoStoreRedirect(LOGIN_PATH)
        try {
            val result = flow.callback(cookie.read(call), call.callbackQuery(), call.clientAddressKey())
            call.respondNoStoreRedirect("/login/sso#code=${result.code}")
        } catch (failure: SsoFlowException) {
            call.redirectFailure(failure, cookie, refusals)
        }
    }
}

/**
 * `POST /login/sso/exchange`: the hand-off code (single use, 60 s) for the ordinary token pair, marked with the sign-in time (the
 * session's absolute lifetime starts there). The code must be the exact shape, the attempt cookie must be genuine and must be the
 * one the code is bound to (a wrong browser burns nothing), and the account is read AGAIN at the revision the hand-off was minted
 * under, so an identity change, a promotion, an email or MFA change, a password change or a delete between the callback and now
 * ends it. Every refusal is the same `401`; one that follows a CONSUMED hand-off names the account in its audit line, one before
 * it (anyone can send those) is coalesced.
 */
private fun Route.ssoExchange(
    flow: SsoFlow,
    cookie: AttemptCookie,
    users: UserService,
    jwt: JwtConfig,
    issuer: String,
    refusals: RefusalAudit,
) {
    post(SSO_EXCHANGE_PATH) {
        val request = call.receive<SsoExchangeRequest>()
        if (!HANDOFF_CODE.matches(request.code)) {
            throw BadRequestException("code must be exactly $MAX_SSO_HANDOFF_CODE_LENGTH URL-safe characters")
        }
        fun reject(userId: Long? = null): Nothing {
            if (userId == null) {
                refusals.coalesced("handoff_invalid")
            } else {
                audit("login.sso_failure", "reason" to "handoff_invalid", "userId" to userId)
            }
            throw UnauthorizedException("Invalid or expired sign-in code")
        }
        val attempt = flow.open(cookie.read(call)) ?: reject()
        val handoff = flow.consume(request.code, attempt) ?: reject()
        cookie.clear(call)
        val user = users.readSsoUser(handoff.userId, handoff.credentialRevision, issuer) ?: reject(handoff.userId.toLong())
        audit("login.sso_success", "userId" to handoff.userId.toLong())
        // The sign-in time starts the session's absolute lifetime (refresh enforces it).
        call.respond(HttpStatusCode.OK, jwt.authResponse(handoff.userId, user, ssoSignedInAt = nowMillis()))
    }
}
