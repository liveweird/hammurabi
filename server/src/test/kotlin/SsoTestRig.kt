package ch.nokillswit

import ch.nokillswit.auth.sso.SsoExchangeRequest
import ch.nokillswit.auth.sso.SsoHttpKey
import ch.nokillswit.users.SsoAssignment
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.head
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

internal const val SSO_TEST_ISSUER = "http://idp.test/oauth2/default"
internal const val SSO_TEST_CLIENT_ID = "hammurabi-sso-test"
internal const val SSO_TEST_CALLBACK = "/api/v1/login/sso/callback"

// The shared rig of the Okta sign-in tests (`SsoProtocolTest`, `SsoHardeningTest`): the app booted with the sign-in on and the fake
// provider (`SsoFakeProvider.kt`) swapped in, a client that never follows redirects, and the one-line asserts on a redirect's headers.

/** One sign-in attempt as the browser holds it: the cookie it was handed and what the authorization URL carried. */
internal class Attempt(
    val cookie: String,
    val state: String,
    val nonce: String,
    val challenge: String,
    /** The `max_age` the authorization URL carried (seconds, as sent), null when it carried none. */
    val maxAge: String? = null,
)

internal class Linked(val id: UInt, val email: String, val subject: String)

internal class Rig(
    val http: HttpClient,
    /** A client WITHOUT the conformance plugin: for what the spec does not declare (HEAD, alternate spellings, malformed escapes). */
    val plain: HttpClient,
    val provider: FakeSsoProvider,
    private val production: Boolean,
) {
    /** The client address the next requests claim (`X-Forwarded-For`, honoured when `http.behindProxy` is on): a second source. */
    var forwardedFor: String? = null

    private fun HttpResponse.cookieHeaders() = headers.getAll(HttpHeaders.SetCookie).orEmpty()

    suspend fun get(path: String, cookie: String? = null): HttpResponse = http.get(path) {
        if (production) header(HttpHeaders.XForwardedProto, "https")
        forwardedFor?.let { header(HttpHeaders.XForwardedFor, it) }
        if (cookie != null) header(HttpHeaders.Cookie, cookie)
    }

    suspend fun head(path: String, cookie: String? = null): HttpResponse = plain.head(path) {
        if (production) header(HttpHeaders.XForwardedProto, "https")
        forwardedFor?.let { header(HttpHeaders.XForwardedFor, it) }
        if (cookie != null) header(HttpHeaders.Cookie, cookie)
    }

    suspend fun start(): Attempt {
        val response = get("/api/v1/login/sso/start")
        assertEquals(HttpStatusCode.Found, response.status)
        val location = Url(assertNotNull(response.headers[HttpHeaders.Location]))
        val cookie = assertNotNull(response.cookieHeaders().singleOrNull()).substringBefore(';')
        return Attempt(
            cookie,
            assertNotNull(location.parameters["state"]),
            assertNotNull(location.parameters["nonce"]),
            assertNotNull(location.parameters["code_challenge"]),
            location.parameters["max_age"],
        )
    }

    /** The provider "authenticating" [user] for [attempt]: returns the authorization code it would put on the redirect. */
    fun grant(
        attempt: Attempt,
        user: Linked,
        mode: FakeTokenMode = FakeTokenMode.VALID,
        email: String = user.email,
        subject: String = user.subject,
    ): String = "code-${UUID.randomUUID()}".also {
        provider.grants[it] = FakeGrant(attempt.nonce, attempt.challenge, subject, email, mode)
    }

    suspend fun callback(attempt: Attempt, code: String, cookie: String? = attempt.cookie): HttpResponse =
        get("/api/v1/login/sso/callback?code=$code&state=${attempt.state}", cookie)

    suspend fun exchange(code: String, cookie: String?, path: String = "/api/v1/login/sso/exchange"): HttpResponse = http.post(path) {
        if (production) header(HttpHeaders.XForwardedProto, "https")
        forwardedFor?.let { header(HttpHeaders.XForwardedFor, it) }
        if (cookie != null) header(HttpHeaders.Cookie, cookie)
        contentType(ContentType.Application.Json)
        setBody(SsoExchangeRequest(code))
    }

    /** The whole happy path up to the hand-off: returns the attempt and the hand-off code the callback left in the fragment. */
    suspend fun handoff(user: Linked): Pair<Attempt, String> {
        val attempt = start()
        val callback = callback(attempt, grant(attempt, user))
        assertEquals(HttpStatusCode.Found, callback.status)
        return attempt to assertNotNull(callback.headers[HttpHeaders.Location]).substringAfter("/login/sso#code=")
    }
}

internal suspend fun ApplicationTestBuilder.ssoRig(
    vararg overrides: Pair<String, String>,
    production: Boolean = false,
    issuer: String = SSO_TEST_ISSUER,
): Rig {
    configureApp(
        "sso.enabled" to "true",
        "sso.issuer" to issuer,
        "sso.clientId" to SSO_TEST_CLIENT_ID,
        "sso.clientSecret" to SSO_TEST_CLIENT_SECRET,
        // Many sign-ins from one address are routine in a test; the per-source budget has its own tests (`SsoBudgetTest`).
        "sso.tokenCallsPerSourcePerMinute" to "1000",
        "sso.redirectUri" to if (production) "https://hammurabi.example.test$SSO_TEST_CALLBACK" else "http://localhost$SSO_TEST_CALLBACK",
        *overrides,
    )
    if (production) serverConfig { developmentMode = false }
    startApplication()
    val provider = FakeSsoProvider(issuer, SSO_TEST_CLIENT_ID)
    // Read at the first request: the routes ask the attribute lazily, so the fake replaces the guarded client published at boot.
    application.attributes.put(SsoHttpKey, provider)
    val http = createClient {
        followRedirects = false
        testClientDefaults()
    }
    return Rig(http, createClient { followRedirects = false }, provider, production)
}

internal suspend fun linkedSsoUser(label: String, language: String = "en", issuer: String = SSO_TEST_ISSUER): Linked {
    val email = uniqueEmail(label)
    val subject = "00u-$label-${UUID.randomUUID()}"
    val id = TestUsers.seed(email, "pw-123456789", role = UserRole.USER, language = language)
    assertEquals(SsoAssignment.ASSIGNED, TestUsers.service.assignSsoIdentity(id, issuer, subject))
    return Linked(id, email, subject)
}

internal fun HttpResponse.setsNoCookie() {
    val cookies = headers.getAll(HttpHeaders.SetCookie)
    assertTrue(cookies.isNullOrEmpty(), "no Set-Cookie: $cookies")
}

internal fun HttpResponse.clearsCookie() =
    assertTrue(headers.getAll(HttpHeaders.SetCookie).orEmpty().any { "Max-Age=0" in it }, "the attempt cookie is cleared")

internal fun HttpResponse.assertNoStore() =
    assertEquals(listOf("no-store"), headers.getAll(HttpHeaders.CacheControl), "exactly one no-store")

internal suspend fun failureAudits(block: suspend () -> Unit): List<ch.qos.logback.classic.spi.ILoggingEvent> =
    withAuditCapture { audit ->
        block()
        audit.events.filter { it.message == "login.sso_failure" }
    }

