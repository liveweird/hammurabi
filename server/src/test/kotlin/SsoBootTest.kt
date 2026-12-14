package ch.nokillswit

import ch.nokillswit.auth.sso.GuardedSsoHttp
import ch.nokillswit.auth.sso.SsoConfig
import ch.nokillswit.auth.sso.SsoConfigKey
import ch.nokillswit.auth.sso.SsoHttpException
import ch.nokillswit.auth.sso.SsoHttpKey
import ch.nokillswit.auth.sso.readSsoConfig
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `sso.*` fails closed (`auth/sso/SsoConfig.kt`, `configureSsoConfig`): every refusal is a startup error that names the KEY, never the
 * value. The matrix is `readSsoConfig` itself (no application, so no database); the later tests boot the real module.
 */
class SsoBootTest {
    private fun config(vararg overrides: Pair<String, String>) = MapApplicationConfig(
        "sso.enabled" to "true",
        "sso.label" to "",
        "sso.issuer" to ISSUER,
        "sso.clientId" to "client-id",
        "sso.clientSecret" to SECRET,
        "sso.redirectUri" to "",
        *overrides,
    )

    private fun read(
        vararg overrides: Pair<String, String>,
        development: Boolean = false,
        mailAppUrl: String? = "https://hammurabi.example.com",
    ): SsoConfig? = readSsoConfig(config(*overrides), development, mailAppUrl)

    /** The refusal's message, which never carries the secret or a marker planted in a value. */
    private fun refusal(
        vararg overrides: Pair<String, String>,
        development: Boolean = false,
        mailAppUrl: String? = "https://hammurabi.example.com",
    ): String = assertFailsWith<IllegalStateException> { read(*overrides, development = development, mailAppUrl = mailAppUrl) }
        .message.orEmpty().also { message ->
            for (leak in listOf(SECRET, "marker-leak", "u:p", "client-id")) {
                assertFalse(leak in message, "the value $leak reached: $message")
            }
        }

    // --- a good configuration ---

    @Test
    fun `a complete production configuration is read, the issuer kept exactly and the secret masked in toString`() {
        val sso = assertNotNull(read("sso.label" to "  Company SSO  ", "sso.clientId" to " client-id ", "sso.clientSecret" to " $SECRET "))
        assertEquals("Company SSO", sso.label)
        assertEquals(ISSUER, sso.issuer)
        assertEquals("client-id", sso.clientId)
        assertEquals(SECRET, sso.clientSecret)
        assertEquals("openid email", sso.scopes, "the scopes are fixed: the subject and the verified email")
        assertEquals("https://hammurabi.example.com/api/v1/login/sso/callback", sso.redirectUri)
        assertEquals("$ISSUER/.well-known/openid-configuration", sso.discoveryUrl)
        assertFalse(sso.development)
        assertFalse(SECRET in sso.toString() || "client-id" in sso.toString(), sso.toString())
        assertTrue("***" in sso.toString() && "idp.example.com" in sso.toString(), sso.toString())
        assertEquals("Okta", assertNotNull(read()).label, "a blank label is Okta")
    }

    @Test
    fun `the token-call budgets default to 300 a minute and 6 a source and a malformed one refuses startup naming the key only`() {
        assertEquals(300, assertNotNull(read()).tokenCallsPerMinute)
        assertEquals(6, assertNotNull(read()).tokenCallsPerSourcePerMinute)
        assertEquals(5, assertNotNull(read("sso.tokenCallsPerMinute" to "5")).tokenCallsPerMinute)
        assertEquals(2, assertNotNull(read("sso.tokenCallsPerSourcePerMinute" to "2")).tokenCallsPerSourcePerMinute)
        for (key in listOf("sso.tokenCallsPerMinute", "sso.tokenCallsPerSourcePerMinute")) {
            for (bad in listOf("0", "-1", "abc", "", "100001", "1.5")) {
                val message = refusal(key to bad)
                assertTrue(key in message, "$key '$bad': $message")
            }
            // Ignored while the sign-in is off, like every other `sso.*` key.
            assertNull(read("sso.enabled" to "false", key to "abc"))
        }
    }

