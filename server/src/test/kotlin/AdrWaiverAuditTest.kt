package ch.nokillswit

import ch.nokillswit.adrs.AdrEventServiceKey
import ch.nokillswit.adrs.AdrWaiverExpiry
import ch.nokillswit.adrs.WaiverState
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The waiver audit events (`observability.md`): every mutation after its commit, ids only - never the asset, the title, the reason or a
 * note; a refusal audits nothing of its own (a `403` is the generic `authz.denied`).
 */
class AdrWaiverAuditTest {

    @Test
    fun `a request and a withdrawal audit with ids, never the asset, the title or the reason`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            withAuditCapture { capture ->
                val waiver = cast.stranger.client.requestWaiverOk(
                    adr.id,
                    waiverRequest("asset-zq7", reason = "reason zq7", entityTitle = "title zq7"),
                )
                val requested = capture.awaitEvent {
                    it.message == "adr.waiver_requested" && it.hasKeyValue("waiverId", waiver.id.toLong())
                }
                assertNotNull(requested, "a request audits")
                assertTrue(requested.hasKeyValue("byUserId", cast.stranger.id.toLong()) && requested.hasKeyValue("adrId", adr.id.toLong()))
                assertTrue(requested.hasKeyValue("number", adr.number))

                assertEquals(HttpStatusCode.NoContent, cast.admin.client.deleteWaiver(adr.id, waiver.id).status)
                val deleted = capture.awaitEvent { it.message == "adr.waiver_deleted" && it.hasKeyValue("waiverId", waiver.id.toLong()) }
                assertNotNull(deleted, "a withdrawal audits")
                assertTrue(deleted.hasKeyValue("byAdmin", true) && deleted.hasKeyValue("byUserId", cast.admin.id.toLong()))
                assertTrue(deleted.hasKeyValue("adrId", adr.id.toLong()) && deleted.hasKeyValue("number", adr.number))

                val own = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("asset-zq7"))
                cast.stranger.client.deleteWaiver(adr.id, own.id)
                val ownDeleted = capture.awaitEvent { it.message == "adr.waiver_deleted" && it.hasKeyValue("waiverId", own.id.toLong()) }
                assertNotNull(ownDeleted)
                assertTrue(ownDeleted.hasKeyValue("byAdmin", false), "the requester's own withdrawal is not moderation")

