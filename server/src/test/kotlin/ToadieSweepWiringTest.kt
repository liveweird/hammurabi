package ch.nokillswit

import ch.nokillswit.infra.outbound.OutboundStatsKey
import ch.nokillswit.toadie.ToadieSweepKey
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The module (`configureToadieSweep`): the loops start only when the integration is on AND `toadie.outbox.enabled` is true, the counters
 * exist for the telemetry sampler whatever the config says, and a booted loop really pushes (its interval is the config's, a second).
 */
class ToadieSweepWiringTest {
    @Test
    fun `the sweep runs only for an enabled integration with the outbox on - the boot validates the keys either way`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            assertNull(application.attributes.getOrNull(ToadieSweepKey), "the suite turns the outbox off")
            assertEquals(setOf("toadie"), application.attributes[OutboundStatsKey].snapshot().keys, "an enabled integration is a target")
        }
    }

    @Test
    fun `a disabled integration has no sweep and no target, even with the outbox switched on`() = testApplication {
        configureApp("toadie.outbox.enabled" to "true")
        startApplication()
        assertNull(application.attributes.getOrNull(ToadieSweepKey))
        assertTrue(application.attributes[OutboundStatsKey].snapshot().isEmpty())
    }

    @Test
    fun `a booted loop pushes an owed rule on its own - at its first tick`() {
        FakeToadie().use { fake ->
            clearOutbox()
            var adrId = 0u
            // A first boot (the suite's: no sweep) leaves a rule owed; a second boot with the outbox ON finds it at its first tick.
            testApplication {
                useToadie(fake)
                adrId = adrCast().activeRule().id
            }
            testApplication {
                useToadie(fake, "toadie.outbox.enabled" to "true")
                assertNotNull(application.attributes.getOrNull(ToadieSweepKey), "the loop started")
                kotlinx.coroutines.withTimeout(WAIT_MILLIS) {
                    while (fake.pushes().none { it.adrId() == adrId.toLong() }) kotlinx.coroutines.delay(POLL_MILLIS)
                }
                kotlinx.coroutines.withTimeout(WAIT_MILLIS) {
                    while (rawOutbox(adrId) != null) kotlinx.coroutines.delay(POLL_MILLIS)
                }
                assertFalse(rawRule(adrId).deliveredRevision == null)
            }
        }
    }

    private companion object {
        const val WAIT_MILLIS = 30_000L
        const val POLL_MILLIS = 50L
    }
}
