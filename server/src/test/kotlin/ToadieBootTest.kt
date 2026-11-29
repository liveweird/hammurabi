package ch.nokillswit

import ch.nokillswit.toadie.DisabledToadieClient
import ch.nokillswit.toadie.HttpToadieClient
import ch.nokillswit.toadie.ToadieClientKey
import ch.nokillswit.toadie.ToadieConfig
import ch.nokillswit.toadie.ToadieConfigKey
import ch.nokillswit.toadie.ToadieFailure
import ch.nokillswit.toadie.ToadieResult
import ch.nokillswit.toadie.readToadieConfig
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.testApplication
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `toadie.*` fails closed (`toadie/ToadieConfig.kt`, `configureToadie`): every refusal is a startup error that names the KEY, never
 * the value. The matrix is `readToadieConfig` itself (no application, so no database); the last tests boot the real module.
 */
class ToadieBootTest {
    private fun config(vararg overrides: Pair<String, String>) = MapApplicationConfig(
        "toadie.enabled" to "true",
        "toadie.baseUrl" to "https://toadie.example.com",
        "toadie.apiKey" to KEY,
        "toadie.allowedCidrs" to "",
        "toadie.resyncIntervalSeconds" to "21600",
        "toadie.outbox.enabled" to "true",
        "toadie.outbox.intervalSeconds" to "15",
        *overrides,
    )

    private fun read(
        vararg overrides: Pair<String, String>,
        development: Boolean = false,
        mailAppUrl: String? = "https://hammurabi.example.com",
    ): ToadieConfig = readToadieConfig(config(*overrides), development, mailAppUrl)

    private fun refusal(
        vararg overrides: Pair<String, String>,
        development: Boolean = false,
        mailAppUrl: String? = "https://hammurabi.example.com",
    ): String = assertFailsWith<IllegalStateException> { read(*overrides, development = development, mailAppUrl = mailAppUrl) }
        .message.orEmpty().also { assertFalse(KEY in it, "the key never reaches a startup error: $it") }

    // --- a good configuration ---

    @Test
    fun `a complete production configuration is read, the origin normalised and the key masked in toString`() {
        val config = read("toadie.baseUrl" to "HTTPS://Toadie.Example.com:8443/", "toadie.allowedCidrs" to "10.20.0.0/16")
        val connection = assertNotNull(config.connection)
        assertTrue(config.enabled)
        assertEquals("https://Toadie.Example.com:8443", connection.baseUrl, "scheme lower-cased, trailing slash trimmed, host as written")
        assertEquals(Triple("https", "toadie.example.com", 8443), connection.origin.let { Triple(it.scheme, it.host, it.port) })
        assertEquals(KEY, connection.apiKey)
        assertTrue(connection.hosts.addressAllowed("toadie.example.com", InetAddress.getByName("10.20.1.5")))
        assertFalse(connection.hosts.addressAllowed("toadie.example.com", InetAddress.getByName("10.21.1.5")))
        assertEquals(21600, config.resyncIntervalSeconds)
        assertEquals(15, config.outboxIntervalSeconds)
        assertFalse(KEY in config.toString() || KEY in connection.toString(), "toString masks the key: $config")
        assertTrue("***" in config.toString())
    }

    @Test
    fun `a disabled integration reads as disabled whatever else is set, but its numbers are still validated`() {
        val off = read("toadie.enabled" to "false", "toadie.baseUrl" to "", "toadie.apiKey" to "")
        assertNull(off.connection)
        assertFalse(off.enabled)
        assertNull(read("toadie.enabled" to "false", "toadie.apiKey" to "", mailAppUrl = null).connection)
        assertTrue("toadie.resyncIntervalSeconds" in refusal("toadie.enabled" to "false", "toadie.resyncIntervalSeconds" to "299"))
        assertTrue("toadie.baseUrl" in refusal("toadie.enabled" to "false", "toadie.baseUrl" to "http://toadie.example.com"))
    }

    // --- enabled needs everything ---

    @Test
    fun `enabled without a base URL, a key or a mail origin refuses startup`() {
        assertTrue("TOADIE_BASE_URL" in refusal("toadie.baseUrl" to ""))
        assertTrue("TOADIE_API_KEY" in refusal("toadie.apiKey" to "   "))
        assertTrue("MAIL_APP_URL" in refusal(mailAppUrl = null))
        assertTrue("MAIL_APP_URL" in refusal(mailAppUrl = "  "))
    }

    @Test
    fun `a key that could split a header, or is absurdly long, is refused without being echoed`() {
        for (bad in listOf("two words", "line\nbreak", "tab\tkey", "café", "x".repeat(513))) {
            assertTrue("toadie.apiKey" in refusal("toadie.apiKey" to bad), "key refused: ${bad.length} chars")
        }
        assertEquals("k".repeat(512), assertNotNull(read("toadie.apiKey" to "k".repeat(512)).connection).apiKey)
    }

