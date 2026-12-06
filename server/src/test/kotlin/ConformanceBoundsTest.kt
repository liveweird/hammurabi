package ch.nokillswit

import ch.nokillswit.adrs.ConformanceAnswer
import ch.nokillswit.adrs.ConformanceFailure
import ch.nokillswit.infra.db.ToadieConformanceGateway
import ch.nokillswit.infra.db.webAddress
import ch.nokillswit.toadie.BlueprintCount
import ch.nokillswit.toadie.ConformanceRecord
import ch.nokillswit.toadie.EntitySample
import ch.nokillswit.toadie.EvidenceHosts
import ch.nokillswit.toadie.LatestResult
import ch.nokillswit.toadie.PreviewResponse
import ch.nokillswit.toadie.QueryDiagnostic
import ch.nokillswit.toadie.RecordsPage
import ch.nokillswit.toadie.RuleDocument
import ch.nokillswit.toadie.RuleResponse
import ch.nokillswit.toadie.SummaryResponse
import ch.nokillswit.toadie.TeamCount
import ch.nokillswit.toadie.TeamSummary
import ch.nokillswit.toadie.ToadieClient
import ch.nokillswit.toadie.ToadieJson
import ch.nokillswit.toadie.ToadieFailure
import ch.nokillswit.toadie.ToadiePriority
import ch.nokillswit.toadie.ToadieResult
import ch.nokillswit.toadie.WaiverSetDocument
import ch.nokillswit.toadie.WaiversResponse
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Toadie is another trust domain: `ToadieConformanceGateway` (the composition root's adapter) BOUNDS every answer before the ADR side
 * sees it. An over-answering stub client stands in for Toadie: what is merely too much is cut, what breaks the contract is
 * `MALFORMED_RESPONSE`.
 */
class ConformanceBoundsTest {
    private var preview: ToadieResult<PreviewResponse> = ToadieResult.Ok(previewOf())
    private var summary: ToadieResult<SummaryResponse> = ToadieResult.Ok(summaryOf())
    private var records: ToadieResult<RecordsPage> = ToadieResult.Ok(pageOf(emptyList()))

    /** The priority of every summary call the stub client saw. */
    private val summaryPriorities = mutableListOf<ToadiePriority>()

    private val gatewayClient =
        object : ToadieClient {
            override suspend fun preview(query: String, sampleSize: Int, priority: ToadiePriority) = preview
            override suspend fun putRule(document: RuleDocument, priority: ToadiePriority): ToadieResult<RuleResponse> = error("not used")
            override suspend fun putWaivers(key: String, document: WaiverSetDocument, priority: ToadiePriority):
                ToadieResult<WaiversResponse> = error("not used")
            override suspend fun getSummary(key: String, priority: ToadiePriority): ToadieResult<SummaryResponse> {
                summaryPriorities += priority
                return summary
            }
            override suspend fun getRecords(
                key: String,
                status: String?,
                team: String?,
                page: Int,
                pageSize: Int,
                priority: ToadiePriority,
            ) = records
        }

    private val gateway = ToadieConformanceGateway(gatewayClient, enabled = true)

    /** The same adapter holding a `TOADIE_BROWSER_URL` (validated and slash-trimmed at boot, as `readToadieConfig` leaves it). */
    private fun linking(origin: String?) = ToadieConformanceGateway(gatewayClient, enabled = true, browserUrl = origin)

    private fun entity(n: Int = 1, identifier: String = "svc-$n") = EntitySample(n.toLong(), "service", identifier, "Title $n", "team-$n")

    private fun previewOf(
        diagnostics: List<QueryDiagnostic> = emptyList(),
        total: Int = 5,
        byBlueprint: List<BlueprintCount> = listOf(BlueprintCount("service", 5)),
        byTeam: List<TeamCount> = listOf(TeamCount("a", 5)),
        undetermined: Int = 0,
        sample: List<EntitySample> = emptyList(),
    ) = PreviewResponse(diagnostics, total, byBlueprint, byTeam, undetermined, sample, 1L)

    private fun summaryOf(
        key: String = "ADR-0042",
        total: Int = 3,
        byStatus: Map<String, Int> = mapOf("COMPLIANT" to 3),
        byTeam: List<TeamSummary> = emptyList(),
        undetermined: Int = 0,
    ) = SummaryResponse(key, 1, null, null, total, byStatus, byTeam, undetermined)

    private fun row(
        status: String = "COMPLIANT",
        mode: String = "AUTOMATED",
        n: Int = 1,
        latest: LatestResult? = null,
        dueOn: String? = null,
    ) =
        ConformanceRecord(entity(n), status, mode, 5L, latest, null, dueOn, null)

    private fun pageOf(items: List<ConformanceRecord>, page: Int = 1, pageSize: Int = 20, total: Long = items.size.toLong()) =
        RecordsPage(items, page, pageSize, total)

    private fun <T> ConformanceAnswer<T>.value(): T = assertIs<ConformanceAnswer.Ok<T>>(this).value

    private fun ConformanceAnswer<*>.assertMalformed(why: String) {
        assertEquals(ConformanceAnswer.Unavailable(ConformanceFailure.MALFORMED_RESPONSE), this, why)
    }

    // --- the preview ---

    @Test
    fun `a preview shows at most the sample asked for, and at most 50 diagnostics`() = runBlocking {
        preview = ToadieResult.Ok(previewOf(sample = List(50) { entity(it) }, diagnostics = List(80) { QueryDiagnostic("E_$it") }))
        val answer = gateway.preview("q", 20).value()
        assertEquals(20, answer.sample.size)
        assertEquals(50, answer.diagnostics.size)
        assertEquals(0, gateway.preview("q", 0).value().sample.size)
    }

    @Test
    fun `a diagnostic code that is not a token reads UNKNOWN, its texts are cut at 500, a position under 1 is dropped`() = runBlocking {
        val codes = listOf("SYNTAX_ERROR", "lower", "HAS SPACE", "", "<script>", "A".repeat(65), "A".repeat(64))
        preview = ToadieResult.Ok(
            previewOf(
                diagnostics = codes.map { QueryDiagnostic(it, "m".repeat(900), 0, -3, 2, 7, "s".repeat(501)) },
            ),
        )
        val shown = gateway.preview("q", 1).value().diagnostics
        assertEquals(listOf("SYNTAX_ERROR", "UNKNOWN", "UNKNOWN", "UNKNOWN", "UNKNOWN", "UNKNOWN", "A".repeat(64)), shown.map { it.code })
        assertTrue(shown.all { it.message?.length == 500 && it.suggestion?.length == 500 })
        assertTrue(shown.all { it.line == null && it.column == null && it.endLine == 2 && it.endColumn == 7 })
    }

    @Test
    fun `the teams and blueprints keep the 100 largest, biggest first, and every name is cut at 300 characters`() = runBlocking {
        preview = ToadieResult.Ok(
            previewOf(
                byTeam = List(150) { TeamCount("t$it".padEnd(400, 'x'), it) },
                byBlueprint = List(120) { BlueprintCount("b$it", it) },
                sample = listOf(
                    entity(identifier = "i".repeat(500)).copy(title = "t".repeat(500), team = "m".repeat(500), blueprint = "b".repeat(500)),
                ),
            ),
        )
        val answer = gateway.preview("q", 20).value()
        assertEquals((149 downTo 50).toList(), answer.byTeam.map { it.count })
        assertEquals((119 downTo 20).toList(), answer.byBlueprint.map { it.count })
        assertTrue(answer.byTeam.all { it.team?.length == 300 })
        val shown = answer.sample.single()
        assertEquals(listOf(300, 300, 300, 300), listOf(shown.identifier, shown.title, shown.team, shown.blueprint).map { it?.length })
    }

    @Test
    fun `a negative count anywhere in a preview is MALFORMED_RESPONSE`() = runBlocking {
        for ((name, bad) in mapOf(
            "total" to previewOf(total = -1),
            "undetermined" to previewOf(undetermined = -1),
            "a blueprint count" to previewOf(byBlueprint = listOf(BlueprintCount("s", -1))),
            "a team count" to previewOf(byTeam = listOf(TeamCount("t", -1))),
        )) {
            preview = ToadieResult.Ok(bad)
            gateway.preview("q", 1).assertMalformed(name)
        }
    }

    // --- the summary ---

    @Test
    fun `a summary of another rule is MALFORMED_RESPONSE, and so is a negative count`() = runBlocking {
        summary = ToadieResult.Ok(summaryOf(key = "ADR-0007"))
        gateway.summary("ADR-0042").assertMalformed("another rule's key")
        for ((name, bad) in mapOf(
            "total" to summaryOf(total = -1),
            "undetermined" to summaryOf(undetermined = -5),
            "a status" to summaryOf(byStatus = mapOf("STALE" to -1)),
            "a team total" to summaryOf(byTeam = listOf(TeamSummary("t", -1, emptyMap()))),
            "a team status" to summaryOf(byTeam = listOf(TeamSummary("t", 1, mapOf("STALE" to -1)))),
        )) {
            summary = ToadieResult.Ok(bad)
            gateway.summary("ADR-0042").assertMalformed(name)
        }
    }

    @Test
    fun `a summary keeps the seven statuses, the 100 teams with most assets, and nothing it does not know`() = runBlocking {
        summary = ToadieResult.Ok(
            summaryOf(
                byStatus = mapOf("STALE" to 2, "BOGUS" to 9),
                byTeam = List(150) { TeamSummary("t$it", it, mapOf("STALE" to it, "BOGUS" to 1)) },
            ),
        )
        val answer = gateway.summary("ADR-0042").value()!!
        assertEquals(
            listOf("COMPLIANT", "NON_COMPLIANT", "ADOPTING", "EXEMPT", "NOT_APPLICABLE", "UNKNOWN", "STALE"),
            answer.byStatus.keys.toList(),
        )
        assertEquals(2, answer.byStatus.getValue("STALE"))
        assertEquals((149 downTo 50).toList(), answer.byTeam.map { it.total })
        assertTrue(answer.byTeam.all { it.byStatus.keys == setOf("STALE") })
    }

    @Test
    fun `a summary read for the report pass is BACKGROUND at the client, a person's read is INTERACTIVE`() = runBlocking {
        gateway.summary("ADR-0042", background = true).value()
        gateway.summary("ADR-0042", background = false).value()
        gateway.summary("ADR-0042").value()
        assertEquals(listOf(ToadiePriority.BACKGROUND, ToadiePriority.INTERACTIVE, ToadiePriority.INTERACTIVE), summaryPriorities)
    }

    @Test
    fun `Toadie's 404 on a summary or a page is the never-pushed answer`() = runBlocking {
        summary = ToadieResult.Failed(ToadieFailure.NOT_FOUND)
        records = ToadieResult.Failed(ToadieFailure.NOT_FOUND)
        assertNull(gateway.summary("ADR-0042").value())
        assertNull(gateway.records("ADR-0042", null, null, 1, 20).value())
    }

    // --- the records ---

    @Test
    fun `a page has at most pageSize rows and OUR page and pageSize, whatever Toadie echoes`() = runBlocking {
        records = ToadieResult.Ok(pageOf(List(500) { row(n = it) }, page = 9, pageSize = 500, total = 12_345))
        val answer = gateway.records("ADR-0042", null, null, 3, 20).value()!!
        assertEquals(20, answer.items.size)
        assertEquals(3, answer.page)
        assertEquals(20, answer.pageSize)
        assertEquals(12_345L, answer.total)
    }

    @Test
    fun `a negative total, a status or a mode that is not ours is MALFORMED_RESPONSE`() = runBlocking {
        for ((name, bad) in mapOf(
            "a negative total" to pageOf(listOf(row()), total = -1),
            "an unknown status" to pageOf(listOf(row(status = "ON_FIRE"))),
            "a lower-case status" to pageOf(listOf(row(status = "compliant"))),
            "an unknown mode" to pageOf(listOf(row(mode = "TELEPATHY"))),
        )) {
            records = ToadieResult.Ok(bad)
            gateway.records("ADR-0042", null, null, 1, 20).assertMalformed(name)
        }
    }

    @Test
    fun `a NOT_APPLICABLE row passes with its status, its verdict and its freshness (A-CR-1)`() = runBlocking {
        val fixture = ToadieJson.decodeFromString(RecordsPage.serializer(), ConformanceContract.text("records-page-not-applicable.json"))
        records = ToadieResult.Ok(fixture)
        val item = gateway.records("ADR-0042", "NOT_APPLICABLE", null, 1, 20).value()!!.items.single()
        assertEquals("NOT_APPLICABLE", item.status)
        assertEquals("NOT_APPLICABLE", item.latest?.verdict)
        assertEquals(fixture.items.single().freshUntil, item.freshUntil)
        assertNull(item.waiver)
    }

    @Test
    fun `a row past the page is not looked at, a long string is cut, a day that is not a day is dropped`() = runBlocking {
        records = ToadieResult.Ok(
            pageOf(
                listOf(
                    row(latest = LatestResult("v".repeat(900), 1, "https://ci.example.com/1", "r".repeat(900)), dueOn = "2027-01-02"),
                    row(n = 2, dueOn = "soon"),
                    row(n = 3, status = "ON_FIRE"), // beyond pageSize 2: cut before it is judged
                ),
            ),
        )
        val items = gateway.records("ADR-0042", null, null, 1, 2).value()!!.items
        assertEquals(2, items.size)
        assertEquals(listOf(300, 300), listOf(items[0].latest?.verdict?.length, items[0].latest?.reporter?.length))
        assertEquals(listOf("2027-01-02", null), items.map { it.dueOn })
    }

    @Test
    fun `a waiver is kept only as an object, cut to its id and its day - Toadie's reason, approver and link never pass`() = runBlocking {
        val page = ToadieJson.decodeFromString(RecordsPage.serializer(), ConformanceContract.text("records-page-exempt.json"))
        val fixtureRow = page.items.single()
        records = ToadieResult.Ok(
            pageOf(
                listOf(
                    fixtureRow, // T-CR-6: the whole 6.5 waiver without its entity
                    row(n = 2).copy(waiver = JsonObject(mapOf("reason" to JsonPrimitive("legacy")))),
                    row(n = 3).copy(waiver = JsonPrimitive("text")),
                    row(n = 4).copy(waiver = JsonObject(mapOf("waiverId" to JsonPrimitive("5"), "until" to JsonPrimitive("soon")))),
                    row(n = 5).copy(waiver = JsonObject(mapOf("waiverId" to JsonPrimitive(0), "until" to JsonPrimitive("2027-02-30")))),
                    row(n = 6).copy(
                        waiver = JsonObject(mapOf("waiverId" to JsonPrimitive(2_147_483_648L), "until" to JsonPrimitive("2027-06-30"))),
                    ),
                    row(n = 7).copy(
                        waiver = JsonObject(mapOf("waiverId" to JsonPrimitive(2_147_483_647L), "until" to JsonPrimitive("2027-13-01"))),
                    ),
                    row(n = 8).copy(waiver = JsonObject(mapOf("waiverId" to JsonPrimitive(1), "until" to JsonPrimitive("2028-02-29")))),
                ),
            ),
        )
        val kept = gateway.records("ADR-0042", null, null, 1, 20).value()!!.items.map { it.waiver }
        assertEquals(JsonObject(mapOf("waiverId" to JsonPrimitive(5), "until" to JsonPrimitive("2027-06-30"))), kept[0])
        assertNull(kept[1], "an object without either member is none, never {}")
        assertNull(kept[2], "anything but an object is none")
        assertNull(kept[3], "a waiverId that is a string, an until that is no day: dropped, and with nothing left it is none")
        assertNull(kept[4], "a waiverId of 0 and a day that does not exist: none")
        assertEquals(JsonObject(mapOf("until" to JsonPrimitive("2027-06-30"))), kept[5], "a waiverId above 2^31-1 is dropped, the day kept")
        assertEquals(JsonObject(mapOf("waiverId" to JsonPrimitive(2_147_483_647L))), kept[6], "2^31-1 is kept, a month 13 is not a day")
        assertEquals(
            JsonObject(mapOf("waiverId" to JsonPrimitive(1), "until" to JsonPrimitive("2028-02-29"))), kept[7], "a leap day is a real day",
        )
        val text = kept.joinToString()
        assertTrue("Ada Lovelace" !in text && "billing-v2" !in text && "hammurabi.example.com" !in text, text)
    }

    @Test
    fun `an evidence address is kept only when it is a plain https address with a DNS host - the whole matrix`() {
        val kept = listOf(
            "https://ci.example.com/runs/991", "HTTPS://CI.EXAMPLE.COM/x", "https://ci.example.com:8443/a?b=c#d",
            "https://a-b.c-d.example.co.uk/x@y",
        )
        for (url in kept) assertEquals(url, webAddress(url)?.url, url)
        assertEquals("ci.example.com", webAddress("HTTPS://CI.Example.COM:8443/x")?.host, "the host is lower-cased, without the port")
        val dropped = listOf(
            null, "", " ", " https://ci.example.com/1", "https://ci.example.com/1 ", "https://ci.example.com/\u0007",
            "https://ci.example.com/\n", "javascript:alert(1)", "JAVASCRIPT:alert(1)", "vbscript:msgbox(1)", "data:text/html,x",
            "file:///etc/passwd", "ftp://ci.example.com/1", "http://ci.example.com/1",
            "//ci.example.com/1", "/runs/1", "runs/1", "https:///nohost", "https:opaque", "https://user@ci.example.com/1",
            "https://user:pw@ci.example.com/1", "https://@ci.example.com/1", "https://", "mailto:a@b.c",
            "https://192.0.2.7/run", "https://[2001:db8::1]/run", "https://[::1]/run", "https://2130706433/run", "https://0x7f.0.0.1/run",
            "https://localhost/run", "https://ci/run", "https://ci.example.com./run", "https://ci_x.example.com/run",
            "https://-a.example.com/run",
            "https://" + "a".repeat(64) + ".example.com/run", "https://" + "a.".repeat(130) + "com/run",
            "https://ci.example.com/caf\u00e9", "https://m\u00fcnchen.example/run", "https://xn--mnchen-3ya.example/\u212A",
            "https://ci.example.com/" + "p".repeat(1990), "https://ci.example.com\\@evil.example/",
        )
        for (url in dropped) assertNull(webAddress(url), "$url")
        val head = "https://ci.example.com/"
        val atLimit = head + "p".repeat(2000 - head.length)
        assertEquals(2000, atLimit.length)
        assertEquals(atLimit, webAddress(atLimit)?.url, "2000 characters")
        assertNull(webAddress(atLimit + "p"), "2001 characters")
    }

    @Test
    fun `http is an evidence address in development only`() {
        assertNull(webAddress("http://ci.example.com/1"))
        assertEquals("http://ci.example.com/1", webAddress("http://ci.example.com/1", developmentMode = true)?.url)
        assertEquals("https://ci.example.com/1", webAddress("https://ci.example.com/1", developmentMode = true)?.url)
        assertNull(webAddress("http://192.0.2.7/1", developmentMode = true), "development takes http, never an IP literal")
        assertNull(webAddress("http://localhost/1", developmentMode = true), "nor a single-label name")
    }

    @Test
    fun `evidence is bounded inside a record too - the row keeps everything else, and only a listed host is a link`() = runBlocking {
        records = ToadieResult.Ok(
            pageOf(
                listOf(
                    row(latest = LatestResult("PASS", 7, "javascript:alert(1)", "ci")),
                    row(n = 2, latest = LatestResult("PASS", 7, "https://ci.example.com/1", null)),
                    row(n = 3, latest = LatestResult("PASS", 7, "https://runs.example.org/2", null)),
                    row(n = 4, latest = LatestResult("PASS", 7, "http://ci.example.com/3", null)),
                ),
            ),
        )
        suspend fun items(gateway: ToadieConformanceGateway) = gateway.records("ADR-0042", null, null, 1, 20).value()!!.items
        val listed = ToadieConformanceGateway(
            gatewayClient, enabled = true, evidenceHosts = EvidenceHosts.parse("ci.example.com,*.example.org", "k"),
        )
        val found = items(listed)
        assertEquals(listOf(null, "https://ci.example.com/1", "https://runs.example.org/2", null), found.map { it.latest?.evidenceUrl })
        assertEquals(listOf(null, "ci.example.com", "runs.example.org", null), found.map { it.latest?.evidenceHost })
        assertEquals(listOf("ci", null, null, null), found.map { it.latest?.reporter })
        // Unset (the default) is no link at all, but the host of an acceptable address still shows.
        val unset = items(gateway)
        assertEquals(listOf(null, null, null, null), unset.map { it.latest?.evidenceUrl })
        assertEquals(listOf(null, "ci.example.com", "runs.example.org", null), unset.map { it.latest?.evidenceHost })
        // Development accepts http, and a listed http host is then a link.
        val devHosts = EvidenceHosts.parse("ci.example.com", "k")
        val dev = items(ToadieConformanceGateway(gatewayClient, true, null, devHosts, developmentMode = true))
        assertEquals(listOf(null, "https://ci.example.com/1", null, "http://ci.example.com/3"), dev.map { it.latest?.evidenceUrl })
    }

    @Test
    fun `a rule link needs an origin and one of OUR ADR keys, and the key is never Toadie's echo`() {
        val linked = linking("https://toadie.example.com:8443")
        assertEquals("https://toadie.example.com:8443/ontology/conformance/ADR-0042", linked.ruleUrl("ADR-0042"))
        assertEquals("https://toadie.example.com:8443/ontology/conformance/ADR-12345", linked.ruleUrl("ADR-12345"))
        assertNull(gateway.ruleUrl("ADR-0042"), "no origin, no link")
        assertNull(linking(null).ruleUrl("ADR-0042"))
        val notOurs = listOf(
            "", "ADR-1", "ADR-042", "adr-0042", "ADR-0042/../x", "ADR-0042?x=1", "ADR-0042#f", "ADR-0042 ", " ADR-0042", "ADR-0042\n",
            "ADR-00a2", "ADR-\u0664\u0662\u0660\u0660", "/ADR-0042", "../ADR-0042", "ADR-0042%2F", "https://evil.example.com/ADR-0042",
            "ADR-",
        )
        for (key in notOurs) assertNull(linked.ruleUrl(key), "not an ADR key: '$key'")
    }

    @Test
    fun `an entity link is the origin, the numeric id and edit - none for a non-positive id, nor without an origin`() = runBlocking {
        val linked = linking("https://toadie.example.com")
        records = ToadieResult.Ok(pageOf(listOf(-5, 0, 1, 311, Int.MAX_VALUE).map { row(n = it) }))
        val urls = linked.records("ADR-0042", null, null, 1, 20).value()!!.items.map { it.entityUrl }
        val base = "https://toadie.example.com/entities"
        assertEquals(listOf(null, null, "$base/1/edit", "$base/311/edit", "$base/2147483647/edit"), urls)
        assertEquals(List(5) { null }, gateway.records("ADR-0042", null, null, 1, 20).value()!!.items.map { it.entityUrl })
        val huge = row().copy(entity = EntitySample(Long.MAX_VALUE, "service", "x", null, null))
        records = ToadieResult.Ok(pageOf(listOf(huge)))
        val last = linked.records("ADR-0042", null, null, 1, 20).value()!!.items.single()
        assertEquals("https://toadie.example.com/entities/9223372036854775807/edit", last.entityUrl)
    }

    @Test
    fun `a link is built from the configured origin only - nothing in Toadie's answer reaches it`() = runBlocking {
        val hostile = row(latest = LatestResult("PASS", 7, "https://evil.example.com/steal", "https://evil.example.com"))
        records = ToadieResult.Ok(pageOf(listOf(hostile.copy(entity = EntitySample(9, "https://evil.example.com", "//evil", "x", "y")))))
        val item = linking("https://toadie.example.com").records("ADR-0042", null, null, 1, 20).value()!!.items.single()
        assertEquals("https://toadie.example.com/entities/9/edit", item.entityUrl)
        assertEquals(null, item.latest?.evidenceUrl, "and Toadie's evidence address is not a link either, without a listed host")
    }

    @Test
    fun `a failure keeps its code and Toadie's own Retry-After`() = runBlocking {
        preview = ToadieResult.Failed(ToadieFailure.RATE_LIMITED, 7)
        assertEquals(ConformanceAnswer.Unavailable(ConformanceFailure.RATE_LIMITED, 7), gateway.preview("q", 1))
        summary = ToadieResult.Failed(ToadieFailure.UNAUTHORIZED)
        assertEquals(ConformanceAnswer.Unavailable(ConformanceFailure.UNAUTHORIZED), gateway.summary("ADR-0042"))
    }
}
