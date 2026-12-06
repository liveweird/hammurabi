package ch.nokillswit

import ch.nokillswit.infra.ProblemTypes
import ch.nokillswit.plugins.ProblemDetail
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What the proxies make of Toadie's `404` once the push is part of the story (`adr-model.md` "Applies to and enforcement" > "Delivery"):
 * an ADR whose rule was never owed to Toadie is answered locally (no call); a rule owed but not yet acknowledged is "never pushed" when
 * Toadie does not know it; a rule Toadie ACKNOWLEDGED and now answers `404` for is an outage (`503`, uncached, WARNed), never an empty
 * answer; and a delivered push drops the cache's entry of that ADR.
 */
class AdrConformanceDeliveredTest {
    private suspend fun AdrCast.reads(id: UInt) = mapOf(
        "summary" to stranger.client.get("/api/v1/adrs/$id/conformance"),
        "records" to stranger.client.get("/api/v1/adrs/$id/conformance/records"),
    )

    @Test
    fun `an ADR that was never ACTIVE with a scope is answered locally - a scope on a draft is not a pushed rule`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val draft = cast.raise(complete = true)
            cast.driver.client.saveEnforcement(draft.id, enforcementRequest())
            val answers = cast.reads(draft.id)
            assertEquals(false, answers.getValue("summary").jsonBody().getValue("pushed").jsonPrimitive.content.toBoolean())
            assertEquals("0", answers.getValue("records").jsonBody().getValue("total").jsonPrimitive.content)
            assertTrue(fake.requests.isEmpty(), "no call, no charge")
        }
    }

    @Test
    fun `a rule that is owed but was never acknowledged is never pushed when Toadie says 404`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val active = cast.activeRule()
            fake.requests.clear()
            fake.status = 404
            val answers = cast.reads(active.id)
            assertEquals(HttpStatusCode.OK, answers.getValue("summary").status)
            assertFalse(answers.getValue("summary").jsonBody().getValue("pushed").jsonPrimitive.content.toBoolean())
            assertEquals(HttpStatusCode.OK, answers.getValue("records").status)
            assertEquals(2, fake.requests.size, "it did ask")
        }
    }

    @Test
    fun `a rule Toadie acknowledged and now cannot find is a 503, WARNed, and nothing of it is cached`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val active = cast.activeRule()
            assertEquals(1, sweepRig().sweep.tick().delivered)
            assertNotNull(rawRule(active.id).deliveredRevision)
            fake.requests.clear()
            val warnings = LogCapture("ch.nokillswit.adrs.AdrConformanceService")
            try {
                fake.status = 404
                for ((name, response) in cast.reads(active.id)) {
                    assertEquals(HttpStatusCode.ServiceUnavailable, response.status, name)
                    val problem = response.body<ProblemDetail>()
                    assertEquals(ProblemTypes.TOADIE_UNAVAILABLE, problem.type, name)
                    assertEquals("The conformance service no longer holds this rule; it will be sent again", problem.detail, name)
                }
                assertEquals(1, assertNotNull(rawOutbox(active.id)).generation, "the lost rule is queued again, once, for the next tick")
                assertNull(assertNotNull(rawOutbox(active.id)).lastError)
                assertTrue(warnings.events.any { "RULE_LOST" in it.formattedMessage }, "the WARN names the code")
                assertFalse(warnings.events.any { TEST_TOADIE_KEY in it.formattedMessage || SCOPE in it.formattedMessage })
                // Toadie has it again: the very next read is a real answer (the 503 was not remembered).
                fake.status = null
                val back = cast.stranger.client.get("/api/v1/adrs/${active.id}/conformance")
                assertEquals(HttpStatusCode.OK, back.status)
                assertTrue(back.jsonBody().getValue("pushed").jsonPrimitive.content.toBoolean())
            } finally {
                warnings.detach()
            }
        }
    }

    @Test
    fun `a delivered waiver set drops the ADR's cached summary and records too`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val rig = sweepRig()
            val active = cast.deliveredRule(rig)
            suspend fun read() = cast.stranger.client.get("/api/v1/adrs/${active.id}/conformance")
            suspend fun records() = cast.stranger.client.get("/api/v1/adrs/${active.id}/conformance/records")
            assertEquals(HttpStatusCode.OK, read().status)
            assertEquals(HttpStatusCode.OK, records().status)
            fake.requests.clear()
            assertEquals(HttpStatusCode.OK, read().status)
            assertEquals(HttpStatusCode.OK, records().status)
            assertTrue(fake.requests.isEmpty(), "both came from memory")

            cast.approvedWaiver(active.id, "legacy-billing")
            rig.delivered.clear()
            assertEquals(1, rig.sweep.tick().delivered)
            assertEquals(listOf(active.id.toLong()), rig.delivered, "the set's delivery is a delivery")
            fake.requests.clear()
            assertEquals(HttpStatusCode.OK, read().status)
            assertEquals(HttpStatusCode.OK, records().status)
            assertEquals(2, fake.requests.size, "the waiver set invalidated both entries: Toadie is asked again")
        }
    }

    @Test
    fun `an EXEMPT row's waiver reaches the browser as its id and day only, never Toadie's reason, approver or link`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val active = cast.activeRule()
            fake.recordsFixture = "records-page-exempt.json"
            val response = cast.stranger.client.get("/api/v1/adrs/${active.id}/conformance/records")
            assertEquals(HttpStatusCode.OK, response.status)
            val row = response.jsonBody().getValue("items").jsonArray.single().jsonObject
            assertEquals("EXEMPT", row.getValue("status").jsonPrimitive.content)
            assertEquals(setOf("waiverId", "until"), row.getValue("waiver").jsonObject.keys)
            assertEquals("2027-06-30", row.getValue("waiver").jsonObject.getValue("until").jsonPrimitive.content)
            val text = row.toString()
            assertTrue(listOf("Ada Lovelace", "billing-v2", "hammurabi.example.com").none { it in text }, text)
        }
    }

    @Test
    fun `a NOT_APPLICABLE row reaches the browser with its status, its verdict and its freshness (A-CR-1)`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val active = cast.activeRule()
            fake.recordsFixture = "records-page-not-applicable.json"
            val response = cast.stranger.client.get("/api/v1/adrs/${active.id}/conformance/records?status=NOT_APPLICABLE")
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("status=NOT_APPLICABLE&page=1&pageSize=20", fake.requests.last().query)
            val row = response.jsonBody().getValue("items").jsonArray.single().jsonObject
            assertEquals("NOT_APPLICABLE", row.getValue("status").jsonPrimitive.content)
            assertEquals("NOT_APPLICABLE", row.getValue("latest").jsonObject.getValue("verdict").jsonPrimitive.content)
            assertEquals(1796504800000, row.getValue("freshUntil").jsonPrimitive.long)
        }
    }

    @Test
    fun `a delivered push drops the ADR's cached summary`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val active = cast.activeRule()
            val rig = sweepRig()
            assertEquals(1, rig.sweep.tick().delivered)
            fake.requests.clear()
            suspend fun read() = cast.stranger.client.get("/api/v1/adrs/${active.id}/conformance")
            assertEquals(HttpStatusCode.OK, read().status)
            assertEquals(HttpStatusCode.OK, read().status)
            assertEquals(1, fake.requests.size, "the second read came from memory")

            val amended = enforcementRequest(enforcement = automatedEnforcement(freshnessDays = 12), reason = "Fresher")
            assertEquals(HttpStatusCode.NoContent, cast.approver.client.saveEnforcement(active.id, amended).status)
            rig.now += 120_000
            assertEquals(1, rig.sweep.tick().delivered)
            fake.requests.clear()
            assertEquals(HttpStatusCode.OK, read().status)
            assertEquals(1, fake.requests.size, "the push invalidated the entry: this read asked Toadie again")
            assertEquals(listOf(active.id.toLong(), active.id.toLong()), rig.delivered)
        }
    }
}
