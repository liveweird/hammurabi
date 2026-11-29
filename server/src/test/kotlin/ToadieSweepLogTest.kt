package ch.nokillswit

import ch.qos.logback.classic.spi.ILoggingEvent
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The outbox sweep's lines carry ids, revisions and failure CODES only (`observability.md`): never the API key, the scope query, the
 * manual instructions, an amendment's reason, a URL or Toadie's answer. The ROOT and the audit loggers are captured over a delivery,
 * every failure kind and a refusal, and every key, value and throwable text of every event is searched for the markers.
 */
class ToadieSweepLogTest {
    private fun ILoggingEvent.everything(): String = buildString {
        append(formattedMessage).append(' ').append(message).append(' ').append(loggerName)
        keyValuePairs?.forEach { append(' ').append(it.key).append('=').append(it.value) }
        generateSequence(throwableProxy) { it.cause }.forEach { append(' ').append(it.className).append(' ').append(it.message) }
    }

    @Test
    fun `no key, query, instruction, reason or URL reaches a sweep log or audit line`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val query = "MATCH (s:service) WHERE s.name = 'QUERY-MARKER-91c3' RETURN s"
            val enforcement = manualEnforcement(instructions = "INSTRUCTIONS-MARKER-5b27")
            val cast = adrCast()
            val adr = cast.raise(complete = true)
            cast.driver.client.saveEnforcement(adr.id, enforcementRequest(scopeQuery = query, enforcement = enforcement))
            cast.activate(adr)
            val amended = enforcement.copy(complyBy = "2031-01-01")
            cast.approver.client.saveEnforcement(
                adr.id, enforcementRequest(scopeQuery = query, enforcement = amended, reason = "REASON-MARKER-0e8d"),
            )
            val rig = sweepRig()
            val root = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
            val audit = LogCapture("ch.nokillswit.audit")
            try {
                for (status in listOf(500, 429, 401, 400, 404, null)) {
                    fake.status = status
                    fake.statusBodyBytes = 32
                    rig.now += OUTBOX_WAIT
                    forceOutbox(adr.id, attempts = 0, nextAttemptAt = rig.now)
                    rig.sweep.tick()
                }
                assertTrue(fake.pushes().isNotEmpty())
                val lines = root.events + audit.events
                assertTrue(lines.any { it.message == "toadie.rule_pushed" }, "the delivery was audited")
                assertTrue(lines.any { it.message == "toadie.push_rejected" }, "the refusal was audited")
                assertTrue(lines.any { it.message == "toadie.auth_rejected" })
                val markers = listOf(
                    TEST_TOADIE_KEY, "QUERY-MARKER-91c3", "INSTRUCTIONS-MARKER-5b27", "REASON-MARKER-0e8d", fake.baseUrl, "localhost:8090",
                )
                for (event in lines) {
                    val text = event.everything()
                    assertEquals(emptyList(), markers.filter { it in text }, "a sweep line leaked: ${event.formattedMessage}")
                }
                assertFalse(lines.isEmpty())
            } finally {
                root.detach()
                audit.detach()
            }
        }
    }

    private companion object {
        const val OUTBOX_WAIT = 4_000_000L
    }
}
