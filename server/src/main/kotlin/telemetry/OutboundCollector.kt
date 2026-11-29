package ch.nokillswit.telemetry

import ch.nokillswit.infra.outbound.OutboundFigures
import ch.nokillswit.infra.outbound.OutboundStats

/**
 * The outbound pushers' figures of this process (`observability.md` "Telemetry"): reads [OutboundStats] (`OutboundStatsKey`, published
 * by the lower layer) every tick. `outbound.delivered|failed|rejected|diverged` are DELTAS of the cumulative counters against the
 * previous tick's, kept here in memory (the first tick counts since process start), written for every registered target even when zero;
 * `outbound.pending` is the gauge, written once its owner has counted, and `outbound.registry_full` is 1 while the target says it is
 * full, else 0. The label is the target (`toadie`); nothing else is recorded.
 */
class OutboundCollector(private val stats: OutboundStats) {
    private var previous: Map<String, OutboundFigures> = emptyMap()

    @Synchronized
    fun collect(): List<Reading> {
        val now = stats.snapshot()
        val readings = now.toSortedMap().flatMap { (target, figures) ->
            val before = previous[target]
            listOfNotNull(
                Reading(TelemetryMetrics.OUTBOUND_DELIVERED, delta(figures.delivered, before?.delivered), target),
                Reading(TelemetryMetrics.OUTBOUND_FAILED, delta(figures.failed, before?.failed), target),
                Reading(TelemetryMetrics.OUTBOUND_REJECTED, delta(figures.rejected, before?.rejected), target),
                Reading(TelemetryMetrics.OUTBOUND_DIVERGED, delta(figures.diverged, before?.diverged), target),
                Reading(TelemetryMetrics.OUTBOUND_REGISTRY_FULL, if (figures.registryFull) 1.0 else 0.0, target),
                figures.pending?.let { Reading(TelemetryMetrics.OUTBOUND_PENDING, it.toDouble(), target) },
            )
        }
        previous = now
        return readings
    }

    private fun delta(current: Long, before: Long?): Double = (current - (before ?: 0L)).coerceAtLeast(0L).toDouble()
}
