package ch.nokillswit.adrs

import io.r2dbc.spi.IsolationLevel
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import java.time.LocalDate

/**
 * The ADR side of the delivery of the waiver SET to Toadie (1.7.0, `adr-model.md` "Waivers" > "Delivery"; `toadie_outbox.kind`
 * `WAIVERS`, `UNIQUE (adr_id, kind)`): the revision of the set and the row that owes it ([AdrWaiverOutbox], in the writes' own
 * transactions), and the one snapshot the sweep builds the push from ([AdrWaiverReader]). The sweep itself is `toadie/ToadieSweep.kt`,
 * which never names this package: the composition root adapts the reader (`infra/db/ToadieRuleSource.kt`).
 */

/** `toadie_outbox.kind` of the waiver set of one ADR (no CHECK on the column, the V5 rule). */
internal const val WAIVERS_KIND = "WAIVERS"

/**
 * The set's revision moves by one, in the caller's transaction and under the ADR row lock the caller holds, so it is monotonic whoever
 * writes. It never moves `adrs.revision` (waivers are not part of the document). The text is constant; the parameter is cast.
 */
private const val BUMP = "UPDATE adrs SET waiver_revision = waiver_revision + 1 WHERE id = CAST(? AS int4)"

private const val RETURNING_REVISION = " RETURNING waiver_revision"

/** [BUMP] for a change of the set of approved waivers: the set is owed whatever it held before. */
private const val ANNOUNCE = BUMP + RETURNING_REVISION

/**
 * [BUMP] for the ADR LEAVING `ACTIVE` or being deleted: only an ADR that ever held a set (`waiver_revision > 0`) owes Toadie the closing
 * `[]`; one that never did owes nothing.
 */
private const val CLOSE = "$BUMP AND waiver_revision > 0$RETURNING_REVISION"

/**
 * The waiver set's outbox as an ADR write uses it: every function runs in the CALLER's transaction with the `adrs` row locked
 * (`FOR NO KEY UPDATE`), so the bump and the owed push commit or roll back with the change that made them, and two writers of one ADR
 * serialise on the row and take two distinct, ordered revisions. `persistence.md` "Waivers (V26)", "The Toadie outbox (V24)".
 */
internal object AdrWaiverOutbox {
    private suspend fun bump(sql: String, adrId: UInt): Long? =
        TransactionManager.current().exec(
            sql, listOf(IntegerColumnType() to adrId.toInt()), explicitStatementType = StatementType.SELECT,
        ) { it.get(0, Long::class.javaObjectType) }?.toList().orEmpty().filterNotNull().singleOrNull()

    /**
     * The set of approved waivers changed (an approval, an extension, a revocation, the expiry pass): bumps the revision and owes Toadie
     * the set. Answers the new revision.
     */
    suspend fun announce(adrId: UInt, stamp: Long): Long {
        val revision = checkNotNull(bump(ANNOUNCE, adrId)) { "ADR $adrId has no row to announce waivers for" }
        AdrRuleOutbox.enqueue(adrId, stamp, WAIVERS_KIND)
        return revision
    }

    /**
     * The ADR leaves `ACTIVE` (withdrawn, superseded, expired) or is deleted: Toadie is owed the closing `[]` at a higher revision, but
     * only when this ADR ever held a set. Answers the new revision, or null when it never did (nothing is owed).
     */
    suspend fun close(adrId: UInt, stamp: Long): Long? {
        val revision = bump(CLOSE, adrId) ?: return null
        AdrRuleOutbox.enqueue(adrId, stamp, WAIVERS_KIND)
        return revision
    }
}

/** The reader's statements run under this `queryTimeout` (the only way a statement timeout is set). */
private const val READER_STATEMENT_TIMEOUT_SECONDS = 10

/**
 * The ADR's facts the set depends on: its number (the rule key), the set's revision, whether Toadie acknowledged the rule and the two
 * flags of its life. The columns are spelled out because the Exposed table does not declare `waiver_revision`.
 */
private const val READ_ADR = """
SELECT number, status, marked_as_deleted, waiver_revision, rule_delivered_revision FROM adrs WHERE id = CAST(? AS int4)"""

/**
 * The approved waivers ending on or after a day, with the display name of whoever decided them (a soft-deleted user keeps the name). The
 * predicate is spelled as LITERALS so the partial index `idx_adr_waivers_approved` is provable (`persistence.md`); `until` compares as
 * text because the column only holds canonical ISO days.
 */
private const val READ_IN_FORCE = """
SELECT w.id, w.entity_key, w.blueprint, w.identifier, w.until, w.reason, u.name
FROM adr_waivers w LEFT JOIN users u ON u.id = w.decided_by
WHERE w.adr_id = CAST(? AS int4) AND w.state = 'APPROVED' AND NOT w.marked_as_deleted AND w.until >= CAST(? AS varchar)
ORDER BY w.id"""

/**
 * Toadie holds this ADR's set at a revision above ours: the revision moves past it (and never down), under the row lock the UPDATE
 * itself takes, so a concurrent approval still takes the next number.
 */
private const val LIFT = "UPDATE adrs SET waiver_revision = GREATEST(waiver_revision, CAST(? AS int8)) + 1 WHERE id = CAST(? AS int4)"

/** The `last_error` of a waiver row that was owed again by a lift: the sweep lifts a row that is not marked, never one that is. */
const val LIFTED_ERROR = "LIFTED"

