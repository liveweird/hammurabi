package ch.nokillswit.notifications

import ch.nokillswit.adrs.AdrService
import ch.nokillswit.adrs.AdrStatus
import ch.nokillswit.adrs.ConformanceAnswer
import ch.nokillswit.adrs.ConformanceFailure
import ch.nokillswit.adrs.ConformanceGateway
import ch.nokillswit.adrs.adrKey
import ch.nokillswit.audit.audit
import ch.nokillswit.infra.config.requireConfigLong
import ch.nokillswit.infra.db.active
import ch.nokillswit.infra.db.nowMillis
import io.ktor.server.config.ApplicationConfig
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.notExists
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("ch.nokillswit.notifications.ConformanceReports")

/** The config key of the report period, validated on every boot ([conformanceReportIntervalSeconds]). */
private const val INTERVAL_KEY = "notifications.conformanceReport.intervalSeconds"

/** The shortest period that is not off: a minute (the e2e and the joint check run on it; a week is the default). */
internal const val MIN_REPORT_INTERVAL_SECONDS = 60L

/** The longest period: 30 days. */
internal const val MAX_REPORT_INTERVAL_SECONDS = 2_592_000L

/** The most ADRs one tick reads from Toadie, one call each: at the sweep's 60 s default, 1000 rules take about 100 minutes. */
internal const val REPORT_BATCH = 10

/** An ADR whose answer was about ITS rule alone, or whose call a rule can make fail (a 5xx, a timeout), is left alone this long. */
internal const val REPORT_RETRY_MILLIS = 3_600_000L

/** The longest the pass waits after a failure of Toadie's or the network that is not one rule's (the interval, when shorter). */
internal const val REPORT_PAUSE_MILLIS = 900_000L

/** 1970-01-05T00:00Z, the first Monday of the epoch: the anchor every period is counted from (epoch zero was a Thursday). */
private const val MONDAY_ANCHOR_MILLIS = 345_600_000L

/** Published once the sweep has built the pass: `NotificationSweepTest`'s handle to run it by hand. A TEST seam; nothing else reads it. */
internal val ConformanceReportsKey = AttributeKey<ConformanceReports>("ConformanceReports")

/**
 * The report period [intervalSeconds] long that contains [nowMillis], as its first instant: whole periods counted from a Monday 00:00 UTC,
 * so the default (a week) is a calendar week from Monday, and a short interval (the e2e's minute) gives short buckets on the same anchor.
 */
internal fun reportPeriodStart(nowMillis: Long, intervalSeconds: Long): Long {
    val interval = intervalSeconds * 1000
    return MONDAY_ANCHOR_MILLIS + Math.floorDiv(nowMillis - MONDAY_ANCHOR_MILLIS, interval) * interval
}

/**
 * `notifications.conformanceReport.intervalSeconds` (`CONFORMANCE_REPORT_INTERVAL_SECONDS`): `0` is off, otherwise 60..2592000. A value
 * the pass could not honour (1..59) refuses to start, naming the key, as every notification setting does.
 */
internal fun conformanceReportIntervalSeconds(config: ApplicationConfig): Long {
    val seconds = requireConfigLong(config, INTERVAL_KEY, min = 0, max = MAX_REPORT_INTERVAL_SECONDS)
    check(seconds == 0L || seconds >= MIN_REPORT_INTERVAL_SECONDS) {
        "Config \"$INTERVAL_KEY\" must be 0 (off) or between $MIN_REPORT_INTERVAL_SECONDS and " +
            "$MAX_REPORT_INTERVAL_SECONDS (was \"$seconds\")"
    }
    return seconds
}

/**
 * Stamps the marker for THIS period and answers whether THIS call did: the first report for an ADR inserts, a later period overwrites (and
 * clears a hold-back), a period the marker already holds changes nothing (no row returned). Under the ADR's row lock, so two passes
 * racing for one ADR serialise and the second finds the first's period.
 */
