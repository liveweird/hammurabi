package ch.nokillswit

import ch.nokillswit.adrs.AdrEventType
import ch.nokillswit.adrs.AdrStatus
import ch.nokillswit.infra.ProblemTypes
import ch.nokillswit.plugins.ProblemDetail
import io.ktor.client.call.body
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Who may write "Applies to" and when (`authorization.md`, `adr-model.md` "Applies to and enforcement"): the content's editors while the
 * ADR is pre-active, the Approver or ADMIN with a reason once it is `ACTIVE`, nobody once terminal; the order of the refusals (403 before
 * 400, a stale revision before the verdict and the reason); the clearing rule; and the typed 503 of a deployment without Toadie.
 */
class AdrEnforcementAccessTest {

    @Test
    fun `pre-active - the Driver, a Contributor and ADMIN write it, the others are refused, and the flag says so`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                val cast = adrCast()
                val adr = cast.raise()
                // `IN_REVIEW` without a scope is the same verdict row (no call is made without a scope to check).
                val review = cast.raise(complete = true).also { cast.driver.client.moveAdrNow(it.id, AdrStatus.IN_REVIEW) }
                for (target in listOf(adr, review)) {
                    for ((role, actor) in cast.everyone) {
                        val may = role in setOf("admin", "driver", "contributor")
                        val before = actor.client.getAdr(target.id)
                        assertEquals(may, before.canEditEnforcement, "$role: canEditEnforcement on ${before.status}")
                        // Unscoped on purpose: a scope would also be asked of Toadie in review (`AdrReviewGateTest`).
                        val request = enforcementRequest(scopeQuery = null, enforcement = manualEnforcement(instructions = "by $role"))
                        val response = actor.client.putEnforcement(target.id, before.revision, request)
                        val expected = if (may) HttpStatusCode.NoContent else HttpStatusCode.Forbidden
                        assertEquals(expected, response.status, "$role on ${before.status}")
                    }
                }
                assertTrue(fake.requests.isEmpty(), "no scope, no call - and a refused caller never costs one")
            }
        }

    @Test
    fun `a 403 beats every 400 and 409 - the header, the body, the stale revision - but a missing ADR is a plain 404`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.raise()
            for (actor in listOf(cast.informed, cast.stranger)) {
                assertEquals(HttpStatusCode.Forbidden, actor.client.putEnforcement(adr.id, null, enforcementRequest()).status, "no header")
                val garbled = actor.client.put("/api/v1/adrs/${adr.id}/enforcement") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"scopeQuery": 12}""")
                }
                assertEquals(HttpStatusCode.Forbidden, garbled.status, "a body that does not decode")
                assertEquals(HttpStatusCode.NotFound, actor.client.putEnforcement(2_000_000_000u, null, enforcementRequest()).status)
            }
            // The Approver passes the coarse guard, so its body and revision ARE judged first - and then its verdict is a 403.
            assertEquals(HttpStatusCode.BadRequest, cast.approver.client.putEnforcement(adr.id, null, enforcementRequest()).status)
            val stale = cast.approver.client.putEnforcement(adr.id, adr.revision + 9, enforcementRequest())
            assertEquals(HttpStatusCode.Conflict, stale.status)
            assertEquals(HttpStatusCode.Forbidden, cast.approver.client.putEnforcement(adr.id, adr.revision, enforcementRequest()).status)
        }
    }

    @Test
    fun `active - only the Approver or ADMIN amend it, with a reason, and each amendment is one history pair`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.raise(complete = true)
            cast.driver.client.moveAdrNow(adr.id, AdrStatus.IN_REVIEW)
            cast.approver.client.moveAdrNow(adr.id, AdrStatus.ACTIVE)
            val reason = "The service blueprint was renamed"
            val amend = enforcementRequest(reason = reason)
            for ((role, actor) in cast.everyone) {
                val may = role in setOf("admin", "approver")
                assertEquals(may, actor.client.getAdr(adr.id).canEditEnforcement, "$role: canEditEnforcement on ACTIVE")
                if (!may) {
                    val refused = actor.client.saveEnforcement(adr.id, amend)
                    assertEquals(HttpStatusCode.Forbidden, refused.status, "$role is refused with a valid reason")
                }
            }
            assertTrue(fake.requests.isEmpty(), "a refused amendment costs no call")
            withAuditCapture { audit ->
                assertEquals(HttpStatusCode.NoContent, cast.approver.client.saveEnforcement(adr.id, amend).status)
                assertEquals(1, fake.requests.size, "a scope new to a decision in force is asked of Toadie once")
                assertEquals("""{"query":"$SCOPE","sampleSize":0}""", fake.requests.single().body)
                val line = audit.events.single { it.message == "adr.enforcement_changed" }
                assertTrue(line.hasKeyValue("amended", true))
                val text = audit.events.joinToString { event ->
                    event.formattedMessage + event.keyValuePairs.orEmpty().joinToString { "${it.value}" }
                }
                assertFalse(reason in text, "the audit never carries the reason")
            }
            val events = cast.approver.client.adrEventsOldestFirst(adr.id)
            val changed = events.last { it.type == AdrEventType.ENFORCEMENT_CHANGED }
            val amended = events.last { it.type == AdrEventType.SCOPE_AMENDED }
            assertEquals(mapOf("reason" to reason), amended.params)
            assertEquals(cast.approver.id, amended.actorId)
            assertTrue(changed.id < amended.id && "scopeQuery" in changed.params.getValue("changed"))
            val read = cast.stranger.client.getAdr(adr.id)
            assertEquals(SCOPE, read.scopeQuery)
            assertEquals(adr.revision + 3, read.revision, "review, activation, amendment: one bump each")
            // An enforcement-only amendment (the scope text unchanged) is no new scope: no second call. ADMIN may as well.
            val stricter = enforcementRequest(enforcement = automatedEnforcement(freshnessDays = 7), reason = "Tighter freshness")
            assertEquals(HttpStatusCode.NoContent, cast.admin.client.saveEnforcement(adr.id, stricter).status)
            assertEquals(1, fake.requests.size)
            val newest = cast.stranger.client.adrEvents(adr.id).items.first()
            assertEquals(AdrEventType.SCOPE_AMENDED, newest.type, "newest first: the second amendment's reason")
        }
    }

    @Test
    fun `active - the reason is required, a scope is never cleared or left bare, and none of it costs a call`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.raise(complete = true)
            cast.driver.client.moveAdrNow(adr.id, AdrStatus.IN_REVIEW)
            cast.approver.client.moveAdrNow(adr.id, AdrStatus.ACTIVE)
            val approver = cast.approver.client
            assertEquals(HttpStatusCode.BadRequest, approver.saveEnforcement(adr.id, enforcementRequest()).status, "no reason")
            val blank = approver.saveEnforcement(adr.id, enforcementRequest(reason = "   "))
            assertEquals(HttpStatusCode.BadRequest, blank.status, "a blank reason")
            // A stale revision beats the reason, and the verdict (a 403 for the Driver) comes after the revision: a stale Driver is a 409.
            assertEquals(HttpStatusCode.Conflict, approver.putEnforcement(adr.id, adr.revision, enforcementRequest()).status)
            assertEquals(HttpStatusCode.Conflict, cast.driver.client.putEnforcement(adr.id, adr.revision, enforcementRequest()).status)
            assertTrue(fake.requests.isEmpty())
            // Add a scope once, then try to lose it.
            assertEquals(HttpStatusCode.NoContent, approver.saveEnforcement(adr.id, enforcementRequest(reason = "First scope")).status)
            val calls = fake.requests.size
            val clearing = approver.saveEnforcement(adr.id, enforcementRequest(scopeQuery = null, enforcement = null, reason = "Drop it"))
            assertEquals(HttpStatusCode.BadRequest, clearing.status)
            assertTrue("withdraw or supersede" in clearing.body<ProblemDetail>().detail.orEmpty())
            val half = enforcementRequest(scopeQuery = "$SCOPE LIMIT 5", enforcement = null, reason = "No enforcement")
            val halfRule = approver.saveEnforcement(adr.id, half)
            assertEquals(HttpStatusCode.BadRequest, halfRule.status)
            assertTrue("enforcement" in halfRule.body<ProblemDetail>().detail.orEmpty())
            assertEquals(calls, fake.requests.size, "each of those was refused before any call")
            assertEquals(SCOPE, approver.getAdr(adr.id).scopeQuery, "nothing was lost")
        }
    }

    @Test
    fun `a deployment without Toadie never holds a rule - a scope is the typed 503 after every other refusal`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.raise()
        val driver = cast.driver.client
        assertFalse(adr.conformanceEnabled, "the SPA hides everything of it")
        val unavailable = driver.putEnforcement(adr.id, adr.revision, enforcementRequest())
        assertEquals(HttpStatusCode.ServiceUnavailable, unavailable.status)
        assertEquals(ProblemTypes.TOADIE_UNAVAILABLE, unavailable.body<ProblemDetail>().type)
        assertEquals(HttpStatusCode.Forbidden, cast.stranger.client.putEnforcement(adr.id, adr.revision, enforcementRequest()).status)
        val stale = driver.putEnforcement(adr.id, adr.revision + 4, enforcementRequest())
        assertEquals(HttpStatusCode.Conflict, stale.status, "a stale revision first")
        assertEquals(HttpStatusCode.BadRequest, driver.putEnforcement(adr.id, adr.revision, enforcementRequest(scopeQuery = " ")).status)
        assertEquals(adr.revision, driver.getAdr(adr.id).revision)
        // No scope: the enforcement and the overrides are plain data, written as ever.
        val open = enforcementRequest(scopeQuery = null, enforcement = manualEnforcement(), overrides = listOf(manualOverride("a")))
        assertEquals(HttpStatusCode.NoContent, driver.putEnforcement(adr.id, adr.revision, open).status)
        assertNull(driver.getAdr(adr.id).scopeQuery)
        assertEquals(manualEnforcement(), driver.getAdr(adr.id).enforcement)
    }
}