    @Test
    fun `disabled reads as null whatever else is set, and enabled is a strict boolean`() {
        assertNull(read("sso.enabled" to "false", "sso.issuer" to "not a url", "sso.clientSecret" to ""))
        assertNull(readSsoConfig(MapApplicationConfig("sso.enabled" to "false"), false, null))
        for (bad in listOf("yes", "1", "TRUE ish", "", "on")) {
            val message = refusal("sso.enabled" to bad)
            assertTrue("sso.enabled" in message && "true or false" in message, "'$bad': $message")
        }
        val absent = assertFailsWith<IllegalStateException> { readSsoConfig(MapApplicationConfig(), false, null) }
        assertTrue("sso.enabled" in absent.message.orEmpty())
        assertTrue("sso.enabled" in refusal("sso.enabled" to " true "), "no trimming: exactly true or false (requireConfigBoolean)")
        assertTrue("sso.enabled" in refusal("sso.enabled" to " false "), "no trimming: exactly true or false (requireConfigBoolean)")
        assertTrue("sso.enabled" in refusal("sso.enabled" to "TRUE"), "strict: only true and false, in lower case")
    }

    // --- enabled needs everything ---

    @Test
    fun `enabled without an issuer, a client id, a secret or a redirect refuses startup naming the variable`() {
        assertTrue("SSO_ISSUER" in refusal("sso.issuer" to ""))
        assertTrue("SSO_ISSUER" in refusal("sso.issuer" to "   "))
        assertTrue("SSO_CLIENT_ID" in refusal("sso.clientId" to "  "))
        assertTrue("SSO_CLIENT_SECRET" in refusal("sso.clientSecret" to ""))
        val redirect = refusal(mailAppUrl = null)
        assertTrue("SSO_REDIRECT_URI" in redirect && "MAIL_APP_URL" in redirect, redirect)
        // Any of them missing from the config source altogether is the same refusal.
        assertTrue("SSO_ISSUER" in assertFailsWith<IllegalStateException> {
            readSsoConfig(MapApplicationConfig("sso.enabled" to "true"), false, "https://h.example.com")
        }.message.orEmpty())
    }

    @Test
    fun `the redirect defaults to the mail origin and may be set explicitly, only ever at the callback path`() {
        val explicit = "https://sso.example.com/api/v1/login/sso/callback"
        assertEquals(explicit, read("sso.redirectUri" to explicit)?.redirectUri)
        assertEquals(explicit, read("sso.redirectUri" to " $explicit ", mailAppUrl = null)?.redirectUri)
        val local = "http://localhost:8090/api/v1/login/sso/callback"
        assertEquals(local, read(mailAppUrl = "http://localhost:8090", development = true)?.redirectUri)
        assertEquals(local, read("sso.redirectUri" to local, mailAppUrl = null, development = true)?.redirectUri)
        for (bad in listOf(
            "https://sso.example.com/wrong", "https://sso.example.com/api/v1/login/sso/callback/", "https://sso.example.com",
            "https://sso.example.com/api/v1/login/sso/callback?x=1", "https://sso.example.com/api/v1/login/sso/callback#f",
            "https://u:p@sso.example.com/api/v1/login/sso/callback", "ftp://sso.example.com/api/v1/login/sso/callback",
            "http://sso.example.com/api/v1/login/sso/callback", "https://sso.example.com:0/api/v1/login/sso/callback",
            "https://sso.example.com:/api/v1/login/sso/callback", "/api/v1/login/sso/callback", "not a url",
            "https:///api/v1/login/sso/callback",
            "https://sso.example.com/api/v1/login/sso/callback/" + "x".repeat(2048),
        )) {
            assertTrue("sso.redirectUri" in refusal("sso.redirectUri" to bad), bad)
        }
    }

    @Test
    fun `values are bounded and carry no control characters`() {
        for ((key, limit) in listOf("sso.label" to 50, "sso.clientId" to 512, "sso.clientSecret" to 4096)) {
            assertNotNull(read(key to "k".repeat(limit)), "$key at its bound")
            assertTrue(key in refusal(key to "k".repeat(limit + 1)), "$key over its bound")
            assertTrue(key in refusal(key to "bad\u0001value"), "$key with a control character")
            assertTrue(key in refusal(key to "bad\nvalue"), "$key with a newline")
        }
    }