private const val MARK_REPORTED = """
INSERT INTO adr_conformance_reports (adr_id, period_start, reported_at, retry_at) VALUES (CAST(? AS int4), CAST(? AS int8), CAST(? AS int8), 0)
ON CONFLICT (adr_id) DO UPDATE SET period_start = EXCLUDED.period_start, reported_at = EXCLUDED.reported_at, retry_at = 0
WHERE adr_conformance_reports.period_start < EXCLUDED.period_start
RETURNING adr_id"""

/**
 * Holds one ADR back until [HOLD_BACK]'s `retry_at`: a row made for this alone has period 0, so it stays a candidate once the hold passes.
 * A marker that exists keeps its period.
 */
private const val HOLD_BACK = """
INSERT INTO adr_conformance_reports (adr_id, period_start, reported_at, retry_at) VALUES (CAST(? AS int4), 0, 0, CAST(? AS int8))
ON CONFLICT (adr_id) DO UPDATE SET retry_at = EXCLUDED.retry_at"""

/** The failures that pause the pass AND hold the ADR that met them: a rule can cause these (the others are the deployment's). */
private val ADR_CAUSED_FAILURES = setOf(ConformanceFailure.SERVER_ERROR, ConformanceFailure.TIMEOUT)

/** What the pass takes from one summary: the two counts the report is about. */
private class Owed(val nonCompliant: Int, val stale: Int) {
    val any: Boolean get() = nonCompliant > 0 || stale > 0
}

/**
 * What reading one ADR's summary came to: counts, a hold-back for this ADR alone, a LOCAL answer that ends the pass at once, or a
 * failure that ends it AND pauses it.
 */
private sealed interface Reading {
    class Counts(val owed: Owed) : Reading

    data object HoldBack : Reading

    /** Nothing was sent (the one background slot was taken, or the client's own budget spent): end the pass, no pause, stamp or hold. */
    class Skip(val failure: ConformanceFailure) : Reading

    class Pause(val failure: ConformanceFailure) : Reading
}

private class Due(val id: UInt, val number: Int)

/**
 * The weekly conformance report (1.5.0; `adr-model.md` "Notifications"; `ExpiryReminders`' shape): an `ACTIVE` ADR whose rule Toadie was
 * given is read once per period (calendar buckets of [intervalSeconds] from a Monday 00:00 UTC, [reportPeriodStart]) and, when it has
 * anything owed (a non-compliant or an overdue record: `NON_COMPLIANT` or `STALE` above zero), notifies its Driver and Approver with the
 * two counts as the notice's `detail`, `"<nonCompliant>,<stale>"`. Counts only: a broken scope is not part of it. Nothing owed stamps the
 * marker (`adr_conformance_reports`, V25, one row per ADR) silently: an all-clear mail every week trains people to ignore it.
 *
 * **What it costs Toadie:** at most [REPORT_BATCH] ADRs a tick, read one after another through the gateway at BACKGROUND priority (a
 * person's read keeps its own reserve) and NEVER inside a transaction. Toadie not answering at all (unreachable, slow, a limit of
 * Toadie's, an integration key it refuses, the outbound guard) stamps nothing, sends nothing and ENDS the pass, which then waits
 * `min(15 minutes, interval)` ([pausedUntil], per process): a period with no answer is skipped, not made up. The two LOCAL answers, where
 * nothing was sent (BUSY: the client's one background slot, which the outbox sweep and its resync also use, stayed taken; LOCAL_LIMIT: the
 * client's own per-minute budget was spent), end the pass WITHOUT a pause and stamp or hold nothing: the next sweep tick simply tries
 * again (a pause would let the routine outbox resync slide the reports for hours). A `5xx` or a timeout also holds the ADR it met for an
 * hour (a rule that always fails would otherwise stay first and starve the rest). An answer about THIS rule alone (Toadie holds no such
 * rule, refuses its request, answers something malformed, or has not reconciled the rule yet) holds that ADR back for an hour and the
 * pass goes on. [intervalSeconds] 0, or
 * a gateway that is not [ConformanceGateway.enabled], makes no query at all.
 *
 * **What it writes:** per ADR ONE transaction: the budget reservation (charged to the ADR's Approver, the system-notice rule; only when a
 * notice is coming), then the ADR's row under its lock, re-checked (still `ACTIVE`, rule still delivered: the read ran outside any lock),
 * then the marker's upsert, which decides (a pass that raced and lost makes nothing), then the notice. Safe on several replicas. Time is
 * the injected [clock], so tests run it deterministically; [afterRead] is a TEST seam that runs between the read and the lock.
 */
