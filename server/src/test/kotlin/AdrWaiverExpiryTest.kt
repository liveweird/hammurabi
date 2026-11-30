package ch.nokillswit

import ch.nokillswit.adrs.AdrEventServiceKey
import ch.nokillswit.adrs.AdrEventType
import ch.nokillswit.adrs.AdrStatus
import ch.nokillswit.adrs.AdrWaiverExpiry
import ch.nokillswit.adrs.EXPIRY_BATCH
import ch.nokillswit.adrs.WaiverState
import io.ktor.client.request.delete
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The expiry of approved waivers (`adrs/AdrWaiverExpiry.kt`): an approval whose last day is BEFORE today (UTC) becomes `EXPIRED` with a
 * system event, never earlier, once, one revision bump and one owed push per ADR and transaction. The pass is built directly over the
 * booted app's own event service (so the notices' budget row is really taken) with a pinned [Clock]; the loop that runs it beside the ADR
 * sweep is in `AdrExpirySweepTest`.
 */
class AdrWaiverExpiryTest {
    private fun clockAt(day: LocalDate): Clock = Clock.fixed(day.atTime(13, 30).toInstant(ZoneOffset.UTC), ZoneOffset.UTC)

    private fun ApplicationTestBuilder.expiryAt(day: LocalDate) =
        AdrWaiverExpiry(sharedDatabaseForTests(), application.attributes[AdrEventServiceKey], clockAt(day))

    private fun today(): LocalDate = LocalDate.now(ZoneOffset.UTC)

