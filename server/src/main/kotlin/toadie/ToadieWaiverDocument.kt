package ch.nokillswit.toadie

import ch.nokillswit.infra.validation.isBidiControl
import ch.nokillswit.infra.validation.isBidiMark
import ch.nokillswit.infra.validation.isHiddenFormatting
import ch.nokillswit.infra.validation.isValidEntityBlueprint
import ch.nokillswit.infra.validation.isValidEntityIdentifier
import io.ktor.util.AttributeKey
import java.time.LocalDate
import java.time.format.DateTimeParseException

/**
 * One approved waiver as the source read it (`adr_waivers`): the asset, the LAST exempt day, the requester's reason and the display name
 * of whoever approved it. [entityKey] is the case-insensitive asset key the write computed (`waiverEntityKey`), the unit of "one waiver
 * per asset". [approvedBy] is null only for a row without a decider (impossible for an approval, tolerated).
 */
data class WaiverRow(
    val waiverId: Long,
    val entityKey: String,
    val blueprint: String,
    val identifier: String,
    val until: String,
    val reason: String,
    val approvedBy: String?,
) {
    /** Ids only: a reason, a name and an asset never reach a log line through a string template or an assertion message. */
    override fun toString() = "WaiverRow(waiverId=$waiverId)"
}

/**
 * The plain facts of one ADR a waiver push is built from, read in ONE snapshot (`infra/db/ToadieRuleSource.kt`'s adapter over
 * `adrs/AdrWaiverReader`): the set's [revision] (`adrs.waiver_revision`), whether Toadie ACKNOWLEDGED the rule ([ruleDelivered]: until it
 * did, a waiver push would be a `404`), whether the ADR is live and `ACTIVE` ([active]: otherwise the set is `[]`) and the approved
 * [waivers] ending today or later (empty unless [active]). `adrs/` owns the ADR and `toadie/` may not name it (`PackageBoundaryTest`).
 */
data class WaiverInput(
    val adrId: Long,
    /** `ADR-0042`. */
    val key: String,
    val revision: Long,
    val ruleDelivered: Boolean,
    val active: Boolean,
    val waivers: List<WaiverRow>,
) {
    /** Ids and a count only, like [WaiverRow]. */
    override fun toString() = "WaiverInput(adrId=$adrId, key=$key, revision=$revision, waivers=${waivers.size})"
}

/** What the push of one ADR's waiver set comes to: a document to send, nothing owed, a rule that must go first, or an unbuildable set. */
sealed interface WaiverBuild {
    data class Ready(val key: String, val document: WaiverSetDocument) : WaiverBuild

    /** The ADR never held a set (`waiver_revision` 0): Toadie must hear nothing. */
    data object NotOwed : WaiverBuild

    /** Toadie has not acknowledged the rule yet, so it has no row to hold waivers under (its `404`): the rule goes first. */
    data object RulePending : WaiverBuild

    /** The set breaks a bound Toadie answers `400` or `413` to; [reason] is a fixed token (never a value from a row). */
    data class Unbuildable(val reason: String) : WaiverBuild
}

/** Where the sweep reads an ADR's waiver set and lifts its revision; wired in the composition root. */
interface WaiverSource {
    /** ADR [adrId]'s set as of ONE snapshot, a soft-deleted ADR included; [today] is the sweep clock's UTC day. Null: no such row. */
    suspend fun load(adrId: Long, today: LocalDate): WaiverInput?

    /**
     * Toadie holds this ADR's set at revision [acknowledged], above ours (its history is not ours: a restore): lifts our revision past it
     * and owes the set again, due at [now] (the sweep's own clock), in one transaction under the ADR row, so the next push wins. The
     * owed row keeps its attempts and is marked [LIFTED] (see [ToadieWaiverPush]: one lift per owed set).
     */
    suspend fun lift(adrId: Long, acknowledged: Long, now: Long)
}

/** Published by the composition root (`configureDatabase`) for the sweep. */
val WaiverSourceKey = AttributeKey<WaiverSource>("ToadieWaiverSource")

/** 6.5: at most this many waivers in one push (a set over it is unbuildable, never cut). */
internal const val MAX_WAIVERS = 1000

/** T-CR-7: the request body is at most 4 MiB (`413`); a set that encodes larger is unbuildable. */
internal const val MAX_WAIVER_BODY_BYTES = 4 * 1024 * 1024

private const val MAX_WAIVER_ID = Int.MAX_VALUE.toLong()
private const val MAX_REASON_LENGTH = 2000
private const val MAX_APPROVER_LENGTH = 50
private const val APPROVER_FALLBACK = "Approver"
private val RULE_KEY = Regex("^ADR-\\d{4,}$")
private val ISO_DAY = Regex("""^\d{4}-\d{2}-\d{2}$""")

