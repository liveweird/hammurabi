package ch.nokillswit.auth.sso

import ch.nokillswit.audit.audit
import ch.nokillswit.infra.catchingFailures
import io.ktor.http.Parameters
import io.ktor.http.URLBuilder
import java.security.MessageDigest

/** The provider's authorization code is opaque and its length is the provider's; 4096 is Flow's and Astrolabe's bound. */
private const val MAX_AUTHORIZATION_CODE_LENGTH = 4096

/** The four `sso_error` values of `/login#sso_error=`: the SPA maps each to a sentence; nothing else ever reaches the address bar. */
internal const val SSO_ERROR_CANCELLED = "cancelled"
internal const val SSO_ERROR_EXPIRED = "expired"
internal const val SSO_ERROR_FAILED = "failed"
internal const val SSO_ERROR_NOT_ALLOWED = "not_allowed"
internal fun ssoErrorLocation(error: String) = "/login#sso_error=$error"

/**
 * A refused sign-in step: [reason] is the audited constant, [error] the `sso_error` the browser is sent back with, [host] the provider
 * host of a failed provider call (never a URL), and [clearCookie] whether the attempt cookie is dropped (not when the request could be
 * somebody else's: a replay or a wrong state must not end the genuine attempt in the owner's browser).
 */
class SsoFlowException(
    val reason: String,
    val error: String,
    val host: String? = null,
    val clearCookie: Boolean = true,
    cause: Throwable? = null,
    /** The account the refusal concerned and a keyed digest of the subject, for the audit line only (`not_linked`). */
    val userId: Long? = null,
    val subjectDigest: String? = null,
) : RuntimeException("SSO sign-in failed: $reason", cause)

/** The one thing a successful callback yields: the hand-off code for the URL fragment, minted only AFTER the account matched. */
internal class SsoCallbackResult(val code: String)

/**
 * The authorization-code flow with PKCE (S256), state and nonce (`.claude/docs/security.md` "SSO login (OIDC)"). The ID token that is
 * verified is ONLY the one fetched from the token endpoint over the guarded client ([exchangeCode]); nothing the browser sends is ever
 * parsed as a token. In-memory state is [SsoStores] (a seen state, a hand-off), so the flow holds no row and a restart only means
 * signing in again. [tokenBudget] holds the per-source and the process-wide rolling budgets of token-endpoint calls: the per-IP bucket
 * counts requests, so it cannot bound what one source, or many together, spend of this deployment's client credentials and provider slots.
 * [subjectDigest] names a subject in an audit line by a keyed digest, never by its text.
 */
