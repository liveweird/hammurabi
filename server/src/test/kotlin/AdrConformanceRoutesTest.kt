package ch.nokillswit

import ch.nokillswit.adrs.AdrResponse
import ch.nokillswit.adrs.adrKey
import ch.nokillswit.infra.ProblemTypes
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal const val CF_ADRS = "/api/v1/adrs"
private const val CONFORMANCE_BASE = "/integration/conformance/v1"

internal fun conformanceFixture(name: String): JsonObject = Json.parseToJsonElement(ConformanceContract.text(name)).jsonObject

internal suspend fun HttpResponse.jsonBody(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

internal suspend fun HttpClient.previewScope(query: String = SCOPE, sampleSize: Int? = null): HttpResponse =
    postJson(
        "$CF_ADRS/scope/preview",
        """{"query":${JsonPrimitive(query)}${sampleSize?.let { ""","sampleSize":$it""" }.orEmpty()}}""",
    )

/**
 * A fresh ADR whose rule is owed to Toadie (it has a scope and the pushed-once marker, as if it had been ACTIVE): the only kind Toadie is
 * ever asked about (an ADR whose rule was never owed is answered locally, `adr-model.md`).
 */
internal suspend fun AdrCast.scoped(): AdrResponse = raise().also {
    forceAdrScope(it.id, SCOPE, automatedEnforcement())
    forceRuleActivated(it.id, System.currentTimeMillis())
}

/** The records page without the `entityUrl` and `evidenceHost` this server adds to every row, to diff the rest of it with a fixture. */
private fun JsonObject.withoutOurFields(): JsonObject = JsonObject(
    this + ("items" to JsonArray(getValue("items").jsonArray.map { it.jsonObject.withoutOurRowFields() })),
)

private fun JsonObject.withoutOurRowFields(): JsonObject {
    val latest = (get("latest") as? JsonObject)?.let { JsonObject(it.filterKeys { key -> key != "evidenceHost" }) }
    return JsonObject(filterKeys { it != "entityUrl" } + ("latest" to (latest ?: JsonNull)))
}

private const val BROWSER_URL = "toadie.browserUrl"
private const val EVIDENCE_HOSTS = "toadie.evidenceHosts"

/** The three proxy reads, each a request that has not been sent yet: the shared cases below run over all of them. */
internal fun HttpClient.conformanceProxies(adr: UInt): Map<String, suspend () -> HttpResponse> = mapOf(
    "preview" to { previewScope() },
    "summary" to { get("$CF_ADRS/$adr/conformance") },
    "records" to { get("$CF_ADRS/$adr/conformance/records") },
)

/**
 * The conformance proxies (`POST /adrs/scope/preview`, `GET /adrs/{id}/conformance`, `.../records`; `adr-model.md` "Applies to and
 * enforcement"): for ANY signed-in user, answered from `FakeToadie` (the contract fixtures). The buckets, the cache, the failure cases and
 * the logs are in `AdrConformanceLimitsTest`.
 */
class AdrConformanceRoutesTest {

    @Test
    fun `the preview is Toadie's answer, any signed-in user, with the query trimmed and the sample defaulted to 20`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val user = adrActor("pv")
            val response = user.client.previewScope("  $SCOPE\n\n")
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(conformanceFixture("preview-response.json"), response.jsonBody(), "the contract's preview, member for member")
            val call = fake.requests.single()
            assertEquals("POST", call.method)
            assertEquals("$CONFORMANCE_BASE/scope/preview", call.path)
            assertEquals("""{"query":"$SCOPE","sampleSize":20}""", call.body)
            assertEquals("Bearer $TEST_TOADIE_KEY", call.authorization, "this deployment's key, never the caller's token")
            // A smaller sample, none at all, and the cap (our cap is 20, below Toadie's 50).
            for (size in listOf(0, 5, 20)) {
                assertEquals(HttpStatusCode.OK, user.client.previewScope(sampleSize = size).status)
                assertTrue(""""sampleSize":$size}""" in fake.requests.last().body, fake.requests.last().body)
            }
        }
    }

    @Test
    fun `a query Toadie refuses is still 200 - its diagnostics, message and suggestion included, pass through as data`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            fake.rawBody = DIAGNOSTIC_PREVIEW
            val response = adrActor("pvd").client.previewScope()
            assertEquals(HttpStatusCode.OK, response.status)
            val body = response.jsonBody()
            val finding = body.getValue("diagnostics").jsonArray.single().jsonObject
            assertEquals("UNKNOWN_BLUEPRINT", finding.getValue("code").jsonPrimitive.content)
            assertEquals("LEAKED-TOADIE-TEXT", finding.getValue("message").jsonPrimitive.content, "the editor shows Toadie's text")
            assertEquals("service", finding.getValue("suggestion").jsonPrimitive.content)
            val positions = listOf("line", "column", "endLine", "endColumn").map { finding.getValue(it).jsonPrimitive.int }
            assertEquals(listOf(1, 8, 1, 15), positions)
            assertEquals(0, body.getValue("total").jsonPrimitive.int)
            assertEquals(JsonArray(emptyList()), body.getValue("sample"))
        }
    }

    @Test
    fun `a bad preview request is a 400 that makes no call and spends no budget`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val client = adrActor("pv400").client
            val bad = listOf(
                """{"query":""}""", """{"query":"   \n "}""", """{"query":"${"x".repeat(2001)}"}""", """{"query":"a\u0007b"}""",
                """{"query":"a\u200Fb"}""",
                """{"query":"q","sampleSize":21}""", """{"query":"q","sampleSize":-1}""", """{"sampleSize":3}""", "[]", "not json",
            )
            for (body in bad) assertEquals(HttpStatusCode.BadRequest, client.postJson("$CF_ADRS/scope/preview", body).status, body)
            assertEquals(emptyList(), fake.requests.toList(), "nothing reached Toadie")
            // All 20 of the minute's budget are still there: the refused bodies spent none.
            repeat(20) { assertEquals(HttpStatusCode.OK, client.previewScope().status, "call ${it + 1}") }
            assertEquals(20, fake.requests.size)
        }
    }

    @Test
    fun `a preview body over 16 KiB is a 413 before it is read`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val response = adrActor("pv413").client.postJson("$CF_ADRS/scope/preview", """{"query":"${"x".repeat(20 * 1024)}"}""")
            assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
            assertTrue(fake.requests.isEmpty())
        }
    }

    @Test
    fun `the summary is Toadie's, under the ADR's own key, for a stranger and an ADMIN alike`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.scoped()
            val key = adrKey(adr.number)
            for (actor in listOf(cast.stranger, cast.admin, cast.driver)) {
                val response = actor.client.get("$CF_ADRS/${adr.id}/conformance")
                assertEquals(HttpStatusCode.OK, response.status)
                val body = response.jsonBody()
                assertEquals(key, body.getValue("key").jsonPrimitive.content, "our key, whatever Toadie's body names")
                assertEquals(JsonPrimitive(true), body.getValue("pushed"))
                assertEquals(JsonObject(conformanceFixture("summary.json").filterKeys { it != "key" }), body.getValue("summary"))
                assertEquals(JsonNull, body.getValue("ruleUrl"), "no TOADIE_BROWSER_URL, no link")
            }
            val call = fake.requests.single()
            assertEquals("GET", call.method)
            assertEquals("$CONFORMANCE_BASE/rules/$key/summary", call.path)
            assertEquals("Bearer $TEST_TOADIE_KEY", call.authorization)
        }
    }

    @Test
    fun `a summary always carries all seven statuses, and nothing Toadie adds`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val adr = adrCast().scoped()
            fake.rawBody = """{"key":"${adrKey(adr.number)}","revision":3,"scopeHealth":"BROKEN","lastReconciledAt":null,"total":4,""" +
                """"byStatus":{"STALE":4,"BOGUS":9},""" +
                """"byTeam":[{"team":null,"total":4,"byStatus":{"STALE":4,"BOGUS":9}}],"undetermined":0}"""
            val summary = adrActor("sum6").client.get("$CF_ADRS/${adr.id}/conformance").jsonBody().getValue("summary").jsonObject
            assertEquals(
                mapOf(
                    "COMPLIANT" to 0, "NON_COMPLIANT" to 0, "ADOPTING" to 0, "EXEMPT" to 0, "NOT_APPLICABLE" to 0, "UNKNOWN" to 0,
                    "STALE" to 4,
                ),
                summary.getValue("byStatus").jsonObject.mapValues { it.value.jsonPrimitive.int },
            )
            assertEquals(JsonPrimitive("BROKEN"), summary.getValue("scopeHealth"))
            assertEquals(JsonNull, summary.getValue("lastReconciledAt"))
            val team = summary.getValue("byTeam").jsonArray.single().jsonObject
            assertEquals(JsonNull, team.getValue("team"))
            assertEquals(mapOf("STALE" to 4), team.getValue("byStatus").jsonObject.mapValues { it.value.jsonPrimitive.int })
        }
    }

    @Test
    fun `an ADR Toadie has never been given is 200 with pushed false and no summary`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val adr = adrCast().scoped()
            fake.status = 404
            val response = adrActor("np").client.get("$CF_ADRS/${adr.id}/conformance")
            assertEquals(HttpStatusCode.OK, response.status)
            val body = response.jsonBody()
            assertEquals(adrKey(adr.number), body.getValue("key").jsonPrimitive.content)
            assertEquals(JsonPrimitive(false), body.getValue("pushed"))
            assertEquals(JsonNull, body.getValue("summary"))
        }
    }

    @Test
    fun `a missing or soft-deleted ADR is 404 on both reads and Toadie is never asked`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.scoped()
            assertEquals(HttpStatusCode.NoContent, cast.admin.client.delete("$CF_ADRS/${adr.id}").status)
            for (id in listOf(adr.id, 2_000_000_000u)) {
                for (path in listOf("$CF_ADRS/$id/conformance", "$CF_ADRS/$id/conformance/records")) {
                    assertEquals(HttpStatusCode.NotFound, cast.stranger.client.get(path).status, path)
                }
            }
            assertTrue(fake.requests.isEmpty())
        }
    }

    @Test
    fun `a MANUAL row answers its due date and the attesting person, with no freshness and no evidence (T-CR-3)`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            fake.recordsFixture = "records-page-manual.json"
            val cast = adrCast()
            val adr = cast.scoped()
            val response = cast.stranger.client.get("$CF_ADRS/${adr.id}/conformance/records")
            assertEquals(HttpStatusCode.OK, response.status)
            val row = response.jsonBody().getValue("items").jsonArray.single().jsonObject
            assertEquals("MANUAL", row.getValue("mode").jsonPrimitive.content)
            assertEquals("2027-02-26", row.getValue("dueOn").jsonPrimitive.content)
            assertEquals(JsonNull, row.getValue("freshUntil"))
            val latest = row.getValue("latest").jsonObject
            assertEquals(JsonNull, latest.getValue("evidenceUrl"))
            assertEquals(JsonNull, latest.getValue("evidenceHost"))
            assertEquals("Alex Reviewer", latest.getValue("reporter").jsonPrimitive.content)
        }
    }

    @Test
    fun `the records pass page, pageSize, status and team to Toadie and answer its page`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake, EVIDENCE_HOSTS to "ci.example.com")
            val cast = adrCast()
            val adr = cast.scoped()
            val key = adrKey(adr.number)
            val query = "status=NON_COMPLIANT&team=payments&page=2&pageSize=50"
            val response = cast.stranger.client.get("$CF_ADRS/${adr.id}/conformance/records?$query")
            assertEquals(HttpStatusCode.OK, response.status)
            // The rows and the total are Toadie's; the page and its size are OUR request's (the fixture echoes page 1).
            val expected = JsonObject(conformanceFixture("records-page.json") + mapOf("page" to JsonPrimitive(2)))
            assertEquals(expected, response.jsonBody().withoutOurFields(), "the contract's page, row for row")
            val call = fake.requests.single()
            assertEquals("$CONFORMANCE_BASE/rules/$key/records", call.path)
            assertEquals(query, call.query)
            // No filters: just the paging, at our defaults.
            cast.stranger.client.get("$CF_ADRS/${adr.id}/conformance/records")
            assertEquals("page=1&pageSize=20", fake.requests.last().query)
            // A team with spaces and an accent travels encoded, and is matched by Toadie as sent.
            cast.stranger.client.get("$CF_ADRS/${adr.id}/conformance/records?team=Zespół%20Płatności")
            val sent = fake.requests.last().query.substringAfter("team=").substringBefore('&')
            assertEquals("Zespół Płatności", java.net.URLDecoder.decode(sent, "UTF-8"))
            // Not cached: every read is a call.
            assertEquals(3, fake.requests.size)
        }
    }

    @Test
    fun `without TOADIE_BROWSER_URL nothing links into Toadie, and without TOADIE_EVIDENCE_HOSTS no evidence is a link, only its host`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                val cast = adrCast()
                val adr = cast.scoped()
                val summary = cast.stranger.client.get("$CF_ADRS/${adr.id}/conformance").jsonBody()
                assertEquals(JsonNull, summary.getValue("ruleUrl"))
                val rows = cast.stranger.client.get("$CF_ADRS/${adr.id}/conformance/records").jsonBody().getValue("items").jsonArray
                val row = rows.single().jsonObject
                assertEquals(JsonNull, row.getValue("entityUrl"))
                // The fixture's evidence (https://ci.example.com/runs/991) is acceptable, so its host is sent; unlisted: no link.
                val latest = row.getValue("latest").jsonObject
                assertEquals(JsonNull, latest.getValue("evidenceUrl"))
                assertEquals(JsonPrimitive("ci.example.com"), latest.getValue("evidenceHost"))
            }
        }

    @Test
    fun `evidence is a link only for a host the operator listed, exact or by wildcard, and its host is always sent`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake, EVIDENCE_HOSTS to "Ci.Example.com, *.runs.example.org")
            val adr = adrCast().scoped()
            fun row(evidence: String) =
                """{"entity":{"id":1,"blueprint":"service","identifier":"a","title":null,"team":null},""" +
                    """"status":"COMPLIANT","mode":"AUTOMATED","enteredAt":5,""" +
                    """"latest":{"verdict":"PASS","checkedAt":6,"evidenceUrl":"$evidence"},""" +
                    """"freshUntil":null,"dueOn":null,"waiver":null}"""
            val evidence = listOf(
                "https://ci.example.com/1", "HTTPS://CI.EXAMPLE.COM/2", "https://a.b.runs.example.org/3", "https://runs.example.org/4",
                "https://evilrunsexample.org/5", "https://ci.example.com.evil.net/6", "https://other.example.net/7",
                "https://192.0.2.7/8", "javascript:alert(1)",
            )
            fake.rawBody = """{"items":[${evidence.joinToString(",") { row(it) }}],"page":1,"pageSize":20,"total":${evidence.size}}"""
            val items = adrActor("ev").client.get("$CF_ADRS/${adr.id}/conformance/records").jsonBody().getValue("items").jsonArray
            val latest = items.map { it.jsonObject.getValue("latest").jsonObject }
            fun text(value: String?): JsonElement = if (value == null) JsonNull else JsonPrimitive(value)
            assertEquals(
                (listOf<String?>("https://ci.example.com/1", "HTTPS://CI.EXAMPLE.COM/2", "https://a.b.runs.example.org/3") +
                    List(6) { null }).map(::text),
                latest.map { it.getValue("evidenceUrl") },
                "a link only for the listed host or a subdomain of a wildcard, never the apex, a lookalike or an IP literal",
            )
            assertEquals(
                listOf(
                    "ci.example.com", "ci.example.com", "a.b.runs.example.org", "runs.example.org", "evilrunsexample.org",
                    "ci.example.com.evil.net", "other.example.net", null, null,
                ).map(::text),
                latest.map { it.getValue("evidenceHost") },
                "the host of every acceptable address, listed or not",
            )
        }
    }

    @Test
    fun `the browser origin is never called, resolved or audited as outbound - only Toadie's own base URL is`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake, BROWSER_URL to "https://browser-origin-marker.invalid")
            val cast = adrCast()
            val adr = cast.scoped()
            withAuditCapture { audit ->
                val summary = cast.stranger.client.get("$CF_ADRS/${adr.id}/conformance").jsonBody()
                assertEquals(
                    JsonPrimitive("https://browser-origin-marker.invalid/ontology/conformance/${adrKey(adr.number)}"),
                    summary.getValue("ruleUrl"),
                )
                val records = cast.stranger.client.get("$CF_ADRS/${adr.id}/conformance/records")
                assertEquals(HttpStatusCode.OK, records.status)
                assertTrue(audit.events.none { it.message == "outbound.blocked" }, "no outbound call was refused, so none was tried")
            }
            // What reached the fake is only our own calls to Toadie's base URL; the audit capture above is the pin that nothing tried the
            // browser origin through the guarded client (it has no other way out: the gateway holds the origin as a String).
            assertTrue(fake.requests.all { it.path.startsWith(CONFORMANCE_BASE) }, fake.requests.map { it.path }.toString())
        }
    }

    @Test
    fun `with TOADIE_BROWSER_URL the summary links the rule by OUR key and every row links its entity by id`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake, BROWSER_URL to "https://Toadie.Example.com:8443/", EVIDENCE_HOSTS to "*.example.com")
            val cast = adrCast()
            val adr = cast.scoped()
            val key = adrKey(adr.number)
            val summary = cast.stranger.client.get("$CF_ADRS/${adr.id}/conformance").jsonBody()
            assertEquals(JsonPrimitive("https://Toadie.Example.com:8443/ontology/conformance/$key"), summary.getValue("ruleUrl"))
            val page = cast.stranger.client.get("$CF_ADRS/${adr.id}/conformance/records").jsonBody()
            val row = page.getValue("items").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("https://Toadie.Example.com:8443/entities/311/edit"), row.getValue("entityUrl"))
            val expected = JsonObject(conformanceFixture("records-page.json") + mapOf("pageSize" to JsonPrimitive(20)))
            assertEquals(expected, page.withoutOurFields(), "the rest of the page is Toadie's, untouched (and OUR page size)")
        }
    }

    @Test
    fun `a rule Toadie has never been given has no link, and a row whose entity id is not positive has none`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake, BROWSER_URL to "https://toadie.example.com")
            val cast = adrCast()
            val adr = cast.scoped()
            fake.status = 404
            val unpushed = cast.stranger.client.get("$CF_ADRS/${adr.id}/conformance").jsonBody()
            assertEquals(JsonNull, unpushed.getValue("ruleUrl"))
            fake.status = null
            val first = conformanceFixture("records-page.json").getValue("items").jsonArray.single().jsonObject
            val entity = first.getValue("entity").jsonObject
            fun row(id: Int) = JsonObject(first + ("entity" to JsonObject(entity + ("id" to JsonPrimitive(id)))))
            fake.rawBody = """{"items":[${listOf(0, -7, 12).joinToString(",") { row(it).toString() }}],"page":1,"pageSize":20,"total":3}"""
            val items = cast.stranger.client.get("$CF_ADRS/${adr.id}/conformance/records").jsonBody().getValue("items").jsonArray
            assertEquals(
                listOf(JsonNull, JsonNull, JsonPrimitive("https://toadie.example.com/entities/12/edit")),
                items.map { it.jsonObject.getValue("entityUrl") },
            )
        }
    }

    @Test
    fun `a rule never pushed is an empty page, not an error`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val adr = adrCast().scoped()
            fake.status = 404
            val response = adrActor("rp").client.get("$CF_ADRS/${adr.id}/conformance/records?page=3&pageSize=10")
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(Json.parseToJsonElement("""{"items":[],"page":3,"pageSize":10,"total":0}"""), response.jsonBody())
        }
    }

    @Test
    fun `a record's waiver is kept only as its id and day and its evidence link only when it is a web address`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake, EVIDENCE_HOSTS to "ci.example.com")
            val adr = adrCast().scoped()
            fun row(waiver: String, evidence: String) =
                """{"entity":{"id":1,"blueprint":"service","identifier":"a","title":null,"team":null},""" +
                    """"status":"EXEMPT","mode":"MANUAL","enteredAt":5,""" +
                    """"latest":{"verdict":"PASS","checkedAt":6,"evidenceUrl":"$evidence"},""" +
                    """"freshUntil":null,"dueOn":"2027-01-02","waiver":$waiver}"""
            val waiver = """{"waiverId":5,"reason":"legacy","until":"2027-06-01","approvedBy":"Ada","url":"https://h.example/x"}"""
            val legacy = row(waiver, "javascript:alert(1)")
            fake.rawBody = """{"items":[$legacy,${row("\"text\"", "HTTPS://ci.example.com/1")},""" +
                """${row("null", "data:text/html,x")}],"page":1,"pageSize":20,"total":3}"""
            val page = adrActor("wv").client.get("$CF_ADRS/${adr.id}/conformance/records").jsonBody()
            val items = page.getValue("items").jsonArray.map { it.jsonObject }
            assertEquals(Json.parseToJsonElement("""{"waiverId":5,"until":"2027-06-01"}"""), items[0]["waiver"], "Toadie's text is cut")
            assertEquals(JsonNull, items[1]["waiver"], "only an object is a waiver")
            assertEquals(JsonNull, items[2]["waiver"])
            val evidence = items.map { it.getValue("latest").jsonObject["evidenceUrl"] }
            assertEquals(listOf(JsonNull, JsonPrimitive("HTTPS://ci.example.com/1"), JsonNull), evidence)
            assertEquals(JsonNull, items[0]["freshUntil"])
            assertEquals(JsonPrimitive("2027-01-02"), items[0]["dueOn"])
        }
    }

    @Test
    fun `a bad records query is a 400 that makes no call - paging, status, team and sort`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val adr = adrCast().scoped()
            val client = adrActor("r400").client
            val bad = listOf(
                "page=0", "page=x", "pageSize=0", "pageSize=101", "pageSize=x", "status=BOGUS", "status=compliant",
                "status=COMPLIANT&status=STALE", "team=a&team=b", "status=", "team=", "team=%20", "team=${"t".repeat(201)}",
                "team=bad%07line", "sort=status", "sort=",
            )
            for (query in bad) {
                assertEquals(HttpStatusCode.BadRequest, client.get("$CF_ADRS/${adr.id}/conformance/records?$query").status, query)
            }
            assertTrue(fake.requests.isEmpty())
            // The edges that are fine: the seven statuses and 100 rows, each one passed on as the filter.
            for (status in listOf("COMPLIANT", "NON_COMPLIANT", "ADOPTING", "EXEMPT", "NOT_APPLICABLE", "UNKNOWN", "STALE")) {
                val path = "$CF_ADRS/${adr.id}/conformance/records?status=$status&pageSize=100"
                assertEquals(HttpStatusCode.OK, client.get(path).status, status)
                assertEquals("status=$status&page=1&pageSize=100", fake.requests.last().query, status)
            }
            // A blank filter is a 400, never "no filter" (the spec says minLength 1 and the enum).
            for (blank in listOf("team=", "status=", "team=%20%20", "team=&status=")) {
                assertEquals(HttpStatusCode.BadRequest, client.get("$CF_ADRS/${adr.id}/conformance/records?$blank").status, blank)
            }
        }
    }

    @Test
    fun `no verdict is the typed 503 with a fixed sentence on all three routes - a rejected key says so`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val adr = adrCast().scoped()
            val client = adrActor("f503").client
            for ((name, call) in client.conformanceProxies(adr.id)) {
                for (status in listOf(401, 403, 500, 502, 400)) {
                    fake.status = status
                    val response = call()
                    if (name == "records" && status == 400) {
                        // Toadie refusing the (validated) filter is OUR caller's 400, not an outage.
                        assertEquals(HttpStatusCode.BadRequest, response.status, "records, Toadie answers 400")
                        continue
                    }
                    assertEquals(HttpStatusCode.ServiceUnavailable, response.status, "$name, Toadie answers $status")
                    val problem = response.body<ProblemDetail>()
                    assertEquals(ProblemTypes.TOADIE_UNAVAILABLE, problem.type, "$name $status")
                    val detail = problem.detail.orEmpty()
                    assertFalse(TEST_TOADIE_KEY in detail || "127.0.0.1" in detail, "no key, no address: $detail")
                    assertEquals(status in listOf(401, 403), "integration key" in detail && "rejected" in detail, "$name $status: $detail")
                }
                fake.status = null
                fake.malformed = true
                assertEquals(HttpStatusCode.ServiceUnavailable, call().status, "$name: a body that is not the contract's")
                fake.malformed = false
            }
            assertEquals(HttpStatusCode.OK, client.get("$CF_ADRS/${adr.id}/conformance").status, "and the fake is fine again")
        }
    }

    @Test
    fun `the preview alone has a 404 from Toadie that is a 503 - for the reads it is the never-pushed answer`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val adr = adrCast().scoped()
            fake.status = 404
            val response = adrActor("f404").client.previewScope()
            assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
            assertEquals(ProblemTypes.TOADIE_UNAVAILABLE, response.body<ProblemDetail>().type)
            assertEquals(HttpStatusCode.OK, adrActor("f404b").client.get("$CF_ADRS/${adr.id}/conformance/records").status)
        }
    }

    @Test
    fun `a Toadie nobody listens to is the same typed 503`() = testApplication {
        configureApp("toadie.enabled" to "true", "toadie.baseUrl" to "http://127.0.0.1:1", "toadie.apiKey" to TEST_TOADIE_KEY)
        startApplication()
        val adr = adrCast().scoped()
        for ((name, call) in adrActor("down").client.conformanceProxies(adr.id)) {
            val response = call()
            assertEquals(HttpStatusCode.ServiceUnavailable, response.status, name)
            assertEquals(ProblemTypes.TOADIE_UNAVAILABLE, response.body<ProblemDetail>().type, name)
        }
    }

    @Test
    fun `a disabled deployment answers the typed 503 on every route, after the 404 of a missing ADR`() = testApplication {
        usePostgresTestcontainer()
        val user = adrActor("dis", UserRole.USER)
        val adr = adrCast().scoped()
        for ((name, call) in user.client.conformanceProxies(adr.id)) {
            val response = call()
            assertEquals(HttpStatusCode.ServiceUnavailable, response.status, name)
            val problem = response.body<ProblemDetail>()
            assertEquals(ProblemTypes.TOADIE_UNAVAILABLE, problem.type, name)
            assertTrue("not enabled" in problem.detail.orEmpty(), problem.detail)
        }
        assertEquals(HttpStatusCode.NotFound, user.client.get("$CF_ADRS/2000000000/conformance").status)
        assertEquals(HttpStatusCode.NotFound, user.client.get("$CF_ADRS/2000000000/conformance/records").status)
    }

    @Test
    fun `an ADR without a scope is answered here - not pushed, an empty page - with no call, no charge and no 503 even when disabled`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                val cast = adrCast()
                val plain = cast.raise()
                val client = cast.stranger.client
                // Far past the 30-a-minute toadie-read budget: not one of these is a call.
                repeat(40) {
                    val summary = client.get("$CF_ADRS/${plain.id}/conformance").jsonBody()
                    assertEquals(JsonPrimitive(false), summary.getValue("pushed"))
                    assertEquals(JsonNull, summary.getValue("summary"))
                    assertEquals(adrKey(plain.number), summary.getValue("key").jsonPrimitive.content)
                }
                val page = client.get("$CF_ADRS/${plain.id}/conformance/records?page=4&pageSize=7").jsonBody()
                assertEquals(Json.parseToJsonElement("""{"items":[],"page":4,"pageSize":7,"total":0}"""), page)
                assertTrue(fake.requests.isEmpty(), "Toadie was never asked")
                // The budget is untouched: a scoped ADR is still read.
                assertEquals(HttpStatusCode.OK, client.get("$CF_ADRS/${cast.scoped().id}/conformance").status)
                assertEquals(1, fake.requests.size)
            }
        }

    @Test
    fun `a disabled deployment still answers an ADR without a scope locally`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val plain = cast.raise()
        assertEquals(HttpStatusCode.OK, cast.stranger.client.get("$CF_ADRS/${plain.id}/conformance").status)
        assertEquals(HttpStatusCode.OK, cast.stranger.client.get("$CF_ADRS/${plain.id}/conformance/records").status)
    }

    @Test
    fun `Toadie refusing a validated filter is a plain 400 with no WARN, not a 503`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val adr = adrCast().scoped()
            val warnings = LogCapture("ch.nokillswit.adrs.AdrConformanceService")
            try {
                fake.status = 400
                val response = adrActor("bad400").client.get("$CF_ADRS/${adr.id}/conformance/records?status=STALE")
                assertEquals(HttpStatusCode.BadRequest, response.status)
                assertEquals("about:blank", response.body<ProblemDetail>().type)
                assertTrue("filter" in response.body<ProblemDetail>().detail.orEmpty())
                assertEquals(emptyList(), warnings.events.map { it.formattedMessage })
            } finally {
                warnings.detach()
            }
        }
    }

    @Test
    fun `a team with every URL metacharacter reaches Toadie as one encoded value`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val adr = adrCast().scoped()
            val team = "a&b=c#d%e+f/g?h i\u00e9"
            val response = adrActor("enc").client.get("$CF_ADRS/${adr.id}/conformance/records") { parameter("team", team) }
            assertEquals(HttpStatusCode.OK, response.status)
            val parts = fake.requests.single().query.split('&')
            assertEquals(listOf("team", "page", "pageSize"), parts.map { it.substringBefore('=') }, "no parameter was smuggled in: $parts")
            assertEquals(team, java.net.URLDecoder.decode(parts.first().substringAfter('='), "UTF-8"))
        }
    }

    @Test
    fun `a preview is audited by who and how much, never by its query - and only when it answered`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val user = adrActor("aud")
            val marker = "MARKER-${java.util.UUID.randomUUID()}"
            withAuditCapture { capture ->
                assertEquals(HttpStatusCode.OK, user.client.previewScope("MATCH (s) WHERE s.name = '$marker' RETURN s").status)
                fake.rawBody = DIAGNOSTIC_PREVIEW
                assertEquals(HttpStatusCode.OK, user.client.previewScope("MATCH (s) WHERE s.name = '$marker' RETURN s").status)
                fake.rawBody = null
                fake.status = 500
                assertEquals(HttpStatusCode.ServiceUnavailable, user.client.previewScope().status)
                assertEquals(HttpStatusCode.BadRequest, user.client.postJson("$CF_ADRS/scope/preview", """{"query":""}""").status)
                val lines = capture.events.filter { it.message == "adr.scope_previewed" }
                assertEquals(3, lines.size, "one line per preview SENT, answered or not: ${capture.events.map { it.message }}")
                assertEquals(capture.events.size, lines.size, "and nothing else is audited (a preview refused before sending is not)")
                assertTrue(lines.all { it.hasKeyValue("byUserId", user.id.toLong()) })
                assertTrue(lines[0].hasKeyValue("outcome", "answered"), lines[0].keyValuePairs.toString())
                assertTrue(lines[0].hasKeyValue("total", 140), lines[0].keyValuePairs.toString())
                assertTrue(lines[0].hasKeyValue("diagnostics", 0), lines[0].keyValuePairs.toString())
                assertTrue(lines[1].hasKeyValue("total", 0) && lines[1].hasKeyValue("diagnostics", 1), lines[1].keyValuePairs.toString())
                assertTrue(lines[2].hasKeyValue("outcome", "SERVER_ERROR"), "a failed call was sent too: ${lines[2].keyValuePairs}")
                val rendered = lines.joinToString { it.formattedMessage + it.keyValuePairs.toString() }
                assertFalse(marker in rendered || "MATCH" in rendered, rendered)
            }
        }
    }
}
