package ch.nokillswit

import ch.nokillswit.infra.outbound.Origin
import ch.nokillswit.infra.outbound.SelfManagedHosts
import ch.nokillswit.toadie.AutomatedEnforcement
import ch.nokillswit.toadie.EnforcementMode
import ch.nokillswit.toadie.EntityIdentity
import ch.nokillswit.toadie.HttpToadieClient
import ch.nokillswit.toadie.ManualEnforcement
import ch.nokillswit.toadie.PreviewResponse
import ch.nokillswit.toadie.RecordsPage
import ch.nokillswit.toadie.RuleDocument
import ch.nokillswit.toadie.RuleEnforcement
import ch.nokillswit.toadie.RuleOverride
import ch.nokillswit.toadie.RuleResponse
import ch.nokillswit.toadie.RuleScope
import ch.nokillswit.toadie.SummaryResponse
import ch.nokillswit.toadie.ToadieJson
import ch.nokillswit.toadie.ToadieResult
import ch.nokillswit.toadie.WaiverEntry
import ch.nokillswit.toadie.WaiverSetDocument
import ch.nokillswit.toadie.WaiversResponse
import ch.nokillswit.toadie.buildGuardedToadieHttpClient
import io.ktor.client.HttpClient
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * `conformance/v1` from Hammurabi's side (contract 6.11): the client produces the REQUEST fixtures (compared as parsed
 * JSON, so key order and whitespace are free) and parses the RESPONSE fixtures, against the in-process [FakeToadie] that answers from
 * those very files. The failure-to-code mapping is `ToadieClientFailureTest`'s.
 */
class ToadieClientContractTest {
    private lateinit var fake: FakeToadie
    private lateinit var http: HttpClient
    private lateinit var client: HttpToadieClient

    private fun json(name: String): JsonElement = Json.parseToJsonElement(ConformanceContract.text(name))

    @BeforeTest
    fun start() {
        fake = FakeToadie()
        http = buildGuardedToadieHttpClient(Origin("http", "127.0.0.1", fake.port), SelfManagedHosts.NONE, developmentMode = true)
        client = HttpToadieClient(http, fake.baseUrl, KEY)
    }

    @AfterTest
    fun stop() {
        http.close()
        fake.close()
    }

    /** The 6.4 example, built from the typed wire classes. */
    private fun ruleDocument() = RuleDocument(
        key = "ADR-0042",
        adrId = 42,
        revision = 7,
        name = "Constructor injection in Quarkus services",
        status = "ACTIVE",
        url = "https://hammurabi.example.com/adrs/42",
        supersededBy = null,
        scope = RuleScope("MATCH (s:service) WHERE 'java' IN s.languages AND 'quarkus' IN s.frameworks RETURN s"),
        enforcement = RuleEnforcement(
            mode = EnforcementMode.AUTOMATED,
            automated = AutomatedEnforcement("archunit-constructor-injection", 7),
            manual = null,
            complyBy = "2027-03-31",
        ),
        overrides = listOf(
            RuleOverride(
                entity = EntityIdentity("service", "legacy-billing"),
                mode = EnforcementMode.MANUAL,
                manual = ManualEnforcement(90, "Check the DI configuration by hand; ArchUnit cannot load this module."),
            ),
        ),
    )

    /** The 6.5 example, built from the typed wire classes. */
    private fun waiverSet() = WaiverSetDocument(
        revision = 12,
        waivers = listOf(
            WaiverEntry(
                waiverId = 5,
                entity = EntityIdentity("service", "legacy-billing"),
                until = "2027-06-30",
                reason = "Replaced by billing-v2 in Q2",
                approvedBy = "Ada Lovelace",
                url = "https://hammurabi.example.com/adrs/42/waivers/5",
            ),
        ),
    )

    private fun encoded(document: RuleDocument): JsonElement = ToadieJson.encodeToJsonElement(RuleDocument.serializer(), document)

    // --- 6.3 ---

    @Test
    fun `the preview request equals preview-request json and the response fixture parses`() = runBlocking {
        val request = json("preview-request.json").jsonObject
        val result = client.preview(request.getValue("query").jsonPrimitive.content, 20)
        val seen = fake.requests.single()
        assertEquals("POST", seen.method)
        assertEquals("/integration/conformance/v1/scope/preview", seen.path)
        assertEquals(request, Json.parseToJsonElement(seen.body), "the body is the fixture, as parsed JSON")
        assertTrue(seen.contentType.orEmpty().startsWith("application/json"), seen.contentType)
        val ok = assertIs<ToadieResult.Ok<PreviewResponse>>(result).value
        assertEquals(140, ok.total)
        assertTrue(ok.diagnostics.isEmpty())
        assertEquals(listOf("payments", null), ok.byTeam.map { it.team })
        assertEquals(9, ok.undetermined)
        assertEquals("Payments API", ok.sample.single().title)
        assertEquals(1795996800000, ok.evaluatedAt)
    }

