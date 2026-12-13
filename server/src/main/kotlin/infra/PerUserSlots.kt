package ch.nokillswit.infra

import java.util.concurrent.ConcurrentHashMap

/**
 * At most [limit] slots held by one user at a time, taken with a `tryAcquire` that never waits (the caller answers the typed `429`
 * itself). It is the per-USER half of a process-wide cap: the process-wide `Semaphore` bounds the total, this bounds what one account
 * can hold of it (the bulk export, the full-text search; `security.md` "Per-process state"). Per process, and bounded by the users
 * holding a slot right now: a user whose last slot is released leaves no entry behind.
 */
class PerUserSlots(private val limit: Int) {
    private val held = ConcurrentHashMap<UInt, Int>()

    init {
        require(limit >= 1) { "A per-user share holds at least one slot" }
    }

    /** Takes one slot of [userId] when it holds fewer than the limit; false (nothing taken) otherwise. */
    fun tryAcquire(userId: UInt): Boolean {
        var granted = false
        held.compute(userId) { _, count ->
            val now = count ?: 0
            if (now < limit) {
                granted = true
                now + 1
            } else {
                now
            }
        }
        return granted
    }

    /** Gives one slot of [userId] back; the last one drops the user's entry. */
    fun release(userId: UInt) {
        held.compute(userId) { _, count -> if (count == null || count <= 1) null else count - 1 }
    }
}
