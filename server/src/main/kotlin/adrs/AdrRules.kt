package ch.nokillswit.adrs

import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update

/**
 * The ADR side of the delivery of conformance rules to Toadie (1.4.0, `adr-model.md` "Applies to and enforcement" > "Delivery"): the
 * enqueue and the row the push is built from. The sweep that sends (`toadie/ToadieSweep.kt`) never names this package; the composition
 * root adapts [AdrRuleReader] to it (`infra/db/ToadieRuleSource.kt`).
 */

/** `toadie_outbox.kind` of a rule push; [WAIVERS_KIND] (`AdrWaiverPush.kt`) is the other, and both share the statements below. */
internal const val RULE_KIND = "RULE"

/**
 * Owes Toadie ADR `adr_id`'s push of one `kind` (the rule, or its waivers): a new row, or - when one is already waiting - its generation
 * +1 with the attempts reset and the next attempt now, so a re-enqueue while a send is in flight survives that send's settle
 * (`DELETE ... WHERE generation = ?`). The first `enqueued_at` is kept (the age of the oldest owed change), and the row stops being a
 * resync's.
 */
private const val ENQUEUE = """
INSERT INTO toadie_outbox (adr_id, kind, generation, enqueued_at, attempts, next_attempt_at)
VALUES (CAST(? AS int4), CAST(? AS varchar), 1, CAST(? AS int8), 0, CAST(? AS int8))
ON CONFLICT (adr_id, kind) DO UPDATE SET generation = toadie_outbox.generation + 1, attempts = 0,
    next_attempt_at = EXCLUDED.next_attempt_at, last_error = NULL, resync = false"""

/**
 * Owes Toadie ADR `adr_id`'s push of one `kind` again UNLESS it is already waiting (a rule Toadie lost: queued once, a row in its
 * backoff stays). The row is a real change's (`resync` false): its turn is before the resync's.
 */
private const val REQUEUE = """
INSERT INTO toadie_outbox (adr_id, kind, generation, enqueued_at, attempts, next_attempt_at)
VALUES (CAST(? AS int4), CAST(? AS varchar), 1, CAST(? AS int8), 0, CAST(? AS int8))
ON CONFLICT (adr_id, kind) DO NOTHING"""

/** The reader's statements run under this `queryTimeout` (the only way a statement timeout is set). */
private const val READER_STATEMENT_TIMEOUT_SECONDS = 10

/** Raises the last revision Toadie acknowledged; never lowers it (two sends of one ADR may finish out of order). */
private const val MARK_DELIVERED = """
UPDATE adrs SET rule_delivered_revision = GREATEST(COALESCE(rule_delivered_revision, 0), CAST(? AS int8)) WHERE id = CAST(? AS int4)"""

/** The outbox as an ADR write uses it: every function runs in the CALLER's transaction, so a push commits or rolls back with its change. */
internal object AdrRuleOutbox {
    /** Owes Toadie this ADR's push of [kind] (see [ENQUEUE]; the rule by default); [stamp] is the write's own instant. */
    suspend fun enqueue(adrId: UInt, stamp: Long, kind: String = RULE_KIND) {
        TransactionManager.current().exec(
            ENQUEUE,
            listOf(IntegerColumnType() to adrId.toInt(), TextColumnType() to kind, LongColumnType() to stamp, LongColumnType() to stamp),
        )
    }

    /** [AdrRuleOutbox.REQUEUE]'s caller: its own short transaction (a proxy read, never an ADR write). */
    suspend fun requeue(database: R2dbcDatabase, adrId: UInt, stamp: Long) {
        suspendTransaction(database) {
            queryTimeout = READER_STATEMENT_TIMEOUT_SECONDS
            TransactionManager.current().exec(
                REQUEUE,
                listOf(
                    IntegerColumnType() to adrId.toInt(), TextColumnType() to RULE_KIND, LongColumnType() to stamp,
                    LongColumnType() to stamp,
                ),
            )
        }
    }

    /**
     * Called by every write that changes what Toadie sees of ADR [id], with the row locked. [pushedAt] is the row's `rule_activated_at`
     * as that lock read it. An ADR that was never ACTIVE with a scope is never sent: it is marked (once, never reset) only when this
     * write makes it so ([nowActiveWithScope]), and then announced; an ADR already marked is announced by every such write.
     */
    suspend fun announce(id: UInt, pushedAt: Long?, nowActiveWithScope: Boolean, stamp: Long) {
        if (pushedAt == null) {
            if (!nowActiveWithScope) return
            AdrService.Adrs.update({ AdrService.Adrs.id eq id }) { it[ruleActivatedAt] = stamp }
        }
        enqueue(id, stamp)
    }
}

/** The facts of one ADR the push is built from: its row as it is NOW, soft-deleted or not, and the ADR that replaced it (if any). */
class AdrRuleSnapshot(val record: AdrRecord, val deleted: Boolean, val successor: AdrRef?)

/** Reads the push's facts and records what Toadie acknowledged (the sweep's two touches of an ADR). */
class AdrRuleReader(private val adrs: AdrService) {
    private val database: R2dbcDatabase get() = adrs.database

    /**
     * The ADR that replaced [id], read WITHOUT the live filter: once an ADR is SUPERSEDED its link is immutable and its successor may
     * have been deleted since, which must not change what this rule says (the same revision would then carry different content).
     */
    private suspend fun successorKey(id: UInt): AdrRef? {
        val t = AdrService.Adrs
        val row = t.selectAll().where { (t.supersedesId eq id) and successorInPlayOrInEffect() }.orderBy(t.id).limit(1).toList()
            .singleOrNull() ?: return null
        return AdrRef(row[t.id].value, adrKey(row[t.number]), row[t.name], AdrStatus.valueOf(row[t.status]))
    }

    /** The ADR [id] as of now, a soft-deleted one included (its delete is itself a push); null only when no such row exists. */
    suspend fun read(id: UInt): AdrRuleSnapshot? = suspendTransaction(database) {
        queryTimeout = READER_STATEMENT_TIMEOUT_SECONDS
        val row = AdrService.Adrs.selectAll().where { AdrService.Adrs.id eq id }.toList().singleOrNull()
            ?: return@suspendTransaction null
        val record = with(adrs) { row.toRecord() }
        val deleted = row[AdrService.Adrs.markedAsDeleted]
        AdrRuleSnapshot(record, deleted, if (record.status == AdrStatus.SUPERSEDED && !deleted) successorKey(id) else null)
    }

    /** Records that Toadie acknowledged revision [revision] of ADR [id] (applied or not): a 404 of its rule is an outage from now on. */
    suspend fun markDelivered(id: UInt, revision: Long) {
        suspendTransaction(database) {
            queryTimeout = READER_STATEMENT_TIMEOUT_SECONDS
            TransactionManager.current().exec(MARK_DELIVERED, listOf(LongColumnType() to revision, IntegerColumnType() to id.toInt()))
        }
    }
}
