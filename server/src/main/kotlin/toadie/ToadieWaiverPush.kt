package ch.nokillswit.toadie

import ch.nokillswit.audit.audit
import ch.nokillswit.infra.catchingFailures
import ch.nokillswit.infra.outbound.OUTBOUND_TARGET_TOADIE
import ch.nokillswit.infra.outbound.OutboundStats
import org.slf4j.LoggerFactory
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

private val log = LoggerFactory.getLogger("ch.nokillswit.toadie.ToadieSweep")

/** The failure code of a waiver row whose rule Toadie has not acknowledged yet: the rule goes first, the set retries with the backoff. */
internal const val RULE_PENDING = "RULE_PENDING"

/**
 * The send of one `WAIVERS` outbox row (6.5, `adr-model.md` "Waivers" > "Delivery"), the waiver set's sibling of the rule push in
 * [ToadieSweep]: the set is read and built at SEND time in one snapshot, then PUT whole under the ADR's rule key with priority
 * BACKGROUND, and a failure goes through the same [PushOutcomes] as the rule's, apart from what a waiver set means differently:
 *
 * - **Nothing owed** (`waiver_revision` 0, or no such ADR): the row is dropped, nothing is sent.
 * - **The rule is not acknowledged yet**: nothing is sent; a `RULE` row is made sure to wait ([ToadieOutbox.requeueRule]) and this row
 *   retries with the transient backoff (`RULE_PENDING`).
 * - **`404`** (CR-C: only while no rule was ever pushed under the key, Toadie lost it): the rule is requeued (due now) and this row
 *   retries as a transient failure; the sweep is NOT paused and the batch goes on, because the cause is this ADR's rule, not the
 *   deployment. A deployment that really is broken is found by the rule's own push (`404` parks and pauses as ever).
 * - **`400`, `413`, the registry full** (`urn:toadie:conformance-registry-full`, the 64 MiB of waiver text), an unbuildable set: permanent
 *   for this row; the 1 h cap, `rejected`, audited `toadie.waivers_rejected` with the code. Never a retry loop, and the parked row is not
 *   woken by a delivery (`ToadieOutbox` UNPARK).
 * - **`401`/`403`**: deployment-wide, the shared path (`toadie.auth_rejected`, the pause).
 * - **A delivery** (`applied` true or false at an equal revision): the cache drops ([onDelivered]), the row settles, and only an applied
 *   one is audited (`toadie.waivers_pushed`: ids, key, revision and the NUMBER of waivers, never a reason, a name or a link).
 * - **Diverged** (`applied: false` at a HIGHER revision: Toadie's set is not ours, a restore): audited `toadie.waivers_diverged` and
 *   counted, and, unlike the rule's park, REPAIRED: the set is whole-replace and Hammurabi is its only writer, so [WaiverSource.lift]
 *   moves our revision past Toadie's and owes the set again, ONCE per owed set (the row is marked [LIFTED]; a second divergence parks it
 *   `DIVERGED` for the hour). An answer under another key is parked `DIVERGED` and repaired by nobody. A revision above 2^53 or more than
 *   a million above ours is `MALFORMED_RESPONSE`: parked and audited (`toadie.waivers_rejected`), never lifted towards.
 */
