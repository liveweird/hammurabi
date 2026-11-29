package ch.nokillswit

import ch.nokillswit.adrs.AdrConformanceResponse
import ch.nokillswit.adrs.ConformanceCache
import ch.nokillswit.adrs.ConformanceRecordsPage
import ch.nokillswit.adrs.RecordsKey
import ch.nokillswit.infra.paging.PageResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/** The proxies' memory (`adrs/ConformanceCache.kt`): bounded, oldest out, short-lived, and never a stale answer past an invalidation. */
class ConformanceCacheTest {
    private var now = 1_000_000L

    private fun cache(max: Int = 1000) =
        ConformanceCache(clock = { now }, summaryTtlMillis = 60_000, recordsTtlMillis = 10_000, maxEntries = max)

    private fun answer(key: String) = AdrConformanceResponse(key, pushed = false, summary = null)

    private fun page(total: Long = 0): ConformanceRecordsPage = PageResponse(emptyList(), 1, 20, total)

    private fun key(adr: UInt, page: Int = 1, team: String? = null) = RecordsKey(adr, page, 20, null, team)

    @Test
    fun `a summary lives its 60 seconds and a page its 10, not a millisecond more`() {
        val cache = cache()
        val one = answer("ADR-0001")
        val rows = page()
        cache.putSummary(1u, one, cache.snapshot())
        cache.putPage(key(1u), rows, cache.snapshot())
        now += 9_999
        assertSame(rows, cache.page(key(1u)))
        now += 1
        assertNull(cache.page(key(1u)), "a page expired at its instant")
        now += 49_999
        assertSame(one, cache.summary(1u))
        now += 1
        assertNull(cache.summary(1u), "a summary too")
        assertEquals(0, cache.size(), "and dropped, not just hidden")
    }

    @Test
    fun `each memory holds at most its bound - the oldest goes first, a re-put is the newest`() {
        val cache = cache(max = 3)
        for (id in 1u..3u) {
            cache.putSummary(id, answer("ADR-000$id"), cache.snapshot())
            now += 10
        }
        cache.putSummary(1u, answer("ADR-0001 again"), cache.snapshot())
        now += 10
        cache.putSummary(4u, answer("ADR-0004"), cache.snapshot())
        assertNull(cache.summary(2u), "2 was the oldest")
        assertEquals("ADR-0001 again", cache.summary(1u)?.key)
        assertEquals(listOf("ADR-0003", "ADR-0004"), listOf(3u, 4u).map { cache.summary(it)?.key })
        repeat(5) { cache.putPage(key(1u, page = it + 1), page(it.toLong()), cache.snapshot()) }
        assertEquals(3 + 3, cache.size(), "three summaries and three pages")
        assertNull(cache.page(key(1u, page = 1)))
        assertEquals(4L, cache.page(key(1u, page = 5))?.total)
    }

    @Test
    fun `a page is held per every parameter that changes it`() {
        val cache = cache()
        cache.putPage(key(1u, team = "a"), page(1), cache.snapshot())
        assertNull(cache.page(key(1u, team = "b")))
        assertNull(cache.page(key(1u, team = null)))
        assertNull(cache.page(key(2u, team = "a")))
        assertNull(cache.page(RecordsKey(1u, 1, 50, null, "a")))
        assertNull(cache.page(RecordsKey(1u, 1, 20, "STALE", "a")))
        assertEquals(1L, cache.page(key(1u, team = "a"))?.total)
    }

    @Test
    fun `an invalidation drops the ADR's summary and every page of it and no other ADR's`() {
        val cache = cache()
        cache.putSummary(1u, answer("one"), cache.snapshot())
        cache.putSummary(2u, answer("two"), cache.snapshot())
        cache.putPage(key(1u, 1), page(), cache.snapshot())
        cache.putPage(key(1u, 2), page(), cache.snapshot())
        cache.putPage(key(2u, 1), page(), cache.snapshot())
        cache.invalidate(1u)
        assertNull(cache.summary(1u))
        assertNull(cache.page(key(1u, 1)))
        assertNull(cache.page(key(1u, 2)))
        assertEquals("two", cache.summary(2u)?.key)
        assertEquals(0L, cache.page(key(2u, 1))?.total)
    }

    @Test
    fun `an answer asked before an invalidation is refused, one asked after is kept - the snapshot is a generation, not a clock`() {
        val cache = cache()
        val askedBefore = cache.snapshot()
        cache.invalidate(1u) // the SAME millisecond: a wall clock could not tell them apart
        cache.putSummary(1u, answer("stale"), askedBefore)
        cache.putPage(key(1u), page(), askedBefore)
        assertNull(cache.summary(1u))
        assertNull(cache.page(key(1u)))
        // Another ADR asked before is untouched by this ADR's bump.
        cache.putSummary(2u, answer("other"), askedBefore)
        assertEquals("other", cache.summary(2u)?.key)
        cache.putSummary(1u, answer("fresh"), cache.snapshot())
        assertEquals("fresh", cache.summary(1u)?.key)
        cache.invalidate(1u)
        now += 3_600_000
        cache.putSummary(1u, answer("old call, long after"), askedBefore)
        assertNull(cache.summary(1u), "no clock to outlive: the generation holds however long the call took")
    }

    @Test
    fun `the memory of invalidations is bounded, and what it forgets it refuses`() {
        val cache = cache(max = 2)
        val early = cache.snapshot()
        cache.invalidate(1u)
        cache.invalidate(2u)
        cache.invalidate(3u) // forgets 1
        cache.putSummary(1u, answer("older than the forgotten bump"), early)
        assertNull(cache.summary(1u), "a bump it can no longer compare is treated as newer than every older snapshot")
        cache.putSummary(1u, answer("asked after"), cache.snapshot())
        assertEquals("asked after", cache.summary(1u)?.key)
    }
}
