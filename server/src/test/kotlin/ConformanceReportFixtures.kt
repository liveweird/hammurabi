package ch.nokillswit

import ch.nokillswit.adrs.CONFORMANCE_STATUSES
import ch.nokillswit.adrs.ConformanceAnswer
import ch.nokillswit.adrs.ConformanceFailure
import ch.nokillswit.adrs.ConformanceGateway
import ch.nokillswit.adrs.ConformanceRecordsPage
import ch.nokillswit.adrs.ConformanceSummary
import ch.nokillswit.adrs.ScopeCheck
import ch.nokillswit.adrs.ScopePreviewResponse
import ch.nokillswit.notifications.reportPeriodStart
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.TemporalAdjusters
import java.util.concurrent.CopyOnWriteArrayList

/** A Monday in 2100, 00:00 UTC (epoch millis): far from every other test's clock, so the report tests own their periods. */
val REPORT_MONDAY: Long = LocalDate.of(2100, 3, 1).with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY))
    .atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()

const val REPORT_DAY = 86_400_000L
const val REPORT_WEEK = 7 * REPORT_DAY
const val REPORT_WEEK_SECONDS = 604_800L

/**
 * Toadie's summary (6.6) with just the two counts the weekly report is about; every other status is a plain number. A null
 * [lastReconciledAt] is a rule Toadie has not reconciled yet.
 */
fun summaryOf(nonCompliant: Int, stale: Int, compliant: Int = 3, lastReconciledAt: Long? = REPORT_MONDAY - REPORT_DAY) = ConformanceSummary(
    revision = 1,
    scopeHealth = null,
    lastReconciledAt = lastReconciledAt,
    total = nonCompliant + stale + compliant,
    byStatus = CONFORMANCE_STATUSES.associateWith { 0 } +
        mapOf("COMPLIANT" to compliant, "NON_COMPLIANT" to nonCompliant, "STALE" to stale),
    byTeam = emptyList(),
    undetermined = 0,
)

/**
 * A [ConformanceGateway] that answers the summary from [answer] and records every call; nothing else of the gateway is used by the report
 * pass, so the rest fails loudly. [enabled] is `TOADIE_ENABLED`.
 */
class RecordingConformance(
    override val enabled: Boolean = true,
    private val answer: (String) -> ConformanceAnswer<ConformanceSummary?>,
) : ConformanceGateway {
    /** The key of every summary asked for, in order. */
    val asked = CopyOnWriteArrayList<String>()

    /** The `background` flag of every call. */
    val background = CopyOnWriteArrayList<Boolean>()

    override suspend fun summary(key: String, background: Boolean): ConformanceAnswer<ConformanceSummary?> {
        asked += key
        this.background += background
        return answer(key)
    }

    override suspend fun checkScope(query: String): ScopeCheck = error("the report pass never checks a scope")

    override suspend fun preview(query: String, sampleSize: Int): ConformanceAnswer<ScopePreviewResponse> =
        error("the report pass never previews")

    override fun ruleUrl(key: String): String? = null

    override suspend fun records(
        key: String,
        status: String?,
        team: String?,
        page: Int,
        pageSize: Int,
    ): ConformanceAnswer<ConformanceRecordsPage?> = error("the report pass never reads records")
}

/** Every key answers [value]. */
fun answering(value: ConformanceSummary?, enabled: Boolean = true) = RecordingConformance(enabled) { ConformanceAnswer.Ok(value) }

/** Every key fails with [failure]. */
fun failing(failure: ConformanceFailure) = RecordingConformance { ConformanceAnswer.Unavailable(failure) }

/** Writes `rule_delivered_revision` straight into the table: Toadie acknowledged a push of the rule (no outbox, no Toadie). */
suspend fun forceRuleDelivered(vararg ids: UInt, revision: Long = 1) {
    ids.forEach { execRaw("UPDATE adrs SET rule_delivered_revision = $revision WHERE id = $it") }
}

/**
 * Parks every ADR the shared container holds that Toadie was given a rule of, EXCEPT [mine], as already reported for the period [now]
 * falls in: the pass reads at most ten ADRs a tick in id order, and other tests' delivered ADRs would take those places (and be asked
 * about). A marker of a later period than a test's is untouched.
 */
suspend fun parkOtherReports(mine: Collection<UInt>, now: Long, intervalSeconds: Long = REPORT_WEEK_SECONDS) {
    val period = reportPeriodStart(now, intervalSeconds)
    val keep = mine.joinToString(",").ifEmpty { "0" }
    execRaw(
        "INSERT INTO adr_conformance_reports (adr_id, period_start, reported_at, retry_at) " +
            "SELECT id, $period, 0, 0 FROM adrs WHERE rule_delivered_revision IS NOT NULL AND id NOT IN ($keep) " +
            "ON CONFLICT (adr_id) DO UPDATE SET period_start = EXCLUDED.period_start, retry_at = 0 " +
            "WHERE adr_conformance_reports.period_start < EXCLUDED.period_start",
    )
}

/** One marker row: the period it holds, when it was made, when the ADR may be read again. */
data class ReportMarker(val periodStart: Long, val reportedAt: Long, val retryAt: Long)

fun reportMarker(adrId: UInt): ReportMarker? = PostgresTestSupport.connect().use { c ->
    c.prepareStatement("SELECT period_start, reported_at, retry_at FROM adr_conformance_reports WHERE adr_id = ?").use { st ->
        st.setInt(1, adrId.toInt())
        st.executeQuery().use { rs -> if (rs.next()) ReportMarker(rs.getLong(1), rs.getLong(2), rs.getLong(3)) else null }
    }
}
