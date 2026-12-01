package ch.nokillswit

import ch.nokillswit.adrs.AdrEventServiceKey
import ch.nokillswit.adrs.AdrEventType
import ch.nokillswit.adrs.AdrStatus
import ch.nokillswit.adrs.AdrWaiverExpiry
import ch.nokillswit.adrs.WaiverResponse
import ch.nokillswit.adrs.WaiverState
import ch.nokillswit.infra.ProblemTypes
import ch.nokillswit.notifications.NotificationType
import ch.nokillswit.plugins.MAX_SMALL_REQUEST_BODY_BYTES
import ch.nokillswit.plugins.ProblemDetail
import io.ktor.client.call.body
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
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

private fun yesterday(): String = LocalDate.now(ZoneOffset.UTC).minusDays(1).toString()

/**
 * Extending a waiver in force (`PUT /adrs/{id}/waivers/{waiverId}/until`, `adr-model.md` "Waivers", 1.8.0): the Approver or an ADMIN
 * moves an approved waiver's last day later in one step; what it writes, bumps, owes and tells, and every refusal in its documented
 * order. The delivery to Toadie is `ToadieWaiverSweepTest`, the lock `AdrRowLockTest`, the budget `NotificationEmailBudgetTest`.
 */
class AdrWaiverExtensionTest {

    /** An approved waiver of [asset] (requested by the stranger, approved by the Approver until [until]). */
    private suspend fun AdrCast.inForce(
        adrId: UInt,
        asset: String = "legacy-billing",
        until: String = waiverDay(10),
        requestedUntil: String = waiverDay(20),
    ): WaiverResponse {
        val asked = stranger.client.requestWaiverOk(adrId, waiverRequest(asset, requestedUntil = requestedUntil))
        return approver.client.approveWaiver(adrId, asked.id, until, note = "granted").waiverOk()
    }

    private suspend fun problemType(response: io.ktor.client.statement.HttpResponse) = response.body<ProblemDetail>().type

    @Test
    fun `an extension is 200 - the day moves on the same waiver beside the approval, one event, the set's revision, the push owed`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                val cast = adrCast()
                val adr = cast.activeScoped()
                val approved = cast.inForce(adr.id, "Legacy-Billing", until = waiverDay(10))
                assertNull(approved.extendedById)
                assertNull(approved.extendedAt)
                assertTrue(approved.canExtend, "the Approver may extend a waiver in force")
                val adrBefore = cast.stranger.client.getAdr(adr.id)
                val stored = storedWaiverDecision(approved.id)
                assertEquals(1, rawWaiverRevision(adr.id))

                val until = waiverDay(40)
                val extended = cast.approver.client.extendWaiver(adr.id, approved.id, until, note = "Migration slipped  \n").waiverOk()
                assertEquals(approved.id, extended.id, "the same waiver")
                assertEquals(WaiverState.APPROVED, extended.state, "it stays APPROVED: an extension is no state")
                assertEquals(until, extended.until, "past the requested day: that is no bound")
                assertEquals(cast.approver.id, extended.extendedById)
                assertEquals("Apr", extended.extendedByName)
                assertFalse(extended.extendedByDeleted)
                assertTrue((extended.extendedAt ?: 0L) > 0)
                assertEquals(cast.approver.id, extended.decidedById, "the approval's decider stays")
                assertEquals(approved.decidedAt, extended.decidedAt, "and its stamp")
                assertEquals("granted", extended.decisionNote, "the approval's note is never touched by an extension")
                assertEquals("Migration slipped", extended.extensionNote, "the extension's own note, sanitised")
                assertTrue(extended.inForce && extended.canExtend && extended.canRevoke)
                assertEquals(extended, cast.approver.client.waiver(adr.id, approved.id), "the read answers the same")

