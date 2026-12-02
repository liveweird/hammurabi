package ch.nokillswit.plugins

import ch.nokillswit.authz.caller
import ch.nokillswit.infra.clientAddressKey
import ch.nokillswit.infra.config.requireConfigInt
import io.ktor.server.application.*
import io.ktor.server.plugins.ratelimit.RateLimit
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.util.AttributeKey
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

/** The name of the bucket a call last rode, stamped by its `requestKey`; read by the 429 audit in ErrorHandling.kt. */
internal val RateLimitBucketKey = AttributeKey<String>("RateLimitBucket")

/**
 * The authenticated user id the PER-USER telemetry bucket keyed the call by, stamped by its `requestKey`;
 * absent on the per-IP buckets. The 429 audit carries it as `byUserId` and throttles per user: it is the server-minted JWT claim
 * of a verified token, never client-chosen text.
 */
internal val RateLimitUserKey = AttributeKey<UInt>("RateLimitUser")

/**
 * Coalesces the `rate_limit.exceeded` audit event (checkup 2C15): an unauthenticated flood must not write one audit line
 * per rejected request. At most ONE event per key per [intervalMs]; [admit] returns the number of rejections folded
 * into the previous window (the event's `suppressed` field) when the caller should emit now, or null when this rejection
 * is folded into the current window. The key is the bucket name for a per-IP bucket (a handful of fixed names, never the
 * client) and `bucket:userId` for a per-user bucket (only a verified, signed-in account can reach it, so the key space is the
 * number of accounts), so memory is bounded no matter who floods; thread-safe via [ConcurrentHashMap.compute]'s per-key atomicity.
 */
internal class RateLimitAuditThrottle(
    private val intervalMs: Long = DEFAULT_INTERVAL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Window(var lastEmitMs: Long, var suppressed: Long)

    private val windows = ConcurrentHashMap<String, Window>()

    fun admit(bucket: String): Long? {
        var emit: Long? = null
        windows.compute(bucket) { _, window ->
            val now = clock()
            when {
                window == null -> Window(now, 0).also { emit = 0 }
                now - window.lastEmitMs >= intervalMs -> window.also {
                    emit = it.suppressed
                    it.lastEmitMs = now
                    it.suppressed = 0
                }
                else -> window.also { it.suppressed++ }
            }
        }
        return emit
    }

    companion object {
        const val DEFAULT_INTERVAL_MS = 60_000L
    }
}

/**
 * Every token bucket the routes ride (per client IP, except [TELEMETRY], [DIRECTORY], [MY_WORK], [READ_STATE], [EXPORT],
 * [PASSWORD_CHANGE], [ADR_WRITE], [SCOPE_CHECK], [TOADIE_READ] and [CONFORMANCE]: per signed-in user), named in one place so a
 * feature module never has to know another's constant (the auth module used to import the try-it bucket's name — a layering
 * inversion the checkup removed). Route files reference these names; only this plugin installs them.
 */
