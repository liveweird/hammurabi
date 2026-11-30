package ch.nokillswit

import ch.nokillswit.adrs.WaiverState
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The waiver audit events (`observability.md`): every mutation after its commit, ids only - never the asset, the title or the reason; a
 * refusal audits nothing of its own (a `403` is the generic `authz.denied`).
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
}
