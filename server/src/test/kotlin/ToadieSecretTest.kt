package ch.nokillswit

import ch.nokillswit.toadie.HttpToadieClient
import ch.nokillswit.toadie.ToadieClientKey
import ch.nokillswit.toadie.ToadieFailure
import ch.nokillswit.toadie.ToadieResult
import ch.nokillswit.toadie.buildGuardedToadieHttpClient
import ch.qos.logback.classic.spi.ILoggingEvent
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking

/**
 * The Toadie API key reaches no log line, no audit line and no `toString` (`.claude/docs/security.md` "Log hygiene"): the real module is
 * booted with a marker key, then driven through success and every failure kind (a 5xx, a 429, a malformed body, a timeout, a refused
 * connection, a guard refusal) with the ROOT logger and the audit logger captured. The marker is also checked against every key and
 * value an event carries and against its throwable's text.
 */
class ToadieSecretTest {
    private fun ILoggingEvent.everything(): String = buildString {
        append(formattedMessage).append(' ').append(message).append(' ').append(loggerName)
        keyValuePairs?.forEach { append(' ').append(it.key).append('=').append(it.value) }
        generateSequence(throwableProxy) { it.cause }.forEach { append(' ').append(it.className).append(' ').append(it.message) }
        throwableProxy?.stackTraceElementProxyArray?.forEach { append(' ').append(it.toString()) }
    }

    @Test
    fun `the API key appears in no log or audit line, whatever the call does`() = testApplication {
        val fake = FakeToadie()
        val root = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
        val audit = LogCapture("ch.nokillswit.audit")
        try {
            configureApp("toadie.enabled" to "true", "toadie.baseUrl" to fake.baseUrl, "toadie.apiKey" to KEY)
            startApplication()
            val client = application.attributes[ToadieClientKey]
            assertIs<HttpToadieClient>(client)
            assertIs<ToadieResult.Ok<*>>(client.getSummary("ADR-0042"))
            for (status in listOf(401, 403, 404, 429, 500)) {
                fake.status = status
                assertIs<ToadieResult.Failed>(client.getSummary("ADR-0042"))
            }
            fake.status = null
            fake.malformed = true
            assertEquals(ToadieResult.Failed(ToadieFailure.MALFORMED_RESPONSE), client.preview("MATCH (s) RETURN s", 20))
            fake.malformed = false
            // A guard refusal (audited) and a refused connection, through the SAME key.
            val guarded = buildGuardedToadieHttpClient(
                ch.nokillswit.infra.outbound.Origin("https", "toadie.example.com", 443), parseToadieHosts("toadie.example.com", ""),
                developmentMode = false, resolver = { listOf(InetAddress.getByName("127.0.0.1")) },
            )
            try {
                val blocked = HttpToadieClient(guarded, "https://toadie.example.com", KEY).getSummary("ADR-0042")
                assertEquals(ToadieResult.Failed(ToadieFailure.BLOCKED), blocked)
            } finally {
                guarded.close()
            }
            assertTrue(audit.events.any { it.message == "outbound.blocked" }, "the refusal was audited")
            // A timeout (the fake holds its answer past a one-second budget) and a refused connection, through the SAME key.
            fake.delayMillis = 2_500
            val impatient = buildGuardedToadieHttpClient(
                ch.nokillswit.infra.outbound.Origin("http", "127.0.0.1", fake.port), ch.nokillswit.infra.outbound.SelfManagedHosts.NONE,
                developmentMode = true, connectTimeoutSeconds = 1, requestTimeoutSeconds = 1,
            )
            try {
                val timedOut = HttpToadieClient(impatient, fake.baseUrl, KEY).getSummary("ADR-0042")
                assertEquals(ToadieResult.Failed(ToadieFailure.TIMEOUT), timedOut)
            } finally {
                impatient.close()
            }
            val closedPort = java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
            val refused = buildGuardedToadieHttpClient(
                ch.nokillswit.infra.outbound.Origin("http", "127.0.0.1", closedPort), ch.nokillswit.infra.outbound.SelfManagedHosts.NONE,
                developmentMode = true, connectTimeoutSeconds = 1, requestTimeoutSeconds = 1,
            )
            try {
                val result = HttpToadieClient(refused, "http://127.0.0.1:$closedPort", KEY).getSummary("ADR-0042")
                assertEquals(ToadieResult.Failed(ToadieFailure.UNREACHABLE), result)
            } finally {
                refused.close()
            }
            for (event in root.events + audit.events) {
                assertFalse(KEY in event.everything(), "the key leaked into a log line: ${event.formattedMessage}")
            }
            assertTrue(fake.requests.all { it.authorization == "Bearer $KEY" }, "and it did travel, as the bearer, on every call")
        } finally {
            root.detach()
            audit.detach()
            fake.close()
        }
    }

    @Test
    fun `a failed result and the client itself render without the key`() = runBlocking {
        val fake = FakeToadie()
        val http = buildGuardedToadieHttpClient(
            ch.nokillswit.infra.outbound.Origin("http", "127.0.0.1", fake.port),
            ch.nokillswit.infra.outbound.SelfManagedHosts.NONE, developmentMode = true,
        )
        try {
            val client = HttpToadieClient(http, fake.baseUrl, KEY)
            fake.status = 500
            val failed = client.getSummary("ADR-0042")
            assertFalse(KEY in failed.toString() || KEY in client.toString(), "$failed $client")
        } finally {
            http.close()
            fake.close()
        }
    }

    private companion object {
        const val KEY = "SECRET-KEY-MARKER-7d41e0"
    }
}
