package ch.nokillswit.toadie

/**
 * The retry delay of a failed push: Flow's `fetch/Backoff.kt` maths on the outbox's scale. A try that failed after `attempts` earlier
 * ones waits 30 s doubling per attempt to a 1 h cap, times a jitter of 0.7 to 1.3 (never past the cap). A `Retry-After` from Toadie
 * REPLACES that: it is honoured between 0 and 120 s (a larger value is clipped to 120 s), and `0` means due again at the next tick.
 * [random] is injectable so a test pins the jitter bounds exactly.
 */
internal object OutboxBackoff {
    const val BASE_MILLIS = 30_000L

    /** The longest a row waits, and where a permanent refusal (`400`/`404`) and a rejected key go at once. */
    const val CAP_MILLIS = 3_600_000L

    private const val MAX_RETRY_AFTER_SECONDS = 120L
    private const val MAX_DOUBLINGS = 20
    private const val JITTER_FLOOR = 0.7
    private const val JITTER_SPAN = 0.6

    fun delayMillis(attempts: Int, retryAfterSeconds: Long?, random: () -> Double = Math::random): Long {
        if (retryAfterSeconds != null) return retryAfterSeconds.coerceIn(0, MAX_RETRY_AFTER_SECONDS) * MILLIS_PER_SECOND
        val exponential = minOf(CAP_MILLIS, BASE_MILLIS * (1L shl attempts.coerceIn(0, MAX_DOUBLINGS)))
        return minOf(CAP_MILLIS, (exponential * (JITTER_FLOOR + random() * JITTER_SPAN)).toLong())
    }

    private const val MILLIS_PER_SECOND = 1_000L
}
