package ch.nokillswit

import ch.nokillswit.adrs.WaiverState
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Who may do what with a waiver (`authorization.md`, `adr-model.md` "Waivers"): everyone signed in reads and requests - no role is
 * asked - a pending request is withdrawn by its requester or an ADMIN, nobody else, not even the Driver or the Approver, and the ADR's
 * Approver or an ADMIN decides (approves, rejects, revokes).
 */
class AdrWaiverAccessTest {

    @Test
    fun `every role reads and requests - an open decision log with no guard on a request`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            for ((role, actor) in cast.everyone) {
                val waiver = actor.client.requestWaiverOk(adr.id, waiverRequest("asset-$role"))
                assertEquals(actor.id, waiver.requestedById, role)
                assertEquals(HttpStatusCode.OK, actor.client.get("$WAIVERS_BASE/${adr.id}/waivers/${waiver.id}").status, role)
            }
            assertEquals(cast.everyone.size.toLong(), cast.stranger.client.waivers(adr.id).total, "everyone sees every request")
        }
    }

    @Test
    fun `only the requester or an ADMIN withdraws - not the Driver, not the Approver - and the verdict says so`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            for ((role, actor) in cast.everyone) {
                val mine = actor.client.requestWaiverOk(adr.id, waiverRequest("own-$role"))
                assertTrue(mine.canDelete, "$role may withdraw their own")
                for ((otherRole, other) in cast.everyone.filterKeys { it != role }) {
                    val seen = other.client.waiver(adr.id, mine.id)
                    val expected = otherRole == "admin"
                    assertEquals(expected, seen.canDelete, "$otherRole's verdict on $role's request")
                    if (!expected) {
                        assertEquals(HttpStatusCode.Forbidden, other.client.deleteWaiver(adr.id, mine.id).status, "$otherRole on $role's")
                    }
                }
                assertEquals(HttpStatusCode.NoContent, actor.client.deleteWaiver(adr.id, mine.id).status, "$role withdraws their own")
            }
            val moderated = cast.stranger.client.requestWaiverOk(adr.id)
            assertEquals(HttpStatusCode.NoContent, cast.admin.client.deleteWaiver(adr.id, moderated.id).status)
        }
    }

    @Test
    fun `404 comes before 403 and 403 before 409 - a caller who may not withdraw learns nothing of the state`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val other = cast.activeScoped()
            val waiver = cast.stranger.client.requestWaiverOk(adr.id)
            assertEquals(HttpStatusCode.NotFound, cast.driver.client.deleteWaiver(adr.id, 2_000_000_000u).status, "no such waiver")
            assertEquals(HttpStatusCode.NotFound, cast.driver.client.deleteWaiver(2_000_000_000u, waiver.id).status, "no such ADR")
            assertEquals(HttpStatusCode.NotFound, cast.driver.client.deleteWaiver(other.id, waiver.id).status, "the waiver of another ADR")
            assertEquals(HttpStatusCode.Forbidden, cast.driver.client.deleteWaiver(adr.id, waiver.id).status)
            forceWaiverState(waiver.id, WaiverState.APPROVED, until = waiverDay(3), decidedBy = cast.approver.id)
            val driver = cast.driver.client.deleteWaiver(adr.id, waiver.id)
            assertEquals(HttpStatusCode.Forbidden, driver.status, "settled, still 403 for the Driver")
            val requester = cast.stranger.client.deleteWaiver(adr.id, waiver.id)
            assertEquals(HttpStatusCode.Conflict, requester.status, "the requester learns it is settled")
            assertFalse(cast.stranger.client.waiver(adr.id, waiver.id).canDelete)
        }
    }

    @Test
    fun `only the Approver or an ADMIN decides - every other role is 403 on each of the three decisions, and the verdicts say so`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                val cast = adrCast()
                val adr = cast.activeScoped()
                for ((role, actor) in cast.everyone) {
                    val decides = role == "approver" || role == "admin"
                    // A fresh request by someone who may not decide it themselves, so self-approval never muddies the row.
                    val toApprove = cast.contributor.client.requestWaiverOk(adr.id, waiverRequest("approve-$role"))
                    val toReject = cast.contributor.client.requestWaiverOk(adr.id, waiverRequest("reject-$role"))
                    val toRevoke = cast.contributor.client.requestWaiverOk(adr.id, waiverRequest("revoke-$role"))
                    cast.approver.client.approveWaiver(adr.id, toRevoke.id).waiverOk()
                    val approve = actor.client.approveWaiver(adr.id, toApprove.id)
                    val reject = actor.client.rejectWaiver(adr.id, toReject.id)
                    val revoke = actor.client.revokeWaiver(adr.id, toRevoke.id)
                    val expected = if (decides) HttpStatusCode.OK else HttpStatusCode.Forbidden
                    assertEquals(listOf(expected, expected, expected), listOf(approve.status, reject.status, revoke.status), role)
                    assertEquals(decides, cast.stranger.client.waiver(adr.id, toApprove.id).state == WaiverState.APPROVED, role)
                }
            }
        }

    @Test
    fun `the Approver of ANOTHER ADR does not decide this one - the role is read per ADR, in the database`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val waiver = cast.stranger.client.requestWaiverOk(adr.id)
            val elsewhere = adrCast()
            assertEquals(HttpStatusCode.Forbidden, elsewhere.approver.client.approveWaiver(adr.id, waiver.id).status)
            assertEquals(HttpStatusCode.Forbidden, elsewhere.approver.client.rejectWaiver(adr.id, waiver.id).status)
            assertFalse(elsewhere.approver.client.waiver(adr.id, waiver.id).canApprove)
        }
    }
}
