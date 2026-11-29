package ch.nokillswit

import ch.nokillswit.adrs.AdrStatus
import ch.nokillswit.toadie.OUTBOX_BATCH
import ch.nokillswit.toadie.OUTBOX_LEASE_MILLIS
import ch.nokillswit.toadie.OutboxBackoff
import io.ktor.client.request.delete
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The outbox sweep against the in-process fake (`toadie/ToadieSweep.kt`): what a delivery settles, what each failure code does to its
 * row, and that the state sent is the state NOW. The sweep is built directly with a clock the test moves and a fixed jitter, so every
 * delay is exact; the loops and their config are `ToadieSweepWiringTest`'s.
 */
class ToadieOutboxSweepTest {
    private val minute = 60_000L

    @Test
    fun `a delivery settles the row, marks the revision, drops the cache entry and is audited - and the push is the contract's document`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                clearOutbox()
                val cast = adrCast()
                val active = cast.activeRule()
                val rig = sweepRig()
                withAuditCapture { audit ->
                    val tick = rig.sweep.tick()
                    assertEquals(1, tick.delivered)
                    val pushed = audit.awaitEvent { it.message == "toadie.rule_pushed" && it.hasKeyValue("adrId", active.id.toLong()) }
                    assertNotNull(pushed)
                    assertTrue(pushed.hasKeyValue("revision", active.revision))
                    assertTrue(pushed.hasKeyValue("applied", true))
                    assertTrue(pushed.hasKeyValue("key", active.key))
                }
                val call = fake.requests.single { it.method == "PUT" }
                assertEquals("/integration/conformance/v1/rules/${active.key}", call.path)
                assertEquals("Bearer $TEST_TOADIE_KEY", call.authorization)
                val body = fake.pushes().single()
                assertEquals(active.revision, body.revision())
                assertEquals("https://localhost:8090/adrs/${active.id}", body.getValue("url").toString().trim('"'))
                assertNull(rawOutbox(active.id), "settled")
                assertEquals(active.revision, rawRule(active.id).deliveredRevision)
                assertEquals(listOf(active.id.toLong()), rig.delivered)
                assertEquals(1, rig.stats.snapshot().getValue("toadie").delivered)
                assertEquals(0L, rig.stats.snapshot().getValue("toadie").pending)
            }
        }

    @Test
    fun `applied false at an equal revision is a delivery too - counted, not audited`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val active = cast.activeRule()
            fake.rawBody = """{"key":"${active.key}","revision":${active.revision},"applied":false}"""
            val rig = sweepRig()
            withAuditCapture { audit ->
                assertEquals(1, rig.sweep.tick().delivered)
                assertTrue(audit.events.none { it.message == "toadie.rule_pushed" }, "only an applied push is audited")
            }
            assertNull(rawOutbox(active.id))
            assertEquals(active.revision, rawRule(active.id).deliveredRevision, "the revision WE sent is the one acknowledged")
            assertEquals(listOf(active.id.toLong()), rig.delivered, "the cache is dropped on applied false as well")
            assertEquals(1, rig.stats.snapshot().getValue("toadie").delivered, "and it counts in telemetry")
        }
    }

    @Test
    fun `a change made while the push is in flight survives its settle and is sent next`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val active = cast.activeRule()
            val rig = sweepRig()
            val release = CompletableDeferred<Unit>()
            fake.hold = release
            coroutineScope {
                val tick = async { rig.sweep.tick() }
                fake.awaitPushes(1)
                // The ADR is amended while the first push is on the wire: the row's generation moves on.
                val amended = enforcementRequest(enforcement = automatedEnforcement(freshnessDays = 21), reason = "Fresher results")
                assertEquals(HttpStatusCode.NoContent, cast.approver.client.putEnforcement(active.id, active.revision, amended).status)
                release.complete(Unit)
                assertEquals(1, tick.await().delivered)
            }
            fake.hold = null
            val row = assertNotNull(rawOutbox(active.id), "the delivered generation was settled, the newer one was not")
            assertEquals(2, row.generation)
            rig.now += minute
            assertEquals(1, rig.sweep.tick().delivered)
            assertNull(rawOutbox(active.id))
            val revisions = fake.pushes().map { it.revision() }
            assertEquals(2, revisions.size)
            assertTrue(revisions[1] > revisions[0], "the second push is the amended state: $revisions")
        }
    }

    @Test
    fun `a failing Toadie backs the row off 30 s doubling, with Retry-After honoured up to 120 s`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val active = cast.activeRule()
            val rig = sweepRig()
            fake.status = 500
            var expected = 30_000L
            for (attempt in 1..3) {
                val tick = rig.sweep.tick()
                assertEquals(1, tick.failed, "attempt $attempt")
                val row = assertNotNull(rawOutbox(active.id))
                assertEquals(attempt, row.attempts)
                assertEquals("SERVER_ERROR", row.lastError)
                assertEquals(rig.now + expected, row.nextAttemptAt)
                val idle = rig.sweep.tick()
                assertEquals(0, idle.delivered + idle.failed + idle.rejected, "not due yet: nothing is sent")
                rig.now += expected
                expected *= 2
            }
            // The cap: far enough in, a try waits an hour at most.
            assertEquals(OutboxBackoff.CAP_MILLIS, OutboxBackoff.delayMillis(attempts = 30, retryAfterSeconds = null, random = { 1.0 }))
            // Toadie's own word, within 120 s; beyond it is clipped.
            fake.status = 429
            fake.retryAfter = "7"
            assertEquals(1, rig.sweep.tick().failed)
            assertEquals(rig.now + 7_000, assertNotNull(rawOutbox(active.id)).nextAttemptAt)
            rig.now += 7_000
            fake.retryAfter = "600"
            assertEquals(1, rig.sweep.tick().failed)
            val row = assertNotNull(rawOutbox(active.id))
            assertEquals(rig.now + 120_000, row.nextAttemptAt)
            assertEquals("RATE_LIMITED", row.lastError)
            assertEquals(5, rig.stats.snapshot().getValue("toadie").failed, "every failure counted")
        }
    }

    @Test
    fun `each transient code waits and keeps its row - a 429 without Retry-After backs off normally and ends the tick`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val first = cast.activeRule()
            val second = cast.activeRule()
            val rig = sweepRig()
            val codes = mapOf(408 to "TIMEOUT", 429 to "RATE_LIMITED", 500 to "SERVER_ERROR", 502 to "SERVER_ERROR", 503 to "SERVER_ERROR")
            for ((status, code) in codes) {
                fake.requests.clear()
                fake.status = status
                forceOutbox(first.id, attempts = 0, nextAttemptAt = rig.now)
                forceOutbox(second.id, attempts = 0, nextAttemptAt = rig.now + 1_000_000)
                val tick = rig.sweep.tick()
                assertEquals(1, tick.failed, "$status")
                val row = assertNotNull(rawOutbox(first.id))
                assertEquals(code, row.lastError, "$status")
                assertEquals(rig.now + 30_000, row.nextAttemptAt, "$status")
                assertEquals(1, row.attempts, "$status")
            }
            // Two rows due and Toadie says it is rate limited: the second is not even tried.
            fake.requests.clear()
            fake.status = 429
            forceOutbox(first.id, attempts = 0, nextAttemptAt = rig.now)
            forceOutbox(second.id, attempts = 0, nextAttemptAt = rig.now)
            val tick = rig.sweep.tick()
            assertEquals(1, fake.requests.size)
            assertTrue(tick.endedEarly)
            assertEquals(0, assertNotNull(rawOutbox(second.id)).attempts, "the untouched row only keeps its lease")
        }
    }

    @Test
    fun `a 400 is permanent for its row - the cap at once, counted rejected, audited and never retried in a loop`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val active = cast.activeRule()
            val rig = sweepRig()
            fake.status = 400
            fake.requests.clear()
            withAuditCapture { audit ->
                val tick = rig.sweep.tick()
                assertEquals(1, tick.rejected)
                val line = audit.awaitEvent { it.message == "toadie.push_rejected" && it.hasKeyValue("adrId", active.id.toLong()) }
                assertNotNull(line)
                assertTrue(line.hasKeyValue("code", "BAD_REQUEST"))
                assertTrue(line.hasKeyValue("key", active.key))
            }
            val row = assertNotNull(rawOutbox(active.id))
            assertEquals(rig.now + OutboxBackoff.CAP_MILLIS, row.nextAttemptAt)
            assertEquals(1, row.attempts)
            rig.now += OutboxBackoff.CAP_MILLIS - 1
            assertEquals(0, rig.sweep.tick().rejected, "still waiting")
            assertEquals(1, fake.requests.size, "one call, not a loop")
            assertEquals(1, rig.stats.snapshot().getValue("toadie").rejected)
            assertEquals(0, rig.stats.snapshot().getValue("toadie").failed)
        }
    }

    @Test
    fun `three transport failures in a row end the tick - the rest of the batch keeps its lease`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val rules = List(5) { cast.activeRule() }
            val rig = sweepRig()
            fake.status = 503
            fake.requests.clear()
            val tick = rig.sweep.tick()
            assertEquals(3, fake.requests.size)
            assertEquals(3, tick.failed)
            assertTrue(tick.endedEarly)
            val untouched = rules.mapNotNull { rawOutbox(it.id) }.filter { it.attempts == 0 }
            assertEquals(2, untouched.size)
            assertTrue(untouched.all { it.nextAttemptAt == rig.now + OUTBOX_LEASE_MILLIS }, "leased, so not hammered again at once")
            // A delivery in between breaks the run.
            fake.status = null
            rig.now += OUTBOX_LEASE_MILLIS + 120_000
            assertEquals(5, rig.sweep.tick().delivered)
        }
    }

    @Test
    fun `a leased row is not sent twice - a second tick finds it leased`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            cast.activeRule()
            val rig = sweepRig()
            val release = CompletableDeferred<Unit>()
            fake.hold = release
            coroutineScope {
                val first = async { rig.sweep.tick() }
                fake.awaitPushes(1)
                val second = rig.sweep.tick()
                assertEquals(0, second.delivered + second.failed + second.rejected + second.dropped)
                release.complete(Unit)
                assertEquals(1, first.await().delivered)
            }
            assertEquals(1, fake.pushes().size)
        }
    }

    @Test
    fun `a batch is at most 20 rows`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            repeat(OUTBOX_BATCH + 3) {
                val adr = cast.raise(complete = true)
                forceAdrScope(adr.id, SCOPE, automatedEnforcement())
                forceRuleActivated(adr.id, 1L)
            }
            val rig = sweepRig()
            assertTrue(rig.sweep.resync() >= OUTBOX_BATCH + 3, "every pushed rule is owed again")
            assertEquals(OUTBOX_BATCH, rig.outbox.lease(rig.now, OUTBOX_BATCH, OUTBOX_LEASE_MILLIS).size)
        }
    }

    @Test
    fun `the row is judged NOW - an ADR that no longer qualifies is dropped without a call`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val active = cast.activeRule()
            forceRuleActivated(active.id, null)
            val rig = sweepRig()
            val tick = rig.sweep.tick()
            assertEquals(1, tick.dropped)
            assertEquals(0, fake.pushes().size, "nothing was sent")
            assertNull(rawOutbox(active.id))
            assertNull(rawRule(active.id).deliveredRevision)
        }
    }

    @Test
    fun `a SUPERSEDED rule names its successor, and a soft-deleted ADR is pushed WITHDRAWN with deleted true at a higher revision`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                clearOutbox()
                val cast = adrCast()
                val old = cast.activeRule()
                val next = cast.raise(complete = true)
                cast.driver.client.setSupersedes(next.id, old.id)
                cast.approver.client.acceptSuccessorOk(old.id, next.id)
                cast.activate(next)
                val rig = sweepRig()
                assertEquals(1, rig.sweep.tick().delivered)
                val superseded = fake.pushes().single()
                assertEquals("SUPERSEDED", superseded.getValue("status").toString().trim('"'))
                assertEquals(next.key, superseded.getValue("supersededBy").toString().trim('"'))
                assertFalse("deleted" in superseded)

                assertEquals(HttpStatusCode.NoContent, cast.admin.client.delete("/api/v1/adrs/${old.id}").status)
                rig.now += minute
                assertEquals(1, rig.sweep.tick().delivered)
                val deleted = fake.pushes().last()
                assertEquals("WITHDRAWN", deleted.getValue("status").toString().trim('"'))
                assertEquals("true", deleted.getValue("deleted").toString())
                assertTrue(deleted.revision() > superseded.revision())
                assertEquals("null", deleted.getValue("supersededBy").toString(), "a deleted rule is WITHDRAWN: no successor")
                assertEquals(AdrStatus.SUPERSEDED.name, rawAdrStatus(old.id), "stored status untouched: only the push says WITHDRAWN")
            }
        }
}