object RateLimits {
    const val LOGIN = "login"
    /**
     * The three Okta sign-in steps (`GET /api/v1/login/sso/start`, `GET .../callback`, `POST .../exchange`, 1.9.0,
     * `auth/sso/SsoRoutes.kt`): ONE per-IP bucket, 120/min in production and 300/min in development (a number in
     * `security.rateLimit.ssoPerMinute` pins it). One browser sign-in is three requests. It bounds ONE source only (a /48 is 65,536
     * keys): what many sources spend of the provider's capacity (the callback's token-endpoint call, our 4 in-flight slots, the client
     * credentials) is bounded by the per-source and process-wide token budgets of `auth/sso/SsoTokenBudget.kt` (this bucket counts
     * requests, not token calls).
     * A throttled GET step is a redirect to `/login#sso_error=failed`, not a problem body.
     */
    const val SSO = "sso"
    const val REFRESH = "refresh"
    const val PASSWORD_RESET = "password-reset"
    const val MFA = "mfa"
    /** `POST /api/v1/password-reset/confirm` - the link's token exchange, 10/min per IP in every mode (the [MFA] idiom). */
    const val PASSWORD_RESET_CONFIRM = "password-reset-confirm"
    /** `GET /api/v1/ready` — the one anonymous route that takes a pooled DB connection per call (checkup D7-2, A16). */
    const val READY = "ready"
    /**
     * Both `GET /api/v1/telemetry/…` reads share ONE bucket per SIGNED-IN USER (the JWT's `userId`, never the client address: a NAT'd
     * office is not one bucket and changing IP buys nothing): 30/min in every mode. The panel polls `current` once a minute and
     * fetches a history per expanded section, a handful of calls a minute; the bound is for a runaway client, since each call is a
     * few `ops` aggregations.
     */
    const val TELEMETRY = "telemetry"
    /**
     * `GET /api/v1/users/directory` — the one read any signed-in user can use to list accounts (id, name, email), so it rides a
     * per-USER bucket (the [TELEMETRY] idiom): 120/min in every mode. A user picker types a handful of lookups a minute (debounced,
     * a page each). With the route's required `q` and 20-row pages the bucket slows, and the coalesced `rate_limit.exceeded` event
     * records, a bulk harvest by a signed-in user; it does not prevent one (the user's decision D2 accepts the disclosure).
     */
    const val DIRECTORY = "directory"
    /**
     * `GET /api/v1/adrs/my-work` (1.3.1): the landing page after sign-in, and its read runs two capped statements with per-ADR lateral
     * subqueries over every ADR the caller is on, so it rides a per-USER bucket (the [DIRECTORY] idiom): 120/min in every mode. A person
     * opens the page, switches the role filter and refetches on focus a handful of times a minute, and every sign-in LANDS on it (the e2e
     * suite signs the one shared ADMIN in ~190 times in ~2.5 min over 4 workers), so the bound sits at the [DIRECTORY] figure: two a
     * second is a script. It is for a runaway client or a polling loop. It rides INSIDE `authenticate {}`.
     */
    const val MY_WORK = "my-work"
    /**
     * Every `/api/v1/notifications` route and `GET`/`PUT /api/v1/users/{id}/notification-preferences` (0.6.0, Adder's bucket): the
     * bell's poll, the two "seen" writes and the switches move or read only the caller's OWN view, so they share ONE bucket per
     * SIGNED-IN USER, 240/min in
     * every mode. The SPA polls the unseen count once a minute and marks a notice seen on a click; the bound is for a runaway client or a
     * script sweeping notice ids through the `404`. It rides INSIDE `authenticate {}` and before every guard (an unknown id spends a
     * token).
     */
    const val READ_STATE = "read-state"
    /**
     * `GET /api/v1/adrs/{id}/export` and `GET /api/v1/adrs/export` (0.8.0): the Markdown download of one ADR and the ZIP of up to 500, ONE
     * bucket per SIGNED-IN USER, 20/min in every mode. A bulk export reads a few hundred ADRs and streams a compressed archive, so the
     * bound is for a runaway script, not for a person (one click is one token); it rides INSIDE `authenticate {}`.
     */
    const val EXPORT = "export"
    /**
     * `PUT /api/v1/users/{id}/password` rides a per-USER bucket (the [TELEMETRY] idiom): 5/min in every mode. The self change verifies
     * `currentPassword` with a bcrypt per request, so without a bound a stolen session guesses the password at dispatcher speed and any
     * user can occupy the small default dispatcher; the per-account lockout (`auth/LoginThrottle.kt`, a wrong current password counts
     * like a failed login) is the real brute-force defence, the bucket is the per-request one. A person changes a password a few times
     * a YEAR, an ADMIN resetting others a few a minute at the very most. The bucket sits BEFORE the guards, so a refused or invalid
     * change spends a token too.
     */
    const val PASSWORD_CHANGE = "password-change"
    /**
     * The 18 writes under `/api/v1/adrs` (checkup C-SEC-4; the document PUT and DELETE, the creation, the transitions, the participants,
     * tags, enforcement and successor writes, the four discussion writes and the waiver request, withdrawal, decision and extension) share
     * ONE per-USER bucket, 120/min in every mode (the [DIRECTORY] idiom).
     * A person drafts, moves and discusses a few times a minute; the bound is for a runaway client or a script, since every write takes the
     * ADR's row lock and a pooled connection and makes history rows and notices. It sits INSIDE `authenticate {}` and BEFORE every guard,
     * so a refused or invalid write spends a token too; reads stay outside it.
     */
    const val ADR_WRITE = "adr-write"
    /**
     * `scope-check`, 20/min per signed-in user (1.4.0): the calls to Toadie's scope check (the review gate, the enforcement PUT and
     * `POST /adrs/scope/preview`), which all spend ONE integration key's 120 a minute shared by every user, so `adr-write` (also
     * 120) could drain it alone. UNLIKE the other buckets it is not mounted on a route: `adrs/AdrScopeCheck.kt` charges it
     * (`RollingWindowLimiter`) exactly where a call is about to be made, so a refused caller, a stale revision and a move without a scope
     * spend nothing. Exhausted it is a `429` with `Retry-After` (the typed `toadie-busy`). The process-wide cap on all Toadie calls is
     * `toadie/HttpToadieClient.kt`'s 110 a minute.
     */
    const val SCOPE_CHECK = "scope-check"
    /**
     * `GET /api/v1/adrs/{id}/conformance` and `.../conformance/records` (1.4.0): the reads that proxy Toadie's summary and records, ONE
     * bucket per SIGNED-IN USER, 60/min in every mode. The panel reads a summary (cached 60 s per ADR) and pages the records a few times
     * a minute; the bound is for a runaway client, since a call that misses the cache spends the integration key's 120 a minute shared
     * by every user (the process cap of 110, each priority at most 80, is `toadie/HttpToadieClient.kt`'s; [TOADIE_READ] bounds the misses).
     * It rides INSIDE `authenticate {}`
     * and before the id is looked up. Exhausted it is a plain `429` (Toadie's own limits are the typed `toadie-busy`).
     */
    const val CONFORMANCE = "conformance"
    /**
     * `toadie-read`, 30/min per signed-in user (1.4.0): the calls a summary that missed its cache and every records page make to Toadie.
     * NOT mounted on a route (the [SCOPE_CHECK] idiom): `adrs/AdrConformanceService.kt` charges it (`RollingWindowLimiter`) only where a
     * call is about to be sent, so a cached answer, a no-scope ADR and a refused caller spend nothing. It keeps one account's reads from
     * taking the client's whole 110 a minute, which the `conformance` request bucket (60) alone cannot (a records page is never a hit).
     * Exhausted it is the typed `toadie-busy` `429` with `Retry-After`; no audit line.
     */
    const val TOADIE_READ = "toadie-read"