    // --- 6.4 ---

    @Test
    fun `the rule document serialises JSON-equal to rule json and, deleted, to rule-deleted json`() {
        assertEquals(json("rule.json"), encoded(ruleDocument()))
        assertFalse("deleted" in encoded(ruleDocument()).jsonObject, "deleted is emitted only when true")
        val deleted = ruleDocument().copy(revision = 8, status = "WITHDRAWN", deleted = true)
        assertEquals(json("rule-deleted.json"), encoded(deleted))
        assertEquals(
            ToadieJson.decodeFromString(RuleDocument.serializer(), ConformanceContract.text("rule-deleted.json")), deleted,
            "the fixture reads back into the same document",
        )
    }

    @Test
    fun `complyBy and supersededBy are always on the wire, null included, and the unused enforcement half is an explicit null`() {
        val manual = ruleDocument().copy(
            supersededBy = "ADR-0050",
            enforcement = RuleEnforcement(EnforcementMode.MANUAL, null, ManualEnforcement(30, "Review it."), complyBy = null),
        )
        val wire = encoded(manual).jsonObject
        assertEquals("\"ADR-0050\"", wire.getValue("supersededBy").toString())
        val enforcement = wire.getValue("enforcement").jsonObject
        assertEquals(setOf("mode", "automated", "manual", "complyBy"), enforcement.keys)
        assertEquals("null", enforcement.getValue("complyBy").toString())
        assertEquals("null", enforcement.getValue("automated").toString())
        assertTrue("supersededBy" in encoded(ruleDocument()).jsonObject, "null is still sent")
    }

    @Test
    fun `putRule sends the document to the key's own path and parses the rule response`() = runBlocking {
        val result = client.putRule(ruleDocument())
        val seen = fake.requests.single()
        assertEquals("PUT", seen.method)
        assertEquals("/integration/conformance/v1/rules/ADR-0042", seen.path)
        assertEquals(json("rule.json"), Json.parseToJsonElement(seen.body))
        assertEquals(ToadieResult.Ok(RuleResponse("ADR-0042", 7, applied = true, scopeHealth = null)), result)
        client.putRule(ruleDocument().copy(revision = 8, status = "WITHDRAWN", deleted = true))
        assertEquals(json("rule-deleted.json"), Json.parseToJsonElement(fake.requests.last().body))
    }

    // --- 6.5 ---

    @Test
    fun `the waiver set serialises JSON-equal to waivers json, and the empty set is a valid body`() {
        assertEquals(json("waivers.json"), ToadieJson.encodeToJsonElement(WaiverSetDocument.serializer(), waiverSet()))
        assertEquals(
            waiverSet(), ToadieJson.decodeFromString(WaiverSetDocument.serializer(), ConformanceContract.text("waivers.json")),
            "the fixture reads back into the same document",
        )
        val empty = ToadieJson.encodeToString(WaiverSetDocument.serializer(), WaiverSetDocument(13, emptyList()))
        assertEquals("""{"revision":13,"waivers":[]}""", empty)
    }

    @Test
    fun `putWaivers sends the set to the rule's own waivers path and parses the answer`() = runBlocking {
        val result = client.putWaivers("ADR-0042", waiverSet())
        val seen = fake.requests.single()
        assertEquals("PUT", seen.method)
        assertEquals("/integration/conformance/v1/rules/ADR-0042/waivers", seen.path)
        assertEquals(json("waivers.json"), Json.parseToJsonElement(seen.body), "the body is the fixture, as parsed JSON")
        assertTrue(seen.contentType.orEmpty().startsWith("application/json"), seen.contentType)
        assertEquals("Bearer $KEY", seen.authorization)
        assertEquals(ToadieResult.Ok(WaiversResponse("ADR-0042", 12, applied = true)), result)
        // The answer follows the rule asked for and the revision sent (the fake echoes them, the fixture is the shape).
        assertEquals(
            ToadieResult.Ok(WaiversResponse("ADR-0050", 13, applied = true)),
            client.putWaivers("ADR-0050", WaiverSetDocument(13, emptyList())),
        )
        fake.waiversStored = 20
        assertEquals(ToadieResult.Ok(WaiversResponse("ADR-0042", 20, applied = false)), client.putWaivers("ADR-0042", waiverSet()))
    }