                val leaked = capture.events.any { e ->
                    "zq7" in e.formattedMessage.orEmpty() || e.keyValuePairs.orEmpty().any { "zq7" in it.value.toString() }
                }
                assertTrue(!leaked, "neither the asset, the title nor the reason reaches the trail")
            }
        }
    }

    @Test
    fun `a refused or invalid write audits nothing, and a denial is authz denied`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val closed = cast.raise().also { forceAdrScope(it.id, SCOPE, automatedEnforcement()) }
            val waiver = cast.stranger.client.requestWaiverOk(adr.id)
            withAuditCapture { capture ->
                cast.stranger.client.requestWaiver(closed.id) // 409 waiver-closed
                cast.stranger.client.requestWaiver(adr.id) // 409 waiver-duplicate
                cast.stranger.client.requestWaiver(adr.id, waiverRequest("other", reason = "")) // 400
                assertEquals(HttpStatusCode.Forbidden, cast.driver.client.deleteWaiver(adr.id, waiver.id).status)
                val path = "/api/v1/adrs/${adr.id}/waivers/${waiver.id}"
                val denied = capture.awaitEvent { it.message == "authz.denied" && it.hasKeyValue("path", path) }
                assertNotNull(denied, "the 403 leaves the denial trail")
                assertTrue(denied.hasKeyValue("byUserId", cast.driver.id.toLong()))
                forceWaiverState(waiver.id, WaiverState.REJECTED, decidedBy = cast.approver.id)
                cast.stranger.client.deleteWaiver(adr.id, waiver.id) // 409 waiver-settled
                val audits = capture.events.filter { it.message?.startsWith("adr.waiver_") == true }
                assertEquals(emptyList(), audits.map { it.message }, "nothing was mutated")
            }
        }
    }

    @Test
    fun `a decision audits who, the move, the day and the set's revision - and the sweep audits the count without an actor`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                val cast = adrCast()
                val adr = cast.activeScoped()
                val asked = cast.stranger.client.requestWaiverOk(
                    adr.id,
                    waiverRequest("asset-zq7", reason = "reason zq7", entityTitle = "title zq7", requestedUntil = waiverDay(30)),
                )
                val other = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("other-zq7", reason = "reason zq7"))
                withAuditCapture { capture ->
                    val until = waiverDay(7)
                    cast.approver.client.approveWaiver(adr.id, asked.id, until, "note zq7").waiverOk()
                    val approved = capture.awaitEvent { it.message == "adr.waiver_decided" && it.hasKeyValue("to", "APPROVED") }
                    assertNotNull(approved, "an approval audits")
                    assertTrue(approved.hasKeyValue("byUserId", cast.approver.id.toLong()))
                    assertTrue(approved.hasKeyValue("adrId", adr.id.toLong()))
                    assertTrue(approved.hasKeyValue("number", adr.number) && approved.hasKeyValue("waiverId", asked.id.toLong()))
                    assertTrue(approved.hasKeyValue("from", "REQUESTED") && approved.hasKeyValue("until", until))
                    assertTrue(approved.hasKeyValue("waiverRevision", 1L))

                    cast.approver.client.approveWaiver(adr.id, asked.id, until, "a different note zq7").waiverOk() // a no-op
                    cast.admin.client.revokeWaiver(adr.id, asked.id, "note zq7").waiverOk()
                    val revoked = capture.awaitEvent { it.message == "adr.waiver_decided" && it.hasKeyValue("to", "REVOKED") }
                    assertNotNull(revoked, "a revocation audits")
                    assertTrue(revoked.hasKeyValue("byUserId", cast.admin.id.toLong()) && revoked.hasKeyValue("from", "APPROVED"))
                    assertTrue(revoked.hasKeyValue("until", until) && revoked.hasKeyValue("waiverRevision", 2L))

                    cast.approver.client.rejectWaiver(adr.id, other.id, "note zq7").waiverOk()
                    val rejected = capture.awaitEvent { it.message == "adr.waiver_decided" && it.hasKeyValue("to", "REJECTED") }
                    assertNotNull(rejected, "a rejection audits")
                    assertTrue(rejected.hasKeyValue("from", "REQUESTED") && rejected.hasKeyValue("waiverId", other.id.toLong()))
                    val moved = rejected.keyValuePairs.orEmpty().filter { it.key == "until" || it.key == "waiverRevision" }
                    assertTrue(moved.all { it.value == null }, "a rejection has no day and no revision")
                    val decided = capture.events.count { it.message == "adr.waiver_decided" && it.hasKeyValue("adrId", adr.id.toLong()) }
                    assertEquals(3, decided, "the no-op audited nothing")

                    val again = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("sweep-zq7", reason = "reason zq7"))
                    cast.approver.client.approveWaiver(adr.id, again.id, waiverDay(2), "note zq7").waiverOk()
                    val expiry = AdrWaiverExpiry(
                        sharedDatabaseForTests(), application.attributes[AdrEventServiceKey],
                        Clock.fixed(LocalDate.now(ZoneOffset.UTC).plusDays(4).atTime(9, 0).toInstant(ZoneOffset.UTC), ZoneOffset.UTC),
                    )
                    expiry.sweep()
                    val expired = capture.awaitEvent { it.message == "adr.waivers_expired" && it.hasKeyValue("adrId", adr.id.toLong()) }
                    assertNotNull(expired, "the sweep audits")
                    assertTrue(expired.hasKeyValue("count", 1) && expired.hasKeyValue("number", adr.number))
                    assertTrue(expired.hasKeyValue("waiverRevision", 4L), "after approve, revoke, approve")
                    assertNull(expired.keyValuePairs.orEmpty().singleOrNull { it.key == "byUserId" }, "the system acts")

                    val leaked = capture.events.any { e ->
                        "zq7" in e.formattedMessage.orEmpty() || e.keyValuePairs.orEmpty().any { "zq7" in it.value?.toString().orEmpty() }
                    }
                    assertTrue(!leaked, "neither the asset, the title, the reason nor a note reaches the trail")
                }
            }
        }

    @Test
    fun `a refused decision audits nothing of its own, and a denial is authz denied`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val waiver = cast.stranger.client.requestWaiverOk(adr.id)
            val own = cast.approver.client.requestWaiverOk(adr.id, waiverRequest("own"))
            withAuditCapture { capture ->
                assertEquals(HttpStatusCode.Forbidden, cast.driver.client.approveWaiver(adr.id, waiver.id).status)
                assertEquals(HttpStatusCode.Forbidden, cast.approver.client.approveWaiver(adr.id, own.id).status, "no self-approval")
                assertEquals(HttpStatusCode.BadRequest, cast.approver.client.approveWaiver(adr.id, waiver.id, "soon").status)
                assertEquals(HttpStatusCode.BadRequest, cast.approver.client.approveWaiver(adr.id, waiver.id, waiverDay(60)).status)
                assertEquals(HttpStatusCode.NotFound, cast.approver.client.approveWaiver(adr.id, 2_000_000_000u).status)
                forceWaiverState(waiver.id, WaiverState.REJECTED, decidedBy = cast.approver.id)
                assertEquals(HttpStatusCode.Conflict, cast.approver.client.approveWaiver(adr.id, waiver.id).status)
                val denied = capture.awaitEvent { it.message == "authz.denied" && it.hasKeyValue("byUserId", cast.approver.id.toLong()) }
                assertNotNull(denied, "the self-approval leaves the denial trail")
                val audits = capture.events.filter { it.message?.startsWith("adr.waiver") == true }
                assertEquals(emptyList(), audits.map { it.message }, "nothing was mutated")
            }
        }
    }
}
