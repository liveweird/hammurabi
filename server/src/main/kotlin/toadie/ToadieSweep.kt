package ch.nokillswit.toadie

import ch.nokillswit.audit.audit
import ch.nokillswit.infra.backgroundScope
import ch.nokillswit.infra.catchingFailures
import ch.nokillswit.infra.db.R2dbcDatabaseKey
import ch.nokillswit.infra.mail.mailAppUrl
import ch.nokillswit.infra.outbound.OUTBOUND_TARGET_TOADIE
import ch.nokillswit.infra.outbound.OutboundStats
import ch.nokillswit.infra.outbound.OutboundStatsKey
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStarted
import io.ktor.util.AttributeKey
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("ch.nokillswit.toadie.ToadieSweep")

/** The most rows one tick leases: at the default 15 s at most 80 calls a minute, Toadie's shared 120 a minute and our 80 per priority. */
internal const val OUTBOX_BATCH = 20

/** How long a leased row is left alone: a sweep that dies mid-tick leaves its rows to come back after this, never forever. */
internal const val OUTBOX_LEASE_MILLIS = 60_000L

/** This many transport failures in a row (Toadie is down or unreachable) end the tick: the rest of the batch keeps its lease. */
internal const val OUTBOX_MAX_TRANSPORT_FAILURES = 3

/** The failure code of a row whose ADR could not be read or built into a document (an exception of ours, isolated to that row). */
internal const val LOAD_FAILED = "LOAD_FAILED"

/** The failure code of a row that could not be built into a document (its reason stays in the debugger, not the log). */
internal const val UNBUILDABLE = "UNBUILDABLE"

/** The failure code of a row parked because Toadie holds the rule at a NEWER revision, or under another key, than the one we sent. */
internal const val DIVERGED = "DIVERGED"

/** What one tick did, for the tests and for a reader of the log. */
internal data class SweepTick(
    val delivered: Int = 0,
    val dropped: Int = 0,
    val failed: Int = 0,
    val rejected: Int = 0,
    val diverged: Int = 0,
    /** The tick stopped before the end of its batch (Toadie's limit, an outage, a deployment-wide refusal or our own database). */
    val endedEarly: Boolean = false,
    /** The tick did nothing: the sweep is backing off after a deployment-wide refusal. */
    val paused: Boolean = false,
)

/** How a failed push is handled (`adr-model.md` "Delivery"). */
private enum class Handling {
    /** The request itself is refused (`400`): this row's, for good. */
    PERMANENT,

    /** Deployment-wide (the key, a missing integration, a full registry): park the row, end the tick, back the whole sweep off. */
    SERVICE,

    /** Decided here, nothing was sent (a busy slot, our own cap, a disabled integration): no attempt, no backoff, end the tick. */
    LOCAL,
    TRANSIENT,
}

private fun ToadieFailure.handling() = when (this) {
    ToadieFailure.BAD_REQUEST -> Handling.PERMANENT
    ToadieFailure.UNAUTHORIZED, ToadieFailure.FORBIDDEN, ToadieFailure.NOT_FOUND, ToadieFailure.REGISTRY_FULL -> Handling.SERVICE
    ToadieFailure.BUSY, ToadieFailure.LOCAL_LIMIT, ToadieFailure.DISABLED -> Handling.LOCAL
    else -> Handling.TRANSIENT
}

/** Toadie's own limit is spent: more sends this tick would only be refused. */
private fun ToadieFailure.endsTick() = this == ToadieFailure.RATE_LIMITED

/** The failures that say Toadie cannot be reached or is failing (three in a row end the tick); anything it ANSWERED breaks the run. */
private fun ToadieFailure.isTransport() = when (this) {
    ToadieFailure.UNREACHABLE, ToadieFailure.TIMEOUT, ToadieFailure.SERVER_ERROR, ToadieFailure.BLOCKED,
    ToadieFailure.MALFORMED_RESPONSE,
    -> true
    else -> false
}

