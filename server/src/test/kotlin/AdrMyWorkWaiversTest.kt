package ch.nokillswit

import ch.nokillswit.adrs.AdrMyWorkResponse
import ch.nokillswit.adrs.AdrParticipantRequest
import ch.nokillswit.adrs.AdrResponse
import ch.nokillswit.adrs.AdrRole
import ch.nokillswit.adrs.AdrStatus
import ch.nokillswit.adrs.MY_WORK_SECTION_CAP
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The waiver queue of My work (1.8.0, `adr-model.md` "My work"): the fifth section, `waiverRequests`. The rest of My work is
 * `AdrMyWorkTest`; the roles of the waivers themselves are `AdrWaiverAccessTest`.
 */
class AdrMyWorkWaiversTest {
    private suspend fun HttpClient.myWork(query: String = ""): AdrMyWorkResponse {
        val response = get("/api/v1/adrs/my-work$query")
        assertEquals(HttpStatusCode.OK, response.status)
        return response.body()
    }

    private suspend fun HttpClient.queue(adrId: UInt, query: String = "") = myWork(query).waiverRequests.items.filter { it.adr.id == adrId }

    private fun forceRequestedUntil(id: UInt, day: String) {
        PostgresTestSupport.connect().use { connection ->
            connection.prepareStatement("UPDATE adr_waivers SET requested_until = ? WHERE id = ?").use {
                it.setString(1, day)
                it.setLong(2, id.toLong())
                assertEquals(1, it.executeUpdate())
            }
        }
    }

    @Test
    fun `only the Approver sees a pending request, as identity and never the reason`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val waiver = cast.stranger.client.requestWaiverOk(
                adr.id, waiverRequest("Legacy-Billing", reason = "a secret reason", entityTitle = "Legacy billing"),
            )

            val row = cast.approver.client.queue(adr.id).single()
            assertEquals(waiver.id, row.waiverId)
            assertEquals(adr.id, row.adr.id)
            assertEquals(adr.key, row.adr.key)
            assertEquals(adr.name, row.adr.name)
            assertEquals(AdrStatus.ACTIVE, row.adr.status)
            assertEquals(waiver.entity, row.entity)
            assertEquals("Legacy billing", row.entityTitle)
            assertEquals(cast.stranger.id, row.requestedById)
            assertEquals("Str", row.requestedByName)
            assertFalse(row.requestedByDeleted)
            assertEquals(waiver.requestedAt, row.requestedAt)
            assertEquals(waiver.requestedUntil, row.requestedUntil)
            val raw = cast.approver.client.get("/api/v1/adrs/my-work").body<String>()
            assertFalse("a secret reason" in raw, "the reason never travels")
            assertFalse("\"reason\":\"a secret" in raw)

