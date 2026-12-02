package ch.nokillswit

import ch.nokillswit.auth.sso.SsoExchangeRequest
import ch.nokillswit.plugins.RateLimits
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The per-IP `sso` bucket shared by the three flow steps (`plugins/RateLimits.kt`, `security.rateLimit.ssoPerMinute`): a throttled GET
 * step is a redirect to the login page (never a JSON problem on a blank page, and it drops the provider's `code` and `state` from the
 * address bar), the exchange is the ordinary `429` problem, and the options read is not on the bucket.
 */
class SsoRateLimitTest {
    private fun enabled(vararg overrides: Pair<String, String>) = arrayOf(
        "sso.enabled" to "true",
        "sso.issuer" to "https://provider.test",
        "sso.clientId" to "hammurabi-test",
        "sso.clientSecret" to "test-secret",
        "sso.redirectUri" to "http://localhost/api/v1/login/sso/callback",
        *overrides,
    )

    @Test
    fun `throttled browser steps redirect without repeating query secrets while the exchange answers 429`() = testApplication {
        configureApp(*enabled("security.rateLimit.ssoPerMinute" to "1"))
        startApplication()
        val browser = createClient {
            testClientDefaults()
            followRedirects = false
        }
        val callback = "/api/v1/login/sso/callback?code=provider-code&state=provider-state"
        assertEquals(HttpStatusCode.OK, browser.get("/api/v1/login/options").status)
        withAuditCapture { audit ->
            assertEquals("/login#sso_error=expired", browser.get(callback).headers[HttpHeaders.Location], "the one token of the minute")
            for (path in listOf("/api/v1/login/sso/start", callback)) {
                val limited = browser.get(path)
                assertEquals(HttpStatusCode.Found, limited.status, path)
                assertEquals("/login#sso_error=failed", limited.headers[HttpHeaders.Location], path)
                assertEquals(listOf("no-store"), limited.headers.getAll(HttpHeaders.CacheControl), path)
                assertNotNull(limited.headers[HttpHeaders.RetryAfter], path)
            }
            val exchange = browser.postJson("/api/v1/login/sso/exchange", SsoExchangeRequest("a".repeat(43)))
            assertEquals(HttpStatusCode.TooManyRequests, exchange.status)
            // ONE coalesced line for the bucket, the path only (never the query: it carries the provider's code and state).
            val lines = audit.events.filter { it.message == "rate_limit.exceeded" && it.hasKeyValue("bucket", "sso") }
            assertEquals(1, lines.size)
            val values = lines.single().keyValuePairs.map { it.value.toString() }
            assertTrue(values.none { "provider-code" in it || "provider-state" in it })
        }
    }

    @Test
    fun `the throttle's redirect is the twin of the flow's failed location`() {
        // plugins/ErrorHandling.kt cannot import auth.sso, so it spells the location; this pins the two together.
        assertEquals("/login#sso_error=failed", ch.nokillswit.auth.sso.ssoErrorLocation(ch.nokillswit.auth.sso.SSO_ERROR_FAILED))
    }

    @Test
    fun `the development default is 300 a minute and a disabled sign-in is not on the bucket at all`() = testApplication {
        configureApp()
        startApplication()
        // Development default: 300 a minute (production's 120 is pinned in SsoProtocolTest's production boot).
        with(RateLimits) { assertEquals(300, application.ssoLimit()) }
        val browser = createClient {
            testClientDefaults()
            followRedirects = false
        }
        repeat(5) { assertEquals(HttpStatusCode.NotFound, browser.get("/api/v1/login/sso/start").status) }
    }
}
