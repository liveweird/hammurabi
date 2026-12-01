package ch.nokillswit.toadie

import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.BooleanColumnType
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/** `toadie_outbox.kind` of an ADR's rule (6.4); the other is [KIND_WAIVERS], the waiver set of the same ADR (6.5). */
internal const val KIND_RULE = "RULE"

/** `toadie_outbox.kind` of an ADR's waiver set (1.7.0, `adrs.waiver_revision`). */
internal const val KIND_WAIVERS = "WAIVERS"

/**
 * One outbox row leased for a send: what the settle and the reschedule need to touch exactly THIS generation of it, and its [kind].
 * [resync] and [dueAt] (when it was due BEFORE the lease moved it) only give the send order: real changes first, then oldest due first,
 * then a rule before a waiver set at the same moment (a set needs its rule first).
 */
internal data class LeasedRule(
    val id: Long,
    val adrId: Long,
    val generation: Long,
    val attempts: Int,
    val resync: Boolean = false,
    val dueAt: Long = 0,
    val kind: String = KIND_RULE,
    /** The failure code of the row's last try (or [LIFTED] for a waiver set owed again by a lift); null for a row never tried. */
    val lastError: String? = null,
)

private fun LeasedRule.kindRank() = if (kind == KIND_RULE) 0 else 1

/** Every statement of the outbox runs in a short transaction of its own under this `queryTimeout`: none spans a call to Toadie. */
private const val OUTBOX_STATEMENT_TIMEOUT_SECONDS = 10

/** Both kinds the sweep sends, as an explicit list (an unknown kind a later build wrote is never leased by this one). */
private const val KINDS = "'$KIND_RULE', '$KIND_WAIVERS'"

/**
 * Leases the due rows of either kind: pushes their next attempt out by the lease (a crashed sweep's rows come back by themselves) and
 * skips what another sweep holds. Real changes before the resync's rows (`resync` false first), then the oldest due, then a rule before
 * a waiver set, then the lowest id.
 */
private const val LEASE = """
WITH due AS (
    SELECT id, resync, kind, next_attempt_at AS due_at FROM toadie_outbox
    WHERE kind IN ($KINDS) AND next_attempt_at <= CAST(? AS int8)
    ORDER BY resync, next_attempt_at, CASE kind WHEN '$KIND_RULE' THEN 0 ELSE 1 END, id LIMIT CAST(? AS int4) FOR UPDATE SKIP LOCKED
)
UPDATE toadie_outbox o SET next_attempt_at = CAST(? AS int8) FROM due WHERE o.id = due.id
RETURNING o.id, o.adr_id, o.generation, o.attempts, o.kind, due.resync, due.due_at, o.last_error"""

/** Delivered: the row goes, but only THIS generation (a change that re-enqueued the rule during the send keeps its newer row). */
private const val SETTLE = "DELETE FROM toadie_outbox WHERE id = CAST(? AS int8) AND generation = CAST(? AS int8)"

private const val RESCHEDULE = """
UPDATE toadie_outbox SET attempts = attempts + 1, next_attempt_at = CAST(? AS int8), last_error = ?
WHERE id = CAST(? AS int8) AND generation = CAST(? AS int8)"""

private const val COUNT = "SELECT count(*) FROM toadie_outbox WHERE kind IN ($KINDS)"

/** Whether any row (either kind) still waits because Toadie's registry was full for it: the telemetry flag stays up while one does. */
private const val REGISTRY_FULL_PARKED =
    "SELECT EXISTS (SELECT 1 FROM toadie_outbox WHERE kind IN ($KINDS) AND last_error = 'REGISTRY_FULL')"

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
 * The same for the waiver sets, run AFTER the rules' (their rows get the higher ids and a rule sorts first at an equal due time anyway):
 * every pushed ADR that ever held a set (`waiver_revision > 0`), re-sent at the SAME revision, so Toadie answers `applied: false` unless
 * it lost the set.
 */
private const val RESYNC_WAIVERS = """
INSERT INTO toadie_outbox (adr_id, kind, generation, enqueued_at, attempts, next_attempt_at, resync)
SELECT id, '$KIND_WAIVERS', 1, CAST(? AS int8), 0, CAST(? AS int8), true FROM adrs
WHERE rule_activated_at IS NOT NULL AND waiver_revision > 0
ON CONFLICT (adr_id, kind) DO NOTHING
RETURNING id"""

/**
 * Owes Toadie ADR `adr_id`'s RULE unless a rule row is already waiting (a rule it does not hold yet, or lost): due now, a real change's
 * row. The waiver set's own enqueue is `adrs/AdrRules.kt`'s; this one is the sweep's, for the rule a waiver push found missing.
 */
private const val REQUEUE_RULE = """
INSERT INTO toadie_outbox (adr_id, kind, generation, enqueued_at, attempts, next_attempt_at)
VALUES (CAST(? AS int4), '$KIND_RULE', 1, CAST(? AS int8), 0, CAST(? AS int8))
ON CONFLICT (adr_id, kind) DO NOTHING"""

/**
 * The marker's self-repair, the same statement as V24's backfill: an ADR that is (or went on to be) ACTIVE with a scope but holds no
 * marker (a build that did not know it activated it, a rollback and a roll forward) is marked, so the resync below owes it. WITHDRAWN is
 * left out on purpose: it is reachable from IN_REVIEW, so a withdrawn ADR with a scope may never have been ACTIVE.
 */
private const val MARK_MISSING = """
UPDATE adrs SET rule_activated_at = status_changed_at
WHERE scope_query IS NOT NULL AND status IN ('ACTIVE', 'EXPIRED', 'SUPERSEDED') AND rule_activated_at IS NULL"""