                val row = storedWaiverDecision(approved.id)
                assertEquals(until, row.until)
                assertEquals(stored.decidedBy, row.decidedBy)
                assertEquals(stored.decidedAt, row.decidedAt)
                assertEquals(stored.decisionNote, row.decisionNote, "decision_note is the approval's")
                assertEquals("Migration slipped", row.extensionNote)
                assertEquals(cast.approver.id.toLong(), row.extendedBy)
                assertEquals(extended.extendedAt, row.extendedAt)

                val event = cast.driver.client.waiverEvents(adr.id).last()
                assertEquals(AdrEventType.WAIVER_EXTENDED, event.type)
                assertEquals(
                    mapOf(
                        "waiverId" to approved.id.toString(), "blueprint" to "service", "identifier" to "Legacy-Billing",
                        "requesterId" to cast.stranger.id.toString(), "from" to waiverDay(10), "until" to until, "noted" to "true",
                    ),
                    event.params,
                    "ids, the asset, the requester, both days and whether a note was given: never the reason or the note",
                )
                assertEquals(cast.approver.id, event.actorId)
                assertEquals(adrBefore.revision, cast.stranger.client.getAdr(adr.id).revision, "a waiver is not part of the document")
                assertEquals(2, rawWaiverRevision(adr.id), "the set Toadie holds changed")
                assertEquals(2L, waiversOutbox(adr.id)?.generation, "owed again: the same row, a higher generation")
            }
        }

    @Test
    fun `an extension's note is its own - beside who extended, NULL when none, never the approval's, cleared by the next one`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                val cast = adrCast()
                val adr = cast.activeScoped()
                val approved = cast.inForce(adr.id)
                assertNull(storedWaiverDecision(approved.id).extensionNote)
                val first = cast.approver.client.extendWaiver(adr.id, approved.id, waiverDay(20)).waiverOk()
                assertNull(first.extensionNote, "no note given: none")
                assertEquals("granted", first.decisionNote)
                val second = cast.approver.client.extendWaiver(adr.id, approved.id, waiverDay(25), note = "approver's words").waiverOk()
                assertEquals("approver's words", second.extensionNote)
                assertEquals("approver's words", storedWaiverDecision(approved.id).extensionNote)
                // A second extender without a note clears the first's: a note is never shown under another person's name.
                val third = cast.admin.client.extendWaiver(adr.id, approved.id, waiverDay(30)).waiverOk()
                assertEquals(cast.admin.id, third.extendedById)
                assertNull(third.extensionNote, "the previous extender's note is not carried over")
                assertNull(storedWaiverDecision(approved.id).extensionNote)
                val fourth = cast.admin.client.extendWaiver(adr.id, approved.id, waiverDay(31), note = " \n ").waiverOk()
                assertNull(fourth.extensionNote, "a blank note is none")
                val fifth = cast.admin.client.extendWaiver(adr.id, approved.id, waiverDay(35), note = "n".repeat(2000)).waiverOk()
                assertEquals(2000, fifth.extensionNote?.length)
                assertEquals("granted", fifth.decisionNote, "the approval's note and its decider never move")
                assertEquals(cast.approver.id, fifth.decidedById)
                assertEquals("granted", storedWaiverDecision(approved.id).decisionNote)
                assertEquals(6, rawWaiverRevision(adr.id), "one bump for the approval and one for each of the five extensions")
                val events = cast.driver.client.waiverEvents(adr.id).filter { it.type == AdrEventType.WAIVER_EXTENDED }
                assertEquals(listOf("false", "true", "false", "false", "true"), events.map { it.params["noted"] }, "whether, never what")
                val days = listOf(10L, 20, 25, 30, 31, 35).map { waiverDay(it) }
                assertEquals(days.dropLast(1), events.map { it.params["from"] })
                assertEquals(days.drop(1), events.map { it.params["until"] })
            }
        }

    @Test
    fun `only the Approver and an ADMIN extend - every other role is 403 whatever the body, and the verdict says so`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val approved = cast.inForce(adr.id)
            for ((role, actor) in cast.everyone) {
                val decides = role == "approver" || role == "admin"
                assertEquals(decides, actor.client.waiver(adr.id, approved.id).canExtend, "$role's verdict")
                val listed = actor.client.waivers(adr.id).items.single { it.id == approved.id }
                assertEquals(decides, listed.canExtend, "$role's verdict in the list")
                if (!decides) {
                    assertEquals(HttpStatusCode.Forbidden, actor.client.extendWaiver(adr.id, approved.id, waiverDay(20)).status, role)
                    val garbled = actor.client.extendWaiver(adr.id, approved.id, "soon")
                    assertEquals(HttpStatusCode.Forbidden, garbled.status, "$role: 403 before 400")
                }
            }
            assertEquals(waiverDay(10), cast.approver.client.waiver(adr.id, approved.id).until, "nothing was written")
            assertEquals(HttpStatusCode.OK, cast.approver.client.extendWaiver(adr.id, approved.id, waiverDay(20)).status)
            assertEquals(HttpStatusCode.OK, cast.admin.client.extendWaiver(adr.id, approved.id, waiverDay(30)).status)
        }
    }

    @Test
    fun `no self-extension - a non-ADMIN cannot extend a waiver they requested, an ADMIN can extend their own and is not told`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                val cast = adrCast()
                val adr = cast.activeScoped()
                val own = cast.approver.client.requestWaiverOk(adr.id, waiverRequest("own", requestedUntil = waiverDay(20)))
                cast.admin.client.approveWaiver(adr.id, own.id, waiverDay(10)).waiverOk()
                val seen = cast.approver.client.waiver(adr.id, own.id)
                assertTrue(seen.inForce && seen.canRevoke, "they may still revoke it")
                assertFalse(seen.canExtend, "the verdict says so")
                assertTrue(cast.admin.client.waiver(adr.id, own.id).canExtend)
                val refused = cast.approver.client.extendWaiver(adr.id, own.id, waiverDay(15))
                assertEquals(HttpStatusCode.Forbidden, refused.status)
                assertEquals(HttpStatusCode.Forbidden, cast.approver.client.extendWaiver(adr.id, own.id, "soon").status, "403 before 400")
                assertEquals(waiverDay(10), storedWaiverDecision(own.id).until, "nothing was written")
                assertEquals(waiverDay(15), cast.admin.client.extendWaiver(adr.id, own.id, waiverDay(15)).waiverOk().until)

                val adminOwn = cast.admin.client.requestWaiverOk(adr.id, waiverRequest("admin-own", requestedUntil = waiverDay(20)))
                cast.admin.client.approveWaiver(adr.id, adminOwn.id, waiverDay(10)).waiverOk()
                assertTrue(cast.admin.client.waiver(adr.id, adminOwn.id).canExtend)
                assertEquals(waiverDay(12), cast.admin.client.extendWaiver(adr.id, adminOwn.id, waiverDay(12)).waiverOk().until)
                assertEquals(
                    emptyList(),
                    rawNotices(cast.admin.id).filter { it.type == "WAIVER_DECIDED" },
                    "the actor is never told of their own act, even as the requester",
                )
            }
        }

    @Test
    fun `404 first, then 403 before 400, 400 of the body before the lock, 409 before the day's 400`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val other = cast.activeScoped()
            val approved = cast.inForce(adr.id)
            val withdrawn = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("gone"))
            cast.stranger.client.deleteWaiver(adr.id, withdrawn.id)
            val approver = cast.approver.client
            assertEquals(HttpStatusCode.NotFound, approver.extendWaiver(adr.id, 2_000_000_000u, waiverDay(20)).status, "no such waiver")
            assertEquals(HttpStatusCode.NotFound, approver.extendWaiver(2_000_000_000u, approved.id, waiverDay(20)).status, "no such ADR")
            assertEquals(HttpStatusCode.NotFound, approver.extendWaiver(other.id, approved.id, waiverDay(20)).status, "another ADR's")
            assertEquals(HttpStatusCode.NotFound, approver.extendWaiver(adr.id, withdrawn.id, waiverDay(20)).status, "a withdrawn one")
            assertEquals(HttpStatusCode.NotFound, cast.driver.client.extendWaiver(adr.id, 2_000_000_000u, "soon").status, "404 before 403")
            assertEquals(HttpStatusCode.Forbidden, cast.driver.client.extendWaiver(adr.id, approved.id, "soon").status, "403 before 400")

            // The shape of the body is judged BEFORE the lock: on a closed ADR a body that is no day is a 400, not a window 409.
            val closed = cast.activeScoped()
            val live = cast.inForce(closed.id)
            forceAdrStatus(closed.id, AdrStatus.WITHDRAWN)
            assertEquals(HttpStatusCode.BadRequest, approver.extendWaiver(closed.id, live.id, "soon").status)
            assertEquals(HttpStatusCode.Conflict, approver.extendWaiver(closed.id, live.id, waiverDay(20)).status)

            // 409 beats the 400 of the day's bounds, and the state beats the window.
            val rejected = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("rejected"))
            approver.rejectWaiver(adr.id, rejected.id).waiverOk()
            val settled = approver.extendWaiver(adr.id, rejected.id, yesterday())
            assertEquals(HttpStatusCode.Conflict, settled.status, "a settled waiver is refused for its state, whatever the day says")
            assertEquals(ProblemTypes.WAIVER_SETTLED, problemType(settled))
            val both = cast.activeScoped()
            val bothWaiver = cast.stranger.client.requestWaiverOk(both.id, waiverRequest("both"))
            forceAdrStatus(both.id, AdrStatus.WITHDRAWN)
            val refusedTwice = approver.extendWaiver(both.id, bothWaiver.id, waiverDay(20))
            assertEquals(ProblemTypes.WAIVER_SETTLED, problemType(refusedTwice), "REQUESTED on an ended ADR: its state first")
        }
    }

    @Test
    fun `the body - until is required and a real day, a note of at most 2000 and no control characters`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val approved = cast.inForce(adr.id)
            val client = cast.approver.client
            suspend fun extend(until: String, note: String? = null) = client.extendWaiver(adr.id, approved.id, until, note)
            assertEquals(HttpStatusCode.BadRequest, extend(" ").status, "a blank day is none")
            assertEquals(HttpStatusCode.BadRequest, extend("2027-02-30").status, "not a real day")
            assertEquals(HttpStatusCode.BadRequest, extend("soon").status)
            assertEquals(HttpStatusCode.BadRequest, extend(waiverDay(20), "x".repeat(2001)).status)
            assertEquals(HttpStatusCode.BadRequest, extend(waiverDay(20), "bell\u0007").status, "control characters")
            val missing = client.put("$WAIVERS_BASE/${adr.id}/waivers/${approved.id}/until") {
                contentType(ContentType.Application.Json)
                setBody("""{"note":"only a note"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, missing.status, "until is required")
            assertEquals(waiverDay(10), storedWaiverDecision(approved.id).until, "nothing was written")
            assertEquals(1, rawWaiverRevision(adr.id), "no bump: only the approval's")
            assertEquals(waiverDay(20), extend(" ${waiverDay(20)} ").waiverOk().until, "the day is trimmed")
        }
    }

    @Test
    fun `the day - strictly after the current one, not after the ADR's expiry date, no other cap - and the same day is a no-op 200`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                val cast = adrCast()
                val adr = cast.activeScoped()
                val approved = cast.inForce(adr.id, until = waiverDay(10), requestedUntil = waiverDay(12))
                val client = cast.approver.client
                assertEquals(HttpStatusCode.BadRequest, client.extendWaiver(adr.id, approved.id, waiverDay(9)).status, "earlier")
                assertEquals(HttpStatusCode.BadRequest, client.extendWaiver(adr.id, approved.id, yesterday()).status, "in the past")
                forceAdrExpiry(adr.id, waiverDay(50))
                val pastEnd = client.extendWaiver(adr.id, approved.id, waiverDay(51))
                assertEquals(HttpStatusCode.BadRequest, pastEnd.status, "after the ADR's end")
                assertEquals(waiverDay(10), storedWaiverDecision(approved.id).until, "nothing was written")
                assertEquals(1, rawWaiverRevision(adr.id))

                // Long past the day the requester asked for (12) and up to the ADR's own expiry date.
                assertEquals(waiverDay(30), client.extendWaiver(adr.id, approved.id, waiverDay(30)).waiverOk().until)
                val atEnd = client.extendWaiver(adr.id, approved.id, waiverDay(50)).waiverOk()
                assertEquals(waiverDay(50), atEnd.until, "the expiry date itself")
                assertFalse(client.waiver(adr.id, approved.id).canExtend, "no later day is left under the ADR's date")
                assertEquals(HttpStatusCode.BadRequest, client.extendWaiver(adr.id, approved.id, waiverDay(51)).status)

                // The same day again: 200, nothing written.
                val revision = rawWaiverRevision(adr.id)
                val generation = waiversOutbox(adr.id)?.generation
                val events = cast.driver.client.waiverEvents(adr.id).size
                val stored = storedWaiverDecision(approved.id)
                val again = client.extendWaiver(adr.id, approved.id, waiverDay(50), note = "a different note").waiverOk()
                assertEquals("granted", again.decisionNote)
                assertNull(again.extensionNote, "a note given with a no-op is ignored")
                assertEquals(stored, storedWaiverDecision(approved.id))
                assertEquals(revision, rawWaiverRevision(adr.id))
                assertEquals(generation, waiversOutbox(adr.id)?.generation)
                assertEquals(events, cast.driver.client.waiverEvents(adr.id).size)

                // An ADR whose date was moved before the waiver's last day leaves no day to grant: the verdict and the 400 agree.
                val squeezed = cast.activeScoped()
                val live = cast.inForce(squeezed.id, "squeezed", until = waiverDay(10))
                forceAdrExpiry(squeezed.id, waiverDay(8))
                assertFalse(client.waiver(squeezed.id, live.id).canExtend)
                assertEquals(HttpStatusCode.BadRequest, client.extendWaiver(squeezed.id, live.id, waiverDay(11)).status)
            }
        }

    @Test
    fun `only a waiver in force is extended - every other state and a lapsed approval are 409 waiver-settled, and never revived`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                val cast = adrCast()
                val adr = cast.activeScoped()
                val client = cast.approver.client
                val pending = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("pending"))
                val rejected = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("rejected"))
                client.rejectWaiver(adr.id, rejected.id).waiverOk()
                val revoked = cast.inForce(adr.id, "revoked")
                client.revokeWaiver(adr.id, revoked.id).waiverOk()
                val expired = cast.inForce(adr.id, "expired")
                forceWaiverState(expired.id, WaiverState.EXPIRED, until = yesterday(), decidedBy = cast.approver.id)
                val lapsed = cast.inForce(adr.id, "lapsed")
                forceWaiverState(lapsed.id, WaiverState.APPROVED, until = yesterday(), decidedBy = cast.approver.id)
                val revision = rawWaiverRevision(adr.id)
                val refusals = listOf(
                    "requested" to pending.id, "rejected" to rejected.id, "revoked" to revoked.id, "expired" to expired.id,
                    "lapsed" to lapsed.id,
                )
                for ((label, id) in refusals) {
                    val refused = client.extendWaiver(adr.id, id, waiverDay(20))
                    assertEquals(HttpStatusCode.Conflict, refused.status, label)
                    assertEquals(ProblemTypes.WAIVER_SETTLED, problemType(refused), label)
                    assertFalse(client.waiver(adr.id, id).canExtend, "no verdict to extend a $label waiver")
                }
                assertEquals(yesterday(), storedWaiverDecision(lapsed.id).until, "a lapsed approval is not revived")
                assertEquals(WaiverState.APPROVED.name, rawWaiverState(lapsed.id), "and not expired inline either")
                assertEquals(revision, rawWaiverRevision(adr.id), "nothing changed for Toadie")
                assertEquals(0, cast.driver.client.waiverEvents(adr.id).count { it.type == AdrEventType.WAIVER_EXTENDED })
                // Extending a lapsed approval to the day it already ends on is the same-day no-op, whatever the clock says.
                assertEquals(HttpStatusCode.OK, client.extendWaiver(adr.id, lapsed.id, yesterday()).status)
                assertEquals(revision, rawWaiverRevision(adr.id))
            }
        }

    @Test
    fun `the window - the ADR must be ACTIVE with a scope and not past its expiry date - else 409 waiver-closed, before the day's 400`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                val cast = adrCast()
                val adr = cast.activeScoped()
                val approved = cast.inForce(adr.id)
                val client = cast.approver.client
                for (status in AdrStatus.entries.filter { it != AdrStatus.ACTIVE }) {
                    forceAdrStatus(adr.id, status)
                    val refused = client.extendWaiver(adr.id, approved.id, waiverDay(20))
                    assertEquals(HttpStatusCode.Conflict, refused.status, "extend in $status")
                    assertEquals(ProblemTypes.WAIVER_CLOSED, problemType(refused), "extend in $status")
                    assertFalse(client.waiver(adr.id, approved.id).canExtend, "no verdict to extend in $status")
                    val inThePast = client.extendWaiver(adr.id, approved.id, yesterday())
                    assertEquals(HttpStatusCode.Conflict, inThePast.status, "409, not the day's 400")
                }
                forceAdrStatus(adr.id, AdrStatus.ACTIVE)
                forceAdrScope(adr.id, null)
                assertEquals(ProblemTypes.WAIVER_CLOSED, problemType(client.extendWaiver(adr.id, approved.id, waiverDay(20))), "no scope")
                assertFalse(client.waiver(adr.id, approved.id).canExtend)
                forceAdrScope(adr.id, SCOPE, automatedEnforcement())
                forceAdrExpiry(adr.id, yesterday())
                val past = client.extendWaiver(adr.id, approved.id, waiverDay(20))
                assertEquals(ProblemTypes.WAIVER_CLOSED, problemType(past), "an ACTIVE ADR past its date is only waiting for the sweep")
                assertFalse(client.waiver(adr.id, approved.id).canExtend)
                assertEquals(waiverDay(10), storedWaiverDecision(approved.id).until, "nothing was written")
                assertEquals(1, rawWaiverRevision(adr.id))
            }
        }

    @Test
    fun `the requester alone is told, with the new day, and never the one who extended`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val approved = cast.inForce(adr.id)
            val before = rawNotices(cast.stranger.id).count { it.type == "WAIVER_DECIDED" }
            cast.approver.client.extendWaiver(adr.id, approved.id, waiverDay(25)).waiverOk()
            val notices = rawNotices(cast.stranger.id).filter { it.type == "WAIVER_DECIDED" }
            assertEquals(before + 1, notices.size)
            val told = notices.last()
            assertEquals("EXTENDED,${waiverDay(25)}", told.detail)
            assertEquals(cast.approver.id, told.actorId)
            assertEquals(adr.id, told.adrId)
            assertEquals(emptyList(), rawNotices(cast.approver.id).filter { it.type == "WAIVER_DECIDED" }, "the extender is not told")
            assertEquals(emptyList(), rawNotices(cast.driver.id).filter { it.type == "WAIVER_DECIDED" }, "nor the leads")
            assertEquals(
                1,
                cast.stranger.client.noticesOf(NotificationType.WAIVER_DECIDED, adr.id).count { it.detail == "EXTENDED,${waiverDay(25)}" },
                "the bell lists it",
            )
            // A refusal and a no-op tell nobody.
            cast.approver.client.extendWaiver(adr.id, approved.id, waiverDay(25)).waiverOk()
            cast.approver.client.extendWaiver(adr.id, approved.id, waiverDay(3))
            assertEquals(before + 1, rawNotices(cast.stranger.id).count { it.type == "WAIVER_DECIDED" })
        }
    }

    @Test
    fun `the audit line carries ids and days only, a no-op and a refusal audit nothing of their own`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val asked = cast.stranger.client.requestWaiverOk(
                adr.id, waiverRequest("asset-zq7", reason = "reason zq7", entityTitle = "title zq7", requestedUntil = waiverDay(20)),
            )
            cast.approver.client.approveWaiver(adr.id, asked.id, waiverDay(10), "approval note zq7").waiverOk()
            withAuditCapture { capture ->
                val until = waiverDay(30)
                cast.approver.client.extendWaiver(adr.id, asked.id, until, "note zq7").waiverOk()
                val line = capture.awaitEvent { it.message == "adr.waiver_extended" && it.hasKeyValue("waiverId", asked.id.toLong()) }
                assertNotNull(line, "an extension audits")
                assertTrue(line.hasKeyValue("byUserId", cast.approver.id.toLong()) && line.hasKeyValue("adrId", adr.id.toLong()))
                assertTrue(line.hasKeyValue("number", adr.number) && line.hasKeyValue("waiverRevision", 2L))
                assertTrue(line.hasKeyValue("from", waiverDay(10)) && line.hasKeyValue("until", until))
                assertTrue(line.hasKeyValue("noted", true), "whether a note was given, never its text")

                cast.approver.client.extendWaiver(adr.id, asked.id, until, "note zq7").waiverOk() // a no-op
                assertEquals(HttpStatusCode.Forbidden, cast.driver.client.extendWaiver(adr.id, asked.id, waiverDay(40)).status)
                assertEquals(HttpStatusCode.BadRequest, cast.approver.client.extendWaiver(adr.id, asked.id, waiverDay(9)).status)
                assertEquals(HttpStatusCode.NotFound, cast.approver.client.extendWaiver(adr.id, 2_000_000_000u, waiverDay(40)).status)
                assertNotNull(capture.awaitEvent { it.message == "authz.denied" && it.hasKeyValue("byUserId", cast.driver.id.toLong()) })
                val audits = capture.events.filter { it.message == "adr.waiver_extended" }
                assertEquals(1, audits.size, "the no-op and the refusals audited nothing")
                val leaked = capture.events.any { e ->
                    "zq7" in e.formattedMessage.orEmpty() || e.keyValuePairs.orEmpty().any { "zq7" in it.value?.toString().orEmpty() }
                }
                assertFalse(leaked, "neither the asset, the title, the reason nor a note reaches the trail")
            }
        }
    }

    @Test
    fun `the body ceiling is 16 KiB - the widest note, every unit escaped, passes and an oversize one is 413`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val approved = cast.inForce(adr.id)
            val path = "$WAIVERS_BASE/${adr.id}/waivers/${approved.id}/until"
            val widest = """{"until":"${waiverDay(20)}","note":"${"\\u2026".repeat(2000)}"}"""
            assertTrue(widest.length < MAX_SMALL_REQUEST_BODY_BYTES, "${widest.length} bytes")
            val passed = cast.approver.client.put(path) {
                contentType(ContentType.Application.Json)
                setBody(widest)
            }
            assertEquals(HttpStatusCode.OK, passed.status)
            val oversize = """{"until":"${waiverDay(30)}","note":"""" + "x".repeat(MAX_SMALL_REQUEST_BODY_BYTES.toInt()) + "\"}"
            val refused = cast.approver.client.put(path) {
                contentType(ContentType.Application.Json)
                setBody(oversize)
            }
            assertEquals(HttpStatusCode.PayloadTooLarge, refused.status)
        }
    }

    @Test
    fun `the expiry sweep honours the new day - an extended waiver outlives its old day and expires after the new one`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val approved = cast.inForce(adr.id, until = waiverDay(10))
            cast.approver.client.extendWaiver(adr.id, approved.id, waiverDay(40)).waiverOk()
            fun sweepOn(days: Long) = AdrWaiverExpiry(
                sharedDatabaseForTests(), application.attributes[AdrEventServiceKey],
                Clock.fixed(LocalDate.now(ZoneOffset.UTC).plusDays(days).atTime(9, 0).toInstant(ZoneOffset.UTC), ZoneOffset.UTC),
            )
            sweepOn(20).sweep() // between the old day and the new one
            assertEquals(WaiverState.APPROVED.name, rawWaiverState(approved.id), "still in force on the new day")
            sweepOn(40).sweep() // the new day itself is its last exempt day
            assertEquals(WaiverState.APPROVED.name, rawWaiverState(approved.id))
            sweepOn(41).sweep()
            assertEquals(WaiverState.EXPIRED.name, rawWaiverState(approved.id), "the day after the new last day")
            val expired = cast.driver.client.waiverEvents(adr.id).single { it.type == AdrEventType.WAIVER_EXPIRED }
            assertEquals(waiverDay(40), expired.params["until"], "the sweep names the extended day")
        }
    }

    @Test
    fun `a deployment without the integration refuses an extension with waiver-closed, and canExtend is false`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.activeScoped()
        seedApprovedWaivers(adr.id, 1, cast.admin.id, waiverDay(10))
        val waiver = cast.admin.client.waivers(adr.id).items.single()
        assertFalse(waiver.canExtend, "the integration is off")
        val refused = cast.admin.client.extendWaiver(adr.id, waiver.id, waiverDay(20))
        assertEquals(HttpStatusCode.Conflict, refused.status)
        assertEquals(ProblemTypes.WAIVER_CLOSED, problemType(refused))
        assertEquals(waiverDay(10), storedWaiverDecision(waiver.id).until, "nothing was written")
    }

    @Test
    fun `the Approver of another ADR has no say - 403 whatever the body, and no verdict`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val elsewhere = adrCast()
            val adr = cast.activeScoped()
            elsewhere.activeScoped() // their own ADR: they are its Approver, which counts for nothing here
            val approved = cast.inForce(adr.id)
            assertFalse(elsewhere.approver.client.waiver(adr.id, approved.id).canExtend)
            assertEquals(HttpStatusCode.Forbidden, elsewhere.approver.client.extendWaiver(adr.id, approved.id, waiverDay(20)).status)
            assertEquals(HttpStatusCode.Forbidden, elsewhere.approver.client.extendWaiver(adr.id, approved.id, "soon").status)
            assertEquals(waiverDay(10), storedWaiverDecision(approved.id).until, "nothing was written")
        }
    }

    @Test
    fun `the last day a date can spell is accepted, and then no later day exists - the verdict and the write agree`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            forceAdrExpiry(adr.id, null)
            val approved = cast.inForce(adr.id)
            val client = cast.approver.client
            val last = "9999-12-31"
            val extended = client.extendWaiver(adr.id, approved.id, last).waiverOk()
            assertEquals(last, extended.until)
            assertTrue(extended.inForce)
            assertFalse(extended.canExtend, "no day can follow it")
            assertFalse(client.waivers(adr.id).items.single { it.id == approved.id }.canExtend)
            val earlier = client.extendWaiver(adr.id, approved.id, "9999-12-30")
            assertEquals(HttpStatusCode.BadRequest, earlier.status, "only earlier days remain")
            val beyond = client.extendWaiver(adr.id, approved.id, "10000-01-01")
            assertEquals(HttpStatusCode.BadRequest, beyond.status, "not a day the API spells")
            val revision = rawWaiverRevision(adr.id)
            assertEquals(HttpStatusCode.OK, client.extendWaiver(adr.id, approved.id, last).status, "the same day: the no-op")
            assertEquals(revision, rawWaiverRevision(adr.id))
        }
    }
}