            for ((name, actor) in mapOf(
                "driver" to cast.driver, "contributor" to cast.contributor, "informed" to cast.informed,
                "stranger" to cast.stranger, "admin" to cast.admin,
            )) {
                assertTrue(actor.client.queue(adr.id).isEmpty(), "$name holds no Approver role here")
            }
        }
    }

    @Test
    fun `an ADMIN sees the queue only where they are the Approver, and never their own request`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScopedWithApprover(cast.admin)
            val waiver = cast.stranger.client.requestWaiverOk(adr.id)
            val own = cast.admin.client.requestWaiverOk(adr.id, waiverRequest("my-own-asset"))

            val rows = cast.admin.client.queue(adr.id)
            assertEquals(listOf(waiver.id), rows.map { it.waiverId }, "the other person's request, not the ADMIN's own ($own)")
            assertTrue(cast.approver.client.queue(adr.id).isEmpty(), "the designated Approver of another ADR is not this one's")
            val other = cast.activeScoped()
            cast.stranger.client.requestWaiverOk(other.id)
            assertTrue(cast.admin.client.queue(other.id).isEmpty(), "ADMIN is no Approver of that ADR")
        }
    }

    @Test
    fun `an own request is not in the Approver's queue and the others stay, oldest first`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val first = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("asset-a"))
            cast.approver.client.requestWaiverOk(adr.id, waiverRequest("asset-own"))
            val second = cast.contributor.client.requestWaiverOk(adr.id, waiverRequest("asset-b"))
            val third = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("asset-c"))

            assertEquals(listOf(first.id, second.id, third.id), cast.approver.client.queue(adr.id).map { it.waiverId })
        }
    }

    @Test
    fun `decided and withdrawn requests leave the queue, ended and deleted ADRs drop out`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val approved = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("asset-approved"))
            val rejected = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("asset-rejected"))
            val withdrawn = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("asset-withdrawn"))
            val waiting = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("asset-waiting"))
            assertEquals(4, cast.approver.client.queue(adr.id).size)

            cast.approver.client.approveWaiver(adr.id, approved.id).waiverOk()
            cast.approver.client.rejectWaiver(adr.id, rejected.id).waiverOk()
            assertEquals(HttpStatusCode.NoContent, cast.stranger.client.deleteWaiver(adr.id, withdrawn.id).status)
            assertEquals(listOf(waiting.id), cast.approver.client.queue(adr.id).map { it.waiverId })

            val ended = cast.activeScoped()
            cast.stranger.client.requestWaiverOk(ended.id)
            assertEquals(1, cast.approver.client.queue(ended.id).size)
            forceAdrStatus(ended.id, AdrStatus.EXPIRED)
            assertTrue(cast.approver.client.queue(ended.id).isEmpty(), "an ADR that ended holds no queue")

            val deleted = cast.activeScoped()
            cast.stranger.client.requestWaiverOk(deleted.id)
            assertEquals(1, cast.approver.client.queue(deleted.id).size)
            assertEquals(HttpStatusCode.NoContent, cast.admin.client.delete("/api/v1/adrs/${deleted.id}").status)
            assertTrue(cast.approver.client.queue(deleted.id).isEmpty(), "a soft-deleted ADR holds no queue")
        }
    }

    @Test
    fun `a request whose day passed or whose asset is already exempt is still listed`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val late = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("asset-late"))
            forceRequestedUntil(late.id, waiverDay(-3))
            val first = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("asset-exempt"))
            cast.approver.client.approveWaiver(adr.id, first.id).waiverOk()
            val again = cast.contributor.client.requestWaiverOk(adr.id, waiverRequest("asset-exempt"))

            val rows = cast.approver.client.queue(adr.id)
            assertEquals(listOf(late.id, again.id), rows.map { it.waiverId })
            assertEquals(waiverDay(-3), rows.first().requestedUntil)
        }
    }

    @Test
    fun `a participantRole other than APPROVER empties the section`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            cast.stranger.client.requestWaiverOk(adr.id)

            assertEquals(1, cast.approver.client.queue(adr.id, "?participantRole=APPROVER").size)
            for (role in AdrRole.entries - AdrRole.APPROVER) {
                val work = cast.approver.client.myWork("?participantRole=$role")
                assertTrue(work.waiverRequests.items.isEmpty(), "$role")
                assertFalse(work.waiverRequests.hasMore)
            }
        }
    }

    @Test
    fun `the section is capped at twelve rows and says there are more`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val ids = (1..MY_WORK_SECTION_CAP + 1).map { cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("asset-$it")).id }

            val full = cast.approver.client.myWork().waiverRequests
            assertEquals(ids.take(MY_WORK_SECTION_CAP), full.items.map { it.waiverId }, "the oldest twelve")
            assertTrue(full.hasMore)

            assertEquals(HttpStatusCode.NoContent, cast.stranger.client.deleteWaiver(adr.id, ids.last()).status)
            val exact = cast.approver.client.myWork().waiverRequests
            assertEquals(MY_WORK_SECTION_CAP, exact.items.size)
            assertFalse(exact.hasMore, "exactly twelve is not more")
        }
    }

    @Test
    fun `a deleted requester keeps their name and is flagged`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            cast.stranger.client.requestWaiverOk(adr.id)
            TestUsers.softDelete(cast.stranger.id)

            val row = cast.approver.client.queue(adr.id).single()
            assertEquals("Str", row.requestedByName)
            assertTrue(row.requestedByDeleted)
            assertNull(row.entityTitle)
        }
    }

    /** An ACTIVE scoped ADR whose Approver is [approver] (the Driver raises it), as `AdrCast.activeScoped` but with another Approver. */
    private suspend fun AdrCast.activeScopedWithApprover(approver: AdrActor): AdrResponse {
        val adr = driver.client.createAdr(complete = true, participants = listOf(AdrParticipantRequest(approver.id, AdrRole.APPROVER)))
        driver.client.moveAdrNow(adr.id, AdrStatus.IN_REVIEW)
        approver.client.moveAdrNow(adr.id, AdrStatus.ACTIVE)
        forceAdrScope(adr.id, SCOPE, automatedEnforcement())
        return adr
    }
}
