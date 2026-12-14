package ch.nokillswit

import ch.nokillswit.adrs.AdrEntityRef
import ch.nokillswit.adrs.AdrEventType
import ch.nokillswit.adrs.AdrStatus
import ch.nokillswit.adrs.MAX_WAIVERS_IN_FORCE
import ch.nokillswit.adrs.WaiverState
import ch.nokillswit.adrs.WaiverStateRequest
import ch.nokillswit.infra.ProblemTypes
import ch.nokillswit.plugins.MAX_SMALL_REQUEST_BODY_BYTES
import ch.nokillswit.plugins.ProblemDetail
import io.ktor.client.call.body
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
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
 * The decision on a waiver (`PUT /adrs/{id}/waivers/{waiverId}/state`, `adr-model.md` "Waivers"): approve with a last day, reject, revoke;
 * what each writes, bumps and owes, every refusal in its documented order. The roles are also in `AdrWaiverAccessTest`, the audit in
 * `AdrWaiverAuditTest`, the revision in `WaiverRevisionMonotonicTest`, the sweep in `AdrWaiverExpiryTest`.
 */
class AdrWaiverDecisionTest {

    @Test
    fun `approve is 200, records who, when and the day, one event, the set's revision and the push owed, never the ADR's revision`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                val cast = adrCast()
                val adr = cast.activeScoped()
                val before = cast.stranger.client.getAdr(adr.id)
                val asked = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("Legacy-Billing"))
                assertFalse(asked.canApprove, "the stranger cannot decide")
                assertEquals(0, rawWaiverRevision(adr.id))
                assertNull(waiversOutbox(adr.id))

                val until = waiverDay(10)
                val approved = cast.approver.client.approveWaiver(adr.id, asked.id, until, note = "Fine until the migration  \n").waiverOk()
                assertEquals(WaiverState.APPROVED, approved.state)
                assertEquals(until, approved.until)
                assertEquals(cast.approver.id, approved.decidedById)
                assertEquals("Apr", approved.decidedByName)
                assertTrue((approved.decidedAt ?: 0L) > 0)
                assertEquals("Fine until the migration", approved.decisionNote, "sanitised: trailing whitespace dropped")
                assertTrue(approved.inForce)
                assertTrue(approved.canRevoke && !approved.canApprove && !approved.canReject)
                val read = cast.stranger.client.waiver(adr.id, asked.id).copy(canRevoke = true, canExtend = true)
                assertEquals(approved, read, "the read answers the same")

                val event = cast.driver.client.waiverEvents(adr.id).last()
                assertEquals(AdrEventType.WAIVER_APPROVED, event.type)
                assertEquals(
                    mapOf(
                        "waiverId" to asked.id.toString(), "blueprint" to "service", "identifier" to "Legacy-Billing",
                        "requesterId" to cast.stranger.id.toString(), "until" to until,
                    ),
                    event.params,
                    "ids, the asset, the requester and the day: never the reason or the note",
                )
                assertEquals(cast.approver.id, event.actorId)
                assertEquals(before.revision, cast.stranger.client.getAdr(adr.id).revision, "a waiver is not part of the document")
                assertEquals(1, rawWaiverRevision(adr.id))
                assertEquals(1L, waiversOutbox(adr.id)?.generation, "the set is owed to Toadie")
            }
        }

    @Test
    fun `reject writes the decision and one event but leaves the pushed set alone`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val asked = cast.stranger.client.requestWaiverOk(adr.id)
            val rejected = cast.admin.client.rejectWaiver(adr.id, asked.id, "Not this quarter").waiverOk()
            assertEquals(WaiverState.REJECTED, rejected.state)
            assertNull(rejected.until)
            assertEquals(cast.admin.id, rejected.decidedById)
            assertEquals("Not this quarter", rejected.decisionNote)
            assertFalse(rejected.inForce)
            assertTrue(!rejected.canApprove && !rejected.canReject && !rejected.canRevoke, "a rejection is final")
            val event = cast.driver.client.waiverEvents(adr.id).last()
            assertEquals(AdrEventType.WAIVER_REJECTED, event.type)
            assertEquals(cast.stranger.id.toString(), event.params["requesterId"])
            assertNull(event.params["until"], "only an approval carries the day")
            assertEquals(0, rawWaiverRevision(adr.id))
            assertNull(waiversOutbox(adr.id), "nothing is owed: the pushed set did not change")
        }
    }

    @Test
    fun `revoke ends an approval, overwrites its note, moves the revision again and owes the set again`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val asked = cast.stranger.client.requestWaiverOk(adr.id)
            cast.approver.client.approveWaiver(adr.id, asked.id, waiverDay(10), "granted").waiverOk()
            val revoked = cast.approver.client.revokeWaiver(adr.id, asked.id).waiverOk()
            assertEquals(WaiverState.REVOKED, revoked.state)
            assertNull(revoked.decisionNote, "a revoke overwrites the approval's note, even with none")
            assertEquals(waiverDay(10), revoked.until, "the last day that was granted stays as history")
            assertFalse(revoked.inForce)
            assertTrue(!revoked.canRevoke)
            assertEquals(2, rawWaiverRevision(adr.id))
            assertEquals(2L, waiversOutbox(adr.id)?.generation, "owed again: the same row, a higher generation")
            val event = cast.driver.client.waiverEvents(adr.id).last()
            assertEquals(AdrEventType.WAIVER_REVOKED, event.type)
            assertNull(event.params["until"])
        }
    }

    @Test
    fun `the state a waiver already has is a no-op 200 - nothing written, no event, no bump`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val approver = cast.approver.client
            val approvedWaiver = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("a"))
            val rejectedWaiver = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("b"))
            val revokedWaiver = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("c"))
            val until = waiverDay(9)
            approver.approveWaiver(adr.id, approvedWaiver.id, until, "first").waiverOk()
            approver.rejectWaiver(adr.id, rejectedWaiver.id, "first").waiverOk()
            approver.approveWaiver(adr.id, revokedWaiver.id, until).waiverOk()
            approver.revokeWaiver(adr.id, revokedWaiver.id, "first").waiverOk()
            val events = cast.driver.client.waiverEvents(adr.id).size
            val revision = rawWaiverRevision(adr.id)
            val generation = waiversOutbox(adr.id)?.generation

            val again = approver.approveWaiver(adr.id, approvedWaiver.id, until, "a different note").waiverOk()
            assertEquals("first", again.decisionNote, "same state, same day: nothing is written, the note included")
            assertEquals("first", approver.rejectWaiver(adr.id, rejectedWaiver.id, "other").waiverOk().decisionNote)
            assertEquals("first", approver.revokeWaiver(adr.id, revokedWaiver.id, "other").waiverOk().decisionNote)
            assertEquals(events, cast.driver.client.waiverEvents(adr.id).size)
            assertEquals(revision, rawWaiverRevision(adr.id))
            assertEquals(generation, waiversOutbox(adr.id)?.generation)
        }
    }

    @Test
    fun `404 comes first, then 403 before 400 and 409, and the body is judged before the lock`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val other = cast.activeScoped()
            val asked = cast.stranger.client.requestWaiverOk(adr.id)
            val withdrawn = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("gone"))
            cast.stranger.client.deleteWaiver(adr.id, withdrawn.id)
            val garbage = WaiverStateRequest(WaiverState.EXPIRED)
            val approver = cast.approver.client
            assertEquals(HttpStatusCode.NotFound, approver.rejectWaiver(adr.id, 2_000_000_000u).status, "no such waiver")
            assertEquals(HttpStatusCode.NotFound, approver.rejectWaiver(2_000_000_000u, asked.id).status, "no such ADR")
            assertEquals(HttpStatusCode.NotFound, approver.rejectWaiver(other.id, asked.id).status, "the waiver of another ADR")
            assertEquals(HttpStatusCode.NotFound, approver.rejectWaiver(adr.id, withdrawn.id).status, "a withdrawn one")
            assertEquals(HttpStatusCode.NotFound, cast.driver.client.decideWaiver(adr.id, 2_000_000_000u, garbage).status, "404 before 403")

            // 403 beats 400 and 409 for everyone who does not decide, however broken the body or settled the waiver.
            for (client in listOf(cast.driver.client, cast.contributor.client, cast.informed.client, cast.stranger.client)) {
                assertEquals(HttpStatusCode.Forbidden, client.decideWaiver(adr.id, asked.id, garbage).status, "403 before 400")
            }
            assertEquals(HttpStatusCode.BadRequest, approver.decideWaiver(adr.id, asked.id, garbage).status)
            approver.rejectWaiver(adr.id, asked.id).waiverOk()
            assertEquals(HttpStatusCode.Forbidden, cast.driver.client.approveWaiver(adr.id, asked.id).status, "403 before 409")

            // 409 beats the 400 of the day's bounds: a settled waiver is refused for its state, whatever `until` says.
            val settled = approver.approveWaiver(adr.id, asked.id, yesterday())
            assertEquals(HttpStatusCode.Conflict, settled.status)
            assertEquals(ProblemTypes.WAIVER_SETTLED, settled.body<ProblemDetail>().type)
            // The shape of the body is judged BEFORE the lock: on a closed ADR a body without `until` is a 400, not a window 409.
            val closed = cast.activeScoped()
            val pending = cast.stranger.client.requestWaiverOk(closed.id)
            forceAdrStatus(closed.id, AdrStatus.WITHDRAWN)
            val noDay = approver.decideWaiver(closed.id, pending.id, WaiverStateRequest(WaiverState.APPROVED))
            assertEquals(HttpStatusCode.BadRequest, noDay.status)
            assertEquals(HttpStatusCode.Conflict, approver.approveWaiver(closed.id, pending.id, waiverDay(5)).status)
        }
    }

    @Test
    fun `the body - a decision state, until with an approval only, a real day, a note of at most 2000`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val asked = cast.stranger.client.requestWaiverOk(adr.id)
            val client = cast.approver.client
            suspend fun refused(request: WaiverStateRequest) = client.decideWaiver(adr.id, asked.id, request)
            for (state in listOf(WaiverState.REQUESTED, WaiverState.EXPIRED)) {
                assertEquals(HttpStatusCode.BadRequest, refused(WaiverStateRequest(state)).status, "$state is no decision")
            }
            val approve = WaiverStateRequest(WaiverState.APPROVED, waiverDay(5))
            assertEquals(HttpStatusCode.BadRequest, refused(approve.copy(until = null)).status, "an approval needs a day")
            assertEquals(HttpStatusCode.BadRequest, refused(approve.copy(until = " ")).status, "a blank day is none")
            assertEquals(HttpStatusCode.BadRequest, refused(approve.copy(until = "2027-02-30")).status, "not a real day")
            assertEquals(HttpStatusCode.BadRequest, refused(approve.copy(until = "soon")).status)
            val rejectedWithDay = refused(WaiverStateRequest(WaiverState.REJECTED, waiverDay(5)))
            assertEquals(HttpStatusCode.BadRequest, rejectedWithDay.status, "no day on a rejection")
            assertEquals(HttpStatusCode.BadRequest, refused(WaiverStateRequest(WaiverState.REVOKED, waiverDay(5))).status)
            assertEquals(HttpStatusCode.BadRequest, refused(approve.copy(note = "x".repeat(2001))).status)
            assertEquals(HttpStatusCode.BadRequest, refused(approve.copy(note = "bell\u0007")).status, "control characters")
            val unknown = client.put("$WAIVERS_BASE/${adr.id}/waivers/${asked.id}/state") {
                contentType(ContentType.Application.Json)
                setBody("""{"state":"NOPE"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, unknown.status, "an unknown state does not decode")
            assertEquals(WaiverState.REQUESTED.name, rawWaiverState(asked.id), "nothing was written")

            val longest = refused(approve.copy(note = "n".repeat(2000)).copy(until = waiverDay(5))).waiverOk()
            assertEquals(2000, longest.decisionNote?.length)
        }
    }

    @Test
    fun `the day is bounded by today, the requested day and the ADR's expiry date - three 400s, judged under the lock`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val asked = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest(requestedUntil = waiverDay(20)))
            val client = cast.approver.client
            suspend fun approve(day: String) = client.approveWaiver(adr.id, asked.id, day)
            val past = approve(yesterday())
            assertEquals(HttpStatusCode.BadRequest, past.status, "before today")
            assertEquals(HttpStatusCode.BadRequest, approve(waiverDay(21)).status, "after the day the requester asked for")
            forceAdrExpiry(adr.id, waiverDay(8))
            assertEquals(HttpStatusCode.BadRequest, approve(waiverDay(9)).status, "after the ADR's own expiry date")
            assertTrue(cast.approver.client.waiver(adr.id, asked.id).canApprove, "a day is left to grant, so the verdict stays")
            assertEquals(WaiverState.REQUESTED.name, rawWaiverState(asked.id), "nothing was written")
            assertEquals(0, rawWaiverRevision(adr.id))

            // Today itself, and the nearest of the two upper bounds, are granted.
            // Today is granted unless the UTC day rolled over during the call (then the server judged it as yesterday: a 400).
            val today = LocalDate.now(ZoneOffset.UTC)
            val todays = approve(today.toString())
            if (LocalDate.now(ZoneOffset.UTC) == today) {
                assertEquals(today.toString(), todays.waiverOk().until)
            } else {
                assertTrue(todays.status in setOf(HttpStatusCode.OK, HttpStatusCode.BadRequest), "today across midnight: ${todays.status}")
                if (todays.status == HttpStatusCode.BadRequest) assertEquals(WaiverState.REQUESTED.name, rawWaiverState(asked.id))
            }
            val other = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("other", requestedUntil = waiverDay(20)))
            assertEquals(waiverDay(8), client.approveWaiver(adr.id, other.id, waiverDay(8)).waiverOk().until, "the expiry date itself")
        }
    }

    @Test
    fun `an ACTIVE ADR with a passed expiry date (the sweep not yet run) takes no approval - a 409 waiver-closed before the day checks`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                val cast = adrCast()
                val adr = cast.activeScoped()
                val asked = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest(requestedUntil = waiverDay(20)))
                forceAdrExpiry(adr.id, yesterday())
                val today = LocalDate.now(ZoneOffset.UTC).toString()
                val refused = cast.approver.client.approveWaiver(adr.id, asked.id, today)
                assertEquals(HttpStatusCode.Conflict, refused.status, "no day is acceptable")
                assertEquals(ProblemTypes.WAIVER_CLOSED, refused.body<ProblemDetail>().type)
                val later = cast.approver.client.approveWaiver(adr.id, asked.id, waiverDay(9))
                assertEquals(HttpStatusCode.Conflict, later.status, "not a 400")
                assertFalse(cast.approver.client.waiver(adr.id, asked.id).canApprove, "the verdict agrees")
                assertEquals(WaiverState.REQUESTED.name, rawWaiverState(asked.id), "nothing was written")
                assertEquals(0, rawWaiverRevision(adr.id))
                val rejected = cast.approver.client.rejectWaiver(adr.id, asked.id).waiverOk()
                assertEquals(WaiverState.REJECTED, rejected.state, "rejecting stays open")
            }
        }

    @Test
    fun `no self-approval - a non-ADMIN cannot approve their own request but may reject it, an ADMIN may approve it`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val own = cast.approver.client.requestWaiverOk(adr.id, waiverRequest("own"))
            assertFalse(own.canApprove, "the verdict says so")
            assertTrue(own.canReject && own.canDelete)
            assertEquals(HttpStatusCode.Forbidden, cast.approver.client.approveWaiver(adr.id, own.id).status)
            assertEquals(WaiverState.REQUESTED.name, rawWaiverState(own.id))
            assertEquals(WaiverState.REJECTED, cast.approver.client.rejectWaiver(adr.id, own.id).waiverOk().state, "rejecting is allowed")

            val again = cast.approver.client.requestWaiverOk(adr.id, waiverRequest("own"))
            assertTrue(cast.admin.client.waiver(adr.id, again.id).canApprove, "an ADMIN decides it")
            assertEquals(WaiverState.APPROVED, cast.admin.client.approveWaiver(adr.id, again.id).waiverOk().state)

            val adminOwn = cast.admin.client.requestWaiverOk(adr.id, waiverRequest("admin-own"))
            assertTrue(adminOwn.canApprove, "an ADMIN may approve their own")
            assertEquals(WaiverState.APPROVED, cast.admin.client.approveWaiver(adr.id, adminOwn.id).waiverOk().state)
        }
    }

    @Test
    fun `an approval needs the window - rejecting and revoking work in every ADR status, and revoking after the ADR ended owes nothing`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                val cast = adrCast()
                val adr = cast.activeScoped()
                val toApprove = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("approve"))
                val approved = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("revoke"))
                cast.approver.client.approveWaiver(adr.id, approved.id).waiverOk()
                val revision = rawWaiverRevision(adr.id)
                for (status in AdrStatus.entries.filter { it != AdrStatus.ACTIVE }) {
                    forceAdrStatus(adr.id, status)
                    val refused = cast.approver.client.approveWaiver(adr.id, toApprove.id)
                    assertEquals(HttpStatusCode.Conflict, refused.status, "approve in $status")
                    assertEquals(ProblemTypes.WAIVER_CLOSED, refused.body<ProblemDetail>().type)
                    assertFalse(cast.approver.client.waiver(adr.id, toApprove.id).canApprove, "no verdict to approve in $status")
                    assertFalse(cast.approver.client.waiver(adr.id, approved.id).inForce, "an ended ADR holds nothing in force ($status)")
                }
                forceAdrStatus(adr.id, AdrStatus.WITHDRAWN)
                assertEquals(WaiverState.REVOKED, cast.approver.client.revokeWaiver(adr.id, approved.id).waiverOk().state)
                assertEquals(revision, rawWaiverRevision(adr.id), "Toadie was sent [] when the ADR left ACTIVE: nothing changes for it")
                assertEquals(WaiverState.REJECTED, cast.approver.client.rejectWaiver(adr.id, toApprove.id).waiverOk().state)
            }
        }

    @Test
    fun `an approval needs the scope - one cleared since the request closes it`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val asked = cast.stranger.client.requestWaiverOk(adr.id)
            forceAdrScope(adr.id, null) // the scope is gone: a waiver exempts an asset from a rule that is no longer there
            val refused = cast.approver.client.approveWaiver(adr.id, asked.id)
            assertEquals(HttpStatusCode.Conflict, refused.status)
            assertEquals(ProblemTypes.WAIVER_CLOSED, refused.body<ProblemDetail>().type)
        }
    }

    @Test
    fun `one approved waiver in force per asset - a lapsed one does not count, and a revoked or expired one never did`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val client = cast.approver.client
            val first = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("Shared-Asset"))
            client.approveWaiver(adr.id, first.id).waiverOk()
            val second = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("shared-asset"))
            // The verdict follows the rule, in the read and in the list: a request for an asset with a live approval cannot be approved,
            // though it can still be rejected; another asset's request is unaffected.
            val unrelated = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("another-asset"))
            val blocked = client.waiver(adr.id, second.id)
            assertFalse(blocked.canApprove, "an approval of this asset is in force")
            assertTrue(blocked.canReject)
            val listed = client.waivers(adr.id).items.associateBy { it.id }
            assertFalse(listed.getValue(second.id).canApprove)
            assertTrue(listed.getValue(unrelated.id).canApprove)
            val refused = client.approveWaiver(adr.id, second.id)
            assertEquals(HttpStatusCode.Conflict, refused.status, "the spelling does not matter")
            assertEquals(ProblemTypes.WAIVER_DUPLICATE, refused.body<ProblemDetail>().type)
            assertEquals(WaiverState.REQUESTED.name, rawWaiverState(second.id))

            // Lapsed but not yet swept: not in force, so it blocks nothing; the new approval stands beside it until the sweep.
            forceWaiverState(first.id, WaiverState.APPROVED, until = yesterday(), decidedBy = cast.approver.id)
            assertFalse(cast.stranger.client.waiver(adr.id, first.id).inForce)
            assertTrue(client.waiver(adr.id, second.id).canApprove, "a lapsed approval does not block the verdict")
            assertEquals(WaiverState.APPROVED, client.approveWaiver(adr.id, second.id).waiverOk().state)

            // Revoke the live one and a third request for the asset may be approved again.
            client.revokeWaiver(adr.id, second.id).waiverOk()
            val third = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("shared-asset"))
            assertEquals(WaiverState.APPROVED, client.approveWaiver(adr.id, third.id).waiverOk().state)
        }
    }

    @Test
    fun `at most 1000 waivers in force on an ADR - the 1001st approval is the typed waiver-in-force-limit 409`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            seedApprovedWaivers(adr.id, MAX_WAIVERS_IN_FORCE - 1, cast.approver.id, waiverDay(40))
            val one = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("one-more"))
            val two = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("one-too-many"))
            assertEquals(WaiverState.APPROVED, cast.approver.client.approveWaiver(adr.id, one.id).waiverOk().state, "the 1000th")
            val refused = cast.approver.client.approveWaiver(adr.id, two.id)
            assertEquals(HttpStatusCode.Conflict, refused.status)
            assertEquals(ProblemTypes.WAIVER_IN_FORCE_LIMIT, refused.body<ProblemDetail>().type)
            // A lapsed approval does not count against the cap: one that lapsed frees its place.
            forceWaiverState(one.id, WaiverState.APPROVED, until = yesterday(), decidedBy = cast.approver.id)
            assertEquals(WaiverState.APPROVED, cast.approver.client.approveWaiver(adr.id, two.id).waiverOk().state)
        }
    }

    @Test
    fun `the decision body ceiling is 16 KiB - the widest note, every unit escaped, passes and an oversize one is 413`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val asked = cast.stranger.client.requestWaiverOk(adr.id)
            val path = "$WAIVERS_BASE/${adr.id}/waivers/${asked.id}/state"
            val note = "\\u2026".repeat(2000)
            val widest = """{"state":"APPROVED","until":"${waiverDay(5)}","note":"$note"}"""
            assertTrue(widest.length < MAX_SMALL_REQUEST_BODY_BYTES, "${widest.length} bytes")
            val passed = cast.approver.client.put(path) {
                contentType(ContentType.Application.Json)
                setBody(widest)
            }
            assertEquals(HttpStatusCode.OK, passed.status)
            val oversize = """{"state":"REVOKED","note":"""" + "x".repeat(MAX_SMALL_REQUEST_BODY_BYTES.toInt()) + "\"}"
            val refused = cast.approver.client.put(path) {
                contentType(ContentType.Application.Json)
                setBody(oversize)
            }
            assertEquals(HttpStatusCode.PayloadTooLarge, refused.status)
        }
    }

    @Test
    fun `the verdicts of the list follow the caller - the Approver and an ADMIN decide, nobody else`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val pending = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("p"))
            val live = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("l"))
            cast.approver.client.approveWaiver(adr.id, live.id).waiverOk()
            for ((role, actor) in cast.everyone) {
                val decides = role == "approver" || role == "admin"
                val page = actor.client.waivers(adr.id)
                val seenPending = page.items.single { it.id == pending.id }
                val seenLive = page.items.single { it.id == live.id }
                assertEquals(decides, seenPending.canApprove, "$role canApprove")
                assertEquals(decides, seenPending.canReject, "$role canReject")
                assertFalse(seenPending.canRevoke, "$role: a request is not revoked")
                assertEquals(decides, seenLive.canRevoke, "$role canRevoke")
                assertTrue(!seenLive.canApprove && !seenLive.canReject, "$role: an approval is not approved or rejected")
                assertTrue(seenLive.inForce, "$role sees it in force")
            }
            assertEquals(AdrEntityRef("service", "p"), cast.informed.client.waiver(adr.id, pending.id).entity)
            assertNotNull(cast.informed.client.waiver(adr.id, live.id).decidedAt)
        }
    }
}
