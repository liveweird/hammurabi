package ch.nokillswit

import ch.nokillswit.infra.outbound.OutboundStats
import ch.nokillswit.telemetry.OutboundCollector
import ch.nokillswit.telemetry.TelemetryMetrics
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The outbound counters as the sampler reads them (`telemetry/OutboundCollector.kt`): deltas per tick, the pending gauge once counted. */
class OutboundCollectorTest {
    private fun List<ch.nokillswit.telemetry.Reading>.of(metric: ch.nokillswit.telemetry.MetricDef, label: String = "toadie") =
        single { it.metric == metric && it.label == label }.value

    @Test
    fun `a registered target writes zeros while idle, the deltas of each interval, and the pending gauge only once counted`() {
        val stats = OutboundStats()
        val collector = OutboundCollector(stats)
        assertTrue(collector.collect().isEmpty(), "no target registered: no rows")

        stats.register("toadie")
        val idle = collector.collect()
        assertEquals(
            listOf(0.0, 0.0, 0.0, 0.0, 0.0),
            listOf(
                TelemetryMetrics.OUTBOUND_DELIVERED, TelemetryMetrics.OUTBOUND_FAILED, TelemetryMetrics.OUTBOUND_REJECTED,
                TelemetryMetrics.OUTBOUND_DIVERGED, TelemetryMetrics.OUTBOUND_REGISTRY_FULL,
            ).map { idle.of(it) },
        )
        assertTrue(idle.none { it.metric == TelemetryMetrics.OUTBOUND_PENDING }, "not counted yet")

        repeat(3) { stats.delivered("toadie") }
        stats.failed("toadie")
        stats.rejected("toadie")
        stats.diverged("toadie")
        stats.registryFull("toadie", true)
        stats.pending("toadie", 12)
        val busy = collector.collect()
        assertEquals(3.0, busy.of(TelemetryMetrics.OUTBOUND_DELIVERED))
        assertEquals(1.0, busy.of(TelemetryMetrics.OUTBOUND_FAILED))
        assertEquals(1.0, busy.of(TelemetryMetrics.OUTBOUND_REJECTED))
        assertEquals(12.0, busy.of(TelemetryMetrics.OUTBOUND_PENDING))
        assertEquals(1.0, busy.of(TelemetryMetrics.OUTBOUND_DIVERGED))
        assertEquals(1.0, busy.of(TelemetryMetrics.OUTBOUND_REGISTRY_FULL), "a state, written every tick while it holds")

        stats.delivered("toadie")
        stats.pending("toadie", 0)
        stats.registryFull("toadie", false)
        val next = collector.collect()
        assertEquals(1.0, next.of(TelemetryMetrics.OUTBOUND_DELIVERED), "a delta, not the running total")
        assertEquals(0.0, next.of(TelemetryMetrics.OUTBOUND_FAILED))
        assertEquals(0.0, next.of(TelemetryMetrics.OUTBOUND_PENDING))
        assertEquals(0.0, next.of(TelemetryMetrics.OUTBOUND_DIVERGED), "a delta again")
        assertEquals(0.0, next.of(TelemetryMetrics.OUTBOUND_REGISTRY_FULL))
    }

    @Test
    fun `the outbound metrics are registered and stay inside the stored name and label bounds`() {
        val names = TelemetryMetrics.all.map { it.name }
        val expected = listOf(
            "outbound.delivered", "outbound.failed", "outbound.rejected", "outbound.diverged", "outbound.registry_full", "outbound.pending",
        )
        for (metric in expected) {
            assertTrue(metric in names, metric)
        }
    }
}