    @Test
    fun `an approval expires the day after its last day - not before, once, with a system event, one bump and the set owed`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                val cast = adrCast()
                val adr = cast.activeScoped()
                val asked = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("Legacy-Billing"))
                val last = today().plusDays(3)
                cast.approver.client.approveWaiver(adr.id, asked.id, last.toString()).waiverOk()
                assertEquals(1, rawWaiverRevision(adr.id))
                val before = cast.stranger.client.getAdr(adr.id)

                expiryAt(last).sweep() // other tests' leftovers in the shared database may move: only THIS waiver is judged
                assertEquals(WaiverState.APPROVED.name, rawWaiverState(asked.id), "the last day itself is still exempt")
                assertEquals(1, rawWaiverRevision(adr.id))

                withAuditCapture { capture ->
                    assertTrue(expiryAt(last.plusDays(1)).sweep() >= 1)
                    assertEquals(WaiverState.EXPIRED.name, rawWaiverState(asked.id))
                    val read = cast.stranger.client.waiver(adr.id, asked.id)
                    assertEquals(WaiverState.EXPIRED, read.state)
                    assertFalse(read.inForce)
                    assertEquals(last.toString(), read.until, "the day that was granted stays")
                    assertEquals(cast.approver.id, read.decidedById, "the last decision is still the approval")
                    assertTrue(!read.canRevoke && !read.canApprove && !read.canReject, "final")
                    assertEquals(2, rawWaiverRevision(adr.id))
                    assertEquals(2L, waiversOutbox(adr.id)?.generation, "the set without it is owed")
                    assertEquals(before.revision, cast.stranger.client.getAdr(adr.id).revision, "never the document's revision")

                    val audited = capture.awaitEvent { it.message == "adr.waivers_expired" && it.hasKeyValue("adrId", adr.id.toLong()) }
                    assertNotNull(audited)
                    assertTrue(audited.hasKeyValue("count", 1) && audited.hasKeyValue("waiverRevision", 2L))
                    assertTrue(audited.hasKeyValue("number", adr.number))
                    assertTrue(audited.keyValuePairs.orEmpty().none { it.key == "byUserId" }, "the system acts")

                    // Idempotent: another pass (or another replica's) finds nothing and writes nothing.
                    val events = cast.driver.client.waiverEvents(adr.id).size
                    expiryAt(last.plusDays(9)).sweep()
                    assertEquals(events, cast.driver.client.waiverEvents(adr.id).size)
                    assertEquals(2, rawWaiverRevision(adr.id))
                }
                val event = cast.driver.client.waiverEvents(adr.id).single { it.type == AdrEventType.WAIVER_EXPIRED }
                assertNull(event.actorId, "the system is the actor")
                assertEquals(
                    mapOf(
                        "waiverId" to asked.id.toString(), "blueprint" to "service", "identifier" to "Legacy-Billing",
                        "requesterId" to cast.stranger.id.toString(), "until" to last.toString(),
                    ),
                    event.params,
                )
            }
        }

    @Test
    fun `several lapsed approvals on one ADR are one pass, one bump and one owed push - two ADRs are two`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val one = cast.activeScoped()
            val two = cast.activeScoped()
            val ids = (1..3).map { n ->
                cast.stranger.client.requestWaiverOk(one.id, waiverRequest("asset-$n")).also {
                    cast.approver.client.approveWaiver(one.id, it.id, waiverDay(2)).waiverOk()
                }
            }
            val lone = cast.stranger.client.requestWaiverOk(two.id)
                .also { cast.approver.client.approveWaiver(two.id, it.id, waiverDay(2)).waiverOk() }
            assertEquals(3, rawWaiverRevision(one.id))
            assertEquals(3L, waiversOutbox(one.id)?.generation)

            assertTrue(expiryAt(today().plusDays(5)).sweep() >= 4, "at least these four")
            assertEquals(4, rawWaiverRevision(one.id), "one bump for the three")
            assertEquals(4L, waiversOutbox(one.id)?.generation, "one owed push, not three")
            assertEquals(2, rawWaiverRevision(two.id))
            assertTrue(ids.all { rawWaiverState(it.id) == WaiverState.EXPIRED.name } && rawWaiverState(lone.id) == WaiverState.EXPIRED.name)
            assertEquals(3, cast.driver.client.waiverEvents(one.id).count { it.type == AdrEventType.WAIVER_EXPIRED })
        }
    }

    @Test
    fun `only approvals of a live ACTIVE ADR expire - an ended or deleted ADR's stay as history, other states and live days stay`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                val cast = adrCast()
                val live = cast.activeScoped()
                val ended = cast.activeScoped()
                val deleted = cast.activeScoped()
                suspend fun approved(adr: UInt, name: String, days: Long = 2) =
                    cast.stranger.client.requestWaiverOk(adr, waiverRequest(name, requestedUntil = waiverDay(60)))
                        .also { cast.approver.client.approveWaiver(adr, it.id, waiverDay(days)).waiverOk() }
                val due = approved(live.id, "due")
                val future = approved(live.id, "future", 40)
                val revoked = approved(live.id, "revoked").also { cast.approver.client.revokeWaiver(live.id, it.id).waiverOk() }
                val pending = cast.stranger.client.requestWaiverOk(live.id, waiverRequest("pending"))
                val onEnded = approved(ended.id, "on-ended")
                val onDeleted = approved(deleted.id, "on-deleted")
                forceAdrStatus(ended.id, AdrStatus.WITHDRAWN)
                assertEquals(HttpStatusCode.NoContent, cast.admin.client.delete("/api/v1/adrs/${deleted.id}").status)
                val revisionOfEnded = rawWaiverRevision(ended.id)

                expiryAt(today().plusDays(5)).sweep()
                assertEquals(WaiverState.EXPIRED.name, rawWaiverState(due.id))
                assertEquals(WaiverState.APPROVED.name, rawWaiverState(future.id), "its day has not passed")
                assertEquals(WaiverState.REVOKED.name, rawWaiverState(revoked.id))
                assertEquals(WaiverState.REQUESTED.name, rawWaiverState(pending.id))
                assertEquals(WaiverState.APPROVED.name, rawWaiverState(onEnded.id), "an ended ADR's waivers are history")
                assertEquals(WaiverState.APPROVED.name, rawWaiverState(onDeleted.id), "a deleted ADR is not swept")
                assertEquals(revisionOfEnded, rawWaiverRevision(ended.id), "and its set is not bumped again")
            }
        }

    @Test
    fun `at most 200 waivers a transaction - 201 lapsed approvals take two transactions and two bumps`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            seedApprovedWaivers(adr.id, EXPIRY_BATCH + 1, cast.approver.id, waiverDay(1))
            val revision = rawWaiverRevision(adr.id)
            val events = cast.driver.client.adrEvents(adr.id).total

            assertTrue(expiryAt(today().plusDays(3)).sweep() >= EXPIRY_BATCH + 1)
            assertEquals(revision + 2, rawWaiverRevision(adr.id), "one bump per transaction")
            assertEquals(events + EXPIRY_BATCH + 1, cast.driver.client.adrEvents(adr.id).total)
            expiryAt(today().plusDays(3)).sweep()
            assertEquals(revision + 2, rawWaiverRevision(adr.id), "nothing is left, so nothing more is bumped")
        }
    }

    @Test
    fun `one ADR failing does not stop the others, and the log names the exception class only`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val poisoned = cast.activeScoped()
            val healthy = cast.activeScoped()
            val bad = cast.stranger.client.requestWaiverOk(poisoned.id, waiverRequest("boom-asset-zq9")).also {
                cast.approver.client.approveWaiver(poisoned.id, it.id, waiverDay(2)).waiverOk()
            }
            val good = cast.stranger.client.requestWaiverOk(healthy.id)
                .also { cast.approver.client.approveWaiver(healthy.id, it.id, waiverDay(2)).waiverOk() }
            val warnings = LogCapture("ch.nokillswit.adrs.AdrWaiverExpiry")
            failUpdatesOf("boom-asset-zq9") {
                try {
                    expiryAt(today().plusDays(5)).sweep()
                } finally {
                    warnings.detach()
                }
            }
            assertEquals(WaiverState.EXPIRED.name, rawWaiverState(good.id), "the healthy ADR was swept")
            assertEquals(WaiverState.APPROVED.name, rawWaiverState(bad.id), "the failed one rolled back whole")
            assertEquals(rawWaiverRevision(poisoned.id), 1L)
            val line = warnings.events.single { "Could not expire the waivers of ADR ${poisoned.id}" in it.formattedMessage }
            assertFalse("zq9" in line.formattedMessage, "no bound value reaches the log: ${line.formattedMessage}")
            assertTrue(line.throwableProxy == null, "no stack, no driver message")
        }
    }
}