/**
 * [AdrRuleOutbox]'s upsert with its three differences for a LIFT: the attempts are kept (not reset), `last_error` is [LIFTED_ERROR]
 * (the mark, which any real change's enqueue clears), and the row is due at the sweep's clock. A row that is gone is created.
 */
private const val REOWE_LIFTED = """
INSERT INTO toadie_outbox (adr_id, kind, generation, enqueued_at, attempts, next_attempt_at, last_error)
VALUES (CAST(? AS int4), '$WAIVERS_KIND', 1, CAST(? AS int8), 0, CAST(? AS int8), '$LIFTED_ERROR')
ON CONFLICT (adr_id, kind) DO UPDATE SET generation = toadie_outbox.generation + 1,
    next_attempt_at = EXCLUDED.next_attempt_at, last_error = '$LIFTED_ERROR', resync = false"""

/** One approved waiver as read for the push; [approvedBy] is the decider's display name. */
class AdrWaiverRow(
    val id: Long,
    val entityKey: String,
    val blueprint: String,
    val identifier: String,
    val until: String,
    val reason: String,
    val approvedBy: String?,
)

/**
 * One ADR's waiver set as ONE snapshot: [revision] and [waivers] agree. [active] is "live and `ACTIVE`" (otherwise [waivers] is empty
 * and the set is `[]`); [ruleDelivered] says Toadie acknowledged the rule (`rule_delivered_revision` set).
 */
class AdrWaiverSet(
    val key: String,
    val revision: Long,
    val ruleDelivered: Boolean,
    val active: Boolean,
    val waivers: List<AdrWaiverRow>,
)

/** The sweep's two touches of an ADR's waiver set: the snapshot it builds the push from, and the lift after a diverged answer. */
class AdrWaiverReader(private val database: R2dbcDatabase) {
    /**
     * REPEATABLE READ, read-only: the revision and the rows come from ONE snapshot, so an old set is never sent under a new revision (the
     * corrected re-send would then be ignored as `applied: false`). A soft-deleted ADR is read too (its delete owes the closing `[]`);
     * null only when no such row exists. The rows are the approvals ending [today] or later, read only for a live `ACTIVE` ADR.
     */
    suspend fun read(id: UInt, today: LocalDate): AdrWaiverSet? = suspendTransaction(
        database,
        transactionIsolation = IsolationLevel.REPEATABLE_READ,
        readOnly = true,
    ) {
        queryTimeout = READER_STATEMENT_TIMEOUT_SECONDS
        val adr = TransactionManager.current().exec(
            READ_ADR, listOf(IntegerColumnType() to id.toInt()), explicitStatementType = StatementType.SELECT,
        ) { row ->
            AdrFacts(
                number = row.get(0, Int::class.javaObjectType)!!,
                active = row.get(1, String::class.java) == AdrStatus.ACTIVE.name && row.get(2, Boolean::class.javaObjectType) == false,
                revision = row.get(3, Long::class.javaObjectType)!!,
                ruleDelivered = row.get(4, Long::class.javaObjectType) != null,
            )
        }?.toList().orEmpty().filterNotNull().singleOrNull() ?: return@suspendTransaction null
        val rows = if (adr.active) inForce(id, today) else emptyList()
        AdrWaiverSet(adrKey(adr.number), adr.revision, adr.ruleDelivered, adr.active, rows)
    }

    private class AdrFacts(val number: Int, val active: Boolean, val revision: Long, val ruleDelivered: Boolean)

    private suspend fun inForce(id: UInt, today: LocalDate): List<AdrWaiverRow> = TransactionManager.current().exec(
        READ_IN_FORCE, listOf(IntegerColumnType() to id.toInt(), TextColumnType() to today.toString()),
        explicitStatementType = StatementType.SELECT,
    ) { row ->
        AdrWaiverRow(
            id = row.get(0, Int::class.javaObjectType)!!.toLong(),
            entityKey = row.get(1, String::class.java)!!,
            blueprint = row.get(2, String::class.java)!!,
            identifier = row.get(3, String::class.java)!!,
            until = row.get(4, String::class.java)!!,
            reason = row.get(5, String::class.java)!!,
            approvedBy = row.get(6, String::class.java),
        )
    }?.toList().orEmpty().filterNotNull()

    /**
     * Toadie answered `applied: false` with its stored revision [acknowledged], above ours (a restore, or another history): lifts
     * `waiver_revision` past it and owes the set again, in ONE transaction, so the next push is newer than anything Toadie holds. The
     * re-enqueue moves the row to a new generation (which the sweep's in-flight settle does not touch), due at [now] (the SWEEP's clock,
     * never the wall clock: the row must be due by the clock that leases it), keeps its attempts and is marked [LIFTED_ERROR], so the
     * next divergence of the same owed set is not lifted again.
     */
    suspend fun lift(id: UInt, acknowledged: Long, now: Long) {
        suspendTransaction(database) {
            queryTimeout = READER_STATEMENT_TIMEOUT_SECONDS
            TransactionManager.current().exec(LIFT, listOf(LongColumnType() to acknowledged, IntegerColumnType() to id.toInt()))
            TransactionManager.current().exec(
                REOWE_LIFTED,
                listOf(IntegerColumnType() to id.toInt(), LongColumnType() to now, LongColumnType() to now),
            )
        }
    }
}