    @Test
    fun `the fake answers 413 to a waivers body over 4 MiB, as Toadie does (T-CR-7) - and takes exactly 4 MiB`() = runBlocking {
        fun sized(bytes: Int): WaiverSetDocument {
            val base = waiverSet()
            val empty = base.copy(waivers = listOf(base.waivers.single().copy(reason = "")))
            val room = bytes - ToadieJson.encodeToString(WaiverSetDocument.serializer(), empty).toByteArray().size
            return base.copy(waivers = listOf(base.waivers.single().copy(reason = "r".repeat(room))))
        }
        val limit = 4 * 1024 * 1024
        assertEquals(limit, ToadieJson.encodeToString(WaiverSetDocument.serializer(), sized(limit)).toByteArray().size)
        assertEquals(ToadieResult.Ok(WaiversResponse("ADR-0042", 12, applied = true)), client.putWaivers("ADR-0042", sized(limit)))
        assertEquals(ToadieResult.Failed(ch.nokillswit.toadie.ToadieFailure.BAD_REQUEST), client.putWaivers("ADR-0042", sized(limit + 1)))
        assertEquals(2, fake.requests.size, "both were sent: the refusal is the far end's")
    }

    // --- 6.6 and 6.7 ---

    @Test
    fun `getSummary and getRecords parse the fixtures and pass their query through`() = runBlocking {
        val summary = assertIs<ToadieResult.Ok<SummaryResponse>>(client.getSummary("ADR-0042")).value
        assertEquals("GET", fake.requests[0].method)
        assertEquals("/integration/conformance/v1/rules/ADR-0042/summary", fake.requests[0].path)
        assertEquals(140, summary.total)
        assertEquals(7, summary.byStatus.size, "A-CR-1: all seven keys")
        assertEquals(0, summary.byStatus.getValue("NOT_APPLICABLE"))
        assertEquals(112, summary.byStatus.getValue("COMPLIANT"))
        assertEquals(10, summary.byTeam.single().byStatus.getValue("COMPLIANT"))
        assertNull(summary.scopeHealth)
        assertEquals(1795996800000, summary.lastReconciledAt)

        val page = assertIs<ToadieResult.Ok<RecordsPage>>(client.getRecords("ADR-0042", "NON_COMPLIANT", "payments", 1, 50)).value
        assertEquals("/integration/conformance/v1/rules/ADR-0042/records", fake.requests[1].path)
        assertEquals("status=NON_COMPLIANT&team=payments&page=1&pageSize=50", fake.requests[1].query)
        assertEquals(1, page.total)
        assertEquals(50, page.pageSize)
        val row = page.items.single()
        assertEquals("NON_COMPLIANT", row.status)
        assertEquals("FAIL", row.latest?.verdict)
        assertEquals("ci-archunit", row.latest?.reporter)
        assertNull(row.waiver)
        assertNull(row.dueOn)

        client.getRecords("ADR-0042", null, null, 2, 20)
        assertEquals("page=2&pageSize=20", fake.requests[2].query, "an absent status or team is not sent")
    }

