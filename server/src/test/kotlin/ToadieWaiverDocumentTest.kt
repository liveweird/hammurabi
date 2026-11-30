package ch.nokillswit

import ch.nokillswit.toadie.EntityIdentity
import ch.nokillswit.toadie.ToadieJson
import ch.nokillswit.toadie.WaiverBuild
import ch.nokillswit.toadie.WaiverInput
import ch.nokillswit.toadie.WaiverRow
import ch.nokillswit.toadie.WaiverSetDocument
import ch.nokillswit.toadie.buildWaiverSet
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The 6.5 document of one ADR's waiver set (`toadie/ToadieWaiverDocument.kt`, `ADR-CONFORMANCE-DESIGN.md` 6.5): what is sent, what
 * is nothing owed, what must wait for the rule and what is refused BEFORE sending because Toadie would answer `400` or `413` for good.
 * Pure: no database and no Toadie.
 */
class ToadieWaiverDocumentTest {
    private val today = LocalDate.parse("2027-01-15")
    private val appUrl = "https://hammurabi.example.com"

    private fun row(
        id: Long = 5,
        asset: String = "legacy-billing",
        until: String = "2027-06-30",
        reason: String = "Replaced by billing-v2 in Q2",
        approvedBy: String? = "Ada Lovelace",
        blueprint: String = "service",
    ) = WaiverRow(id, "$blueprint $asset".lowercase(), blueprint, asset, until, reason, approvedBy)

    private fun input(
        waivers: List<WaiverRow> = listOf(row()),
        revision: Long = 12,
        delivered: Boolean = true,
        active: Boolean = true,
        adrId: Long = 42,
        key: String = "ADR-0042",
    ) = WaiverInput(adrId, key, revision, delivered, active, waivers)

    private fun ready(input: WaiverInput, url: String = appUrl): WaiverSetDocument =
        assertIs<WaiverBuild.Ready>(buildWaiverSet(input, url, today)).document

    private fun unbuildable(input: WaiverInput, url: String = appUrl): String =
        assertIs<WaiverBuild.Unbuildable>(buildWaiverSet(input, url, today)).reason

    @Test
    fun `the contract's example is built JSON-equal to waivers json, in the fixture's field order`() {
        val document = ready(input())
        val fixture = ConformanceContract.text("waivers.json")
        assertEquals(Json.parseToJsonElement(fixture), ToadieJson.encodeToJsonElement(WaiverSetDocument.serializer(), document))
        val wire = Json.parseToJsonElement(ToadieJson.encodeToString(WaiverSetDocument.serializer(), document)).jsonObject
        assertEquals(listOf("revision", "waivers"), wire.keys.toList())
        assertEquals(
            listOf("waiverId", "entity", "until", "reason", "approvedBy", "url"),
            wire.getValue("waivers").jsonArray.single().jsonObject.keys.toList(),
        )
        assertEquals(EntityIdentity("service", "legacy-billing"), document.waivers.single().entity)
        assertEquals("https://hammurabi.example.com/adrs/42/waivers/5", document.waivers.single().url)
    }

    @Test
    fun `nothing is owed at revision 0, and the rule goes first while Toadie has not acknowledged it`() {
        assertEquals(WaiverBuild.NotOwed, buildWaiverSet(input(revision = 0), appUrl, today))
        assertEquals(WaiverBuild.NotOwed, buildWaiverSet(input(revision = 0, delivered = false), appUrl, today), "revision first")
        assertEquals(WaiverBuild.RulePending, buildWaiverSet(input(delivered = false), appUrl, today))
        val closed = input(delivered = false, active = false, waivers = emptyList())
        assertEquals(WaiverBuild.RulePending, buildWaiverSet(closed, appUrl, today))
    }

    @Test
    fun `an ADR that is not live and ACTIVE sends the empty set at its revision`() {
        val closed = ready(input(active = false, revision = 13))
        assertEquals(WaiverSetDocument(13, emptyList()), closed)
        val rows = input(active = false, waivers = listOf(row(), row(id = 6, asset = "other")))
        assertEquals(emptyList(), ready(rows).waivers, "whatever the source holds, an ended ADR sends []")
        assertEquals("""{"revision":12,"waivers":[]}""", ToadieJson.encodeToString(WaiverSetDocument.serializer(), ready(rows)))
    }