    const val DEFAULT_REFRESH_PER_MINUTE = 30
    /**
     * 60/min per IP: the kubelet probes `/ready` every 5 s per container (12/min, `k8s/app-deployment.yaml`; the e2e global setup
     * polls every 2 s = 30/min), so real probers stay at a fifth to a half
     * of it, while one host can no longer hold the 20-connection pool busy with a flood of anonymous round trips.
     */
    const val DEFAULT_READY_PER_MINUTE = 60
    private const val MAX_LIMIT_PER_MINUTE = 1_000_000
    private const val TELEMETRY_PER_MINUTE = 30
    private const val DIRECTORY_PER_MINUTE = 120
    private const val MY_WORK_PER_MINUTE = 120
    private const val READ_STATE_PER_MINUTE = 240
    private const val EXPORT_PER_MINUTE = 20
    private const val PASSWORD_CHANGE_PER_MINUTE = 5
    private const val ADR_WRITE_PER_MINUTE = 120
    private const val SCOPE_CHECK_PER_MINUTE = 20
    private const val CONFORMANCE_PER_MINUTE = 60
    private const val TOADIE_READ_PER_MINUTE = 30
    private const val MFA_PER_MINUTE = 10
    private const val PASSWORD_RESET_CONFIRM_PER_MINUTE = 10
    private const val LOGIN_PER_MINUTE_PRODUCTION = 10
    private const val LOGIN_PER_MINUTE_DEVELOPMENT = 1000
    private const val SSO_PER_MINUTE_PRODUCTION = 120
    private const val SSO_PER_MINUTE_DEVELOPMENT = 300
    private const val RESET_PER_MINUTE_PRODUCTION = 5
    private const val RESET_PER_MINUTE_DEVELOPMENT = 100

    /** Blank follows the mode; a number pins the bucket in either mode (the `http.exposeOpenApi` idiom). */
    internal fun Application.configuredLimit(key: String, default: Int): Int =
        if (environment.config.propertyOrNull(key)?.getString().isNullOrBlank()) {
            default
        } else {
            // Boot-validated: a non-numeric or non-positive limit (0 blocks every request) refuses startup.
            requireConfigInt(environment.config, key, min = 1, max = MAX_LIMIT_PER_MINUTE)
        }

