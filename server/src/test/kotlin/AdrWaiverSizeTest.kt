package ch.nokillswit

import ch.nokillswit.adrs.WAIVER_SET_BYTE_LIMIT
import ch.nokillswit.adrs.WAIVER_SET_SAFETY_MARGIN
import ch.nokillswit.adrs.WaiverState
import ch.nokillswit.infra.ProblemTypes
import ch.nokillswit.infra.mail.MailAppUrlKey
import ch.nokillswit.plugins.ProblemDetail
import io.ktor.client.call.body
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * An approval that would take the set past what Toadie accepts (4 MiB, a `413` beyond) is the typed `409` `waiver-set-too-large` while it
 * still fits: the sweep's builder refuses an oversize set for good, after which even a revocation could never be sent and nobody would be
 * told (`adrs/AdrWaiverSize.kt`, `authorization.md`: the order of an approval's checks).
 */
class AdrWaiverSizeTest {
    private val wide = "€".repeat(2000) // 6000 bytes of UTF-8

    @Test
    fun `an approval that would take the set past the margin under 4 MiB is a plain 409 and writes nothing`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            // A wide waiver is estimated at its 6,000-byte reason, a short identifier, "service" and the decider's name, plus 192 bytes,
            // the configured link and its 35-character tail, so how many fit follows from the configured address.
            val link = application.attributes[MailAppUrlKey].origin.orEmpty().length
            val perEntry = 6_000 + 8 + 7 + 3 + 192 + link + 35
            val budget = WAIVER_SET_BYTE_LIMIT - WAIVER_SET_SAFETY_MARGIN
            seedWideWaivers(adr.id, (budget - 64) / perEntry - 2, cast.approver.id, waiverDay(40)) // two entries of room, or a little more
            val small = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("small-one"))
            val approvedSmall = cast.approver.client.approveWaiver(adr.id, small.id).waiverOk()
            assertEquals(WaiverState.APPROVED, approvedSmall.state, "a small one still fits")

            // Wide ones go in until the room is spent: at most three, and then the plain 409 that writes nothing.
            var refused: io.ktor.client.statement.HttpResponse? = null
            var refusedId = 0u
            for (n in 1..5) {
                val big = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("big-$n", reason = wide))
                val answer = cast.approver.client.approveWaiver(adr.id, big.id)
                if (answer.status == HttpStatusCode.Conflict) {
                    refused = answer
                    refusedId = big.id
                    break
                }
                assertEquals(WaiverState.APPROVED, answer.waiverOk().state, "big-$n")
            }
            val response = assertNotNull(refused, "the budget was never reached")
            val problem = response.body<ProblemDetail>()
            assertEquals(ProblemTypes.WAIVER_SET_TOO_LARGE, problem.type)
            assertTrue("exceed what Toadie accepts" in problem.detail.orEmpty(), problem.detail)
            assertEquals("REQUESTED", rawWaiverState(refusedId))
            val revision = rawWaiverRevision(adr.id)

            // Room again: revoking a wide one (open in every status) lets the refused one in; the revision moves once for each.
            val seeded = seededWideIds(adr.id).first()
            assertEquals(WaiverState.REVOKED, cast.approver.client.decideWaiver(adr.id, seeded, revokeRequest()).waiverOk().state)
            assertEquals(WaiverState.APPROVED, cast.approver.client.approveWaiver(adr.id, refusedId).waiverOk().state)
            assertEquals(revision + 2, rawWaiverRevision(adr.id))
        }
    }

    private fun seededWideIds(adrId: UInt): List<UInt> = PostgresTestSupport.connect().use { c ->
        c.prepareStatement("SELECT id FROM adr_waivers WHERE adr_id = ? AND identifier LIKE 'wide-%' ORDER BY id").use { st ->
            st.setInt(1, adrId.toInt())
            st.executeQuery().use { rs -> generateSequence { if (rs.next()) rs.getLong(1).toUInt() else null }.toList() }
        }
    }

    private fun revokeRequest() = ch.nokillswit.adrs.WaiverStateRequest(WaiverState.REVOKED)
}
