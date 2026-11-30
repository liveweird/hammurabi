package ch.nokillswit.adrs

import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import java.time.LocalDate

/**
 * Toadie takes a waiver set of at most 4 MiB (T-CR-7, `ADR-CONFORMANCE-DESIGN.md` 6.5: a `413` beyond) and the sweep's builder refuses a
 * larger one for good (`toadie/ToadieWaiverDocument.kt`, "unbuildable, never cut"), after which the set, a REVOCATION included, could
 * never be sent and nobody would be told. So an APPROVAL is refused (`409`) while it would still fit, by an ESTIMATE of the encoded
 * set (the builder stays the backstop): this is the byte budget, the limit Toadie states.
 */
const val WAIVER_SET_BYTE_LIMIT = 4 * 1024 * 1024

/** What an approval leaves unspent: the estimate is not the encoder, and the url (our own address) is not measured. */
const val WAIVER_SET_SAFETY_MARGIN = 256 * 1024

/**
 * What one entry costs beyond its four measured texts and its link: the JSON keys and punctuation (about 150 bytes), the `waiverId` (10),
 * the day (12) and a little slack.
 */
private const val ENTRY_FIXED_BYTES = 192

/**
 * The longest tail the link adds to the application's address: `/adrs/` and an ADR id of up to ten digits, `/waivers/` and a waiver id of
 * up to ten digits (the tail `readToadieConfig` bounds the address by). The link of an entry is the configured `mail.appUrl` plus this.
 */
private const val LINK_TAIL_BYTES = 35

/** The address length assumed when none is configured (a deployment without the integration takes no waiver at all). */
const val DEFAULT_APP_URL_LENGTH = 200

/** The document's own braces, keys and the revision. */
private const val DOCUMENT_OVERHEAD_BYTES = 64

/** The approver's name leaves as at most 50 UTF-16 units: 3 bytes each is the most UTF-8 spends on a unit. */
private const val MAX_APPROVER_BYTES = 150

/**
 * A text column's encoded size: its UTF-8 octets plus one more for each `"` and `\` (the two characters JSON escapes in text that holds
 * no control character, which a reason never does). An over-estimate for a reason with edge whitespace (the builder trims it). The two
 * characters are spelled `chr(34)` and `chr(92)`: a backslash inside a SQL literal confuses the statement's parameter scan.
 */
private fun encodedBytes(column: String) =
    "(octet_length($column) + char_length($column) - char_length(translate($column, chr(34) || chr(92), '')))"

/**
 * The in-force approved waivers of one ADR (the literals of `idx_adr_waivers_approved`, so the partial index is provable) and the one
 * about to be approved, each with the decider's name as it will be sent (the pending one has none yet: the most a name costs). The
 * parameters are cast.
 */
private val ESTIMATE = """
SELECT count(*), COALESCE(sum(
    ${encodedBytes("w.reason")} + ${encodedBytes("w.identifier")} + ${encodedBytes("w.blueprint")} +
    COALESCE(LEAST(octet_length(u.name), $MAX_APPROVER_BYTES), $MAX_APPROVER_BYTES)
), 0)
FROM (
    SELECT reason, identifier, blueprint, decided_by FROM adr_waivers
    WHERE adr_id = CAST(? AS int4) AND state = 'APPROVED' AND NOT marked_as_deleted AND until >= CAST(? AS varchar)
    UNION ALL
    SELECT reason, identifier, blueprint, NULL FROM adr_waivers WHERE id = CAST(? AS int4)
) w LEFT JOIN users u ON u.id = w.decided_by"""

/**
 * The encoded size, in bytes, of the set Toadie would be sent if [pendingWaiverId] were approved today: every approved waiver ending
 * [today] or later plus the pending one, each at its texts' UTF-8 size (the reason, the identifier, the blueprint and the approver's
 * name) plus a fixed overhead and the link (the configured address, [appUrlLength] characters, plus its longest tail) per entry.
 * Runs in the caller's transaction (the ADR row is locked, so the set cannot move under it).
 */
internal suspend fun estimatedWaiverSetBytes(adrId: UInt, today: LocalDate, pendingWaiverId: UInt, appUrlLength: Int): Long {
    val (count, text) = TransactionManager.current().exec(
        ESTIMATE,
        listOf(IntegerColumnType() to adrId.toInt(), TextColumnType() to today.toString(), IntegerColumnType() to pendingWaiverId.toInt()),
        explicitStatementType = StatementType.SELECT,
    ) { (it.get(0, Long::class.javaObjectType) ?: 0L) to (it.get(1, Long::class.javaObjectType) ?: 0L) }
        ?.toList().orEmpty().filterNotNull().single()
    return DOCUMENT_OVERHEAD_BYTES + count * (ENTRY_FIXED_BYTES + appUrlLength + LINK_TAIL_BYTES) + text
}

/** Whether the set of [estimatedWaiverSetBytes] still fits the budget Toadie states, less [WAIVER_SET_SAFETY_MARGIN]. */
internal fun fitsWaiverSetBudget(estimatedBytes: Long): Boolean = estimatedBytes <= WAIVER_SET_BYTE_LIMIT - WAIVER_SET_SAFETY_MARGIN