/**
 * The outbox sweep (`adr-model.md` "Delivery"): every tick leases at most [OUTBOX_BATCH] due rows in a short transaction (real changes
 * before the resync's), then sends each OUTSIDE any transaction ([ToadiePriority.BACKGROUND]), building the document from the ADR as it is
 * NOW. A push Toadie answers is settled with `DELETE ... WHERE generation = ?` (a change made during the send keeps its row), records
 * `rule_delivered_revision` and drops the summary cache's entry ([onDelivered]); `applied: false` at an equal revision is a delivery too,
 * but `applied: false` at a HIGHER revision (Toadie was restored, or holds another history), or under another key, is DIVERGED: audited,
 * counted and parked at the cap, never settled. Failures: a `400` and an unbuildable row are permanent for their row (the 1 h cap,
 * `rejected`, audited); a deployment-wide refusal (`401`, `403`, `404` on a PUT, the registry full) parks its row, ends the tick and
 * pauses the whole sweep by one backoff; our own busy slot or cap ends the tick and costs no attempt; everything else waits 30 s
 * doubling to 1 h; an exception while reading ONE ADR reschedules that row (`LOAD_FAILED`) and the batch continues.
 * Nothing here logs or audits a query, instructions, a reason, a URL or the key, and a log line names an exception by CLASS only.
 *
 * Time and randomness are injected ([clock], [random]); the loops that call [tick] and [resync] live in `configureToadieSweep`.
 */