    @Test
    fun `hidden direction characters are refused in the label, the issuer, the client id and the secret`() {
        for (hidden in listOf('\u202E', '\u2066', '\u2028', '\u200E', '\u061C')) {
            for (key in listOf("sso.label", "sso.clientId", "sso.clientSecret")) {
                assertTrue(key in refusal(key to "ok${hidden}value"), "$key with U+${hidden.code.toString(16)}")
            }
            val message = refusal("sso.issuer" to "https://idp.example.com/oauth2${hidden}marker-leak")
            assertTrue("sso.issuer" in message && "hidden direction" in message, message)
        }
        assertNotNull(read("sso.label" to "Zażółć gęślą jaźń \u200D"), "ordinary non-ASCII text is fine")
    }

    // --- the issuer ---

    @Test
    fun `the issuer is compared exactly, so a trailing slash is kept and whitespace is refused, not trimmed`() {
        val slashed = assertNotNull(read("sso.issuer" to "$ISSUER/"))
        assertEquals("$ISSUER/", slashed.issuer)
        assertEquals("$ISSUER/.well-known/openid-configuration", slashed.discoveryUrl, "no doubled slash in the well-known URL")
        val bare = read("sso.issuer" to "https://idp.example.com")
        assertEquals("https://idp.example.com/.well-known/openid-configuration", bare?.discoveryUrl)
        for (padded in listOf(" $ISSUER", "$ISSUER ", "$ISSUER\n", "\t$ISSUER")) {
            assertTrue("sso.issuer" in refusal("sso.issuer" to padded), "'$padded' is not trimmed into validity")
        }
    }

    @Test
    fun `the issuer is at most 512 characters and an absolute URL without credentials, query or fragment`() {
        val exactly512 = "https://idp.example.com/" + "x".repeat(512 - "https://idp.example.com/".length)
        assertEquals(512, exactly512.length)
        assertEquals(exactly512, read("sso.issuer" to exactly512)?.issuer)
        val tooLong = refusal("sso.issuer" to exactly512 + "x")
        assertTrue("sso.issuer" in tooLong && "512" in tooLong, tooLong)
        val shapes = listOf(
            "not a url", "idp.example.com", "//idp.example.com", "https:///oauth2", "https://", "ftp://idp.example.com",
            "https://u:p@marker-leak.example.com", "https://marker-leak.example.com/path?query=yes",
            "https://marker-leak.example.com/path#fragment", "https://marker-leak.example.com:0", "https://marker-leak.example.com:70000",
            "https://marker-leak.example.com:", "https://marker_leak.example.com", "http://marker-leak.example.com/oauth2/default",
        )
        for (bad in shapes) {
            val message = refusal("sso.issuer" to bad)
            assertTrue("sso.issuer" in message, "$bad: $message")
        }
        val withPort = "https://idp.example.com:8443/oauth2/default"
        assertEquals(withPort, read("sso.issuer" to withPort)?.issuer)
    }

    @Test
    fun `production refuses an address-literal issuer without relying on anything listening, and never echoes it`() {
        for (bad in listOf(
            "https://10.0.0.5", "https://127.0.0.1:8443/marker-leak", "https://[::1]", "https://[fd12:3456::1]/oauth2",
            "https://203.0.113.10", "https://169.254.169.254",
        )) {
            val message = refusal("sso.issuer" to bad)
            assertTrue("sso.issuer" in message && "DNS host name" in message, "$bad: $message")
        }
        // The spellings the JDK would read as an address (or java.net.URI cannot parse as a host at all) never become a DNS name either.
        for (bad in listOf("https://2130706433", "https://0x7f.1", "https://01.2.3.4.5", "https://0177.0.0.1")) {
            assertTrue("sso.issuer" in refusal("sso.issuer" to bad), bad)
        }
        // A DNS name that resolves to loopback is a valid production origin; what it resolves to is the guarded DNS's to refuse.
        assertNotNull(read("sso.issuer" to "https://localhost:8443"))
    }

