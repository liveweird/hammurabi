package ch.nokillswit.infra.outbound

import io.ktor.util.AttributeKey
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** The target label of the Toadie push outbox in [OutboundStats] (and in the stored `outbound.*` samples). */
const val OUTBOUND_TARGET_TOADIE = "toadie"

/**
 * What one outbound target (a service this deployment pushes to) has done since the process started: `delivered` (acknowledged),
 * `failed` (a try that will be retried), `rejected` (refused for good: the target will not take it as it stands) and `diverged` (the
 * target holds the same thing at another revision or under another key: its history is not ours), all cumulative; the `pending` gauge
 * (rows still owed), null until the owner has counted them; and whether the target says it is FULL ([registryFull], a state, not a count).
 */
data class OutboundFigures(
    val delivered: Long,
    val failed: Long,
    val rejected: Long,
    val diverged: Long,
    val registryFull: Boolean,
    val pending: Long?,
)

/**
 * The seam between a pusher (today the Toadie outbox sweep) and the telemetry sampler (`observability.md` "Telemetry"): the lower layer
 * counts here and publishes this under [OutboundStatsKey]; the sampler reads [snapshot] every tick and stores the deltas, so nothing
 * imports `telemetry/`. Per process, in memory (a restart starts the counters at zero); numbers only, never an id, a key or a URL.
 */
class OutboundStats {
    private class Target {
        val delivered = AtomicLong()
        val failed = AtomicLong()
        val rejected = AtomicLong()
        val diverged = AtomicLong()

        @Volatile
        var registryFull = false

        @Volatile
        var pending: Long? = null
    }

    private val targets = ConcurrentHashMap<String, Target>()

    private fun target(name: String) = targets.computeIfAbsent(name) { Target() }

    /** Makes [target] visible to the sampler (with zero counters) so a quiet but enabled integration still shows. */
    fun register(target: String) {
        target(target)
    }

    fun delivered(target: String) {
        target(target).delivered.incrementAndGet()
    }

    fun failed(target: String) {
        target(target).failed.incrementAndGet()
    }

    fun rejected(target: String) {
        target(target).rejected.incrementAndGet()
    }

    fun diverged(target: String) {
        target(target).diverged.incrementAndGet()
    }

    /** The target refused a push because it is full ([full] true) or accepted one since ([full] false). */
    fun registryFull(target: String, full: Boolean) {
        target(target).registryFull = full
    }

    /** The rows still owed by [target], as its owner last counted them. */
    fun pending(target: String, count: Long) {
        target(target).pending = count
    }

    /** Every registered target's cumulative figures. */
    fun snapshot(): Map<String, OutboundFigures> = targets.mapValues { (_, t) ->
        OutboundFigures(t.delivered.get(), t.failed.get(), t.rejected.get(), t.diverged.get(), t.registryFull, t.pending)
    }
}

/** Published by `configureToadie` (always), read by the telemetry sampler and the Toadie sweep. */
val OutboundStatsKey = AttributeKey<OutboundStats>("OutboundStats")