/**
 * After a push went through, the rows parked by a deployment-wide refusal are due again: the key (`401`, `403`) of either kind, and a
 * RULE's `404`. A full registry is NEVER woken, rule or waiver set (both are parked for the hour: a registry that stays full would be
 * asked again, and refuse again, at every delivery, and a revocation would queue behind such rows), nor is a `400` of either kind.
 */
private const val UNPARK = """
UPDATE toadie_outbox SET next_attempt_at = CAST(? AS int8)
WHERE kind IN ($KINDS) AND next_attempt_at > CAST(? AS int8)
    AND (last_error IN ('UNAUTHORIZED', 'FORBIDDEN') OR (kind = '$KIND_RULE' AND last_error = 'NOT_FOUND'))"""

/**
 * ONE ADR's waiver set, waiting for ITS rule, is due now: [RULE_PENDING] (we had no acknowledgement yet) whenever the rule was delivered,
 * and `NOT_FOUND` (Toadie held no rule under the key) only when the rule's push was APPLIED (the parameter), because only then did
 * Toadie really lack it: an `applied: false` answer means Toadie already had the rule, so the set's `404` meant something else (a
 * Toadie without 6.5) and the set keeps its backoff, or the two would wake each other every tick for ever.
 */
private const val WAKE_SET = """
UPDATE toadie_outbox SET next_attempt_at = CAST(? AS int8)
WHERE adr_id = CAST(? AS int4) AND kind = '$KIND_WAIVERS' AND next_attempt_at > CAST(? AS int8)
    AND (last_error = '$RULE_PENDING' OR (CAST(? AS boolean) AND last_error = 'NOT_FOUND'))"""

/**
 * The delivery outbox of the conformance rules and their waiver sets (`toadie_outbox`, V24; `persistence.md`): the sweep's side of the
 * table the ADR writes fill (`adrs/AdrRules.kt`, `adrs/AdrWaiverPush.kt`). Raw statements, constant text with every parameter cast;
 * `last_error` is only ever a failure CODE. The resync reads `adrs.rule_activated_at` and `adrs.waiver_revision` (the one cross-feature
 * read, listed in `persistence.md`).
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
                kind = row.get(4, String::class.java)!!,
                resync = row.get(5, Boolean::class.javaObjectType)!!,
                dueAt = row.get(6, Long::class.javaObjectType)!!,
                lastError = row.get(7, String::class.java),
            )
        }?.toList().orEmpty().filterNotNull().sortedWith(compareBy({ it.resync }, { it.dueAt }, { it.kindRank() }, { it.id }))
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

    /** How many pushes are owed, rules and waiver sets (the telemetry gauge). */
    suspend fun pending(): Long = short {
        TransactionManager.current().exec(COUNT, explicitStatementType = StatementType.SELECT) { it.get(0, Long::class.javaObjectType) }
            ?.toList().orEmpty().filterNotNull().singleOrNull() ?: 0L
    }

    /** True while some row is parked as [REGISTRY_FULL_PARKED] says: the registry is still full for it, whatever else was delivered. */
    suspend fun registryFullParked(): Boolean = short {
        TransactionManager.current().exec(REGISTRY_FULL_PARKED, explicitStatementType = StatementType.SELECT) {
            it.get(0, Boolean::class.javaObjectType)
        }?.toList().orEmpty().filterNotNull().singleOrNull() ?: false
    }

    /** Makes the rows parked by a deployment-wide refusal due now ([UNPARK]; their attempts stay: the next failure still backs off). */
    suspend fun unpark(now: Long) {
        short { TransactionManager.current().exec(UNPARK, listOf(LongColumnType() to now, LongColumnType() to now)) }
    }

    /**
     * Wakes the waiver sets of the ADRs whose RULE push was just delivered ([WAKE_SET]); [rules] maps each such ADR id to whether Toadie
     * APPLIED the rule. Only THOSE ADRs' sets are touched: another ADR's rule says nothing about this one's.
     */
    suspend fun wakeSets(now: Long, rules: Map<Long, Boolean>) {
        if (rules.isEmpty()) return
        short {
            rules.forEach { (adrId, applied) ->
                TransactionManager.current().exec(
                    WAKE_SET,
                    listOf(
                        LongColumnType() to now, IntegerColumnType() to adrId.toInt(), LongColumnType() to now,
                        BooleanColumnType() to applied,
                    ),
                )
            }
        }
    }

    /**
     * Owes Toadie every pushed rule, and then every waiver set, not already waiting (marking the ADRs that lack their marker first);
     * answers the rows it added.
     */
    suspend fun resync(now: Long): Int = short {
        TransactionManager.current().exec(MARK_MISSING)
        listOf(RESYNC, RESYNC_WAIVERS).sumOf { sql ->
            TransactionManager.current().exec(
                sql, listOf(LongColumnType() to now, LongColumnType() to now), explicitStatementType = StatementType.SELECT,
            ) { it.get(0, Long::class.javaObjectType) }?.toList().orEmpty().size
        }
    }

    /** Owes ADR [adrId]'s rule again UNLESS a rule row is waiting ([REQUEUE_RULE]): the waiver set found Toadie without it. */
    suspend fun requeueRule(adrId: Long, now: Long) {
        short {
            TransactionManager.current().exec(
                REQUEUE_RULE, listOf(IntegerColumnType() to adrId.toInt(), LongColumnType() to now, LongColumnType() to now),
            )
        }
    }
}
