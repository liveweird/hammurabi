package ch.nokillswit

import ch.nokillswit.infra.PerUserSlots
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
    fun `a share holds at least one slot`() {
        assertFailsWith<IllegalArgumentException> { PerUserSlots(limit = 0) }
        assertEquals(Unit, PerUserSlots(limit = 1).release(3u))
    }
}
