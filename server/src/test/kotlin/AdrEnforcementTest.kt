package ch.nokillswit

import ch.nokillswit.adrs.AdrEnforcementRequest
import ch.nokillswit.adrs.AdrEventType
import ch.nokillswit.adrs.AdrStatus
import ch.nokillswit.infra.ProblemTypes
import ch.nokillswit.plugins.MAX_ADR_REQUEST_BODY_BYTES
import ch.nokillswit.plugins.ProblemDetail
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * "Applies to" (V23, `adr-model.md` "Applies to and enforcement"): the PUT's validation bounds, the round trip, the no-op, the revision
 * bump, the history events and the audit line. Who may write, and when, is `AdrEnforcementAccessTest`; the review gate
 * `AdrReviewGateTest`. A pre-active ADR keeps its scope unchecked, so no call reaches the fake here.
 */
class AdrEnforcementTest {
    private val json = Json

    @Test
    fun `a complete document round-trips, bumps the revision once, records one event and names no text`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.raise()
            assertNull(adr.scopeQuery)
            assertNull(adr.enforcement)
            assertEquals(emptyList(), adr.overrides)
            assertTrue(adr.conformanceEnabled)
            assertTrue(adr.canEditEnforcement, "the Driver may write it")
            val request = enforcementRequest(
                enforcement = automatedEnforcement(complyBy = "2027-01-31"),
                overrides = listOf(manualOverride("legacy-billing")),
            )
            withAuditCapture { audit ->
                assertEquals(HttpStatusCode.NoContent, cast.driver.client.putEnforcement(adr.id, adr.revision, request).status)
                val line = audit.events.single { it.message == "adr.enforcement_changed" && it.hasKeyValue("adrId", adr.id.toLong()) }
                assertTrue(line.hasKeyValue("byUserId", cast.driver.id.toLong()))
                assertTrue(line.hasKeyValue("changed", "scopeQuery,mode,checkId,freshnessDays,complyBy,overrides"))
                assertTrue(line.hasKeyValue("revision", adr.revision + 1))
                assertTrue(line.hasKeyValue("amended", false))
                val text = audit.events.joinToString { event ->
                    event.formattedMessage + event.keyValuePairs.orEmpty().joinToString { "${it.value}" }
                }
                assertFalse("java" in text || "legacy-billing" in text, "the audit names the fields, never the query")
            }
            val read = cast.stranger.client.getAdr(adr.id)
            assertEquals(SCOPE, read.scopeQuery)
            assertEquals(request.enforcement, read.enforcement)
            assertEquals(request.overrides, read.overrides)
            assertEquals(adr.revision + 1, read.revision, "one real change, one bump")
            assertFalse(read.canEditEnforcement, "a stranger may not")
            val event = cast.driver.client.adrEventsOldestFirst(adr.id).single { it.type == AdrEventType.ENFORCEMENT_CHANGED }
            assertEquals(cast.driver.id, event.actorId)
            assertEquals(
                mapOf(
                    "changed" to "scopeQuery,mode,checkId,freshnessDays,complyBy,overrides",
                    "mode.to" to "AUTOMATED", "checkId.to" to "arch-check", "freshnessDays.to" to "30", "complyBy.to" to "2027-01-31",
                    "overrides.from" to "0", "overrides.to" to "1",
                ),
                event.params,
                "the scope text is named, never carried",
            )
            assertTrue(fake.requests.isEmpty(), "a pre-active scope is not sent to Toadie")
            val list = cast.stranger.client.get("/api/v1/adrs?pageSize=100").bodyAsText()
            assertFalse("scopeQuery" in list || "overrides" in list, "the list rows do not carry the big fields")
        }
    }

    @Test
    fun `the same document again changes nothing - no bump, no event, no audit - even spelled with other whitespace`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.raise()
            cast.driver.client.saveEnforcement(adr.id, enforcementRequest(overrides = listOf(manualOverride("a"))))
            val before = cast.driver.client.getAdr(adr.id)
            val events = cast.driver.client.adrEvents(adr.id).total
            withAuditCapture { audit ->
                val again = enforcementRequest(scopeQuery = "  $SCOPE  \r\n", overrides = listOf(manualOverride(" a ")), reason = "ignored")
                assertEquals(HttpStatusCode.NoContent, cast.driver.client.putEnforcement(adr.id, before.revision, again).status)
                assertTrue(audit.events.none { it.message == "adr.enforcement_changed" })
            }
            assertEquals(before.revision, cast.driver.client.getAdr(adr.id).revision)
            assertEquals(events, cast.driver.client.adrEvents(adr.id).total)
        }
    }

    @Test
    fun `a change of mode carries the short sides, the long text only by name, and an override swap is name-only`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.raise()
            cast.driver.client.saveEnforcement(adr.id, enforcementRequest(overrides = listOf(manualOverride("a"))))
            val manual = enforcementRequest(enforcement = manualEnforcement(cadenceDays = 14), overrides = listOf(manualOverride("b")))
            cast.driver.client.saveEnforcement(adr.id, manual)
            cast.driver.client.saveEnforcement(adr.id, enforcementRequest(scopeQuery = null, enforcement = null))
            val events = cast.driver.client.adrEventsOldestFirst(adr.id)
            val params = events.filter { it.type == AdrEventType.ENFORCEMENT_CHANGED }.map { it.params }
            assertEquals(3, params.size)
            assertEquals(
                mapOf(
                    "changed" to "mode,checkId,freshnessDays,cadenceDays,instructions,overrides",
                    "mode.from" to "AUTOMATED", "mode.to" to "MANUAL", "checkId.from" to "arch-check", "freshnessDays.from" to "30",
                    "cadenceDays.to" to "14",
                ),
                params[1],
                "instructions are named; the override swap (one for one) is a bare name",
            )
            assertEquals(
                mapOf(
                    "changed" to "scopeQuery,mode,cadenceDays,instructions,overrides",
                    "mode.from" to "MANUAL", "cadenceDays.from" to "14", "overrides.from" to "1", "overrides.to" to "0",
                ),
                params[2],
            )
            val read = cast.driver.client.getAdr(adr.id)
            assertNull(read.scopeQuery)
            assertNull(read.enforcement)
            assertEquals(emptyList(), read.overrides)
        }
    }

    private fun edge(label: String, request: AdrEnforcementRequest) = label to request

    @Test
    fun `every bound is judged - the edges are accepted, one past them is a 400 and nothing is stored`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.raise()
            val client = cast.driver.client
            val longestCheckId = "a" + "b.-_".repeat(15) + "cde"
            val someManual = manualEnforcement().manual
            val someAutomated = automatedEnforcement().automated
            val accepted = listOf(
                edge("a 2000-character scope", enforcementRequest(scopeQuery = "x".repeat(2000), enforcement = null)),
                edge("a multi-line scope", enforcementRequest(scopeQuery = "MATCH (s:service)\n  RETURN s", enforcement = null)),
                edge("a 64-character check id", enforcementRequest(enforcement = automatedEnforcement(checkId = longestCheckId))),
                edge("freshness 1", enforcementRequest(enforcement = automatedEnforcement(freshnessDays = 1))),
                edge("freshness 365", enforcementRequest(enforcement = automatedEnforcement(freshnessDays = 365))),
                edge("cadence 7", enforcementRequest(enforcement = manualEnforcement(cadenceDays = 7))),
                edge(
                    "cadence 730, 4000 characters of instructions",
                    enforcementRequest(enforcement = manualEnforcement(730, "i".repeat(4000))),
                ),
                edge("a leap day", enforcementRequest(enforcement = automatedEnforcement(complyBy = "2028-02-29"))),
                edge("200 overrides", enforcementRequest(overrides = List(200) { manualOverride("svc-$it", instructions = "x") })),
                edge(
                    "20,000 characters of override instructions",
                    enforcementRequest(overrides = List(5) { manualOverride("big-$it", instructions = "y".repeat(4000)) }),
                ),
                edge("a 500-character reason", enforcementRequest(reason = "r".repeat(500))),
                edge("500 code points of reason (1000 UTF-16 units)", enforcementRequest(reason = "\uD83D\uDE00".repeat(500))),
                edge("no scope and no enforcement", enforcementRequest(scopeQuery = null, enforcement = null)),
            )
            for ((label, request) in accepted) {
                assertEquals(HttpStatusCode.NoContent, client.saveEnforcement(adr.id, request).status, label)
            }
            val settled = client.getAdr(adr.id)
            val tooMany = List(201) { manualOverride("svc-$it", instructions = "x") }
            val rejected = listOf(
                edge("a blank scope", enforcementRequest(scopeQuery = "  \n ")),
                edge("a 2001-character scope", enforcementRequest(scopeQuery = "x".repeat(2001))),
                edge("a scope with a control character", enforcementRequest(scopeQuery = "MATCH\u0007 (s)")),
                edge("a scope with a right-to-left mark", enforcementRequest(scopeQuery = "MATCH (s) WHERE s.t /*\u200F*/ < 3 RETURN s")),
                edge(
                    "instructions with a left-to-right mark",
                    enforcementRequest(enforcement = manualEnforcement(instructions = "a\u200Eb")),
                ),
                edge(
                    "override instructions with an Arabic letter mark",
                    enforcementRequest(overrides = listOf(manualOverride("a", instructions = "a\u061Cb"))),
                ),
                edge("AUTOMATED without its body", enforcementRequest(enforcement = automatedEnforcement().copy(automated = null))),
                edge("AUTOMATED with a manual body", enforcementRequest(enforcement = automatedEnforcement().copy(manual = someManual))),
                edge("MANUAL without its body", enforcementRequest(enforcement = manualEnforcement().copy(manual = null))),
                edge(
                    "MANUAL with an automated body",
                    enforcementRequest(enforcement = manualEnforcement().copy(automated = someAutomated)),
                ),
                edge("an upper-case check id", enforcementRequest(enforcement = automatedEnforcement(checkId = "Arch"))),
                edge("a check id starting with a dash", enforcementRequest(enforcement = automatedEnforcement(checkId = "-arch"))),
                edge("a 65-character check id", enforcementRequest(enforcement = automatedEnforcement(checkId = "a".repeat(65)))),
                edge("an empty check id", enforcementRequest(enforcement = automatedEnforcement(checkId = ""))),
                edge("freshness 0", enforcementRequest(enforcement = automatedEnforcement(freshnessDays = 0))),
                edge("freshness 366", enforcementRequest(enforcement = automatedEnforcement(freshnessDays = 366))),
                edge("cadence 6", enforcementRequest(enforcement = manualEnforcement(cadenceDays = 6))),
                edge("cadence 731", enforcementRequest(enforcement = manualEnforcement(cadenceDays = 731))),
                edge("blank instructions", enforcementRequest(enforcement = manualEnforcement(instructions = " \n "))),
                edge(
                    "4001 characters of instructions",
                    enforcementRequest(enforcement = manualEnforcement(instructions = "i".repeat(4001))),
                ),
                edge("a date that is not a day", enforcementRequest(enforcement = automatedEnforcement(complyBy = "2027-02-30"))),
                edge("a date in another shape", enforcementRequest(enforcement = automatedEnforcement(complyBy = "1/2/2027"))),
                edge("201 overrides", enforcementRequest(overrides = tooMany)),
                edge(
                    "the same entity twice, in another case",
                    enforcementRequest(overrides = listOf(manualOverride("Aa"), manualOverride("aA"))),
                ),
                edge("an empty blueprint", enforcementRequest(overrides = listOf(manualOverride("a", blueprint = " ")))),
                edge("a 201-character identifier", enforcementRequest(overrides = listOf(manualOverride("i".repeat(201))))),
                edge("an identifier over two lines", enforcementRequest(overrides = listOf(manualOverride("a\nb")))),
                edge(
                    "an override with both bodies",
                    enforcementRequest(overrides = listOf(manualOverride("a").copy(automated = someAutomated))),
                ),
                edge("an override with a bad cadence", enforcementRequest(overrides = listOf(manualOverride("a", cadenceDays = 1)))),
                edge(
                    "over 20,000 characters of override instructions",
                    enforcementRequest(overrides = List(6) { manualOverride("big-$it", instructions = "y".repeat(3500)) }),
                ),
                edge("a 501-character reason", enforcementRequest(reason = "r".repeat(501))),
                edge("501 code points of reason", enforcementRequest(reason = "\uD83D\uDE00".repeat(501))),
                edge("a reason over two lines", enforcementRequest(reason = "one\ntwo")),
            )
            for ((label, request) in rejected) {
                val response = client.putEnforcement(adr.id, settled.revision, request)
                assertEquals(HttpStatusCode.BadRequest, response.status, label)
            }
            val unchanged = client.getAdr(adr.id)
            assertEquals(settled.revision, unchanged.revision, "no refused write bumped the revision")
            assertNull(unchanged.scopeQuery)
        }
    }

    @Test
    fun `the largest honest body fits its ceiling and one past it is a 413`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.raise()
            val wide = "€" // three bytes in UTF-8: the worst raw unit
            val request = enforcementRequest(
                scopeQuery = wide.repeat(2000),
                enforcement = manualEnforcement(instructions = wide.repeat(4000)),
                overrides = List(200) {
                    // The names of an asset are Toadie's grammar: the longest identifier is 199 three-byte LETTERS and a digit, the
                    // longest blueprint ASCII only.
                    manualOverride(
                        "あ".repeat(199) + (it % 10),
                        blueprint = "b".repeat(98) + (it / 10 % 10) + (it / 100),
                        instructions = wide.repeat(100),
                    )
                },
                reason = wide.repeat(500),
            )
            val body = json.encodeToString(AdrEnforcementRequest.serializer(), request)
            assertTrue(body.toByteArray().size < MAX_ADR_REQUEST_BODY_BYTES, "${body.toByteArray().size} bytes must fit the ceiling")
            assertEquals(HttpStatusCode.NoContent, cast.driver.client.saveEnforcement(adr.id, request).status)
            val oversize = """{"scopeQuery":"""" + "x".repeat(MAX_ADR_REQUEST_BODY_BYTES.toInt()) + "\"}"
            val refused = cast.driver.client.put("/api/v1/adrs/${adr.id}/enforcement") {
                header("X-Expected-Revision", "1")
                contentType(ContentType.Application.Json)
                setBody(oversize)
            }
            assertEquals(HttpStatusCode.PayloadTooLarge, refused.status)
        }
    }

    @Test
    fun `the header is required, a stale revision is the typed 409, an unknown ADR 404, an unknown field 400`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.raise()
            val client = cast.driver.client
            assertEquals(HttpStatusCode.BadRequest, client.putEnforcement(adr.id, null, enforcementRequest()).status, "no header")
            val stale = client.putEnforcement(adr.id, adr.revision + 5, enforcementRequest())
            assertEquals(HttpStatusCode.Conflict, stale.status)
            assertEquals(ProblemTypes.REVISION_CONFLICT, stale.body<ProblemDetail>().type)
            assertEquals(HttpStatusCode.NotFound, client.putEnforcement(2_000_000_000u, 1, enforcementRequest()).status)
            val unknown = client.put("/api/v1/adrs/${adr.id}/enforcement") {
                header("X-Expected-Revision", adr.revision.toString())
                contentType(ContentType.Application.Json)
                setBody("""{"scopeQuery":null,"surprise":1}""")
            }
            assertEquals(HttpStatusCode.BadRequest, unknown.status)
            assertEquals(adr.revision, client.getAdr(adr.id).revision, "nothing above wrote")
        }
    }

    @Test
    fun `a terminal ADR is frozen for everyone, a soft-deleted one is gone`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.raise()
            val cancelled = cast.driver.client.moveAdrNow(adr.id, AdrStatus.CANCELLED)
            val frozen = cast.admin.client.putEnforcement(adr.id, cancelled.revision, enforcementRequest())
            assertEquals(HttpStatusCode.Conflict, frozen.status)
            assertEquals(ProblemTypes.ADR_FROZEN, frozen.body<ProblemDetail>().type)
            assertFalse(cast.admin.client.getAdr(adr.id).canEditEnforcement, "nobody may write a terminal ADR's scope")
            val other = cast.raise()
            assertEquals(HttpStatusCode.NoContent, cast.admin.client.delete("/api/v1/adrs/${other.id}").status)
            assertEquals(HttpStatusCode.NotFound, cast.admin.client.putEnforcement(other.id, other.revision, enforcementRequest()).status)
        }
    }
}