    // --- production: https and a DNS name ---

    @Test
    fun `production refuses http, an address literal and every non-origin shape, naming the key and not the value`() {
        val http = refusal("toadie.baseUrl" to "http://toadie.example.com")
        assertTrue("toadie.baseUrl" in http && "toadie.example.com" !in http, http)
        for (bad in listOf("https://10.0.0.5", "https://127.0.0.1:8443", "https://[::1]")) {
            val message = refusal("toadie.baseUrl" to bad)
            assertTrue("DNS host name" in message, "$bad: $message")
        }
        val shapes = listOf(
            "https://toadie.example.com/api", "https://u:p@toadie.example.com", "https://t.example.com?x=1", "ftp://t", "t.example.com",
        )
        for (bad in shapes) {
            val message = refusal("toadie.baseUrl" to bad)
            assertTrue("toadie.baseUrl" in message && "u:p" !in message, "$bad: $message")
        }
    }

    @Test
    fun `an unparseable or over-wide allowed range refuses startup naming toadie_allowedCidrs`() {
        for (bad in listOf("10.20.0.0/7", "0.0.0.0/0", "127.0.0.0/8", "169.254.0.0/16", "10.20.0.1/16", "not-a-cidr", "10.20.0.0/16,")) {
            assertTrue("toadie.allowedCidrs" in refusal("toadie.allowedCidrs" to bad), bad)
        }
        val orphan = refusal("toadie.enabled" to "false", "toadie.baseUrl" to "", "toadie.allowedCidrs" to "10.20.0.0/16")
        assertTrue("toadie.allowedCidrs" in orphan && "toadie.baseUrl" in orphan, orphan)
    }

    // --- development ---

    @Test
    fun `development takes http and an address literal, which skips the address check, but no range for a literal`() {
        val http = assertNotNull(read("toadie.baseUrl" to "http://host.docker.internal:18081", development = true).connection)
        assertEquals(Triple("http", "host.docker.internal", 18081), http.origin.let { Triple(it.scheme, it.host, it.port) })
        val literal = assertNotNull(read("toadie.baseUrl" to "http://127.0.0.1:18081", development = true).connection)
        assertEquals("127.0.0.1", literal.origin.host)
        assertEquals(80, assertNotNull(read("toadie.baseUrl" to "http://localhost", development = true).connection).origin.port)
        assertEquals("::1", assertNotNull(read("toadie.baseUrl" to "http://[::1]:8081", development = true).connection).origin.host)
        val range = "toadie.allowedCidrs" to "10.20.0.0/16"
        assertTrue("toadie.allowedCidrs" in refusal("toadie.baseUrl" to "http://127.0.0.1", range, development = true))
        // A DNS name keeps its range in development too.
        assertNotNull(read("toadie.baseUrl" to "http://toadie.local", range, development = true).connection)
    }

    @Test
    fun `a mail origin too long for Toadie's url bound refuses startup when enabled`() {
        // The rule's url is appUrl + "/adrs/" + an id of up to ten digits, and Toadie accepts at most 2000 characters.
        val longest = "https://" + "h".repeat(2000 - "https://".length - "/adrs/".length - 10)
        assertEquals(2000 - 16, longest.length)
        assertNotNull(read(mailAppUrl = longest).connection, "exactly at the bound")
        val message = refusal(mailAppUrl = longest + "h")
        assertTrue("mail.appUrl" in message && "2000" in message, message)
        assertNull(read("toadie.enabled" to "false", mailAppUrl = longest + "hhhh").connection, "a disabled integration builds no link")
    }

    @Test
    fun `development refuses a link-local, metadata or reserved address literal for Toadie`() {
        for (bad in listOf(
            "http://169.254.169.254", "http://169.254.0.7:8080", "http://100.100.100.200", "http://168.63.129.16",
            "http://[fd00:ec2::254]", "http://[fe80::1]", "http://240.0.0.1", "http://0.0.0.0", "http://224.0.0.1",
        )) {
            val message = refusal("toadie.baseUrl" to bad, development = true)
            assertTrue("toadie.baseUrl" in message && "not even in development" in message, "$bad: $message")
        }
        for (bad in listOf("http://0x7f.1", "http://2130706433", "http://01.2.3.4.5")) {
            assertTrue("toadie.baseUrl" in refusal("toadie.baseUrl" to bad, development = true), bad)
        }
        val fine = listOf("http://127.0.0.1:1", "http://10.0.0.5", "http://[::1]:1", "http://192.168.65.2:18081", "http://[fd12:3456::1]")
        for (ok in fine) {
            assertNotNull(read("toadie.baseUrl" to ok, development = true).connection, ok)
        }
    }

    // --- the numbers ---

