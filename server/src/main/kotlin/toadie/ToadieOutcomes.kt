package ch.nokillswit.toadie

import ch.nokillswit.audit.audit
import ch.nokillswit.infra.outbound.OUTBOUND_TARGET_TOADIE
import ch.nokillswit.infra.outbound.OutboundStats
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("ch.nokillswit.toadie.ToadieSweep")

/** The failure code of a row whose ADR could not be read or built into a document (an exception of ours, isolated to that row). */
internal const val LOAD_FAILED = "LOAD_FAILED"

/** The failure code of a row that could not be built into a document (its reason stays in the debugger, not the log). */
internal const val UNBUILDABLE = "UNBUILDABLE"

/** The failure code of a waiver row a lift owed again, so it is not lifted twice (`LIFTED_ERROR` in `adrs/AdrWaiverPush.kt`, same text). */
internal const val LIFTED = "LIFTED"

/** The failure code of a row parked because Toadie holds the rule (or the waiver set) at a NEWER revision or under another key. */
internal const val DIVERGED = "DIVERGED"

/** What one push of one leased row came to; [ToadieSweep.tick] folds it into the tick and decides whether the batch goes on. */
internal sealed interface Pushed {
    data object Delivered : Pushed

    data object Dropped : Pushed

    data object Refused : Pushed

    /** Nothing was sent (our own busy slot or cap): the row keeps its lease and no attempt is counted. */
    data object Deferred : Pushed

    data object Diverged : Pushed

    /** Deployment-wide: the row is parked and the sweep paused; [rejected] says which counter it belongs to. */
    data class Service(val rejected: Boolean) : Pushed

    /** A failed try that will be retried; [failure] is null for a row that could not be read or built, or that waits for its rule. */
    data class Failed(val failure: ToadieFailure?) : Pushed
}

/** How a failed push is handled (`adr-model.md` "Delivery"). */
private enum class Handling {
    /** The request itself is refused (`400`): this row's, for good. */
    PERMANENT,

    /** Deployment-wide (the key, a missing integration): park the row, end the tick, back the whole sweep off. */
    SERVICE,

    /**
     * Toadie's mirror is full (a rule's and a waiver set's alike): this row is parked for the hour like a permanent refusal, the telemetry
     * flag is raised, and nothing else happens: the tick goes on, the sweep is NOT paused and no later delivery wakes the row (it would
     * re-send, be refused and pause again, and a revocation would queue behind it for hours).
     */
    REGISTRY_FULL,

    /** Decided here, nothing was sent (a busy slot, our own cap, a disabled integration): no attempt, no backoff, end the tick. */
    LOCAL,
    TRANSIENT,
}

private fun ToadieFailure.handling() = when (this) {
    ToadieFailure.BAD_REQUEST -> Handling.PERMANENT
    ToadieFailure.UNAUTHORIZED, ToadieFailure.FORBIDDEN, ToadieFailure.NOT_FOUND -> Handling.SERVICE
    ToadieFailure.REGISTRY_FULL -> Handling.REGISTRY_FULL
    ToadieFailure.BUSY, ToadieFailure.LOCAL_LIMIT, ToadieFailure.DISABLED -> Handling.LOCAL
    else -> Handling.TRANSIENT
}

/** What a log line calls the push of this row. */
private fun LeasedRule.noun() = if (kind == KIND_WAIVERS) "waivers" else "rule"

/**
 * What the sweep does with a push that did not go through, for BOTH kinds of row (the rule's and the waiver set's): the failure codes
 * that reach `toadie_outbox.last_error`, the audit lines, the WARN lines (a rule's keep their exact text; a waiver set's say "waivers"),
 * the telemetry counters, and the deployment-wide pause the whole sweep honours. One instance per [ToadieSweep]; the pause state belongs
 * to the sweep's own loop coroutine only. Nothing here logs or audits a query, instructions, a reason, a name, a URL or the key, and a
 * line names an exception by CLASS only.
 */