    @Test
    fun `a day that has ended is left out and today is still in force`() {
        val set = ready(
            input(waivers = listOf(row(1, "gone", until = "2027-01-14"), row(2, "today", until = "2027-01-15"), row(3, "later"))),
        )
        assertEquals(listOf(2L, 3L), set.waivers.map { it.waiverId })
    }

    @Test
    fun `one waiver per asset - a lapsed approval beside a new one of the same asset leaves the newer, whatever the spelling`() {
        val set = ready(
            input(
                waivers = listOf(
                    row(4, "Legacy-Billing", until = "2027-01-10"),
                    row(9, "legacy-billing", until = "2027-03-01"),
                    row(7, "legacy-billing", until = "2027-02-01"),
                    row(8, "other-service"),
                ),
            ),
        )
        assertEquals(listOf(8L, 9L), set.waivers.map { it.waiverId }, "the lapsed one is gone, the highest id wins, the set is by id")
        assertEquals(1, set.waivers.count { it.entity.identifier.equals("legacy-billing", ignoreCase = true) })
    }

    @Test
    fun `the cap is 1000 waivers - 1001 is unbuildable and is never cut`() {
        val thousand = List(1000) { row(it + 1L, "asset-$it") }
        assertEquals(1000, ready(input(waivers = thousand)).waivers.size)
        assertEquals("COUNT", unbuildable(input(waivers = thousand + row(1001, "asset-1000"))))
        val duplicates = List(1500) { row(it + 1L, "asset-${it % 900}") }
        assertEquals(900, ready(input(waivers = duplicates)).waivers.size, "the cap counts the set, after the one-per-asset pick")
    }

    @Test
    fun `the body is at most 4 MiB of UTF-8 - 1000 waivers with 2000-unit reasons of 3-byte letters are unbuildable`() {
        val ascii = List(1000) { row(it + 1L, "asset-$it", reason = "a".repeat(2000)) }
        assertEquals(1000, ready(input(waivers = ascii)).waivers.size, "about 2.4 MB fits")
        val wide = List(1000) { row(it + 1L, "asset-$it", reason = cp(0x20AC).repeat(2000)) }
        assertEquals("SIZE", unbuildable(input(waivers = wide)))
        assertTrue(
            ToadieJson.encodeToString(WaiverSetDocument.serializer(), WaiverSetDocument(1, wide.map { entryOf(it) })).toByteArray().size >
                4 * 1024 * 1024,
        )
    }

    /** A string of the given code points: the source never holds a hidden or unpaired character itself. */
    private fun cp(vararg codePoints: Int) = String(codePoints, 0, codePoints.size)

    private fun entryOf(row: WaiverRow) = ready(input(waivers = listOf(row))).waivers.single()

    @Test
    fun `every field Toadie bounds is checked here first`() {
        val bad = mapOf(
            "waiverId 0" to row(0),
            "waiverId over 2^31-1" to row(Int.MAX_VALUE + 1L),
            "blueprint" to row(blueprint = "bad blueprint"),
            "identifier" to row(asset = ".."),
            "identifier too long" to row(asset = "a".repeat(201)),
            "until is not a real day" to row(until = "2027-02-30"),
            "until is not a day at all" to row(until = "soon"),
            "empty reason" to row(reason = "  "),
            "reason 2001 units" to row(reason = "r".repeat(2001)),
            "reason with a line break" to row(reason = "two\nlines"),
            "reason with a control character" to row(reason = "bell\u0007"),
            "reason with a hidden direction mark" to row(reason = "evil" + cp(0x202E) + "gnp"),
            "reason with the Arabic letter mark" to row(reason = "mark" + cp(0x61C) + "text"),
            "reason with the left-to-right mark" to row(reason = "mark" + cp(0x200E) + "text"),
            "reason with the right-to-left mark" to row(reason = "mark" + cp(0x200F) + "text"),
        )
        for ((name, waiver) in bad) assertEquals("WAIVER", unbuildable(input(waivers = listOf(waiver))), name)
        val limits = listOf(row(Int.MAX_VALUE.toLong(), "ok", reason = "r".repeat(2000)), row(1, "a".repeat(200)))
        assertEquals(2, ready(input(waivers = limits)).waivers.size, "the bounds themselves are fine")
        assertEquals("IDENTITY", unbuildable(input(key = "ADR-12")))
        assertEquals("IDENTITY", unbuildable(input(adrId = 0)))
    }