    @Test
    fun `every numeric and boolean key is bounded or strict`() {
        for ((key, bad) in listOf(
            "toadie.resyncIntervalSeconds" to "299", "toadie.resyncIntervalSeconds" to "604801",
            "toadie.resyncIntervalSeconds" to "six hours",
            "toadie.outbox.intervalSeconds" to "0", "toadie.outbox.intervalSeconds" to "1", "toadie.outbox.intervalSeconds" to "14",
            "toadie.outbox.intervalSeconds" to "3601", "toadie.outbox.intervalSeconds" to "",
            "toadie.enabled" to "yes", "toadie.outbox.enabled" to "1",
        )) {
            assertTrue(key in refusal(key to bad), "$key = '$bad' must be refused")
        }
        val edge = read(
            "toadie.resyncIntervalSeconds" to "300", "toadie.outbox.intervalSeconds" to "3600", "toadie.outbox.enabled" to "false",
        )
        assertEquals(300, edge.resyncIntervalSeconds)
        assertEquals(3600, edge.outboxIntervalSeconds)
        assertFalse(edge.outboxEnabled)
        assertEquals(604_800, read("toadie.resyncIntervalSeconds" to "604800").resyncIntervalSeconds)
        val floor = read("toadie.outbox.intervalSeconds" to "15").outboxIntervalSeconds
        assertEquals(15, floor, "15 s is the floor: 20 rows must fit 80 calls a minute")
    }

    // --- the module, booted ---

    @Test
    fun `the module publishes a disabled client by default and a real one when enabled`() = testApplication {
        configureApp()
        startApplication()
        assertEquals(DisabledToadieClient, application.attributes[ToadieClientKey])
        assertFalse(application.attributes[ToadieConfigKey].enabled)
    }

    @Test
    fun `an enabled development boot publishes the guarded client and logs the host only`() = testApplication {
        val log = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
        try {
            configureApp("toadie.enabled" to "true", "toadie.baseUrl" to "http://127.0.0.1:18081/", "toadie.apiKey" to KEY)
            startApplication()
            assertIs<HttpToadieClient>(application.attributes[ToadieClientKey])
            val lines = log.events.map { it.formattedMessage }.filter { "Toadie conformance integration" in it }
            assertTrue(lines.any { "127.0.0.1" in it }, lines.toString())
            assertTrue(lines.none { KEY in it || "http://" in it }, "the host only, never the URL or the key: $lines")
        } finally {
            log.detach()
        }
    }

    @Test
    fun `an incomplete enabled boot fails closed in any mode`() = testApplication {
        configureApp("toadie.enabled" to "true", "toadie.baseUrl" to "http://127.0.0.1:18081", "toadie.apiKey" to "")
        assertStartupFails("TOADIE_API_KEY") { startApplication() }
    }

    @Test
    fun `enabled with a blank MAIL_APP_URL fails closed at boot`() = testApplication {
        configureApp("toadie.enabled" to "true", "toadie.baseUrl" to "http://127.0.0.1:18081", "toadie.apiKey" to KEY, "mail.appUrl" to "")
        assertStartupFails("MAIL_APP_URL") { startApplication() }
    }

    @Test
    fun `a production boot publishes a client that refuses a loopback Toadie`() = testApplication {
        val password = "rotated-${java.util.UUID.randomUUID()}"
        configureApp(
            "bootstrap.adminInitialPassword" to password,
            "jwt.secret" to strongJwtSecret(),
            "security.encryption.key" to strongEncryptionKey(),
            "mail.transport" to "disabled",
            "toadie.enabled" to "true",
            // `localhost` is a valid production origin (https, a DNS name); what it resolves to is what production refuses.
            "toadie.baseUrl" to "https://localhost:8443",
            "toadie.apiKey" to KEY,
        )
        serverConfig { developmentMode = false }
        withSeedRestored {
            startApplication()
            val client = application.attributes[ToadieClientKey]
            assertIs<HttpToadieClient>(client)
            withAuditCapture { audit ->
                assertEquals(ToadieResult.Failed(ToadieFailure.BLOCKED), client.getSummary("ADR-0042"))
                assertTrue(audit.events.any { it.message == "outbound.blocked" && it.hasKeyValue("host", "localhost") })
            }
        }
    }

    @Test
    fun `production refuses an http Toadie at boot`() = testApplication {
        configureApp(
            "jwt.secret" to strongJwtSecret(),
            "security.encryption.key" to strongEncryptionKey(),
            "mail.transport" to "disabled",
            "toadie.enabled" to "true",
            "toadie.baseUrl" to "http://toadie.example.com",
            "toadie.apiKey" to KEY,
        )
        serverConfig { developmentMode = false }
        assertStartupFails("toadie.baseUrl") { startApplication() }
    }

    private companion object {
        const val KEY = "boot-test-key-3a9f"
    }
}
