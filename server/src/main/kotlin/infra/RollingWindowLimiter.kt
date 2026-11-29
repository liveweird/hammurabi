package ch.nokillswit.infra

/**
 * A rolling-window call budget: at most [limit] admissions per key in any [windowMillis]. It is for a budget that must be charged AT a
 * decision inside a service (the one Toadie call a write is about to make), where a route-mounted `RateLimit` bucket would also charge
 * the refused and the no-call requests. In memory and per process, like the per-IP buckets; a key is dropped once its window empties
 * (the map is pruned whenever it grows past [PRUNE_AT] keys), so memory is bounded by the keys active within one window.
 */
class RollingWindowLimiter<K : Any>(
    private val limit: Int,
    private val windowMillis: Long = DEFAULT_WINDOW_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val admitted = HashMap<K, ArrayDeque<Long>>()

    init {
        require(limit >= 1 && windowMillis >= 1) { "a limiter needs a positive limit and window" }
    }

    /**
     * Charges one call to [key] and answers null, or - over the limit, charging nothing - the seconds (at least 1) until a slot frees.
     * With [admitBelow] the call is admitted only while FEWER than that many calls (all kinds) are in the window: a class of callers
     * held to a lower ceiling than [limit] leaves the rest of the budget to the others (the Toadie client's reserve for background work).
     */
    @Synchronized
    fun tryAcquire(key: K, admitBelow: Int = limit): Long? {
        val now = clock()
        if (admitted.size > PRUNE_AT) admitted.values.removeAll { it.isEmpty() || now - it.last() >= windowMillis }
        val window = admitted.getOrPut(key) { ArrayDeque() }
        while (window.isNotEmpty() && now - window.first() >= windowMillis) window.removeFirst()
        val ceiling = minOf(admitBelow, limit).coerceAtLeast(1)
        if (window.size >= ceiling) {
            val waitMillis = window[window.size - ceiling] + windowMillis - now
            return ((waitMillis + MILLIS_PER_SECOND - 1) / MILLIS_PER_SECOND).coerceAtLeast(1)
        }
        window.addLast(now)
        return null
    }

    /** Takes back the newest call charged to [key] (a call refused by ANOTHER limiter after this one admitted it spent nothing). */
    @Synchronized
    fun undo(key: K) {
        admitted[key]?.takeIf { it.isNotEmpty() }?.removeLast()
    }

    private companion object {
        const val DEFAULT_WINDOW_MILLIS = 60_000L
        const val MILLIS_PER_SECOND = 1000L
        const val PRUNE_AT = 1024
    }
}