    @Test
    fun `every response fixture parses with the contract's types, and an unknown key is tolerated`() {
        assertNotNull(ToadieJson.decodeFromString(PreviewResponse.serializer(), ConformanceContract.text("preview-response.json")))
        assertNotNull(ToadieJson.decodeFromString(RuleResponse.serializer(), ConformanceContract.text("rule-response.json")))
        assertEquals(
            WaiversResponse("ADR-0042", 12, applied = true),
            ToadieJson.decodeFromString(WaiversResponse.serializer(), ConformanceContract.text("waivers-response.json")),
        )
        assertNotNull(ToadieJson.decodeFromString(SummaryResponse.serializer(), ConformanceContract.text("summary.json")))
        val page = ToadieJson.decodeFromString(RecordsPage.serializer(), ConformanceContract.text("records-page.json"))
        assertEquals("payments-api", page.items.single().entity.identifier)
        // T-CR-3: a MANUAL row has a due date and no freshness, and its latest result names the person and no evidence.
        val manualPage = ToadieJson.decodeFromString(RecordsPage.serializer(), ConformanceContract.text("records-page-manual.json"))
        val manual = manualPage.items.single()
        assertEquals("MANUAL", manual.mode)
        assertEquals("2027-02-26", manual.dueOn)
        assertNull(manual.freshUntil)
        assertNull(manual.latest?.evidenceUrl)
        assertEquals("Alex Reviewer", manual.latest?.reporter)
        // T-CR-6: an EXEMPT row keeps its mode, has neither freshness nor due day, and carries the 6.5 waiver without its entity.
        val exempt = ToadieJson.decodeFromString(RecordsPage.serializer(), ConformanceContract.text("records-page-exempt.json"))
        val row = exempt.items.single()
        assertEquals(1, exempt.total)
        assertEquals(50, exempt.pageSize)
        assertEquals("legacy-billing", row.entity.identifier)
        assertEquals(312, row.entity.id)
        assertEquals("EXEMPT", row.status)
        assertEquals("MANUAL", row.mode)
        assertNull(row.latest)
        assertNull(row.freshUntil)
        assertNull(row.dueOn)
        val waiver = row.waiver?.jsonObject
        assertEquals(setOf("waiverId", "until", "reason", "approvedBy", "url"), waiver?.keys, "the waiver without its entity")
        assertEquals("2027-06-30", waiver?.getValue("until")?.jsonPrimitive?.content)
        assertEquals("Ada Lovelace", waiver?.getValue("approvedBy")?.jsonPrimitive?.content)
        // A-CR-1: a NOT_APPLICABLE row is an AUTOMATED row whose latest verdict is NOT_APPLICABLE too, fresh until an instant.
        val notApplicableText = ConformanceContract.text("records-page-not-applicable.json")
        val notApplicable = ToadieJson.decodeFromString(RecordsPage.serializer(), notApplicableText)
        val skipped = notApplicable.items.single()
        assertEquals("NOT_APPLICABLE", skipped.status)
        assertEquals("AUTOMATED", skipped.mode)
        assertEquals("NOT_APPLICABLE", skipped.latest?.verdict)
        assertEquals("anubis", skipped.latest?.reporter)
        assertNull(skipped.latest?.evidenceUrl)
        assertEquals(1796504800000, skipped.freshUntil)
        assertNull(skipped.dueOn)
        assertNull(skipped.waiver)
        val summary = ToadieJson.decodeFromString(SummaryResponse.serializer(), ConformanceContract.text("summary.json"))
        assertEquals(
            listOf("COMPLIANT", "NON_COMPLIANT", "ADOPTING", "EXEMPT", "NOT_APPLICABLE", "UNKNOWN", "STALE"),
            summary.byStatus.keys.toList(),
            "the seven keys in the contract's order",
        )
        val withWaiver = ConformanceContract.text("records-page.json")
            .replace("\"waiver\": null", "\"waiver\": {\"waiverId\": 5, \"until\": \"2027-06-30\"}, \"added\": 1")
        val opaque = ToadieJson.decodeFromString(RecordsPage.serializer(), withWaiver).items.single().waiver
        assertEquals(
            5,
            assertNotNull(opaque).jsonObject.getValue("waiverId").toString().toInt(),
            "the 6.7 waiver is carried as an opaque value",
        )
    }

    @Test
    fun `a waiver that is not an object is carried opaquely, and a rule document refuses deleted without WITHDRAWN`() {
        for (waiver in listOf("[1, 2]", "\"waived\"", "7", "true")) {
            val text = ConformanceContract.text("records-page.json").replace("\"waiver\": null", "\"waiver\": $waiver")
            val opaque = ToadieJson.decodeFromString(RecordsPage.serializer(), text).items.single().waiver
            assertEquals(Json.parseToJsonElement(waiver), opaque, waiver)
        }
        assertFailsWith<IllegalArgumentException> { ruleDocument().copy(deleted = true) }
        assertFailsWith<IllegalArgumentException> { ruleDocument().copy(deleted = true, status = "EXPIRED") }
        assertEquals(true, ruleDocument().copy(deleted = true, status = "WITHDRAWN").deleted)
    }

    @Test
    fun `the Authorization header carries the key on every call and nothing else of it travels`() = runBlocking {
        client.preview("MATCH (s) RETURN s", 5)
        client.putRule(ruleDocument())
        client.getSummary("ADR-0042")
        client.getRecords("ADR-0042", null, null, 1, 10)
        assertEquals(4, fake.requests.size)
        assertTrue(fake.requests.all { it.authorization == "Bearer $KEY" }, fake.requests.toString())
        assertTrue(fake.requests.none { KEY in it.path || KEY in it.query || KEY in it.body })
        assertTrue(fake.requests.all { it.acceptEncoding == "identity" }, "the identity encoding is what travels: ${fake.requests}")
        assertTrue(fake.requests.all { it.httpVersion == "HTTP/1.1" }, "HTTP/1.1 only: ${fake.requests.map { it.httpVersion }}")
    }

    private companion object {
        const val KEY = "test-key-5f1c9d"
    }
}