internal class ConformanceReports(
    private val database: R2dbcDatabase,
    private val notices: NotificationService,
    private val gateway: ConformanceGateway,
    private val intervalSeconds: Long,
    private val clock: () -> Long = ::nowMillis,
    private val afterRead: suspend (UInt) -> Unit = {},
) {
    private object Markers : Table("adr_conformance_reports") {
        val adrId = reference("adr_id", AdrService.Adrs)
        val periodStart = long("period_start")
        val retryAt = long("retry_at")
    }

    private val adrs = AdrService.Adrs

    /** Until when the pass leaves Toadie alone after a failure that was not one rule's and not local (the sweep's coroutine writes it). */
    @Volatile
    private var pausedUntil = 0L

    /** Reads and reports the next candidates; answers how many ADRs THIS call stamped (a zero-count one included). */
    suspend fun run(): Int {
        if (intervalSeconds <= 0 || !gateway.enabled) return 0
        val now = clock()
        if (now < pausedUntil) return 0
        val period = reportPeriodStart(now, intervalSeconds)
        var stamped = 0
        for (due in candidates(period, now)) {
            when (val reading = read(due)) {
                is Reading.Pause -> {
                    // A 5xx or a timeout may be THIS rule's doing (a query that always fails or never finishes): hold the ADR back too, or
                    // it stays first in id order and every ADR behind it waits for it forever. The deployment-wide failures hold nothing.
                    if (reading.failure in ADR_CAUSED_FAILURES) quietly(due) { holdBack(due.id) }
                    pausedUntil = clock() + minOf(REPORT_PAUSE_MILLIS, intervalSeconds * 1000)
                    // The code only: never the answer's text, never an address (observability.md). In the BLOCKED case nothing was sent.
                    log.warn("Conformance reports paused: {}", reading.failure.name)
                    return stamped
                }
                // Nothing was sent: no pause, no hold, no stamp. The next tick tries this ADR again (it is still first in id order).
                is Reading.Skip -> {
                    log.debug("Conformance reports ended without a call: {}", reading.failure.name)
                    return stamped
                }
                Reading.HoldBack -> quietly(due) { holdBack(due.id) }
                is Reading.Counts -> if (quietly(due) { afterRead(due.id); settle(due, period, reading.owed) } == true) stamped++
            }
        }
        return stamped
    }

    private suspend fun candidates(period: Long, now: Long): List<Due> = suspendTransaction(database) {
        adrs.select(adrs.id, adrs.number).where {
            adrs.active() and (adrs.status eq AdrStatus.ACTIVE.name) and adrs.ruleDeliveredRevision.isNotNull() and
                notExists(Markers.select(Markers.adrId).where {
                    (Markers.adrId eq adrs.id) and ((Markers.periodStart greaterEq period) or (Markers.retryAt greater now))
                })
        }.orderBy(adrs.id).limit(REPORT_BATCH).map { Due(it[adrs.id].value, it[adrs.number]) }.toList()
    }

    /** The one call to Toadie, outside any transaction. */
    private suspend fun read(due: Due): Reading = when (val answer = gateway.summary(adrKey(due.number), background = true)) {
        // A rule Toadie has not reconciled yet (`lastReconciledAt` null) has no counts to speak of: zero would be stamped as "all clear"
        // for the whole period, so it is held back like a rule Toadie does not hold, and read again once Toadie has data.
        is ConformanceAnswer.Ok -> answer.value?.takeIf { it.lastReconciledAt != null }?.let {
            Reading.Counts(Owed(it.byStatus["NON_COMPLIANT"] ?: 0, it.byStatus["STALE"] ?: 0))
        } ?: Reading.HoldBack
        is ConformanceAnswer.Unavailable -> classify(answer.failure)
    }

    /**
     * Every failure is classified explicitly (no `else`: a new code must be decided here). About THIS rule alone: hold the ADR back. Local
     * (nothing was sent): end the pass, no pause. Everything else came from Toadie or the network (or BLOCKED, which the guard will keep
     * refusing, and DISABLED, which a tick will not change): end the pass and pause it.
     */
    private fun classify(failure: ConformanceFailure): Reading = when (failure) {
        ConformanceFailure.BAD_REQUEST, ConformanceFailure.MALFORMED_RESPONSE, ConformanceFailure.NOT_FOUND,
        ConformanceFailure.RULE_LOST,
        -> Reading.HoldBack
        ConformanceFailure.BUSY, ConformanceFailure.LOCAL_LIMIT -> Reading.Skip(failure)
        ConformanceFailure.UNREACHABLE, ConformanceFailure.TIMEOUT, ConformanceFailure.SERVER_ERROR, ConformanceFailure.UNAUTHORIZED,
        ConformanceFailure.FORBIDDEN, ConformanceFailure.RATE_LIMITED, ConformanceFailure.REGISTRY_FULL, ConformanceFailure.BLOCKED,
        ConformanceFailure.DISABLED,
        -> Reading.Pause(failure)
    }

    private suspend fun holdBack(id: UInt) {
        val until = clock() + REPORT_RETRY_MILLIS
        suspendTransaction(database) {
            TransactionManager.current().exec(HOLD_BACK, listOf(IntegerColumnType() to id.toInt(), LongColumnType() to until))
        }
    }

    /** One ADR's failure is logged and does not stop the rest (its marker is unchanged, so the next tick tries it again). */
    private suspend fun <T> quietly(due: Due, block: suspend () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        // Not the message: a driver message can carry bound values (observability.md "The 500 line").
        log.warn("Could not report the conformance of ADR {}: {}", due.id, failure.javaClass.name)
        null
    }

    /** True when THIS call stamped the marker (and, when something was owed, made the notice). */
    private suspend fun settle(due: Due, period: Long, owed: Owed): Boolean {
        val done = suspendTransaction(database) {
            // The notices are charged to the ADR's Approver (no actor): their budget row is the first lock, as in a user write. Nothing
            // owed makes no notice, so it reserves nothing.
            if (owed.any) notices.reserve(null, due.id)
            val row = adrs.selectAll().where { (adrs.id eq due.id) and adrs.active() }
                .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate).toList().singleOrNull() ?: return@suspendTransaction null
            if (row[adrs.status] != AdrStatus.ACTIVE.name || row[adrs.ruleDeliveredRevision] == null) return@suspendTransaction null
            val stamp = clock()
            val marked = TransactionManager.current().exec(
                MARK_REPORTED,
                listOf(IntegerColumnType() to due.id.toInt(), LongColumnType() to period, LongColumnType() to stamp),
                explicitStatementType = StatementType.SELECT,
            ) { it.get(0, Int::class.javaObjectType) }?.toList().orEmpty().isNotEmpty()
            if (!marked) return@suspendTransaction null
            val recipients = if (owed.any) {
                val plan = NoticePlan(
                    NotificationType.CONFORMANCE_REPORT, due.id, Audience.Roles(due.id, LEADS, onlyWhile = AdrStatus.ACTIVE),
                    detail = "${owed.nonCompliant},${owed.stale}",
                )
                notices.make(plan, null, nowMillis()).size
            } else {
                null
            }
            row[adrs.number] to recipients
        } ?: return false
        done.second?.let { recipients ->
            audit(
                "adr.conformance_reported", "adrId" to due.id.toLong(), "number" to done.first,
                "nonCompliant" to owed.nonCompliant, "stale" to owed.stale, "recipients" to recipients,
            )
        }
        return true
    }
}
