package ch.nokillswit.toadie

import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * One outbox row leased for a send: what the settle and the reschedule need to touch exactly THIS generation of it. [resync] and [dueAt]
 * (when it was due BEFORE the lease moved it) only give the send order: real changes first, then oldest due first.
 */
internal data class LeasedRule(
    val id: Long,
    val adrId: Long,
    val generation: Long,
    val attempts: Int,
    val resync: Boolean = false,
    val dueAt: Long = 0,
)

/** Every statement of the outbox runs in a short transaction of its own under this `queryTimeout`: none spans a call to Toadie. */
private const val OUTBOX_STATEMENT_TIMEOUT_SECONDS = 10

private const val KIND_RULE = "RULE"

/**
 * Leases the due rows: pushes their next attempt out by the lease (a crashed sweep's rows come back by themselves) and skips what another
 * sweep holds. Real changes before the resync's rows (`resync` false first), then the oldest due, then the lowest id.
 */
private const val LEASE = """
WITH due AS (
    SELECT id, resync, next_attempt_at AS due_at FROM toadie_outbox
    WHERE kind = '$KIND_RULE' AND next_attempt_at <= CAST(? AS int8)
    ORDER BY resync, next_attempt_at, id LIMIT CAST(? AS int4) FOR UPDATE SKIP LOCKED
)
UPDATE toadie_outbox o SET next_attempt_at = CAST(? AS int8) FROM due WHERE o.id = due.id
RETURNING o.id, o.adr_id, o.generation, o.attempts, due.resync, due.due_at"""

/** Delivered: the row goes, but only THIS generation (a change that re-enqueued the rule during the send keeps its newer row). */
private const val SETTLE = "DELETE FROM toadie_outbox WHERE id = CAST(? AS int8) AND generation = CAST(? AS int8)"

private const val RESCHEDULE = """
UPDATE toadie_outbox SET attempts = attempts + 1, next_attempt_at = CAST(? AS int8), last_error = ?
WHERE id = CAST(? AS int8) AND generation = CAST(? AS int8)"""

private const val COUNT = "SELECT count(*) FROM toadie_outbox WHERE kind = '$KIND_RULE'"

/**
 * The resync: every rule ever pushed (soft-deleted ones included: their push is `applied: false` and harmless) owed again, once each, as
 * `resync` rows (a real change's row is served first). A row already waiting is left as it is, its backoff included.
 */
private const val RESYNC = """
INSERT INTO toadie_outbox (adr_id, kind, generation, enqueued_at, attempts, next_attempt_at, resync)
SELECT id, '$KIND_RULE', 1, CAST(? AS int8), 0, CAST(? AS int8), true FROM adrs WHERE rule_activated_at IS NOT NULL
ON CONFLICT (adr_id, kind) DO NOTHING
RETURNING id"""

/**
 * The marker's self-repair, the same statement as V24's backfill: an ADR that is (or went on to be) ACTIVE with a scope but holds no
 * marker (a build that did not know it activated it, a rollback and a roll forward) is marked, so the resync below owes it. WITHDRAWN is
 * left out on purpose: it is reachable from IN_REVIEW, so a withdrawn ADR with a scope may never have been ACTIVE.
 */
private const val MARK_MISSING = """
UPDATE adrs SET rule_activated_at = status_changed_at
WHERE scope_query IS NOT NULL AND status IN ('ACTIVE', 'EXPIRED', 'SUPERSEDED') AND rule_activated_at IS NULL"""

/** After a push went through, the rows parked by a deployment-wide refusal (the key, no integration, a full registry) are due again. */
private const val UNPARK = """
UPDATE toadie_outbox SET next_attempt_at = CAST(? AS int8)
WHERE kind = '$KIND_RULE' AND next_attempt_at > CAST(? AS int8)
    AND last_error IN ('UNAUTHORIZED', 'FORBIDDEN', 'NOT_FOUND', 'REGISTRY_FULL')"""

/**
 * The delivery outbox of the conformance rules (`toadie_outbox`, V24; `persistence.md`): the sweep's side of the table the ADR writes fill
 * (`adrs/AdrRules.kt`). Raw statements, constant text with every parameter cast; `last_error` is only ever a failure CODE. The resync reads
 * `adrs.rule_activated_at` (the one cross-feature read, listed in `persistence.md`).
 */
internal class ToadieOutbox(private val database: R2dbcDatabase) {
    private suspend fun <T> short(block: suspend () -> T): T = suspendTransaction(database) {
        queryTimeout = OUTBOX_STATEMENT_TIMEOUT_SECONDS
        block()
    }

    /** At most [limit] due rows at [now], each leased for [leaseMillis]; real changes before resync rows, then the earliest due. */
    suspend fun lease(now: Long, limit: Int, leaseMillis: Long): List<LeasedRule> = short {
        TransactionManager.current().exec(
            LEASE,
            listOf(LongColumnType() to now, IntegerColumnType() to limit, LongColumnType() to now + leaseMillis),
            explicitStatementType = StatementType.SELECT,
        ) { row ->
            LeasedRule(
                id = row.get(0, Long::class.javaObjectType)!!,
                adrId = row.get(1, Int::class.javaObjectType)!!.toLong(),
                generation = row.get(2, Long::class.javaObjectType)!!,
                attempts = row.get(3, Int::class.javaObjectType)!!,
                resync = row.get(4, Boolean::class.javaObjectType)!!,
                dueAt = row.get(5, Long::class.javaObjectType)!!,
            )
        }?.toList().orEmpty().filterNotNull().sortedWith(compareBy({ it.resync }, { it.dueAt }, { it.id }))
    }

    /** Deletes the delivered row's generation; a newer generation of the same row stays. */
    suspend fun settle(row: LeasedRule) {
        short { TransactionManager.current().exec(SETTLE, listOf(LongColumnType() to row.id, LongColumnType() to row.generation)) }
    }

    /** Counts a failed try of THIS generation and sets when the next one is due; [error] is a failure code. */
    suspend fun reschedule(row: LeasedRule, nextAttemptAt: Long, error: String) {
        short {
            TransactionManager.current().exec(
                RESCHEDULE,
                listOf(
                    LongColumnType() to nextAttemptAt, TextColumnType() to error, LongColumnType() to row.id,
                    LongColumnType() to row.generation,
                ),
            )
        }
    }

    /** How many rules are owed (the telemetry gauge). */
    suspend fun pending(): Long = short {
        TransactionManager.current().exec(COUNT, explicitStatementType = StatementType.SELECT) { it.get(0, Long::class.javaObjectType) }
            ?.toList().orEmpty().filterNotNull().singleOrNull() ?: 0L
    }

    /** Makes the rows parked by a deployment-wide refusal due now (their attempts stay: the next failure still backs off). */
    suspend fun unpark(now: Long) {
        short { TransactionManager.current().exec(UNPARK, listOf(LongColumnType() to now, LongColumnType() to now)) }
    }

    /** Owes Toadie every pushed rule not already waiting (marking the ADRs that lack their marker first); answers the rows it added. */
    suspend fun resync(now: Long): Int = short {
        TransactionManager.current().exec(MARK_MISSING)
        TransactionManager.current().exec(
            RESYNC, listOf(LongColumnType() to now, LongColumnType() to now), explicitStatementType = StatementType.SELECT,
        ) { it.get(0, Long::class.javaObjectType) }?.toList().orEmpty().size
    }
}
