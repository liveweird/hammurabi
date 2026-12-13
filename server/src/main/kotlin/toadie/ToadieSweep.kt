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
 * The outbox sweep (`adr-model.md` "Delivery"): every tick leases at most [OUTBOX_BATCH] due rows of either kind in a short transaction
 * (real changes before the resync's, a rule before a waiver set), then sends each OUTSIDE any transaction ([ToadiePriority.BACKGROUND]),
 * building the document from the ADR as it is NOW. A `RULE` row is sent here; a `WAIVERS` row goes to [ToadieWaiverPush] (the same
 * rules, its own outcomes). A push Toadie answers is settled with `DELETE ... WHERE generation = ?` (a change made during the send keeps
 * its row), records `rule_delivered_revision` (the rule) and drops the summary cache's entry ([onDelivered]); `applied: false` at an
 * equal revision is a delivery too, but `applied: false` at a HIGHER revision (Toadie was restored, or holds another history), or under
 * another key, is DIVERGED: audited, counted and parked at the cap, never settled. Failures ([PushOutcomes]): a `400` and an unbuildable
 * row are permanent for their row (the 1 h cap, `rejected`, audited), and so is a full registry (the flag is raised too: no pause, and
 * no delivery wakes the row); a deployment-wide refusal (`401`, `403`, `404` on a rule PUT) parks its row, ends the tick and pauses the
 * whole sweep by one backoff; our own busy slot or cap ends the tick and costs
 * no attempt; everything else waits 30 s doubling to 1 h; an exception while reading ONE ADR reschedules that row (`LOAD_FAILED`) and
 * the batch continues. Nothing here logs or audits a query, instructions, a reason, a name, a URL or the key, and a log line names an
 * exception by CLASS only.
 *
 * Time and randomness are injected ([clock], and the backoff's jitter); the loops that call [tick] and [resync] live in
 * `configureToadieSweep`.
 */
internal class ToadieSweep(
    private val outbox: ToadieOutbox,
    private val client: ToadieClient,
    private val source: RuleSource,
    waivers: WaiverSource,
    private val appUrl: String,
    private val stats: OutboundStats,
    private val onDelivered: (Long) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    random: () -> Double = Math::random,
) {
    private val outcomes = PushOutcomes(outbox, stats, clock, random)
    /** The ADRs whose RULE push was delivered in this tick, with whether Toadie applied it (the sweep's loop only). */
    private val appliedRules = mutableMapOf<Long, Boolean>()
    private val waiverPush = ToadieWaiverPush(outbox, client, waivers, appUrl, stats, onDelivered, clock, outcomes)

    /** One pass. A failure of our own database ends it (logged by class only); the rows stay for the next pass. */
    suspend fun tick(): SweepTick {
        if (outcomes.paused()) return SweepTick(paused = true)
        outcomes.beginTick()
        var done = SweepTick()
        val leased = catchingFailures(
            block = { outbox.lease(clock(), OUTBOX_BATCH, OUTBOX_LEASE_MILLIS) },
            onFailure = { e ->
                log.warn("Toadie outbox could not lease its rows: {}", e.javaClass.name)
                return done.copy(endedEarly = true)
            },
        )
        var transportFailures = 0
        appliedRules.clear()
        for (row in leased) {
            val outcome = catchingFailures(
                block = { push(row) },
                onFailure = { e ->
                    log.warn("Toadie outbox could not settle a push: {}", e.javaClass.name)
                    return finish(done.copy(endedEarly = true), refused = false)
                },
            )
            done = done.plus(outcome)
            val failure = (outcome as? Pushed.Failed)?.failure
            transportFailures = if (failure?.isTransport() == true) transportFailures + 1 else 0
            val stop = outcome is Pushed.Service || outcome is Pushed.Deferred || failure?.endsTick() == true ||
                transportFailures >= OUTBOX_MAX_TRANSPORT_FAILURES
            // A deployment-wide refusal ends the tick, and a delivery earlier in it proves nothing against it: no resume, no unpark.
            if (stop) return finish(done.copy(endedEarly = row != leased.last()), refused = outcome is Pushed.Service)
        }
        return finish(done, refused = false)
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
     * The end of a tick: a push that went through proves the deployment-wide trouble over (the pause clears, the parked rows are due
     * again, and the sets waiting for a rule delivered in the tick are woken: [ToadieOutbox.wakeSets]), unless the same tick ended in a
     * deployment-wide refusal ([refused]: that is the newer evidence, and the pause it set stands). The registry-full flag clears with
     * it only when NO row is left parked as registry-full: a rule or a set found the registry full in this tick
     * ([PushOutcomes.registryFullRaised]) or in an earlier one (a row still parked for its hour, [ToadieOutbox.registryFullParked]; a
     * failed read keeps the flag up); then the pending gauge the telemetry sampler reads (a failed step leaves the previous figure).
     */
    private suspend fun finish(tick: SweepTick, refused: Boolean): SweepTick {
        if (tick.delivered > 0 && !refused) {
            outcomes.resume()
            if (!outcomes.registryFullRaised && !registryFullStillParked()) stats.registryFull(OUTBOUND_TARGET_TOADIE, false)
            catchingFailures(
                block = {
                    outbox.unpark(clock())
                    outbox.wakeSets(clock(), appliedRules)
                },
                onFailure = { log.warn("Toadie outbox could not wake its parked rows: {}", it.javaClass.name) },
            )
        }
        catchingFailures(
            block = { stats.pending(OUTBOUND_TARGET_TOADIE, outbox.pending()) },
            onFailure = { log.warn("Toadie outbox could not count its rows: {}", it.javaClass.name) },
        )
        return tick
    }

    /** Whether a row is still parked as registry-full; a failed read says yes (the flag is only cleared on evidence). */
    private suspend fun registryFullStillParked(): Boolean = catchingFailures(
        block = { outbox.registryFullParked() },
        onFailure = {
            log.warn("Toadie outbox could not look for registry-full rows: {}", it.javaClass.name)
            true
        },
    )

    /** Owes Toadie every rule it was ever given and every waiver set (the periodic full resync); the sweep drains them at its own pace. */
    suspend fun resync(): Int {
        val added = outbox.resync(clock())
        if (added > 0) log.info("Toadie resync: {} push(es) queued", added)
        return added
    }

    private suspend fun push(row: LeasedRule): Pushed = if (row.kind == KIND_WAIVERS) waiverPush.push(row) else pushRule(row)

    private suspend fun pushRule(row: LeasedRule): Pushed {
        val input = catchingFailures(block = { source.load(row.adrId) }, onFailure = { return outcomes.loadFailed(row, it) })
        val built = if (input == null) {
            RuleBuild.NotOwed
        } else {
            catchingFailures(block = { buildRuleDocument(input, appUrl) }, onFailure = { return outcomes.loadFailed(row, it) })
        }
        val document = when (built) {
            RuleBuild.NotOwed -> {
                // An ADR that is gone or was never ACTIVE with a scope is not Toadie's: the row is dropped, nothing is sent.
                outbox.settle(row)
                return Pushed.Dropped
            }
            is RuleBuild.Unbuildable -> return outcomes.refuse(row, input?.key.orEmpty(), UNBUILDABLE)
            is RuleBuild.Ready -> built.document
        }
        return when (val result = client.putRule(document, ToadiePriority.BACKGROUND)) {
            is ToadieResult.Ok -> acknowledged(row, document, result.value)
            is ToadieResult.Failed -> outcomes.failed(row, document.key, result)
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
        appliedRules[row.adrId] = answer.applied
        stats.delivered(OUTBOUND_TARGET_TOADIE)
        if (answer.applied) {
            audit("toadie.rule_pushed", "adrId" to row.adrId, "key" to document.key, "revision" to document.revision, "applied" to true)
        }
        return Pushed.Delivered
    }
}

/** The resync's first run: a minute after start (a rule lost while the process was down is re-sent soon), then every interval. */
internal const val RESYNC_FIRST_DELAY_MILLIS = 60_000L

/** Published once the sweep loops run: `ToadieSweepWiringTest`'s "loop started" seam and the handle a test ticks by hand. */
internal val ToadieSweepKey = AttributeKey<ToadieSweep>("ToadieSweep")

/**
 * The outbox sweep's module (registered after the notifications sweep): starts on [ApplicationStarted], on the ONE background scope
 * (`infra/BackgroundScope.kt`), only when the integration is enabled and `toadie.outbox.enabled` is true (the test harness turns it off:
 * no booted app sends from the shared database). Two loops: [ToadieSweep.tick] every `toadie.outbox.intervalSeconds` (at least 15 in
 * production: the 20 rows of a tick must fit the 80 calls a minute the background priority may use; 1 in development, for the e2e
 * stack), and the resync [RESYNC_FIRST_DELAY_MILLIS] after start and then every `toadie.resyncIntervalSeconds`. A failed pass is
 * logged (class only) and retried at the next.
 * The ADR sources and the cache callback are published by the composition root ([RuleSourceKey], [WaiverSourceKey], [RuleDeliveredKey]).
 */
fun Application.configureToadieSweep() {
    val config = attributes[ToadieConfigKey]
    if (!config.enabled || !config.outboxEnabled) return
    monitor.subscribe(ApplicationStarted) { app ->
        val sweep = ToadieSweep(
            outbox = ToadieOutbox(app.attributes[R2dbcDatabaseKey]),
            client = app.attributes[ToadieClientKey],
            source = app.attributes[RuleSourceKey],
            waivers = app.attributes[WaiverSourceKey],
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