/**
 * Builds the 6.5 document from the CURRENT [input] (contract 6.5); [appUrl] is the validated `mail.appUrl` origin and
 * [today] the UTC day of the sweep's clock. The set is `[]` unless the ADR is live and `ACTIVE`; otherwise every approved waiver ending
 * [today] or later, ONE per asset (a lapsed approval the expiry sweep has not yet marked can sit beside a new approval of the same asset:
 * the newest id wins). The bounds are Toadie's validation of the push (a `400` is permanent for the whole ADR), checked here so nothing
 * is sent that is certain to fail: the key shape, `waiverId` 1 to 2^31-1, the asset in the identity grammar, `until` a real day, the
 * reason 1 to 2000 UTF-16 units on one line free of control and hidden direction characters (the three bidirectional marks
 * included), `approvedBy` 1 to 50 (see [approverName]),
 * a `url` of at most 2000 characters, at most [MAX_WAIVERS] waivers AND an encoded body of at most [MAX_WAIVER_BODY_BYTES]. A set over
 * either cap is [WaiverBuild.Unbuildable]: it is never truncated, because a silently shorter set would drop an exemption somebody was
 * granted.
 */
fun buildWaiverSet(input: WaiverInput, appUrl: String, today: LocalDate): WaiverBuild {
    if (input.revision < 1) return WaiverBuild.NotOwed
    if (!input.ruleDelivered) return WaiverBuild.RulePending
    val picked = if (input.active) onePerAsset(input.waivers, today) else emptyList()
    val base = "${appUrl.trimEnd('/')}/adrs/${input.adrId}/waivers/"
    val entries = picked.map { entry(it, base) }
    val problem = when {
        input.adrId < 1 || !RULE_KEY.matches(input.key) -> "IDENTITY"
        picked.size > MAX_WAIVERS -> "COUNT"
        entries.any { it == null } -> "WAIVER"
        else -> null
    }
    if (problem != null) return WaiverBuild.Unbuildable(problem)
    val document = WaiverSetDocument(input.revision, entries.filterNotNull())
    if (entries.isNotEmpty() && encodedSize(document) > MAX_WAIVER_BODY_BYTES) return WaiverBuild.Unbuildable("SIZE")
    return WaiverBuild.Ready(input.key, document)
}

/** The bytes the body takes on the wire (the client sends exactly this text, UTF-8). */
private fun encodedSize(document: WaiverSetDocument): Int =
    ToadieJson.encodeToString(WaiverSetDocument.serializer(), document).toByteArray().size

/**
 * The rows still in force on [today] (one ending before it is lapsed: Toadie would ignore it), the highest id per asset key, by id. A row
 * whose `until` is no real day is kept here so that [entry] refuses the whole set instead of silently leaving it out.
 */
private fun onePerAsset(rows: List<WaiverRow>, today: LocalDate): List<WaiverRow> {
    val inForce = rows.filter { row ->
        val day = parseDay(row.until)
        day == null || !day.isBefore(today)
    }
    return inForce.groupBy { it.entityKey }.values.map { sameAsset -> sameAsset.maxBy { it.waiverId } }.sortedBy { it.waiverId }
}

/** One waiver on the wire, or null when it breaks a bound Toadie would refuse. */
private fun entry(row: WaiverRow, urlBase: String): WaiverEntry? {
    val reason = row.reason.trim()
    val url = urlBase + row.waiverId
    val idValid = row.waiverId in 1..MAX_WAIVER_ID && url.length <= MAX_RULE_URL_LENGTH && parseDay(row.until) != null
    val entityValid = isValidEntityBlueprint(row.blueprint) && isValidEntityIdentifier(row.identifier)
    val reasonValid = reason.length in 1..MAX_REASON_LENGTH && reason.none(::refusedByToadie)
    return if (idValid && entityValid && reasonValid) {
        WaiverEntry(row.waiverId, EntityIdentity(row.blueprint, row.identifier), row.until, reason, approverName(row.approvedBy), url)
    } else {
        null
    }
}

/**
 * What Toadie refuses in the reason and the approver's name (its `BIDI_CONTROLS` and `isISOControl`): control characters, the line and
 * paragraph separators and the bidirectional controls, among them the three marks [isHiddenFormatting] leaves out ([isBidiMark]).
 */
private fun refusedByToadie(c: Char): Boolean = c.isISOControl() || isBidiControl(c)

/** A real calendar day in the canonical `YYYY-MM-DD` form, or null (the table only checks the shape). */
private fun parseDay(text: String): LocalDate? = if (!ISO_DAY.matches(text)) null else try {
    LocalDate.parse(text)
} catch (_: DateTimeParseException) {
    null
}

/**
 * The approver's display name as Toadie takes it (6.5: 1 to 50 characters, one line, trimmed, no control or bidirectional characters):
 * those characters are dropped, the rest trimmed, a name longer than 50 UTF-16 units cut there (never inside a surrogate pair) and
 * trimmed again, and a name nothing is left of reads "Approver". A person's name is a label, so cutting it is no loss of meaning;
 * nothing else in a set is ever cut.
 */
internal fun approverName(raw: String?): String {
    val clean = raw.orEmpty().filterNot(::refusedByToadie).trim()
    val cut = if (clean.length > MAX_APPROVER_LENGTH) {
        val end = if (clean[MAX_APPROVER_LENGTH - 1].isHighSurrogate()) MAX_APPROVER_LENGTH - 1 else MAX_APPROVER_LENGTH
        clean.substring(0, end).trimEnd()
    } else {
        clean
    }
    return cut.ifEmpty { APPROVER_FALLBACK }
}
