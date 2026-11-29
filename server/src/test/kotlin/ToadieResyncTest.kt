package ch.nokillswit

import ch.nokillswit.toadie.OUTBOX_BATCH
import ch.nokillswit.toadie.OUTBOX_LEASE_MILLIS
import io.ktor.client.request.delete
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The full resync (`ToadieSweep.resync`, 60 s after start and then every `toadie.resyncIntervalSeconds`): every rule ever pushed is owed
 * again, once, by ONE statement; the sweep then drains the rows at its own pace (20 a tick). A rule lost on Toadie's side is back after it.
 */
class ToadieResyncTest {
    @Test
    fun `every pushed rule is owed again - a deleted one too - and nothing else, and a waiting row is left as it is`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val delivered = cast.activeRule()
            val deleted = cast.activeRule()
            cast.admin.client.delete("/api/v1/adrs/${deleted.id}")
            val rig = sweepRig()
            repeat(2) { rig.sweep.tick() }
            assertNull(rawOutbox(delivered.id), "delivered, nothing owed")
            assertNull(rawOutbox(deleted.id))

            val plain = cast.raise(complete = true)
            val draft = cast.raise(complete = true)
            cast.driver.client.saveEnforcement(draft.id, enforcementRequest())
            val waiting = cast.activeRule()
            forceOutbox(waiting.id, attempts = 3, nextAttemptAt = rig.now + 5 * OUTBOX_LEASE_MILLIS)
            val before = assertNotNull(rawOutbox(waiting.id))

            assertTrue(rig.sweep.resync() >= 2, "at least the two delivered ones")
            assertEquals(1, assertNotNull(rawOutbox(delivered.id)).generation)
            assertNotNull(rawOutbox(deleted.id), "a deleted ADR is re-pushed too (applied false, harmless)")
            assertNull(rawOutbox(plain.id))
            assertNull(rawOutbox(draft.id), "never ACTIVE with a scope: never owed")
            assertEquals(before, rawOutbox(waiting.id), "ON CONFLICT DO NOTHING keeps the waiting row, its backoff included")
            assertEquals(0, rig.sweep.resync(), "and a second resync adds nothing")
        }
    }

    @Test
    fun `a resync is drained at most 20 rows a tick, and a rule Toadie already acknowledged is pushed again`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val rule = cast.activeRule()
            val rig = sweepRig()
            assertEquals(1, rig.sweep.tick().delivered)
            assertEquals(1, fake.pushes().count { it.adrId() == rule.id.toLong() })
            assertTrue(rig.sweep.resync() >= 1)
            // Every ADR the shared database ever pushed is owed now: drain it a batch at a time until ours has gone out again.
            var ticks = 0
            while (fake.pushes().count { it.adrId() == rule.id.toLong() } < 2) {
                assertTrue(++ticks < MAX_TICKS, "the resynced rule never went out")
                rig.now += OUTBOX_LEASE_MILLIS
                val before = fake.requests.size
                val tick = rig.sweep.tick()
                assertTrue(tick.delivered + tick.failed <= OUTBOX_BATCH && fake.requests.size - before <= OUTBOX_BATCH, "$tick")
            }
            assertNull(rawOutbox(rule.id), "and settled")
        }
    }

    private companion object {
        const val MAX_TICKS = 500
    }
}
