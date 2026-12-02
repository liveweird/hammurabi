package ch.nokillswit.auth.sso

import ch.nokillswit.audit.audit
import ch.nokillswit.plugins.RateLimitAuditThrottle
import io.ktor.http.Cookie
import io.ktor.http.CookieEncoding
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondRedirect
import io.ktor.util.date.GMTDate

private const val COOKIE_MAX_AGE_SECONDS = 10 * 60

/**
 * The attempt cookie: HttpOnly (no script reads it), `Secure` and the `__Host-` name in production (`SsoStateCookie`), `SameSite=Lax`
 * (the provider's redirect back is a top-level navigation, which Lax still carries; a cross-site POST or subresource does not) and
 * `Path=/`, ten minutes. It holds the sealed attempt, so the browser that started the sign-in is the only one that can finish it.
 *
 * It is READ raw ([CookieEncoding.RAW]): the sealed value is base64url and a dot, so there is nothing to decode, and the default
 * URI-decoding throws on a stray `%` (an exception whose message carries the raw cookie text, outside the flow's own handling: a logged
 * 500 for a client's malformed input). A value that is not a genuine seal is simply "no attempt" (`attempt_expired`).
 */
internal class AttemptCookie(production: Boolean) {
    private val name = ssoCookieName(production)
    private val secure = production

    private fun cookie(value: String, maxAge: Int, expires: GMTDate? = null) = Cookie(
        name = name,
        value = value,
        maxAge = maxAge,
        expires = expires,
        path = "/",
        secure = secure,
        httpOnly = true,
        extensions = mapOf("SameSite" to "Lax"),
    )

    fun read(call: ApplicationCall): String? = call.request.cookies[name, CookieEncoding.RAW]
    fun set(call: ApplicationCall, value: String) = call.response.cookies.append(cookie(value, COOKIE_MAX_AGE_SECONDS))

    /** Expires the cookie under the SAME name, path and flags it was set with (a browser matches on name, domain and path). */
    fun clear(call: ApplicationCall) = call.response.cookies.append(cookie("", 0, GMTDate.START))
}

/**
 * The `login.sso_failure` lines. A refusal that names no account (`userId` null) is something ANY caller can cause (no cookie, a forged
 * one, a repeated parameter, a junk code, a spent budget, a provider that failed), so each reason writes at most ONE line a minute with
 * the number folded in since the previous one (`suppressed`), like `rate_limit.exceeded`: the per-IP bucket bounds one source, not a
 * flood from many, and a line per request would let one write the log. Only a refusal that concerned an identified account is written
 * in full. The test is the account, never a list of reasons, so a reason added later is bounded by default.
 */
internal class RefusalAudit(private val throttle: RateLimitAuditThrottle = RateLimitAuditThrottle()) {
    fun coalesced(reason: String, host: String? = null, subjectDigest: String? = null) {
        throttle.admit(reason)?.let { suppressed ->
            audit("login.sso_failure", "reason" to reason, "host" to host, "subjectDigest" to subjectDigest, "suppressed" to suppressed)
        }
    }

    fun refused(failure: SsoFlowException) {
        if (failure.userId == null) {
            coalesced(failure.reason, failure.host, failure.subjectDigest)
        } else {
            audit(
                "login.sso_failure",
                "reason" to failure.reason,
                "host" to failure.host,
                "userId" to failure.userId,
                "subjectDigest" to failure.subjectDigest,
            )
        }
    }
}

/**
 * A redirect of the sign-in is never cached: it can carry the provider's request (the start) or the hand-off code (the callback). The
 * JSON answers are `no-store` already (`CachingHeaders` in `plugins/Http.kt`); a redirect has no body, so that plugin misses it, and
 * setting the header for the whole path would double it on the JSON answers.
 */
internal suspend fun ApplicationCall.respondNoStoreRedirect(location: String) {
    response.header(HttpHeaders.CacheControl, "no-store")
    respondRedirect(location)
}

/**
 * A HEAD request. `AutoHeadResponse` runs the GET handler for it and drops the body (routing sees GET; `request.local.method` stays
 * HEAD), which for the start and the callback would run the whole flow: burn a state, spend a token call. They answer HEAD with the same
 * `no-store` redirect to the login page and do nothing else.
 */
internal fun ApplicationCall.isHead(): Boolean = request.local.method == HttpMethod.Head
