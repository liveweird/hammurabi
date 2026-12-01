package ch.nokillswit

import ch.nokillswit.adrs.AdrStatus
import ch.nokillswit.adrs.WaiverState
import ch.nokillswit.toadie.OUTBOX_LEASE_MILLIS
import ch.nokillswit.toadie.OutboxBackoff
import ch.nokillswit.toadie.RuleResponse
import ch.nokillswit.toadie.ToadieFailure
import ch.nokillswit.toadie.ToadieResult
import ch.nokillswit.toadie.WaiversResponse
import io.ktor.client.request.delete
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The delivery of the WAIVER SET by the outbox sweep (`toadie/ToadieWaiverPush.kt`, `adr-model.md` "Waivers" > "Delivery", the 6.5
 * contract): what is sent at send time and what each answer of Toadie does to its row. The set is built NOW from one snapshot, so an
 * ended ADR sends `[]`, a lapsed approval is left out and an asset appears once; a set that cannot be built is refused, never cut.
 */
class ToadieWaiverSweepTest {
    private val minute = 60_000L

    private fun rule(document: ch.nokillswit.toadie.RuleDocument) =
        ToadieResult.Ok(RuleResponse(document.key, document.revision, applied = true))

    // ---- the delivery ----------------------------------------------------------------------------------------------------------

