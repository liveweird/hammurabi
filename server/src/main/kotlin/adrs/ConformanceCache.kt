package ch.nokillswit.adrs

/** How long a summary is served from memory; a delivered push drops its ADR's entry at once ([AdrConformanceService.invalidate]). */
internal const val SUMMARY_TTL_MILLIS = 60_000L

/** How long a records page is served from memory: long enough that paging back and forth is free, short enough to feel live. */
internal const val RECORDS_TTL_MILLIS = 10_000L

/** The most entries each memory holds (summaries, pages, remembered invalidations): the oldest goes first. */
internal const val MAX_CACHED_ENTRIES = 1000

/** One records page as asked for: the ADR and every parameter that changes the answer. */
internal data class RecordsKey(val adrId: UInt, val page: Int, val pageSize: Int, val status: String?, val team: String?)

/**
 * The memory of the conformance proxies, per process (`security.md` "Per-process state"): a summary for 60 s per ADR and a records page for
 * 10 s per [RecordsKey], each map bounded and holding only what Toadie ANSWERED (an answer or "never pushed"), never a failure. Every entry
 * of a map lives the same time, so insertion order IS expiry order: the head is the oldest, a sweep and an eviction both stop at it.
 *
 * **The generation.** A read takes a [snapshot] BEFORE it asks Toadie and hands it back to a `put`; [invalidate] (the push of the ADR's
 * rule was delivered) bumps a monotonic sequence and records it against the ADR, and a put whose snapshot is older than the ADR's last
 * bump is refused: a read already on its way when the push landed can never cache the pre-push state. The per-ADR bumps are bounded too;
 * a bump forgotten under that bound raises a floor that refuses every older snapshot (never trusts what it can no longer compare).
 */
internal class ConformanceCache(
    private val clock: () -> Long = System::currentTimeMillis,
    private val summaryTtlMillis: Long = SUMMARY_TTL_MILLIS,
    private val recordsTtlMillis: Long = RECORDS_TTL_MILLIS,
    private val maxEntries: Int = MAX_CACHED_ENTRIES,
) {
    private class Entry<V>(val expiresAt: Long, val value: V)

    private val summaries = LinkedHashMap<UInt, Entry<AdrConformanceResponse>>()
    private val pages = LinkedHashMap<RecordsKey, Entry<ConformanceRecordsPage>>()
    private val bumps = LinkedHashMap<UInt, Long>()
    private var sequence = 0L
    private var forgotten = 0L

    @Synchronized
    fun summary(id: UInt): AdrConformanceResponse? {
        dropExpired(clock())
        return summaries[id]?.value
    }

    @Synchronized
    fun page(key: RecordsKey): ConformanceRecordsPage? {
        dropExpired(clock())
        return pages[key]?.value
    }

    /** The generation a read takes before it asks Toadie. */
    @Synchronized
    fun snapshot(): Long = sequence

    @Synchronized
    fun putSummary(id: UInt, value: AdrConformanceResponse, snapshot: Long) {
        val now = clock()
        dropExpired(now)
        if (staleFor(id, snapshot)) return
        summaries.remove(id)
        while (summaries.size >= maxEntries) summaries.remove(summaries.keys.first())
        summaries[id] = Entry(now + summaryTtlMillis, value)
    }

    @Synchronized
    fun putPage(key: RecordsKey, value: ConformanceRecordsPage, snapshot: Long) {
        val now = clock()
        dropExpired(now)
        if (staleFor(key.adrId, snapshot)) return
        pages.remove(key)
        while (pages.size >= maxEntries) pages.remove(pages.keys.first())
        pages[key] = Entry(now + recordsTtlMillis, value)
    }

    /** Drops the ADR's summary and every page of it, and refuses what a read asked before this moment may still bring back. */
    @Synchronized
    fun invalidate(id: UInt) {
        dropExpired(clock())
        summaries.remove(id)
        pages.keys.removeAll { it.adrId == id }
        sequence++
        bumps.remove(id)
        while (bumps.size >= maxEntries) {
            val oldest = bumps.entries.first()
            forgotten = maxOf(forgotten, oldest.value)
            bumps.remove(oldest.key)
        }
        bumps[id] = sequence
    }

    @Synchronized
    fun size(): Int = summaries.size + pages.size

    private fun staleFor(id: UInt, snapshot: Long): Boolean = (bumps[id] ?: forgotten) > snapshot

    private fun dropExpired(now: Long) {
        summaries.values.iterator().let { while (it.hasNext() && it.next().expiresAt <= now) it.remove() }
        pages.values.iterator().let { while (it.hasNext() && it.next().expiresAt <= now) it.remove() }
    }
}