    @Test
    fun `development takes http, a DNS name and a loopback or private literal, never a link-local, metadata or reserved one`() {
        val http = assertNotNull(read("sso.issuer" to "http://idp.example.com/oauth2/default", development = true))
        assertEquals("http://idp.example.com/oauth2/default", http.issuer)
        assertTrue(http.development)
        assertNotNull(read("sso.issuer" to "http://localhost:18091/oauth2/default", development = true))
        for (ok in listOf(
            "http://127.0.0.1:18091/issuer", "http://[::1]:1/x", "http://10.0.0.5", "http://192.168.65.2:18081", "http://[fd12:3456::1]",
            "https://127.0.0.1",
        )) {
            assertNotNull(read("sso.issuer" to ok, development = true), ok)
        }
        for (bad in listOf(
            "http://169.254.169.254", "http://169.254.0.7:8080", "http://100.100.100.200", "http://168.63.129.16",
            "http://[fd00:ec2::254]", "http://[fe80::1]", "http://240.0.0.1", "http://0.0.0.0", "http://224.0.0.1",
        )) {
            val message = refusal("sso.issuer" to bad, development = true)
            assertTrue("sso.issuer" in message && "not even in development" in message, "$bad: $message")
        }
        for (bad in listOf("http://0x7f.1", "http://2130706433", "http://01.2.3.4.5")) {
            assertTrue("sso.issuer" in refusal("sso.issuer" to bad, development = true), bad)
        }
    }

    // --- the module, booted ---

    private fun ApplicationTestBuilder.productionApp(vararg overrides: Pair<String, String>) {
        configureApp(
            "jwt.secret" to strongJwtSecret(), "security.encryption.key" to strongEncryptionKey(),
            "mail.transport" to "disabled", *overrides,
        )
        serverConfig { developmentMode = false }
    }

    private suspend fun startupMessage(start: suspend () -> Unit): String {
        val failure = assertNotNull(runCatching { start() }.exceptionOrNull(), "startup must fail closed")
        return generateSequence(failure) { it.cause }.mapNotNull { it.message }.joinToString(" | ")
    }

    @Test
    fun `a default boot publishes no provider and no client, and says once that the sign-in is off`() = testApplication {
        val log = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
        try {
            configureApp()
            startApplication()
            assertNull(application.attributes[SsoConfigKey].config)
            assertFalse(application.attributes.contains(SsoHttpKey), "a disabled sign-in builds no client")
            val lines = log.events.filter { "Okta sign-in" in it.formattedMessage }
            assertEquals(listOf("Okta sign-in is off"), lines.map { it.formattedMessage })
            assertEquals(ch.qos.logback.classic.Level.INFO, lines.single().level)
        } finally {
            log.detach()
        }
    }

    @Test
    fun `an enabled development boot publishes the guarded client, logs the host only and closes the client on stop`() {
        var client: GuardedSsoHttp? = null
        testApplication {
            val log = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
            try {
                configureApp(
                    "sso.enabled" to "true", "sso.issuer" to "http://127.0.0.1:18091/oauth2/default",
                    "sso.clientId" to "boot-client-id", "sso.clientSecret" to SECRET,
                )
                startApplication()
                val published = assertNotNull(application.attributes[SsoConfigKey].config)
                assertEquals("http://127.0.0.1:18091/oauth2/default", published.issuer)
                assertEquals("https://localhost:8090/api/v1/login/sso/callback", published.redirectUri, "the mail origin plus the callback")
                client = assertIs<GuardedSsoHttp>(application.attributes[SsoHttpKey])
                assertFalse(client.client.dispatcher.executorService.isShutdown)
                val lines = log.events.map { it.formattedMessage }.filter { "Okta sign-in" in it }
                assertTrue(lines.any { "127.0.0.1" in it }, lines.toString())
                assertTrue(lines.none { SECRET in it || "boot-client-id" in it || "http://" in it }, "the host only: $lines")
                assertFalse(log.events.any { SECRET in it.formattedMessage }, "no line carries the secret")
            } finally {
                log.detach()
            }
        }
        assertTrue(assertNotNull(client).client.dispatcher.executorService.isShutdown, "closed on ApplicationStopped")
    }

