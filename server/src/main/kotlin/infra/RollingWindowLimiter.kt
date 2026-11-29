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

    /** Charges one call to [key] and answers null, or - over the limit, charging nothing - the seconds (at least 1) until a slot frees. */
    @Synchronized
    fun tryAcquire(key: K): Long? {
        val now = clock()
        if (admitted.size > PRUNE_AT) admitted.values.removeAll { it.isEmpty() || now - it.last() >= windowMillis }
        val window = admitted.getOrPut(key) { ArrayDeque() }
        while (window.isNotEmpty() && now - window.first() >= windowMillis) window.removeFirst()
        if (window.size >= limit) {
            val waitMillis = window.first() + windowMillis - now
            return ((waitMillis + MILLIS_PER_SECOND - 1) / MILLIS_PER_SECOND).coerceAtLeast(1)
        }
        window.addLast(now)
        return null
    }

    private companion object {
        const val DEFAULT_WINDOW_MILLIS = 60_000L
        const val MILLIS_PER_SECOND = 1000L
        const val PRUNE_AT = 1024
    }
}
