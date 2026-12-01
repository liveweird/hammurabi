package ch.nokillswit

import ch.nokillswit.adrs.LIFTED_ERROR
import ch.nokillswit.toadie.LIFTED
import ch.nokillswit.toadie.OutboxBackoff
import ch.nokillswit.toadie.RuleResponse
import ch.nokillswit.toadie.ToadieFailure
import ch.nokillswit.toadie.ToadieResult
import ch.nokillswit.toadie.WaiversResponse
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What a Toadie's answer can make of the waiver set's revision (`toadie/ToadieWaiverPush.kt`, `adrs/AdrWaiverPush.kt` `lift`): bounded, at
 * most one lift per owed set, due by the SWEEP's clock; and what a tick that ended in a refusal, or found the registry full, leaves
 * behind (`ToadieSweep.finish`, `ToadieOutbox` UNPARK).
 */
class ToadieWaiverLiftTest {
    private val registryFull = """{"type":"urn:toadie:conformance-registry-full","title":"The registry is full"}"""

    @Test
    fun `the marker the sweep reads and the marker the lift writes are one text`() {
        assertEquals(LIFTED, LIFTED_ERROR)
    }

    // ---- the lift is bounded ---------------------------------------------------------------------------------------------------

    @Test
    fun `a revision above 2^53, or more than a million above ours, is MALFORMED_RESPONSE - parked and audited, never lifted towards`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                clearOutbox()
                val cast = adrCast()
                val rig = sweepRig()
                for (stored in listOf(1L shl 60, (1L shl 53) + 1, 1_000_002L, Long.MAX_VALUE)) {
                    val adr = cast.deliveredRule(rig)
                    cast.approvedWaiver(adr.id, "legacy-billing")
                    fake.waiversStored = stored
                    withAuditCapture { audit ->
                        val tick = rig.sweep.tick()
                        assertEquals(1, tick.rejected, "stored $stored")
                        assertEquals(0, tick.diverged)
                        val line = assertNotNull(
                            audit.awaitEvent { it.message == "toadie.waivers_rejected" && it.hasKeyValue("adrId", adr.id.toLong()) },
                        )
                        assertTrue(line.hasKeyValue("code", "MALFORMED_RESPONSE") && line.hasKeyValue("key", adr.key), "$stored")
                        assertTrue(audit.events.none { it.message == "toadie.waivers_diverged" }, "no divergence is claimed for nonsense")
                    }
                    assertEquals(1L, rawWaiverRevision(adr.id), "never lifted towards $stored")
                    val row = assertNotNull(waiversOutbox(adr.id), "not settled")
                    assertEquals(1L, row.generation, "no re-enqueue")
                    assertEquals("MALFORMED_RESPONSE", row.lastError)
                    assertEquals(rig.now + OutboxBackoff.CAP_MILLIS, row.nextAttemptAt)
                    dropOutbox(adr.id, "WAIVERS")
                }
                fake.waiversStored = null
            }
        }

    @Test
    fun `a leap of exactly a million is still a restore and is lifted past`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val rig = sweepRig()
            val adr = cast.deliveredRule(rig)
            cast.approvedWaiver(adr.id, "legacy-billing")
            fake.waiversStored = 1_000_001L
            assertEquals(1, rig.sweep.tick().diverged)
            assertEquals(1_000_002L, rawWaiverRevision(adr.id))
        }
    }

    @Test
    fun `a Toadie that is one revision ahead every time costs exactly one lift, then the row is parked DIVERGED for the hour`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                clearOutbox()
                val cast = adrCast()
                val rig = sweepRig()
                val adr = cast.deliveredRule(rig)
                cast.approvedWaiver(adr.id, "legacy-billing")
                fake.waiversAhead = 1
                // The first answer is above ours: lifted, owed again at once, marked.
                assertEquals(1, rig.sweep.tick().diverged)
                assertEquals(3L, rawWaiverRevision(adr.id), "max(1, 2) + 1")
                assertEquals(LIFTED, assertNotNull(waiversOutbox(adr.id)).lastError)
                // The lifted push is answered above ours again: parked, not lifted again.
                assertEquals(1, rig.sweep.tick().diverged)
                assertEquals(3L, rawWaiverRevision(adr.id), "the second divergence of the same owed set lifts nothing")
                val parked = assertNotNull(waiversOutbox(adr.id))
                assertEquals("DIVERGED", parked.lastError)
                assertEquals(rig.now + OutboxBackoff.CAP_MILLIS, parked.nextAttemptAt)
                assertEquals(0, rig.sweep.tick().diverged, "nothing is due for the hour: no loop")
                assertEquals(listOf(1L, 3L), fake.waiverPushes().map { it.second.revision() })
                // After the hour the same push is diverged again and still not lifted.
                rig.now += OutboxBackoff.CAP_MILLIS
                assertEquals(1, rig.sweep.tick().diverged)
                assertEquals(3L, rawWaiverRevision(adr.id))
                assertEquals(3, fake.waiverPushes().size)
                assertEquals(3L, rig.stats.snapshot().getValue("toadie").diverged)

                // A new change of the set is a new owed set: lifted once more.
                cast.approvedWaiver(adr.id, "payments-api")
                assertEquals(4L, rawWaiverRevision(adr.id))
                assertNull(assertNotNull(waiversOutbox(adr.id)).lastError, "a real change clears the mark")
                assertEquals(1, rig.sweep.tick().diverged)
                assertEquals(6L, rawWaiverRevision(adr.id), "max(4, 5) + 1")
            }
        }

    @Test
    fun `the lifted row is due by the sweep's clock, whatever the wall clock says - a rig clock behind real time still finds it due`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                clearOutbox()
                val cast = adrCast()
                val rig = sweepRig()
                val adr = cast.deliveredRule(rig)
                cast.approvedWaiver(adr.id, "legacy-billing")
                rig.now = System.currentTimeMillis() - 3_600_000L // an hour BEHIND the wall clock
                forceOutbox(adr.id, attempts = 2, nextAttemptAt = rig.now - 1, kind = "WAIVERS")
                fake.waiversStored = 500
                assertEquals(1, rig.sweep.tick().diverged)
                val row = assertNotNull(waiversOutbox(adr.id))
                assertEquals(2, row.attempts, "the attempts are carried through the lift, not reset")
                assertTrue(row.nextAttemptAt <= rig.now, "due by the clock that leases it: ${row.nextAttemptAt} vs ${rig.now}")
                fake.waiversStored = null
                assertEquals(1, rig.sweep.tick().delivered, "the next tick sends the lifted set")
                assertNull(waiversOutbox(adr.id))
                assertEquals(listOf(1L, 501L), fake.waiverPushes().map { it.second.revision() })
            }
        }

    // ---- a refusal in the tick stands --------------------------------------------------------------------------------------------

    @Test
    fun `a rule delivered and then a 403 on a set in the same tick leaves the sweep paused and the parked rows parked`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val rig = sweepRig()
            val set = cast.deliveredRule(rig)
            val locked = cast.deliveredRule(rig)
            cast.approvedWaiver(locked.id, "payments-api")
            val parkedAt = rig.now + OutboxBackoff.CAP_MILLIS
            forceOutbox(locked.id, attempts = 1, nextAttemptAt = parkedAt, kind = "WAIVERS")
            forceOutboxError(locked.id, "WAIVERS", "UNAUTHORIZED")
            val rule = cast.activeRule() // its rule is owed before the set below, so it goes first
            cast.approvedWaiver(set.id, "legacy-billing")
            fake.waiversStatus = 403
            val tick = rig.sweep.tick()
            assertEquals(1, tick.delivered, "the rule went through")
            assertEquals(1, tick.failed, "the set was refused: the key")
            assertNull(rawOutbox(rule.id), "the rule settled")
            assertEquals("FORBIDDEN", assertNotNull(waiversOutbox(set.id)).lastError)
            assertTrue(rig.sweep.tick().paused, "the refusal is the newer evidence: the sweep stays paused")
            assertEquals(parkedAt, assertNotNull(waiversOutbox(locked.id)).nextAttemptAt, "and the parked rows are not woken")
        }
    }

    // ---- registry full -----------------------------------------------------------------------------------------------------------

    @Test
    fun `a set refused as the registry full raises the flag, a delivery keeps it while the set stays parked, a later one clears it`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                clearOutbox()
                val cast = adrCast()
                val rig = sweepRig()
                val full = cast.deliveredRule(rig)
                cast.activeRule() // a rule owed before the set: delivered in the same tick
                cast.approvedWaiver(full.id, "legacy-billing")
                fake.waiversStatus = 400
                fake.statusJson = registryFull
                val tick = rig.sweep.tick()
                assertEquals(1, tick.delivered)
                assertEquals(1, tick.rejected)
                assertTrue(rig.stats.snapshot().getValue("toadie").registryFull, "the flag the rule's full registry raises")
                assertEquals("REGISTRY_FULL", assertNotNull(waiversOutbox(full.id)).lastError)
                fake.waiversStatus = null
                fake.statusJson = null
                cast.activeRule()
                assertEquals(1, rig.sweep.tick().delivered)
                assertTrue(rig.stats.snapshot().getValue("toadie").registryFull, "the set is still parked: a delivery elsewhere keeps it")
                // The hour is up and Toadie has room: the set goes, none is parked any more, and the flag clears.
                rig.now += OutboxBackoff.CAP_MILLIS + 1
                assertEquals(1, rig.sweep.tick().delivered)
                assertNull(waiversOutbox(full.id))
                assertFalse(rig.stats.snapshot().getValue("toadie").registryFull, "a tick that delivers with nothing parked clears it")
            }
        }

    // ---- waking the sets that waited for a rule ---------------------------------------------------------------------------------

    private fun ruleAnswer(applied: () -> Boolean): (ch.nokillswit.toadie.RuleDocument) -> ToadieResult<RuleResponse> =
        { ToadieResult.Ok(RuleResponse(it.key, it.revision, applied())) }

    @Test
    fun `a delivered rule wakes its own ADR's set only - RULE_PENDING always, NOT_FOUND only when applied, never a permanent refusal`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                clearOutbox()
                val cast = adrCast()
                var applied = true
                val rig = sweepRig(client = StubToadie(answer = ruleAnswer { applied }))
                val parkedAt = rig.now + OutboxBackoff.CAP_MILLIS
                val codes = listOf("NOT_FOUND", "RULE_PENDING", "BAD_REQUEST", "REGISTRY_FULL", "UNBUILDABLE")
                val parked = codes.associateWith { cast.activeRule() }
                val sender = cast.deliveredRule(rig) // also delivers every rule above
                cast.approvedWaiver(sender.id, "legacy-billing")
                fun park() {
                    for ((code, adr) in parked) {
                        forceEnqueue(adr.id, nextAttemptAt = parkedAt, kind = "WAIVERS")
                        forceOutbox(adr.id, attempts = 3, nextAttemptAt = parkedAt, kind = "WAIVERS")
                        forceOutboxError(adr.id, "WAIVERS", code)
                    }
                }

                fun assertWoken(woken: Set<String>) {
                    for ((code, adr) in parked) {
                        val row = assertNotNull(waiversOutbox(adr.id), code)
                        assertEquals(3, row.attempts, "$code: the attempts stay, the next failure still backs off")
                        if (code in woken) {
                            assertTrue(row.nextAttemptAt <= rig.now, "$code is due")
                        } else {
                            assertEquals(parkedAt, row.nextAttemptAt, code)
                        }
                    }
                }
                park()
                // A set delivered, and ANOTHER ADR's rule delivered: nothing of these ADRs is woken.
                assertEquals(1, rig.sweep.tick().delivered, "the sender's set")
                cast.activeRule()
                assertEquals(1, rig.sweep.tick().delivered, "another ADR's rule")
                assertWoken(emptySet())
                // Their own rules, applied: both waiting kinds are woken.
                parked.values.forEach { forceEnqueue(it.id, kind = "RULE") }
                assertEquals(codes.size, rig.sweep.tick().delivered)
                assertWoken(setOf("NOT_FOUND", "RULE_PENDING"))
                // Their own rules, answered applied: false (Toadie already held them): only the pending one is woken.
                park()
                applied = false
                parked.values.forEach { forceEnqueue(it.id, kind = "RULE") }
                assertEquals(codes.size, rig.sweep.tick().delivered)
                assertWoken(setOf("RULE_PENDING"))
            }
        }

    @Test
    fun `a Toadie that takes the rule but 404s the set does not cycle - the rule is applied false, the set backs off further`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                clearOutbox()
                val cast = adrCast()
                var applied = true
                val stub = StubToadie(
                    waiversAnswer = { _, _ -> ToadieResult.Failed(ToadieFailure.NOT_FOUND) }, answer = ruleAnswer { applied },
                )
                val rig = sweepRig(client = stub)
                val adr = cast.deliveredRule(rig)
                cast.approvedWaiver(adr.id, "legacy-billing")
                applied = false
                assertEquals(1, rig.sweep.tick().failed, "the set is answered 404 and the rule is queued again")
                assertNotNull(rawOutbox(adr.id), "the rule is owed")
                val first = assertNotNull(waiversOutbox(adr.id))
                assertEquals(listOf(1, "NOT_FOUND"), listOf(first.attempts, first.lastError))
                assertEquals(rig.now + OutboxBackoff.BASE_MILLIS, first.nextAttemptAt)

                assertEquals(1, rig.sweep.tick().delivered, "the rule goes: applied false, Toadie already held it")
                assertEquals(first.nextAttemptAt, assertNotNull(waiversOutbox(adr.id)).nextAttemptAt, "the set is NOT woken")

                for (round in 2..4) {
                    rig.now = assertNotNull(waiversOutbox(adr.id)).nextAttemptAt
                    assertEquals(1, rig.sweep.tick().failed, "round $round: the set again")
                    val row = assertNotNull(waiversOutbox(adr.id))
                    assertEquals(round, row.attempts, "the attempts grow")
                    assertTrue(row.nextAttemptAt > rig.now + OutboxBackoff.BASE_MILLIS * (round - 1) / 2, "and the delay with them")
                    assertEquals(1, rig.sweep.tick().delivered, "round $round: the rule")
                    assertEquals(row.nextAttemptAt, assertNotNull(waiversOutbox(adr.id)).nextAttemptAt, "round $round: not woken")
                }
            }
        }

    @Test
    fun `a NOT_FOUND set IS woken when its own rule answers applied true - Toadie really lacked it`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            var applied = true
            var lost = true
            val stub = StubToadie(
                waiversAnswer = { key, set ->
                    if (lost) ToadieResult.Failed(ToadieFailure.NOT_FOUND) else ToadieResult.Ok(WaiversResponse(key, set.revision, true))
                },
                answer = ruleAnswer { applied },
            )
            val rig = sweepRig(client = stub)
            val adr = cast.deliveredRule(rig)
            cast.approvedWaiver(adr.id, "legacy-billing")
            assertEquals(1, rig.sweep.tick().failed)
            assertTrue(assertNotNull(waiversOutbox(adr.id)).nextAttemptAt > rig.now, "backing off")
            assertEquals(1, rig.sweep.tick().delivered, "the rule is applied this time: Toadie lost it")
            val woken = assertNotNull(waiversOutbox(adr.id))
            assertTrue(woken.nextAttemptAt <= rig.now, "due at once")
            assertEquals(1, woken.attempts)
            lost = false
            assertEquals(1, rig.sweep.tick().delivered, "and the set goes")
            assertNull(waiversOutbox(adr.id))
        }
    }
}