    internal fun Application.loginLimit() = configuredLimit(
        "security.rateLimit.loginPerMinute",
        if (developmentMode) LOGIN_PER_MINUTE_DEVELOPMENT else LOGIN_PER_MINUTE_PRODUCTION,
    )
    internal fun Application.ssoLimit() = configuredLimit(
        "security.rateLimit.ssoPerMinute",
        if (developmentMode) SSO_PER_MINUTE_DEVELOPMENT else SSO_PER_MINUTE_PRODUCTION,
    )
    internal fun Application.refreshLimit() = configuredLimit("security.rateLimit.refreshPerMinute", DEFAULT_REFRESH_PER_MINUTE)
    internal fun Application.readyLimit() = configuredLimit("security.rateLimit.readyPerMinute", DEFAULT_READY_PER_MINUTE)
    internal fun Application.passwordResetLimit() = configuredLimit(
        "security.rateLimit.passwordResetPerMinute",
        if (developmentMode) RESET_PER_MINUTE_DEVELOPMENT else RESET_PER_MINUTE_PRODUCTION,
    )
    internal fun telemetryLimit() = TELEMETRY_PER_MINUTE
    internal fun directoryLimit() = DIRECTORY_PER_MINUTE
    internal fun myWorkLimit() = MY_WORK_PER_MINUTE
    internal fun readStateLimit() = READ_STATE_PER_MINUTE
    internal fun exportLimit() = EXPORT_PER_MINUTE
    internal fun passwordChangeLimit() = PASSWORD_CHANGE_PER_MINUTE
    internal fun adrWriteLimit() = ADR_WRITE_PER_MINUTE
    internal fun scopeCheckLimit() = SCOPE_CHECK_PER_MINUTE
    internal fun conformanceLimit() = CONFORMANCE_PER_MINUTE
    internal fun toadieReadLimit() = TOADIE_READ_PER_MINUTE
    internal fun mfaLimit() = MFA_PER_MINUTE
    internal fun passwordResetConfirmLimit() = PASSWORD_RESET_CONFIRM_PER_MINUTE
}

/**
 * The buckets (see application.yaml `security.rateLimit` and security.md): per IP, except the per-USER telemetry, directory,
 * my-work, read-state, export, password-change, adr-write and conformance buckets.
 * Login and password-reset follow the mode — production keeps them tight, development lifts them so one host
 * driving the e2e suite is not throttled (the per-account lockout and the per-email throttle are the
 * abuse defences in both modes); refresh, ready, MFA and the password-reset confirm are the same in every mode. Installed here, before
 * the feature modules, so any route may ride any bucket regardless of module order.
 */
fun Application.configureRateLimits() {
    val buckets = with(RateLimits) {
        mapOf(
            LOGIN to loginLimit(),
            SSO to ssoLimit(),
            REFRESH to refreshLimit(),
            PASSWORD_RESET to passwordResetLimit(),
            MFA to mfaLimit(),
            PASSWORD_RESET_CONFIRM to passwordResetConfirmLimit(),
            READY to readyLimit(),
        )
    }
    val perUserBuckets = with(RateLimits) {
        mapOf(
            TELEMETRY to telemetryLimit(),
            DIRECTORY to directoryLimit(),
            MY_WORK to myWorkLimit(),
            READ_STATE to readStateLimit(),
            EXPORT to exportLimit(),
            PASSWORD_CHANGE to passwordChangeLimit(),
            ADR_WRITE to adrWriteLimit(),
            CONFORMANCE to conformanceLimit(),
        )
    }
    install(RateLimit) {
        buckets.forEach { (name, limit) ->
            register(RateLimitName(name)) {
                rateLimiter(limit = limit, refillPeriod = 60.seconds)
                requestKey { call ->
                    // The plugin gives its 429 no handle on the bucket, but it computes this key right before
                    // rejecting, so the name stamped here is the rejecting bucket's (the `rate_limit.exceeded` audit).
                    call.attributes.put(RateLimitBucketKey, name)
                    call.clientAddressKey()
                }
            }
        }
        // The per-USER buckets (telemetry, directory, my-work, read-state, export, password-change, adr-write, conformance). Routes mount
        // them
        // INSIDE `authenticate {}` (telemetry/TelemetryRoutes.kt, users/UserRoutes.kt, adrs/AdrRoutes.kt, ...), so this key runs only for a
        // verified token: an anonymous call is a 401 that never reaches it and never creates a limiter.
        // The plugin keeps one limiter per key and drops it after its refill period, so memory is bounded by the accounts active
        // within a minute.
        perUserBuckets.forEach { (name, limit) ->
            register(RateLimitName(name)) {
                rateLimiter(limit = limit, refillPeriod = 60.seconds)
                requestKey { call ->
                    call.attributes.put(RateLimitBucketKey, name)
                    val userId = call.caller().userId
                    call.attributes.put(RateLimitUserKey, userId)
                    userId
                }
            }
        }
    }
}