internal class PushOutcomes(
    private val outbox: ToadieOutbox,
    private val stats: OutboundStats,
    private val clock: () -> Long,
    private val random: () -> Double,
) {
    /** When the sweep may send again after a deployment-wide refusal, and how many in a row. */
    private var pausedUntil = 0L
    private var serviceFailures = 0

    /** A push of THIS tick found Toadie's registry full: the tick's delivery must not clear the flag it raised. */
    var registryFullRaised = false
        private set

    /** A new tick begins. */
    fun beginTick() {
        registryFullRaised = false
    }

    /** Raises the telemetry panel's "registry full" flag, for a rule and a waiver set alike (a flag only, no pause). */
    fun raiseRegistryFull() {
        registryFullRaised = true
        stats.registryFull(OUTBOUND_TARGET_TOADIE, true)
    }

    /** The sweep is backing off after a deployment-wide refusal. */
    fun paused(): Boolean = clock() < pausedUntil

    /** A push went through: the deployment-wide trouble is over. */
    fun resume() {
        serviceFailures = 0
        pausedUntil = 0
    }

    /** When a transient failure of [row] is tried again: 30 s doubling to 1 h, with Toadie's own `Retry-After` honoured. */
    fun retryAt(row: LeasedRule, retryAfterSeconds: Long? = null): Long =
        clock() + OutboxBackoff.delayMillis(row.attempts, retryAfterSeconds, random)

    /** An exception while reading or building ONE ADR: this row waits, the batch continues. */
    suspend fun loadFailed(row: LeasedRule, cause: Exception): Pushed {
        outbox.reschedule(row, retryAt(row), LOAD_FAILED)
        stats.failed(OUTBOUND_TARGET_TOADIE)
        val attempt = row.attempts + 1
        log.warn("Toadie {} push could not read ADR {}: {} (attempt {})", row.noun(), row.adrId, cause.javaClass.name, attempt)
        return Pushed.Failed(null)
    }

    /**
     * A push Toadie did not accept, by code: `400` permanent, a full registry the row's own, the deployment-wide three, our own limits,
     * the rest transient.
     */
    suspend fun failed(row: LeasedRule, key: String, result: ToadieResult.Failed): Pushed {
        val failure = result.failure
        return when (failure.handling()) {
            Handling.PERMANENT -> refuse(row, key, failure.name)
            Handling.SERVICE -> parkService(row, key, failure)
            Handling.REGISTRY_FULL -> {
                raiseRegistryFull()
                refuse(row, key, failure.name)
            }
            Handling.LOCAL -> Pushed.Deferred
            Handling.TRANSIENT -> {
                outbox.reschedule(row, retryAt(row, result.retryAfterSeconds), failure.name)
                stats.failed(OUTBOUND_TARGET_TOADIE)
                log.warn("Toadie {} push failed: ADR {} {} (attempt {})", row.noun(), row.adrId, failure, row.attempts + 1)
                Pushed.Failed(failure)
            }
        }
    }

    /**
     * A refusal that is about the DEPLOYMENT, not this row (the key, a missing integration): the row is parked at the cap with the code,
     * the tick ends (the rest of the batch keeps its lease), and the whole sweep backs off by one growing delay; ONE audit line and ONE
     * WARN per tick. A later push that goes through wakes the parked rows (`ToadieSweep.finish`).
     */
    private suspend fun parkService(row: LeasedRule, key: String, failure: ToadieFailure): Pushed {
        outbox.reschedule(row, clock() + OutboxBackoff.CAP_MILLIS, failure.name)
        pausedUntil = clock() + OutboxBackoff.delayMillis(serviceFailures++, null, random)
        val rejected = failure == ToadieFailure.NOT_FOUND
        if (rejected) stats.rejected(OUTBOUND_TARGET_TOADIE) else stats.failed(OUTBOUND_TARGET_TOADIE)
        if (rejected) {
            audit("toadie.push_rejected", "adrId" to row.adrId, "key" to key, "code" to failure.name)
        } else {
            audit("toadie.auth_rejected", "code" to failure.name)
        }
        val what = if (row.kind == KIND_WAIVERS) "waivers push" else "push"
        log.warn("Toadie refused the {} of ADR {} for the whole deployment: {} (sweep paused)", what, row.adrId, failure)
        return Pushed.Service(rejected)
    }

    /**
     * A push Toadie will never accept as it stands (or one we cannot build): the 1 h cap, counted `rejected`, audited by code
     * (`toadie.push_rejected` for a rule, `toadie.waivers_rejected` for a waiver set; a rule refused as the registry full keeps its own
     * line, `toadie.registry_full`).
     */
    suspend fun refuse(row: LeasedRule, key: String, code: String): Pushed {
        outbox.reschedule(row, clock() + OutboxBackoff.CAP_MILLIS, code)
        stats.rejected(OUTBOUND_TARGET_TOADIE)
        val event = when {
            row.kind == KIND_WAIVERS -> "toadie.waivers_rejected"
            code == ToadieFailure.REGISTRY_FULL.name -> "toadie.registry_full"
            else -> "toadie.push_rejected"
        }
        audit(event, "adrId" to row.adrId, "key" to key, "code" to code)
        log.warn("Toadie {} push refused: ADR {} {} (attempt {})", row.noun(), row.adrId, code, row.attempts + 1)
        return Pushed.Refused
    }
}