internal class ToadieSweep(
    private val outbox: ToadieOutbox,
    private val client: ToadieClient,
    private val source: RuleSource,
    private val appUrl: String,
    private val stats: OutboundStats,
    private val onDelivered: (Long) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: () -> Double = Math::random,
) {
    /** When the sweep may send again after a deployment-wide refusal, and how many in a row; the loop's own coroutine only. */
    private var pausedUntil = 0L
    private var serviceFailures = 0

    /** One pass. A failure of our own database ends it (logged by class only); the rows stay for the next pass. */
    suspend fun tick(): SweepTick {
        if (clock() < pausedUntil) return SweepTick(paused = true)
        var done = SweepTick()
        val leased = catchingFailures(
            block = { outbox.lease(clock(), OUTBOX_BATCH, OUTBOX_LEASE_MILLIS) },
            onFailure = { e ->
                log.warn("Toadie outbox could not lease its rows: {}", e.javaClass.name)
                return done.copy(endedEarly = true)
            },
        )
        var transportFailures = 0
        for (row in leased) {
            val outcome = catchingFailures(
                block = { push(row) },
                onFailure = { e ->
                    log.warn("Toadie outbox could not settle a push: {}", e.javaClass.name)
                    return finish(done.copy(endedEarly = true))
                },
            )
            done = done.plus(outcome)
            val failure = (outcome as? Pushed.Failed)?.failure
            transportFailures = if (failure?.isTransport() == true) transportFailures + 1 else 0
            val stop = outcome is Pushed.Service || outcome is Pushed.Deferred || failure?.endsTick() == true ||
                transportFailures >= OUTBOX_MAX_TRANSPORT_FAILURES
            if (stop) return finish(done.copy(endedEarly = row != leased.last()))
        }
        return finish(done)
    }

    private fun SweepTick.plus(outcome: Pushed) = when (outcome) {
        is Pushed.Delivered -> copy(delivered = delivered + 1)
        is Pushed.Dropped -> copy(dropped = dropped + 1)
        is Pushed.Refused -> copy(rejected = rejected + 1)
        is Pushed.Service -> if (outcome.rejected) copy(rejected = rejected + 1) else copy(failed = failed + 1)
        is Pushed.Diverged -> copy(diverged = diverged + 1)
        is Pushed.Failed -> copy(failed = failed + 1)
        Pushed.Deferred -> this
    }

    /**
     * The end of a tick: a push that went through proves the deployment-wide trouble over (the pause and the registry-full flag clear, the
     * parked rows are due again), then the pending gauge the telemetry sampler reads (a failed step leaves the previous figure).
     */
    private suspend fun finish(tick: SweepTick): SweepTick {
        if (tick.delivered > 0) {
            serviceFailures = 0
            pausedUntil = 0
            stats.registryFull(OUTBOUND_TARGET_TOADIE, false)
            catchingFailures(
                block = { outbox.unpark(clock()) },
                onFailure = { log.warn("Toadie outbox could not wake its parked rows: {}", it.javaClass.name) },
            )
        }
        catchingFailures(
            block = { stats.pending(OUTBOUND_TARGET_TOADIE, outbox.pending()) },
            onFailure = { log.warn("Toadie outbox could not count its rows: {}", it.javaClass.name) },
        )
        return tick
    }

    /** Owes Toadie every rule it was ever given (the periodic full resync); the sweep drains the rows at its own pace. */
    suspend fun resync(): Int {
        val added = outbox.resync(clock())
        if (added > 0) log.info("Toadie resync: {} rule(s) queued", added)
        return added
    }

    private sealed interface Pushed {
        data object Delivered : Pushed

        data object Dropped : Pushed

        data object Refused : Pushed

        /** Nothing was sent (our own busy slot or cap): the row keeps its lease and no attempt is counted. */
        data object Deferred : Pushed

        data object Diverged : Pushed

        /** Deployment-wide: the row is parked and the sweep paused; [rejected] says which counter it belongs to. */
        data class Service(val rejected: Boolean) : Pushed

        /** A failed try that will be retried; [failure] is null for a row that could not be read or built (`LOAD_FAILED`). */
        data class Failed(val failure: ToadieFailure?) : Pushed
    }

    private suspend fun push(row: LeasedRule): Pushed {
        val input = catchingFailures(block = { source.load(row.adrId) }, onFailure = { return loadFailed(row, it) })
        val built = if (input == null) {
            RuleBuild.NotOwed
        } else {
            catchingFailures(block = { buildRuleDocument(input, appUrl) }, onFailure = { return loadFailed(row, it) })
        }
        val document = when (built) {
            RuleBuild.NotOwed -> {
                // An ADR that is gone or was never ACTIVE with a scope is not Toadie's: the row is dropped, nothing is sent.
                outbox.settle(row)
                return Pushed.Dropped
            }
            is RuleBuild.Unbuildable -> return refuse(row, input?.key.orEmpty(), UNBUILDABLE)
            is RuleBuild.Ready -> built.document
        }
        return when (val result = client.putRule(document, ToadiePriority.BACKGROUND)) {
            is ToadieResult.Ok -> acknowledged(row, document, result.value)
            is ToadieResult.Failed -> failed(row, document.key, result)
        }
    }

    /**
     * Toadie answered. A newer rule it already holds is an answer too (`applied` false at an EQUAL revision is a delivery), but one at a
     * HIGHER revision, or under another key, means its history is not ours (a restore, another deployment): that is [Pushed.Diverged].
     */
    private suspend fun acknowledged(row: LeasedRule, document: RuleDocument, answer: RuleResponse): Pushed {
        if (answer.key != document.key || (!answer.applied && answer.revision > document.revision)) {
            if (answer.key == document.key) source.markDelivered(row.adrId, document.revision)
            outbox.reschedule(row, clock() + OutboxBackoff.CAP_MILLIS, DIVERGED)
            stats.diverged(OUTBOUND_TARGET_TOADIE)
            audit(
                "toadie.push_diverged", "adrId" to row.adrId, "key" to document.key, "sentRevision" to document.revision,
                "acknowledgedRevision" to answer.revision,
            )
            log.warn("Toadie holds ADR {} at another revision than ours (attempt {})", row.adrId, row.attempts + 1)
            return Pushed.Diverged
        }
        // The marker and the cache first, the settle last: a crash in between only re-sends a harmless duplicate.
        source.markDelivered(row.adrId, document.revision)
        onDelivered(row.adrId)
        outbox.settle(row)
        stats.delivered(OUTBOUND_TARGET_TOADIE)
        if (answer.applied) {
            audit("toadie.rule_pushed", "adrId" to row.adrId, "key" to document.key, "revision" to document.revision, "applied" to true)
        }
        return Pushed.Delivered
    }

    private suspend fun loadFailed(row: LeasedRule, cause: Exception): Pushed {
        outbox.reschedule(row, clock() + OutboxBackoff.delayMillis(row.attempts, null, random), LOAD_FAILED)
        stats.failed(OUTBOUND_TARGET_TOADIE)
        log.warn("Toadie rule push could not read ADR {}: {} (attempt {})", row.adrId, cause.javaClass.name, row.attempts + 1)
        return Pushed.Failed(null)
    }

    private suspend fun failed(row: LeasedRule, key: String, result: ToadieResult.Failed): Pushed {
        val failure = result.failure
        return when (failure.handling()) {
            Handling.PERMANENT -> refuse(row, key, failure.name)
            Handling.SERVICE -> parkService(row, key, failure)
            Handling.LOCAL -> Pushed.Deferred
            Handling.TRANSIENT -> {
                outbox.reschedule(row, clock() + OutboxBackoff.delayMillis(row.attempts, result.retryAfterSeconds, random), failure.name)
                stats.failed(OUTBOUND_TARGET_TOADIE)
                log.warn("Toadie rule push failed: ADR {} {} (attempt {})", row.adrId, failure, row.attempts + 1)
                Pushed.Failed(failure)
            }
        }
    }

    /**
     * A refusal that is about the DEPLOYMENT, not this rule (the key, a missing integration, a full registry): the row is parked at the
     * cap with the code, the tick ends (the rest of the batch keeps its lease), and the whole sweep backs off by one growing delay; ONE
     * audit line and ONE WARN per tick. A later push that goes through wakes the parked rows ([finish]).
     */
    private suspend fun parkService(row: LeasedRule, key: String, failure: ToadieFailure): Pushed {
        outbox.reschedule(row, clock() + OutboxBackoff.CAP_MILLIS, failure.name)
        pausedUntil = clock() + OutboxBackoff.delayMillis(serviceFailures++, null, random)
        val rejected = failure == ToadieFailure.NOT_FOUND || failure == ToadieFailure.REGISTRY_FULL
        if (rejected) stats.rejected(OUTBOUND_TARGET_TOADIE) else stats.failed(OUTBOUND_TARGET_TOADIE)
        when (failure) {
            ToadieFailure.REGISTRY_FULL -> {
                stats.registryFull(OUTBOUND_TARGET_TOADIE, true)
                audit("toadie.registry_full", "adrId" to row.adrId, "key" to key)
            }
            ToadieFailure.NOT_FOUND -> audit("toadie.push_rejected", "adrId" to row.adrId, "key" to key, "code" to failure.name)
            else -> audit("toadie.auth_rejected", "code" to failure.name)
        }
        log.warn("Toadie refused the push of ADR {} for the whole deployment: {} (sweep paused)", row.adrId, failure)
        return Pushed.Service(rejected)
    }

    /** A push Toadie will never accept as it stands (or one we cannot build): the 1 h cap, counted `rejected`, audited by code. */
    private suspend fun refuse(row: LeasedRule, key: String, code: String): Pushed {
        outbox.reschedule(row, clock() + OutboxBackoff.CAP_MILLIS, code)
        stats.rejected(OUTBOUND_TARGET_TOADIE)
        audit("toadie.push_rejected", "adrId" to row.adrId, "key" to key, "code" to code)
        log.warn("Toadie rule push refused: ADR {} {} (attempt {})", row.adrId, code, row.attempts + 1)
        return Pushed.Refused
    }
}