internal class ToadieWaiverPush(
    private val outbox: ToadieOutbox,
    private val client: ToadieClient,
    private val source: WaiverSource,
    private val appUrl: String,
    private val stats: OutboundStats,
    private val onDelivered: (Long) -> Unit,
    private val clock: () -> Long,
    private val outcomes: PushOutcomes,
) {
    suspend fun push(row: LeasedRule): Pushed {
        val today = LocalDate.ofInstant(Instant.ofEpochMilli(clock()), ZoneOffset.UTC)
        val input = catchingFailures(block = { source.load(row.adrId, today) }, onFailure = { return outcomes.loadFailed(row, it) })
        val built = if (input == null) {
            WaiverBuild.NotOwed
        } else {
            catchingFailures(block = { buildWaiverSet(input, appUrl, today) }, onFailure = { return outcomes.loadFailed(row, it) })
        }
        val ready = when (built) {
            WaiverBuild.NotOwed -> {
                outbox.settle(row)
                return Pushed.Dropped
            }
            WaiverBuild.RulePending -> return awaitRule(row)
            is WaiverBuild.Unbuildable -> return outcomes.refuse(row, input?.key.orEmpty(), UNBUILDABLE)
            is WaiverBuild.Ready -> built
        }
        return when (val result = client.putWaivers(ready.key, ready.document, ToadiePriority.BACKGROUND)) {
            is ToadieResult.Ok -> acknowledged(row, ready, result.value)
            is ToadieResult.Failed -> failed(row, ready.key, result)
        }
    }

    /** The set cannot go before its rule: make sure a rule row waits, and try this one again later (transient, counted `failed`). */
    private suspend fun awaitRule(row: LeasedRule): Pushed {
        outbox.requeueRule(row.adrId, clock())
        outbox.reschedule(row, outcomes.retryAt(row), RULE_PENDING)
        stats.failed(OUTBOUND_TARGET_TOADIE)
        log.warn("Toadie waivers push waits for its rule: ADR {} (attempt {})", row.adrId, row.attempts + 1)
        return Pushed.Failed(null)
    }

    private suspend fun failed(row: LeasedRule, key: String, result: ToadieResult.Failed): Pushed = when (result.failure) {
        ToadieFailure.NOT_FOUND -> ruleMissing(row)
        // A full registry is deployment-wide for a rule, but a waiver set is refused per row here (1 h, no pause): see the class doc.
        ToadieFailure.REGISTRY_FULL -> {
            outcomes.raiseRegistryFull()
            outcomes.refuse(row, key, ToadieFailure.REGISTRY_FULL.name)
        }
        else -> outcomes.failed(row, key, result)
    }

    /** Toadie holds no rule under the key (CR-C): the rule is owed again, this set tries again later, and the batch goes on. */
    private suspend fun ruleMissing(row: LeasedRule): Pushed {
        outbox.requeueRule(row.adrId, clock())
        outbox.reschedule(row, outcomes.retryAt(row), ToadieFailure.NOT_FOUND.name)
        stats.failed(OUTBOUND_TARGET_TOADIE)
        log.warn("Toadie waivers push found no rule: ADR {} (attempt {}); the rule is queued again", row.adrId, row.attempts + 1)
        return Pushed.Failed(ToadieFailure.NOT_FOUND)
    }

    private suspend fun acknowledged(row: LeasedRule, ready: WaiverBuild.Ready, answer: WaiversResponse): Pushed {
        val sent = ready.document.revision
        // A revision Toadie could not honestly hold is no answer: park it and never lift towards it (it would push OUR counter there).
        if (answer.revision > MAX_ACKNOWLEDGED_REVISION || answer.revision - sent > MAX_REVISION_LEAP) {
            return outcomes.refuse(row, ready.key, ToadieFailure.MALFORMED_RESPONSE.name)
        }
        val higher = !answer.applied && answer.revision > sent
        if (answer.key != ready.key || higher) return diverged(row, ready, answer)
        // The cache first, the settle last: a crash in between only re-sends a harmless duplicate (applied: false at an equal revision).
        onDelivered(row.adrId)
        outbox.settle(row)
        stats.delivered(OUTBOUND_TARGET_TOADIE)
        if (answer.applied) {
            audit(
                "toadie.waivers_pushed", "adrId" to row.adrId, "key" to ready.key, "revision" to sent,
                "count" to ready.document.waivers.size,
            )
        }
        return Pushed.Delivered
    }

    /**
     * Toadie holds the set at another revision than ours: audited and counted. A HIGHER revision under OUR key is repaired at once (our
     * revision is lifted past it and the set owed again, which also moves the row to a newer generation, so nothing is settled or
     * rescheduled here), but ONCE per owed set: a row that a lift owed again ([LIFTED]) or that was parked here ([DIVERGED]) answered as
     * diverged AGAIN parks at the cap, as the rule's does, so a Toadie that keeps raising its revision costs one lift and an hourly
     * retry, never a loop. Anything else (another key) parks the row too and is repaired by nobody.
     */
    private suspend fun diverged(row: LeasedRule, ready: WaiverBuild.Ready, answer: WaiversResponse): Pushed {
        stats.diverged(OUTBOUND_TARGET_TOADIE)
        audit(
            "toadie.waivers_diverged", "adrId" to row.adrId, "key" to ready.key, "sentRevision" to ready.document.revision,
            "acknowledgedRevision" to answer.revision,
        )
        log.warn("Toadie holds the waivers of ADR {} at another revision than ours (attempt {})", row.adrId, row.attempts + 1)
        val liftable = answer.key == ready.key && row.lastError != LIFTED && row.lastError != DIVERGED
        if (liftable) {
            source.lift(row.adrId, answer.revision, clock())
        } else {
            outbox.reschedule(row, clock() + OutboxBackoff.CAP_MILLIS, DIVERGED)
        }
        return Pushed.Diverged
    }
}

/** 2^53: the largest revision a JSON number carries exactly, so the most a peer can honestly acknowledge. */
private const val MAX_ACKNOWLEDGED_REVISION = 1L shl 53

/** The most Toadie's acknowledged revision may lie above the one we sent: a restore is a handful of revisions, not a million. */
private const val MAX_REVISION_LEAP = 1_000_000L