    @Test
    fun `a non-BMP letter, a backslash and an apostrophe in the identifier and a reason of non-ASCII letters go through unchanged`() {
        val identifier = "svc-" + cp(0x1D49C) + "\\it's"
        val sentence = "Za" + cp(0x17C, 0xF3, 0x142, 0x107) + " g" + cp(0x119, 0x15B, 0x6C, 0x105) + " " + cp(0x1F600)
        val reason = sentence.repeat(133) // 1995 units, whole pairs
        val entry = ready(input(waivers = listOf(row(asset = identifier, reason = reason)))).waivers.single()
        assertEquals(identifier, entry.entity.identifier)
        assertEquals(reason, entry.reason)
    }

    @Test
    fun `the link is the app URL plus the ADR and the waiver, and a URL that cannot fit is unbuildable`() {
        assertEquals("https://h.example/adrs/42/waivers/5", ready(input(), "https://h.example/").waivers.single().url)
        val longest = "https://" + "h".repeat(2000 - "https://".length - "/adrs/42/waivers/5".length)
        assertEquals(2000, ready(input(), longest).waivers.single().url.length)
        assertEquals("WAIVER", unbuildable(input(), longest + "h"))
    }

    @Test
    fun `the approver is a display name - 1 to 50 units, one clean line, cut safely and never empty`() {
        fun name(raw: String?) = ready(input(waivers = listOf(row(approvedBy = raw)))).waivers.single().approvedBy
        assertEquals("Ada Lovelace", name("  Ada Lovelace  "))
        assertEquals("Ada Lovelace", name("Ada Love\u0000lace" + cp(0x202E)))
        assertEquals("AdaLovelace", name("Ada\n\u0007Love" + cp(0x2028) + "lace"), "control and hidden characters are dropped, not spaced")
        assertEquals("x".repeat(50), name("x".repeat(80)))
        val pairs = "a" + cp(0x1F600).repeat(30)
        val cut = name(pairs)
        assertEquals(49, cut.length, "49 units: the pair that would straddle unit 50 is dropped whole")
        assertTrue(cut.last().isLowSurrogate() && !cut.last().isHighSurrogate(), "ends on a whole pair")
        assertEquals("Ada", name("Ada" + " ".repeat(60) + "Lovelace"), "trimmed again after the cut")
        assertEquals("Approver", name(null))
        assertEquals("Approver", name("   "))
        assertEquals("Approver", name(cp(0x202E) + "\u0007"))
        val marked = "Ada" + cp(0x61C) + cp(0x200E) + "Love" + cp(0x200F) + "lace"
        assertEquals("AdaLovelace", name(marked), "Toadie's three bidirectional marks go too")
        assertEquals("Approver", name(cp(0x61C, 0x200E, 0x200F)))
    }

    @Test
    fun `a row, an entry and a document print ids and counts only - never a reason, a name, an asset or a link`() {
        val secret = row(7, asset = "asset-marker", reason = "reason-marker", approvedBy = "name-marker")
        val document = ready(input(waivers = listOf(secret)))
        val ready = WaiverBuild.Ready("ADR-0042", document)
        val things = listOf(secret, document.waivers.single(), document, input(waivers = listOf(secret)), ready)
        val printed = things.joinToString(" ") { it.toString() }
        val markers = listOf("asset-marker", "reason-marker", "name-marker", "hammurabi.example.com")
        assertEquals(emptyList(), markers.filter { it in printed }, printed)
        assertTrue("waiverId=7" in printed && "waivers=1" in printed && "revision=12" in printed, printed)
    }
}
