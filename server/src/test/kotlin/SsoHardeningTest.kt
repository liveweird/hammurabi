package ch.nokillswit

import ch.nokillswit.auth.LoginResponse
import ch.nokillswit.auth.sso.SsoFlowException
import ch.nokillswit.auth.sso.guardedQuery
import ch.nokillswit.users.UserRole
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import io.ktor.client.call.body
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLDecodeException
import io.ktor.http.contentType
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The Okta sign-in's hardening (`security.md` "SSO login (OIDC)"): malformed client input is a refusal, never a logged 500 and never an
 * ended attempt; the process-wide token budget; HEAD never runs the flow; alternate spellings of a route keep its `no-store` and its
 * bucket; the production cookie is read and cleared under its own name; one code is redeemed once even concurrently; and nothing secret
 * reaches ANY log line. It shares the rig and the fake provider of `SsoProtocolTest`.
 */
class SsoHardeningTest {
    private fun rootLog() = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)

    private fun List<ILoggingEvent>.errors() = filter { it.level.isGreaterOrEqual(Level.ERROR) }

    private fun HttpResponse.location() = headers[HttpHeaders.Location]

    // --- malformed client input (M1) ---

    @Test
    fun `a malformed escape in the attempt cookie is the normal refusal, never a 500 or an ERROR line, on the callback and the exchange`() =
        testApplication {
            val rig = ssoRig()
            val user = linkedSsoUser("sso-cookie-escape")
            val (attempt, handoff) = rig.handoff(user)
            val log = rootLog()
            try {
                val malformed = listOf("%", "%zz", "%E0%A4%A", "a%2", "%00").map { "hammurabi_sso=$it" }
                for (bad in malformed) {
                    val callback = rig.callback(attempt, "any-code", cookie = bad)
                    assertEquals("/login#sso_error=expired", callback.location(), bad)
                    val exchange = rig.exchange(handoff, bad)
                    assertEquals(HttpStatusCode.Unauthorized, exchange.status, bad)
                }
                assertEquals(emptyList(), log.events.errors().map { it.formattedMessage }, "no ERROR line for a client's malformed cookie")
                val raw = log.events.map { it.formattedMessage }
                assertTrue(raw.none { "%zz" in it || "%E0" in it }, "the raw cookie text is never logged")
            } finally {
                log.detach()
            }
            // None of that burned the hand-off: the browser it is bound to still redeems it.
            assertEquals(HttpStatusCode.OK, rig.exchange(handoff, attempt.cookie).status)
        }

    @Test
    fun `an undecodable callback query is its own refusal that keeps the cookie`() {
        // A test client never sends a lone `%` (it decodes the URL it is given and throws), and on the real Netty engine Ktor answers it
        // with its own fixed 400 before any handler: so the handler's guard (the second line) is driven directly.
        val refusal = assertFailsWith<SsoFlowException> { guardedQuery { throw URLDecodeException("marker-%zz-leak") } }
        assertEquals("callback_query_malformed", refusal.reason)
        assertEquals("failed", refusal.error)
        assertFalse(refusal.clearCookie, "a request that could be someone else's must not end the owner's attempt")
        assertFalse("marker" in refusal.message.orEmpty(), "the raw text is never carried")
        val ordinary = guardedQuery { io.ktor.http.parametersOf("code" to listOf("a")) }
        assertEquals("a", ordinary["code"])
    }

    @Test
    fun `a URL decode failure anywhere is a fixed 400 that echoes nothing and writes no ERROR line`() = testApplication {
        configureApp()
        startApplication()
        // A route-independent probe of the net in ErrorHandling: whichever route decodes lazily and throws, the input is the fault.
        application.routing {
            get("/api/v1/scratch-decode") { throw URLDecodeException("marker-%zz-leak") }
        }
        val log = rootLog()
        try {
            val response = createClient { }.get("/api/v1/scratch-decode")
            assertEquals(HttpStatusCode.BadRequest, response.status)
            val body = response.bodyAsText()
            assertTrue("malformed percent-encoding" in body && "marker" !in body && "%zz" !in body, body)
            assertEquals(listOf("no-store"), response.headers.getAll(HttpHeaders.CacheControl))
            assertEquals(emptyList(), log.events.errors().map { it.formattedMessage })
            assertTrue(log.events.none { "marker" in it.formattedMessage })
        } finally {
            log.detach()
        }
    }

    // --- HEAD ---

    @Test
    fun `HEAD on the start and the callback never runs the flow`() = testApplication {
        val rig = ssoRig()
        val user = linkedSsoUser("sso-head")
        val attempt = rig.start()
        val code = rig.grant(attempt, user)
        val log = withAuditCapture { audit ->
            val start = rig.head("/api/v1/login/sso/start")
            assertEquals(HttpStatusCode.Found, start.status)
            assertEquals("/login", start.location())
            start.assertNoStore()
            start.setsNoCookie()
            val callback = rig.head("/api/v1/login/sso/callback?code=$code&state=${attempt.state}", attempt.cookie)
            assertEquals(HttpStatusCode.Found, callback.status)
            assertEquals("/login", callback.location())
            callback.assertNoStore()
            callback.setsNoCookie()
            assertEquals(emptyList(), audit.events.map { it.message }.filter { it.startsWith("login.sso") }, "the flow did not run")
            audit
        }
        assertNotNull(log)
        assertEquals(0, rig.provider.tokenRequests.size)
        // The state was not burned by the HEAD: the genuine callback still works.
        assertTrue(assertNotNull(rig.callback(attempt, code).location()).startsWith("/login/sso#code="))
    }

    @Test
    fun `a throttled HEAD is the same redirect as a throttled GET`() = testApplication {
        val rig = ssoRig("security.rateLimit.ssoPerMinute" to "1")
        assertEquals(HttpStatusCode.Found, rig.get("/api/v1/login/sso/start").status, "the one token of the minute")
        val head = rig.head("/api/v1/login/sso/callback?code=a&state=b")
        assertEquals(HttpStatusCode.Found, head.status)
        assertEquals("/login#sso_error=failed", head.location())
        head.assertNoStore()
        val get = rig.get("/api/v1/login/sso/callback?code=a&state=b")
        assertEquals("/login#sso_error=failed", get.location())
    }

    // --- alternate spellings keep the headers and the bucket ---

    @Test
    fun `an alternate spelling of the exchange is still no-store and still in the sso bucket`() = testApplication {
        val rig = ssoRig("security.rateLimit.ssoPerMinute" to "3")
        // A plain client: these spellings are not spec paths, which the conformance plugin would rightly flag.
        val plain = rig.plain
        suspend fun post(path: String) = plain.post(path) {
            contentType(ContentType.Application.Json)
            setBody("""{"code":"${"a".repeat(43)}"}""")
        }
        // `/%61pi/...` changes the PREFIX itself: a raw `startsWith("/api/")` would miss it (`CachingHeaders` uses `routedPath`).
        for (path in listOf("/api/v1//login/sso/exchange", "/api/v1/login/sso/%65xchange", "/%61pi/v1/login/sso/exchange")) {
            val response = post(path)
            assertEquals(HttpStatusCode.Unauthorized, response.status, path)
            assertEquals(listOf("no-store"), response.headers.getAll(HttpHeaders.CacheControl), path)
        }
        // The bucket is two a minute: the three above spent it (the throttled one is still `no-store`).
        val limited = post("/api/v1/%6Cogin/sso/exchange")
        assertEquals(HttpStatusCode.TooManyRequests, limited.status, "the fourth spelling met the same per-IP bucket")
        assertEquals(listOf("no-store"), limited.headers.getAll(HttpHeaders.CacheControl))
    }

    // --- headers ---

    @Test
    fun `every kind of redirect carries the security headers and no-store`() = testApplication {
        val rig = ssoRig()
        val user = linkedSsoUser("sso-headers")
        val start = rig.get("/api/v1/login/sso/start")
        val attempt = rig.start()
        val success = rig.callback(attempt, rig.grant(attempt, user))
        val failure = rig.callback(attempt, "x", cookie = null)
        for ((label, response) in listOf("start" to start, "callback" to success, "refusal" to failure)) {
            assertEquals(HttpStatusCode.Found, response.status, label)
            assertNotNull(response.headers["Content-Security-Policy"], label)
            assertEquals("nosniff", response.headers["X-Content-Type-Options"], label)
            assertEquals("no-referrer", response.headers["Referrer-Policy"], label)
            assertEquals("DENY", response.headers["X-Frame-Options"], label)
            response.assertNoStore()
        }
    }

    // --- production ---

    @Test
    fun `in production the callback and the exchange read the host-prefixed cookie and the clearing cookie carries its name and flags`() =
        testApplication {
            withSeedRestored {
                val rig = ssoRig(
                    "bootstrap.adminInitialPassword" to "rotated-${UUID.randomUUID()}",
                    "jwt.secret" to strongJwtSecret(),
                    "security.encryption.key" to strongEncryptionKey(),
                    "mail.transport" to "disabled",
                    "http.behindProxy" to "true",
                    production = true,
                    issuer = PRODUCTION_ISSUER,
                )
                val user = linkedSsoUser("sso-prod", issuer = PRODUCTION_ISSUER)
                val attempt = rig.start()
                assertTrue(attempt.cookie.startsWith("__Host-hammurabi_sso="))
                val callback = rig.callback(attempt, rig.grant(attempt, user))
                assertTrue(assertNotNull(callback.location()).startsWith("/login/sso#code="), "the callback read the __Host- cookie")
                val handoff = assertNotNull(callback.location()).substringAfter("#code=")
                val exchange = rig.exchange(handoff, attempt.cookie)
                assertEquals(HttpStatusCode.OK, exchange.status, "the exchange read the __Host- cookie")
                assertEquals(user.id, exchange.body<LoginResponse>().userId)
                val cleared = assertNotNull(exchange.headers.getAll(HttpHeaders.SetCookie)?.singleOrNull())
                assertTrue(cleared.startsWith("__Host-hammurabi_sso=;") || cleared.startsWith("__Host-hammurabi_sso=\"\";"), cleared)
                for (attribute in listOf("Secure", "HttpOnly", "SameSite=Lax", "Path=/", "Max-Age=0")) {
                    assertTrue(attribute in cleared, "$attribute in $cleared")
                }
                assertFalse("Domain" in cleared)
                // A refusal clears it under the same name too.
                val other = rig.start()
                val cancelled = rig.get("/api/v1/login/sso/callback?state=${other.state}&error=access_denied", other.cookie)
                val clearing = assertNotNull(cancelled.headers.getAll(HttpHeaders.SetCookie)?.singleOrNull())
                assertTrue(clearing.startsWith("__Host-hammurabi_sso=") && "Secure" in clearing && "Path=/" in clearing, clearing)
            }
        }

    // --- one code, one redemption ---

    /**
     * Honest limit: the consume is synchronized, and on the test engine the six requests are largely serialised, so this may
     * NOT fail if the lock were missing; it pins the contract (exactly one 200) and catches a gross regression, not a lost race.
     */
    @Test
    fun `two concurrent exchanges of one hand-off code redeem it exactly once`() = testApplication {
        val rig = ssoRig()
        val user = linkedSsoUser("sso-concurrent")
        val (attempt, handoff) = rig.handoff(user)
        val statuses = coroutineScope {
            (1..6).map { async { rig.exchange(handoff, attempt.cookie).status } }.awaitAll()
        }
        assertEquals(1, statuses.count { it == HttpStatusCode.OK }, "$statuses")
        assertEquals(5, statuses.count { it == HttpStatusCode.Unauthorized }, "$statuses")
    }

    // --- nothing secret reaches any log ---

    @Test
    fun `no logger ever sees a code, state, nonce, hand-off, ID token, cookie, email, subject or the client secret`() = testApplication {
        val rig = ssoRig()
        val user = linkedSsoUser("sso-markers")
        val other = linkedSsoUser("sso-markers-other")
        val log = rootLog()
        val secrets = mutableListOf(SSO_TEST_CLIENT_SECRET, user.email, user.subject, other.email, other.subject)
        try {
            // A whole sign-in.
            val (attempt, handoff) = rig.handoff(user)
            secrets += listOf(attempt.state, attempt.nonce, attempt.challenge, attempt.cookie.substringAfter('='), handoff)
            secrets += rig.provider.grants.keys
            assertEquals(HttpStatusCode.OK, rig.exchange(handoff, attempt.cookie).status)
            // And a refusal of every kind.
            for (mode in listOf(
                FakeTokenMode.WRONG_NONCE, FakeTokenMode.EMAIL_UNVERIFIED, FakeTokenMode.TOKEN_REFUSED, FakeTokenMode.TRANSPORT_FAILURE,
                FakeTokenMode.INTERNAL_FAILURE, FakeTokenMode.AUTH_TIME_MISSING, FakeTokenMode.AUTH_TIME_STALE,
            )) {
                val a = rig.start()
                secrets += listOf(a.state, a.nonce, a.cookie.substringAfter('='))
                secrets += rig.grant(a, user, mode).also { rig.callback(a, it) }
            }
            val unlinked = rig.start()
            rig.callback(unlinked, rig.grant(unlinked, user, subject = other.subject, email = other.email))
            val replay = rig.start()
            val replayCode = rig.grant(replay, user)
            rig.callback(replay, replayCode)
            rig.callback(replay, replayCode)
            secrets += replayCode
            rig.get("/api/v1/login/sso/callback?code=a&code=b&state=${replay.state}", replay.cookie)
            rig.exchange("z".repeat(43), "hammurabi_sso=%zz")
            secrets += rig.provider.idTokens
            assertTrue(rig.provider.idTokens.isNotEmpty())

            val texts = log.events.flatMap { event ->
                listOf(event.formattedMessage, event.loggerName, event.throwableProxy?.message.orEmpty()) +
                    event.keyValuePairs.orEmpty().map { "${it.key}=${it.value}" } + event.argumentArray.orEmpty().map { "$it" }
            }
            val sawAudit = texts.any { "login.sso_failure" in it } && texts.any { "login.sso_success" in it }
            assertTrue(sawAudit, "the capture sees the audit lines")
            for (secret in secrets.filter { it.length >= 8 }) {
                assertTrue(texts.none { secret in it }, "a log line carries a secret of ${secret.length} characters: ${secret.take(6)}...")
            }
            assertEquals(emptyList(), log.events.errors().map { it.formattedMessage }, "no ERROR line for any of it")
        } finally {
            log.detach()
        }
    }

    // --- attribution ---

    @Test
    fun `a hand-off is audited when issued and a sign-in names the account`() = testApplication {
        val rig = ssoRig()
        val user = linkedSsoUser("sso-attribution")
        withAuditCapture { audit ->
            val (attempt, handoff) = rig.handoff(user)
            val issued = audit.events.single { it.message == "login.sso_handoff_issued" }
            assertTrue(issued.hasKeyValue("userId", user.id.toLong()))
            assertEquals(HttpStatusCode.OK, rig.exchange(handoff, attempt.cookie).status)
            assertTrue(audit.events.single { it.message == "login.sso_success" }.hasKeyValue("userId", user.id.toLong()))
            assertTrue(audit.events.none { it.keyValuePairs.orEmpty().any { pair -> user.email in "${pair.value}" } })
        }
        assertEquals(UserRole.USER, assertNotNull(TestUsers.service.read(user.id)).role)
    }

    private companion object {
        const val PRODUCTION_ISSUER = "https://idp.example.test/oauth2/default"
    }
}