    @Test
    fun `an incomplete enabled boot fails closed in any mode`() = testApplication {
        configureApp("sso.enabled" to "true", "sso.issuer" to "http://127.0.0.1:18091", "sso.clientId" to "id", "sso.clientSecret" to "")
        assertStartupFails("SSO_CLIENT_SECRET") { startApplication() }
    }

    @Test
    fun `a malformed enabled flag fails the boot closed`() = testApplication {
        configureApp("sso.enabled" to "maybe")
        assertStartupFails("sso.enabled") { startApplication() }
    }

    @Test
    fun `production refuses an http issuer and an address-literal issuer at boot`() {
        val issuers = listOf(
            "http://idp.example.com/oauth2/default", "https://10.0.0.5/oauth2/default", "https://127.0.0.1:8443", "https://[::1]",
        )
        for (issuer in issuers) {
            testApplication {
                productionApp("sso.enabled" to "true", "sso.issuer" to issuer, "sso.clientId" to "id", "sso.clientSecret" to SECRET)
                val message = startupMessage { startApplication() }
                assertTrue("sso.issuer" in message, message)
                assertFalse(SECRET in message || issuer in message, "the value never reaches the startup error: $message")
            }
        }
    }

    @Test
    fun `the fail-closed order is JWT, mail, crypto, Toadie, SSO, DB password, seed passwords`() {
        val brokenSso = arrayOf(
            "sso.enabled" to "true", "sso.issuer" to "https://10.0.0.5", "sso.clientId" to "id", "sso.clientSecret" to SECRET,
        )
        // Crypto (the burned dev key) comes before SSO...
        testApplication {
            configureApp("jwt.secret" to strongJwtSecret(), "mail.transport" to "disabled", *brokenSso)
            serverConfig { developmentMode = false }
            val message = startupMessage { startApplication() }
            assertTrue("Data encryption key" in message && "sso.issuer" !in message, message)
        }
        // ...Toadie comes before SSO...
        testApplication {
            productionApp("toadie.enabled" to "true", "toadie.baseUrl" to "http://toadie.example.com", "toadie.apiKey" to "k", *brokenSso)
            val message = startupMessage { startApplication() }
            assertTrue("toadie.baseUrl" in message && "sso.issuer" !in message, message)
        }
        // ...and SSO comes before the database password.
        testApplication {
            productionApp("postgres.password" to "hammurabi", *brokenSso)
            val message = startupMessage { startApplication() }
            assertTrue("sso.issuer" in message && "POSTGRES_PASSWORD" !in message, message)
        }
        // With SSO sound, the next check in line is the one that speaks.
        testApplication {
            productionApp(
                "postgres.password" to "hammurabi", "sso.enabled" to "true", "sso.issuer" to "https://idp.example.com",
                "sso.clientId" to "id", "sso.clientSecret" to SECRET,
            )
            assertStartupFails("POSTGRES_PASSWORD") { startApplication() }
        }
    }

    @Test
    fun `a production boot publishes a client that refuses an issuer which resolves to loopback`() = testApplication {
        val password = "rotated-${java.util.UUID.randomUUID()}"
        productionApp(
            "bootstrap.adminInitialPassword" to password,
            // `localhost` is a valid production origin (https, a DNS name); what it resolves to is what production refuses.
            "sso.enabled" to "true", "sso.issuer" to "https://localhost:8443", "sso.clientId" to "id", "sso.clientSecret" to SECRET,
        )
        withSeedRestored {
            startApplication()
            val client = assertIs<GuardedSsoHttp>(application.attributes[SsoHttpKey])
            withAuditCapture { audit ->
                assertFailsWith<SsoHttpException> { client.getJson("https://localhost:8443/.well-known/openid-configuration") }
                assertTrue(audit.events.any { it.message == "outbound.blocked" && it.hasKeyValue("host", "localhost") })
            }
        }
    }

    private companion object {
        const val ISSUER = "https://idp.example.com/oauth2/default"
        const val SECRET = "sso-secret-marker-5d1e"
    }
}
