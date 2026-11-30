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
    fun `the resync owes the waiver set of every ADR that ever held one, after the rules, and leaves a waiting set as it is`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                clearOutbox()
                val cast = adrCast()
                val rig = sweepRig()
                val held = cast.deliveredRule(rig)
                cast.approvedWaiver(held.id, "legacy-billing")
                val never = cast.deliveredRule(rig)
                assertNull(waiversOutbox(held.id), "delivered by the second tick")

                assertTrue(rig.sweep.resync() >= 3, "two rules and one set at least")
                assertNotNull(rawOutbox(held.id))
                assertNotNull(rawOutbox(never.id))
                assertEquals(1, assertNotNull(waiversOutbox(held.id)).generation)
                assertNull(waiversOutbox(never.id), "an ADR that never held a set owes none")
                assertEquals(0, rig.sweep.resync(), "a second resync adds nothing")

                forceOutbox(held.id, attempts = 4, nextAttemptAt = rig.now + 5 * OUTBOX_LEASE_MILLIS, kind = "WAIVERS")
                val before = assertNotNull(waiversOutbox(held.id))
                rig.sweep.resync()
                assertEquals(before, waiversOutbox(held.id), "a waiting set keeps its backoff")

                // Ours first (the shared database holds every ADR other tests pushed), then the set goes out again at the SAME revision.
                forceOutbox(held.id, attempts = 0, nextAttemptAt = rig.now - 2, kind = "RULE")
                forceOutbox(held.id, attempts = 0, nextAttemptAt = rig.now - 1, kind = "WAIVERS")
                fake.requests.clear()
                val tick = rig.sweep.tick()
                assertTrue(tick.delivered + tick.failed <= OUTBOX_BATCH)
                assertEquals(listOf(1L), fake.waiverPushes().filter { it.first == held.key }.map { it.second.revision() })
                assertNull(waiversOutbox(held.id))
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
            // Every ADR the shared database ever pushed is owed now, and the resync stamps them all with one due time, so where ours
            // stands among them is the database's history, not the test's: put ours first, so the drain is a few ticks whatever
            // the other tests of this fork left behind (rows that fail or park would otherwise keep refilling the batch).
            forceOutbox(rule.id, attempts = 0, nextAttemptAt = rig.now - 1)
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
        const val MAX_TICKS = 50
    }
}