    @Test
    fun `an approval is pushed as the waiver set under the rule's path, with the approver's name and the waiver's link, and settles`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                clearOutbox()
                val cast = adrCast()
                val rig = sweepRig()
                val adr = cast.deliveredRule(rig)
                val waiver = cast.approvedWaiver(adr.id, "legacy-billing")
                assertEquals(1L, rawWaiverRevision(adr.id))
                assertNotNull(waiversOutbox(adr.id))
                fake.requests.clear()
                rig.delivered.clear()
                withAuditCapture { audit ->
                    assertEquals(1, rig.sweep.tick().delivered)
                    val pushed = audit.awaitEvent { it.message == "toadie.waivers_pushed" && it.hasKeyValue("adrId", adr.id.toLong()) }
                    val line = assertNotNull(pushed)
                    assertTrue(line.hasKeyValue("key", adr.key) && line.hasKeyValue("revision", 1L) && line.hasKeyValue("count", 1))
                    assertTrue(audit.events.none { it.message == "toadie.push_rejected" || it.message == "toadie.waivers_rejected" })
                }
                val call = fake.requests.single()
                assertEquals("PUT", call.method)
                assertEquals("/integration/conformance/v1/rules/${adr.key}/waivers", call.path)
                assertEquals("Bearer $TEST_TOADIE_KEY", call.authorization)
                val (key, body) = fake.waiverPushes().single()
                assertEquals(adr.key, key)
                assertEquals(setOf("revision", "waivers"), body.keys)
                assertEquals(1L, body.revision())
                val sent = body.waivers().single()
                assertEquals(listOf("waiverId", "entity", "until", "reason", "approvedBy", "url"), sent.keys.toList())
                assertEquals(waiver.id.toLong(), sent.getValue("waiverId").toString().toLong())
                val entity = sent.getValue("entity").jsonObject
                assertEquals(listOf("blueprint", "identifier"), entity.keys.toList())
                assertEquals("service", entity.text("blueprint"))
                assertEquals("legacy-billing", entity.text("identifier"))
                assertEquals(waiver.until, sent.text("until"))
                assertEquals("Replaced by billing-v2 in Q2", sent.text("reason"))
                assertEquals("Apr", sent.text("approvedBy"), "the approver's display name")
                assertEquals("https://localhost:8090/adrs/${adr.id}/waivers/${waiver.id}", sent.text("url"))
                assertNull(waiversOutbox(adr.id), "settled")
                assertEquals(listOf(adr.id.toLong()), rig.delivered, "the summary and records caches are dropped")
                assertEquals(0L, rig.stats.snapshot().getValue("toadie").pending)
            }
        }

    @Test
    fun `an extension is an ordinary replace of the set - same waiverId, the new day, a higher revision, the same approver`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                clearOutbox()
                val cast = adrCast()
                val rig = sweepRig()
                val adr = cast.deliveredRule(rig)
                val waiver = cast.approvedWaiver(adr.id, "legacy-billing")
                assertEquals(1, rig.sweep.tick().delivered)
                val first = fake.waiverPushes().single().second
                assertEquals(1L, first.revision())
                assertEquals("Apr", first.waivers().single().text("approvedBy"))
                assertNull(waiversOutbox(adr.id), "settled")
                fake.requests.clear()

                // The ADMIN extends it: the pushed approver stays the one who granted the waiver.
                val until = waiverDay(60)
                cast.admin.client.extendWaiver(adr.id, waiver.id, until, note = "extension note zq7").waiverOk()
                assertEquals(2L, rawWaiverRevision(adr.id))
                assertNotNull(waiversOutbox(adr.id), "the set is owed again")
                assertEquals(1, rig.sweep.tick().delivered)
                val (key, body) = fake.waiverPushes().single()
                assertEquals(adr.key, key)
                assertEquals(2L, body.revision(), "a higher revision of the whole set")
                val sent = body.waivers().single()
                assertEquals(waiver.id.toLong(), sent.getValue("waiverId").toString().toLong(), "the same waiver")
                assertEquals(until, sent.text("until"), "the new day")
                assertEquals("Apr", sent.text("approvedBy"), "the approver, not the extender")
                assertEquals("Replaced by billing-v2 in Q2", sent.text("reason"))
                assertEquals("https://localhost:8090/adrs/${adr.id}/waivers/${waiver.id}", sent.text("url"))
                assertFalse("zq7" in body.toString(), "the extension's note never leaves the deployment")
                assertNull(waiversOutbox(adr.id), "settled")
            }
        }

    @Test
    fun `at the same due time the rule goes before its waiver set, in one tick`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val adr = cast.activeRule()
            cast.approvedWaiver(adr.id, "legacy-billing")
            val rig = sweepRig()
            forceOutbox(adr.id, attempts = 0, nextAttemptAt = rig.now - 1, kind = "RULE")
            forceOutbox(adr.id, attempts = 0, nextAttemptAt = rig.now - 1, kind = "WAIVERS")
            fake.requests.clear()
            assertEquals(2, rig.sweep.tick().delivered)
            assertEquals(listOf("/rules/${adr.key}", "/rules/${adr.key}/waivers"), fake.requests.map { it.path.substringAfter("/v1") })
            assertNull(rawOutbox(adr.id))
            assertNull(waiversOutbox(adr.id))
        }
    }

    @Test
    fun `applied false at an equal revision is a delivery - counted and the cache dropped, not audited`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val adr = cast.activeRule()
            val stub = StubToadie(
                waiversAnswer = { key, set -> ToadieResult.Ok(WaiversResponse(key, set.revision, applied = false)) },
                answer = ::rule,
            )
            val rig = sweepRig(client = stub)
            assertEquals(1, rig.sweep.tick().delivered)
            cast.approvedWaiver(adr.id, "legacy-billing")
            rig.delivered.clear()
            withAuditCapture { audit ->
                assertEquals(1, rig.sweep.tick().delivered)
                assertTrue(audit.events.none { it.message == "toadie.waivers_pushed" }, "only an applied set is audited")
            }
            assertNull(waiversOutbox(adr.id))
            assertEquals(listOf(adr.id.toLong()), rig.delivered)
            assertEquals(1, stub.pushedWaivers.size)
        }
    }

    // ---- nothing owed, and the rule first -----------------------------------------------------------------------------------------

    @Test
    fun `a row for an ADR that never held a set is dropped and nothing is sent`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val rig = sweepRig()
            val adr = cast.deliveredRule(rig)
            assertEquals(0L, rawWaiverRevision(adr.id))
            forceEnqueue(adr.id, kind = "WAIVERS")
            fake.requests.clear()
            val tick = rig.sweep.tick()
            assertEquals(1, tick.dropped)
            assertTrue(fake.requests.isEmpty(), "nothing was sent")
            assertNull(waiversOutbox(adr.id))
        }
    }

    @Test
    fun `a set waits for its rule - nothing is sent, the rule is queued, the row retries with the backoff and goes after the rule`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                clearOutbox()
                val cast = adrCast()
                val adr = cast.activeRule()
                cast.approvedWaiver(adr.id, "legacy-billing")
                dropOutbox(adr.id, "RULE")
                assertNull(rawRule(adr.id).deliveredRevision, "Toadie never acknowledged the rule")
                val rig = sweepRig()
                fake.requests.clear()
                val tick = rig.sweep.tick()
                assertEquals(1, tick.failed)
                assertTrue(fake.requests.isEmpty(), "no call: Toadie would answer 404")
                val waiting = assertNotNull(waiversOutbox(adr.id))
                assertEquals(1, waiting.attempts)
                assertEquals("RULE_PENDING", waiting.lastError)
                assertEquals(rig.now + 30_000, waiting.nextAttemptAt)
                val queued = assertNotNull(rawOutbox(adr.id), "a rule row is waiting again")
                assertEquals(0, queued.attempts)
                assertTrue(queued.nextAttemptAt <= rig.now, "due now")

                rig.now += 30_000
                assertEquals(2, rig.sweep.tick().delivered)
                assertEquals(listOf("/rules/${adr.key}", "/rules/${adr.key}/waivers"), fake.requests.map { it.path.substringAfter("/v1") })
                assertNull(rawOutbox(adr.id))
                assertNull(waiversOutbox(adr.id))
            }
        }

    // ---- Toadie's 404 (CR-C) --------------------------------------------------------------------------------------------------

    @Test
    fun `a 404 on the set requeues the rule, retries the set, does not pause the sweep and goes on with the batch`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            var lost: String? = null
            val stub = StubToadie(
                waiversAnswer = { key, set ->
                    if (key == lost) {
                        ToadieResult.Failed(ToadieFailure.NOT_FOUND)
                    } else {
                        ToadieResult.Ok(WaiversResponse(key, set.revision, true))
                    }
                },
                answer = ::rule,
            )
            val rig = sweepRig(client = stub)
            val first = cast.activeRule()
            val second = cast.activeRule()
            assertEquals(2, rig.sweep.tick().delivered)
            cast.approvedWaiver(first.id, "legacy-billing")
            cast.approvedWaiver(second.id, "legacy-billing")
            lost = first.key
            withAuditCapture { audit ->
                val tick = rig.sweep.tick()
                assertEquals(1, tick.failed, "the lost rule's set")
                assertEquals(1, tick.delivered, "the next ADR's set went out in the same tick")
                assertFalse(tick.endedEarly)
                assertFalse(tick.paused)
                assertTrue(
                    audit.events.none { it.message in setOf("toadie.push_rejected", "toadie.waivers_rejected", "toadie.auth_rejected") },
                    "a 404 of a set is no refusal",
                )
            }
            val retry = assertNotNull(waiversOutbox(first.id))
            assertEquals(1, retry.attempts)
            assertEquals("NOT_FOUND", retry.lastError)
            assertEquals(rig.now + 30_000, retry.nextAttemptAt, "transient: 30 s, not the cap")
            val rule = assertNotNull(rawOutbox(first.id), "the rule is owed again")
            assertEquals(0, rule.attempts)
            assertTrue(rule.nextAttemptAt <= rig.now, "due now")
            assertNull(waiversOutbox(second.id))
            val next = rig.sweep.tick()
            assertFalse(next.paused, "the sweep was never paused")
            assertEquals(1, next.delivered, "the rule that was queued again goes out at the very next tick")
            assertEquals(0L, rig.stats.snapshot().getValue("toadie").rejected)
            assertNull(rawOutbox(first.id))

            lost = null
            rig.now += 30_000
            assertEquals(1, rig.sweep.tick().delivered, "then the set")
            assertNull(waiversOutbox(first.id))
            assertEquals(listOf(first.key, second.key, first.key), stub.pushed.map { it.key }, "the lost rule went again, then its set")
        }
    }

    // ---- refusals --------------------------------------------------------------------------------------------------------------

    @Test
    fun `a 400, a 413 and the registry-full 400 are permanent for the row - the cap, rejected, audited with the code, no loop, no pause`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                clearOutbox()
                val cast = adrCast()
                val rig = sweepRig()
                val cases = listOf(
                    Triple(400, null, "BAD_REQUEST"),
                    Triple(413, null, "BAD_REQUEST"),
                    Triple(400, """{"type":"urn:toadie:conformance-registry-full","title":"full"}""", "REGISTRY_FULL"),
                )
                for ((status, problem, code) in cases) {
                    val adr = cast.deliveredRule(rig)
                    val id = adr.id.toLong()
                    cast.approvedWaiver(adr.id, "legacy-billing")
                    fake.requests.clear()
                    fake.waiversStatus = status
                    fake.statusJson = problem
                    withAuditCapture { audit ->
                        val tick = rig.sweep.tick()
                        assertEquals(1, tick.rejected, "$status $code")
                        assertFalse(tick.paused)
                        val rejected = audit.awaitEvent { it.message == "toadie.waivers_rejected" && it.hasKeyValue("adrId", id) }
                        val line = assertNotNull(rejected)
                        assertTrue(line.hasKeyValue("code", code) && line.hasKeyValue("key", adr.key), "$status")
                        assertTrue(audit.events.none { it.message == "toadie.push_rejected" || it.message == "toadie.registry_full" })
                    }
                    val row = assertNotNull(waiversOutbox(adr.id), "not settled")
                    assertEquals(code, row.lastError)
                    assertEquals(1, row.attempts)
                    assertEquals(rig.now + OutboxBackoff.CAP_MILLIS, row.nextAttemptAt)
                    rig.now += OutboxBackoff.CAP_MILLIS - 1
                    assertEquals(0, rig.sweep.tick().rejected, "still waiting: never a loop")
                    assertEquals(1, fake.waiverPushes().size, "one call")
                    dropOutbox(adr.id, "WAIVERS") // the next case starts clean
                    fake.waiversStatus = null
                    fake.statusJson = null
                }
                assertTrue(
                    rig.stats.snapshot().getValue("toadie").registryFull,
                    "a set's full registry raises the same panel flag as the rule's (and the tick's own delivery does not clear it)",
                )
            }
        }

    @Test
    fun `a parked registry-full set is not woken by a later delivery, but the key refusals of either kind are`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val rig = sweepRig()
            val full = cast.deliveredRule(rig)
            val locked = cast.deliveredRule(rig)
            cast.approvedWaiver(full.id, "legacy-billing")
            cast.approvedWaiver(locked.id, "legacy-billing")
            val parkedAt = rig.now + OutboxBackoff.CAP_MILLIS
            forceOutbox(full.id, attempts = 1, nextAttemptAt = parkedAt, kind = "WAIVERS")
            forceOutboxError(full.id, "WAIVERS", "REGISTRY_FULL")
            forceOutbox(locked.id, attempts = 1, nextAttemptAt = parkedAt, kind = "WAIVERS")
            forceOutboxError(locked.id, "WAIVERS", "UNAUTHORIZED")
            val other = cast.activeRule()
            assertEquals(1, rig.sweep.tick().delivered, "a push goes through")
            assertEquals(parkedAt, assertNotNull(waiversOutbox(full.id)).nextAttemptAt, "a full registry is the row's, for the hour")
            assertTrue(assertNotNull(waiversOutbox(locked.id)).nextAttemptAt <= rig.now, "a refused key is the deployment's: due again")
            assertNull(rawOutbox(other.id))
        }
    }

    @Test
    fun `a 401 on a set is the deployment-wide refusal - the row parked, the sweep paused, one audit line`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val rig = sweepRig()
            val adr = cast.deliveredRule(rig)
            cast.approvedWaiver(adr.id, "legacy-billing")
            fake.waiversStatus = 401
            withAuditCapture { audit ->
                val tick = rig.sweep.tick()
                assertEquals(1, tick.failed)
                assertNotNull(audit.awaitEvent { it.message == "toadie.auth_rejected" && it.hasKeyValue("code", "UNAUTHORIZED") })
            }
            val row = assertNotNull(waiversOutbox(adr.id))
            assertEquals("UNAUTHORIZED", row.lastError)
            assertEquals(rig.now + OutboxBackoff.CAP_MILLIS, row.nextAttemptAt)
            assertTrue(rig.sweep.tick().paused, "the whole sweep backs off")
            fake.waiversStatus = null
            rig.now += OUTBOX_LEASE_MILLIS
            // A push that goes through wakes the parked set, which then goes out.
            val other = cast.activeRule()
            assertEquals(1, rig.sweep.tick().delivered)
            assertEquals(1, rig.sweep.tick().delivered, "the woken set")
            assertNull(waiversOutbox(adr.id))
            assertNull(rawOutbox(other.id))
        }
    }

    @Test
    fun `a transient failure of a set backs off like the rule's - 30 s doubling`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val rig = sweepRig()
            val adr = cast.deliveredRule(rig)
            cast.approvedWaiver(adr.id, "legacy-billing")
            fake.waiversStatus = 503
            var expected = 30_000L
            for (attempt in 1..3) {
                assertEquals(1, rig.sweep.tick().failed, "attempt $attempt")
                val row = assertNotNull(waiversOutbox(adr.id))
                assertEquals(attempt, row.attempts)
                assertEquals("SERVER_ERROR", row.lastError)
                assertEquals(rig.now + expected, row.nextAttemptAt)
                rig.now += expected
                expected *= 2
            }
        }
    }

    // ---- sets that cannot be built --------------------------------------------------------------------------------------------

    @Test
    fun `a set over 1000 waivers or 4 MiB, or with a reason Toadie would refuse, is unbuildable - parked, audited, never cut`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                clearOutbox()
                val cast = adrCast()
                val rig = sweepRig()
                val tooMany = cast.deliveredRule(rig)
                val tooBig = cast.deliveredRule(rig)
                val badReason = cast.deliveredRule(rig)
                cast.approvedWaiver(tooMany.id, "legacy-billing")
                seedApprovedWaivers(tooMany.id, 1000, cast.approver.id, waiverDay(10))
                seedWideWaivers(tooBig.id, 1000, cast.approver.id, waiverDay(10))
                forceWaiverRevision(tooBig.id, 1)
                forceEnqueue(tooBig.id, kind = "WAIVERS")
                val planted = cast.approvedWaiver(badReason.id, "legacy-billing")
                forceWaiverReason(planted.id, "bell" + 7.toChar())
                fake.requests.clear()
                withAuditCapture { audit ->
                    val tick = rig.sweep.tick()
                    assertEquals(3, tick.rejected)
                    for (adr in listOf(tooMany, tooBig, badReason)) {
                        val line = audit.awaitEvent { it.message == "toadie.waivers_rejected" && it.hasKeyValue("adrId", adr.id.toLong()) }
                        assertTrue(assertNotNull(line).hasKeyValue("code", "UNBUILDABLE") && line.hasKeyValue("key", adr.key))
                        val row = assertNotNull(waiversOutbox(adr.id))
                        assertEquals("UNBUILDABLE", row.lastError)
                        assertEquals(rig.now + OutboxBackoff.CAP_MILLIS, row.nextAttemptAt)
                    }
                }
                assertTrue(fake.waiverPushes().isEmpty(), "nothing was sent, and nothing was truncated")
                assertEquals(3L, rig.stats.snapshot().getValue("toadie").rejected)
            }
        }

    // ---- what is sent: the set as it is NOW -------------------------------------------------------------------------------------

    @Test
    fun `a lapsed approval is left out and an asset with a lapsed and a new approval is sent once`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val rig = sweepRig()
            val adr = cast.deliveredRule(rig)
            val old = cast.approvedWaiver(adr.id, "legacy-billing")
            val gone = cast.approvedWaiver(adr.id, "retired-service")
            val kept = cast.approvedWaiver(adr.id, "other-service")
            // Both days passed and the expiry sweep has not run: the rows still read APPROVED.
            forceWaiverState(old.id, WaiverState.APPROVED, until = waiverDay(-1), decidedBy = cast.approver.id)
            forceWaiverState(gone.id, WaiverState.APPROVED, until = waiverDay(-2), decidedBy = cast.approver.id)
            val renewed = cast.approvedWaiver(adr.id, "Legacy-Billing", days = 20)
            fake.requests.clear()
            assertEquals(1, rig.sweep.tick().delivered)
            val (_, body) = fake.waiverPushes().single()
            assertEquals(listOf(kept.id.toLong(), renewed.id.toLong()), body.waiverIds())
            assertEquals(4L, body.revision(), "four approvals bumped the revision to 4")
        }
    }

    @Test
    fun `an ADR that left ACTIVE sends the empty set at a higher revision, and so does a soft-deleted one`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val rig = sweepRig()
            val ended = cast.deliveredRule(rig)
            val deleted = cast.deliveredRule(rig)
            cast.approvedWaiver(ended.id, "legacy-billing")
            cast.approvedWaiver(deleted.id, "legacy-billing")
            assertEquals(2, rig.sweep.tick().delivered, "both sets are out")
            fake.requests.clear()
            assertEquals(AdrStatus.WITHDRAWN, cast.approver.client.moveAdrNow(ended.id, AdrStatus.WITHDRAWN, "No longer wanted").status)
            assertEquals(HttpStatusCode.NoContent, cast.admin.client.delete("/api/v1/adrs/${deleted.id}").status)
            rig.now += minute
            rig.sweep.tick()
            val sets = fake.waiverPushes().associate { it.first to it.second }
            for (adr in listOf(ended, deleted)) {
                val set = assertNotNull(sets[adr.key], adr.key)
                assertEquals(emptyList(), set.waivers(), "[]")
                assertEquals(2L, set.revision(), "a higher revision than the approval's")
            }
        }
    }

    // ---- divergence ------------------------------------------------------------------------------------------------------------

    @Test
    fun `applied false at a HIGHER revision is repaired - audited, counted, our revision lifted past Toadie's and the set owed again`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                clearOutbox()
                val cast = adrCast()
                val rig = sweepRig()
                val adr = cast.deliveredRule(rig)
                cast.approvedWaiver(adr.id, "legacy-billing")
                fake.waiversStored = 500
                rig.delivered.clear()
                withAuditCapture { audit ->
                    val tick = rig.sweep.tick()
                    assertEquals(1, tick.diverged)
                    assertEquals(0, tick.delivered)
                    val line = assertNotNull(audit.awaitEvent { it.message == "toadie.waivers_diverged" })
                    assertTrue(line.hasKeyValue("adrId", adr.id.toLong()) && line.hasKeyValue("key", adr.key))
                    assertTrue(line.hasKeyValue("sentRevision", 1L) && line.hasKeyValue("acknowledgedRevision", 500L))
                    assertTrue(audit.events.none { it.message == "toadie.waivers_pushed" })
                }
                assertEquals(501L, rawWaiverRevision(adr.id), "lifted past Toadie's")
                val row = assertNotNull(waiversOutbox(adr.id), "owed again")
                assertEquals(2L, row.generation)
                assertEquals(0, row.attempts, "carried through, not reset (the row had none)")
                assertEquals("LIFTED", row.lastError, "the mark: this owed set is lifted once")
                assertTrue(row.nextAttemptAt <= rig.now)
                assertTrue(rig.delivered.isEmpty(), "nothing changed on Toadie")
                assertEquals(1L, rig.stats.snapshot().getValue("toadie").diverged)

                withAuditCapture { audit ->
                    assertEquals(1, rig.sweep.tick().delivered)
                    assertNotNull(audit.awaitEvent { it.message == "toadie.waivers_pushed" && it.hasKeyValue("revision", 501L) })
                }
                assertEquals(listOf(1L, 501L), fake.waiverPushes().map { it.second.revision() })
                assertNull(waiversOutbox(adr.id))
            }
        }

    @Test
    fun `an answer under another key is parked DIVERGED and nobody lifts anything`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val adr = cast.activeRule()
            val stub = StubToadie(
                waiversAnswer = { _, set -> ToadieResult.Ok(WaiversResponse("ADR-9999", set.revision, applied = true)) },
                answer = ::rule,
            )
            val rig = sweepRig(client = stub)
            assertEquals(1, rig.sweep.tick().delivered)
            cast.approvedWaiver(adr.id, "legacy-billing")
            assertEquals(1, rig.sweep.tick().diverged)
            val row = assertNotNull(waiversOutbox(adr.id))
            assertEquals("DIVERGED", row.lastError)
            assertEquals(rig.now + OutboxBackoff.CAP_MILLIS, row.nextAttemptAt)
            assertEquals(1L, rawWaiverRevision(adr.id))
        }
    }
}