internal class SsoFlow(
    private val config: SsoConfig,
    private val http: () -> SsoHttp,
    private val discovery: SsoDiscovery,
    private val verifier: IdTokenVerifier,
    private val cookies: SsoStateCookie,
    private val stores: SsoStores,
    private val accounts: SsoAccounts,
    private val tokenBudget: SsoTokenBudget,
    private val subjectDigest: (String) -> String,
    private val onUnexpected: (Throwable) -> Unit = {},
) {
    fun newAttempt() = cookies.newAttempt()
    fun seal(attempt: SsoAttempt) = cookies.seal(attempt)
    fun open(cookie: String?) = cookies.open(cookie)

    /** The hand-off for [code], removed on success, only when it was minted for THIS attempt's browser (a wrong browser burns nothing). */
    fun consume(code: String, attempt: SsoAttempt) = stores.consumeIfBound(code, bindHash(attempt.bind))

    suspend fun authorizationUrl(attempt: SsoAttempt): String = failuresAsSso {
        URLBuilder(discovery.endpoints().authorizationEndpoint).apply {
            parameters.append("response_type", "code")
            parameters.append("response_mode", "query")
            parameters.append("client_id", config.clientId)
            parameters.append("redirect_uri", config.redirectUri)
            parameters.append("scope", config.scopes)
            parameters.append("state", attempt.state)
            parameters.append("nonce", attempt.nonce)
            parameters.append("code_challenge", pkceChallenge(attempt.verifier))
            parameters.append("code_challenge_method", "S256")
            // The authentication behind the sign-in is asked to be no older than the session limit, and the ID token is held to it.
            parameters.append("max_age", verifier.maxAgeSeconds.toString())
        }.buildString()
    }

    /**
     * The callback, in this order: a repeated `code`, `state` or `error` (never "the first one wins": Flow's rule); the attempt cookie
     * (absent, forged, other-browser or expired: `expired`); the `state` against the cookie's; the provider's own `error`; the code's
     * bound; the state's first use; the token exchange and the ID token verification; the ACCOUNT MATCH; and only then the hand-off.
     */
    suspend fun callback(cookie: String?, query: Parameters, source: String): SsoCallbackResult = failuresAsSso {
        val code = query.single("code")
        val state = query.single("state")
        val error = query.single("error")
        val attempt = cookies.open(cookie) ?: throw SsoFlowException("attempt_expired", SSO_ERROR_EXPIRED)
        if (state == null || !MessageDigest.isEqual(state.toByteArray(), attempt.state.toByteArray())) {
            throw SsoFlowException("state_invalid", SSO_ERROR_FAILED, clearCookie = false)
        }
        if (error != null) {
            throw SsoFlowException("idp_error", if (error == "access_denied") SSO_ERROR_CANCELLED else SSO_ERROR_FAILED)
        }
        if (code.isNullOrEmpty() || code.length > MAX_AUTHORIZATION_CODE_LENGTH) {
            throw SsoFlowException("authorization_code_invalid", SSO_ERROR_FAILED)
        }
        if (!stores.firstUse(attempt.state, attempt.exp)) {
            throw SsoFlowException("state_replayed", SSO_ERROR_FAILED, clearCookie = false)
        }
        val token = verifier.verify(exchangeCode(code, attempt, source), attempt.nonce)
        val resolved = try {
            accounts.resolve(config.issuer, token)
        } catch (refusal: SsoAccountRefusedException) {
            throw SsoFlowException(
                refusal.reason,
                SSO_ERROR_NOT_ALLOWED,
                cause = refusal,
                userId = refusal.userId,
                subjectDigest = subjectDigest(token.subject),
            )
        }
        val handoff = stores.issue(resolved.userId, resolved.credentialRevision, bindHash(attempt.bind))
        // A matched account is a real sign-in: its per-source slot goes back (the process-wide charge stays), so a shared address is
        // limited in FAILED exchanges, not in successful ones.
        tokenBudget.releaseSource(source)
        audit("login.sso_handoff_issued", "userId" to resolved.userId.toLong())
        SsoCallbackResult(handoff)
    }

    /** The ID token, from the token endpoint ONLY (`client_secret_basic`, PKCE): the sole input of [IdTokenVerifier.verify]. */
    private suspend fun exchangeCode(code: String, attempt: SsoAttempt, source: String): String {
        // Resolved BEFORE charging: a discovery failure sends nothing to the token endpoint, so it spends nothing.
        val tokenEndpoint = discovery.endpoints().tokenEndpoint
        // Charged only for a call that is about to be sent (a refused callback and a replayed state spend nothing): over either budget the
        // sign-in is refused with nothing sent, so neither one source nor many together can spend this deployment's client credentials.
        tokenBudget.charge(source)?.let { throw SsoFlowException(it, SSO_ERROR_FAILED) }
        val response = try {
            http().postForm(
                tokenEndpoint,
                mapOf(
                    "grant_type" to "authorization_code",
                    "code" to code,
                    "redirect_uri" to config.redirectUri,
                    "code_verifier" to attempt.verifier,
                ),
                config.clientId to config.clientSecret,
            )
        } catch (failure: SsoHttpException) {
            // Nothing left this process (no provider slot freed, or the URL was refused): the call is given back.
            if (!failure.sent) tokenBudget.refund(source)
            throw failure
        }
        return (if (response.status == 200) parseObject(response.body)?.string("id_token") else null)
            ?: throw SsoFlowException("token_exchange_failed", SSO_ERROR_FAILED)
    }

    private suspend fun <T> failuresAsSso(block: suspend () -> T): T = catchingFailures({ block() }) { cause ->
        throw when (cause) {
            is SsoFlowException -> cause
            is IdTokenRejectedException -> SsoFlowException(
                cause.reason,
                // Only an unverified email is the person's to fix at the provider; every other rejection is a failed sign-in.
                if (cause.reason == "email_unverified") SSO_ERROR_NOT_ALLOWED else SSO_ERROR_FAILED,
            )
            is SsoHttpException -> SsoFlowException("idp_unavailable", SSO_ERROR_FAILED, host = cause.host)
            is SsoUpstreamException -> SsoFlowException("idp_unavailable", SSO_ERROR_FAILED)
            is SsoStores.CapacityExceededException -> SsoFlowException("handoff_capacity", SSO_ERROR_FAILED)
            else -> {
                onUnexpected(cause)
                SsoFlowException("internal_error", SSO_ERROR_FAILED)
            }
        }
    }
}

/** The one value of a query parameter, null when absent; a repeated one is refused, never silently the first (Flow's rule). */
private fun Parameters.single(name: String): String? {
    val values = getAll(name).orEmpty()
    if (values.size > 1) throw SsoFlowException("callback_parameter_repeated", SSO_ERROR_FAILED, clearCookie = false)
    return values.firstOrNull()
}