/** The resync's first run: a minute after start (a rule lost while the process was down is re-sent soon), then every interval. */
internal const val RESYNC_FIRST_DELAY_MILLIS = 60_000L

/** Published once the sweep loops run: `ToadieSweepWiringTest`'s "loop started" seam and the handle a test ticks by hand. */
internal val ToadieSweepKey = AttributeKey<ToadieSweep>("ToadieSweep")

/**
 * The outbox sweep's module (registered after the notifications sweep): starts on [ApplicationStarted], on the ONE background scope
 * (`infra/BackgroundScope.kt`), only when the integration is enabled and `toadie.outbox.enabled` is true (the test harness turns it off:
 * no booted app sends from the shared database). Two loops: [ToadieSweep.tick] every `toadie.outbox.intervalSeconds` (at least 15: the
 * 20 rows of a tick must fit the 80 calls a minute the background priority may use), and the resync [RESYNC_FIRST_DELAY_MILLIS] after
 * start and then every `toadie.resyncIntervalSeconds`. A failed pass is logged (class only) and retried at the next.
 * The ADR source and the cache callback are published by the composition root ([RuleSourceKey], [RuleDeliveredKey]).
 */
fun Application.configureToadieSweep() {
    val config = attributes[ToadieConfigKey]
    if (!config.enabled || !config.outboxEnabled) return
    monitor.subscribe(ApplicationStarted) { app ->
        val sweep = ToadieSweep(
            outbox = ToadieOutbox(app.attributes[R2dbcDatabaseKey]),
            client = app.attributes[ToadieClientKey],
            source = app.attributes[RuleSourceKey],
            appUrl = checkNotNull(app.mailAppUrl()) { "toadie.enabled requires mail.appUrl" },
            stats = app.attributes[OutboundStatsKey],
            onDelivered = app.attributes[RuleDeliveredKey],
        )
        app.attributes.put(ToadieSweepKey, sweep)
        val scope = app.backgroundScope("hammurabi-toadie-outbox")
        scope.launch {
            while (isActive) {
                catchingFailures(
                    block = { sweep.tick() },
                    onFailure = { log.warn("The Toadie outbox sweep failed: {}", it.javaClass.name) },
                )
                delay(config.outboxIntervalSeconds * MILLIS_PER_SECOND)
            }
        }
        scope.launch {
            delay(RESYNC_FIRST_DELAY_MILLIS)
            while (isActive) {
                catchingFailures(block = { sweep.resync() }, onFailure = { log.warn("The Toadie resync failed: {}", it.javaClass.name) })
                delay(config.resyncIntervalSeconds * MILLIS_PER_SECOND)
            }
        }
    }
}

private const val MILLIS_PER_SECOND = 1_000L
