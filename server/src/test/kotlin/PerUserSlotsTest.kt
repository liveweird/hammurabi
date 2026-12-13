package ch.nokillswit

import ch.nokillswit.infra.PerUserSlots
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The per-user share of a process-wide cap (`infra/PerUserSlots.kt`): a user's own count, and nothing left behind. */
class PerUserSlotsTest {
    @Test
    fun `a user holds at most the limit and another user is not affected`() {
        val slots = PerUserSlots(limit = 2)
        assertTrue(slots.tryAcquire(1u))
        assertTrue(slots.tryAcquire(1u))
        assertFalse(slots.tryAcquire(1u), "a third slot of the same user")
        assertTrue(slots.tryAcquire(2u), "another user has its own share")
    }

    @Test
    fun `a released slot is free again, and releasing more than was taken is harmless`() {
        val slots = PerUserSlots(limit = 1)
        assertTrue(slots.tryAcquire(7u))
        assertFalse(slots.tryAcquire(7u))
        slots.release(7u)
        assertTrue(slots.tryAcquire(7u))
        slots.release(7u)
        slots.release(7u)
        assertTrue(slots.tryAcquire(7u))
        assertFalse(slots.tryAcquire(7u), "the surplus release did not mint a slot")
    }

    @Test
    fun `many threads racing for one user's slots never hold more than the limit`() {
        val limit = 3
        val slots = PerUserSlots(limit)
        val holding = AtomicInteger()
        val highWater = AtomicInteger()
        val granted = AtomicInteger()
        val pool = Executors.newFixedThreadPool(16)
        try {
            val start = CountDownLatch(1)
            val jobs = List(16) {
                pool.submit {
                    start.await()
                    repeat(2_000) {
                        if (slots.tryAcquire(42u)) {
                            granted.incrementAndGet()
                            highWater.accumulateAndGet(holding.incrementAndGet(), ::maxOf)
                            holding.decrementAndGet()
                            slots.release(42u)
                        }
                    }
                }
            }
            start.countDown()
            jobs.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        assertTrue(granted.get() > 0, "some acquisitions succeeded")
        assertTrue(highWater.get() <= limit, "never more than $limit held at once (saw ${highWater.get()})")
        // Everything was released: the full share is available again, and no more.
        repeat(limit) { assertTrue(slots.tryAcquire(42u)) }
        assertFalse(slots.tryAcquire(42u))
    }

    @Test
    fun `a share holds at least one slot`() {
        assertFailsWith<IllegalArgumentException> { PerUserSlots(limit = 0) }
        assertEquals(Unit, PerUserSlots(limit = 1).release(3u))
    }
}
