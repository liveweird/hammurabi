package ch.nokillswit

import ch.nokillswit.infra.RollingWindowLimiter
import ch.nokillswit.infra.outbound.Origin
import ch.nokillswit.infra.outbound.SelfManagedHosts
import ch.nokillswit.toadie.HttpToadieClient
import ch.nokillswit.toadie.TOADIE_MAX_CALLS_PER_MINUTE
import ch.nokillswit.toadie.TOADIE_MAX_RESPONSE_BYTES
import ch.nokillswit.toadie.TOADIE_PERMIT_WAIT_MILLIS
import ch.nokillswit.toadie.ToadieFailure
import ch.nokillswit.toadie.ToadieResult
import ch.nokillswit.toadie.buildGuardedToadieHttpClient
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The rolling-window budget (`infra/RollingWindowLimiter.kt`) and the process-wide cap it gives the Toadie client (110 a minute). */
class ToadieCallBudgetTest {

    @Test
    fun `a window admits its limit, then says when the oldest call leaves it - and charges nothing for a refusal`() {
        var now = 1_000_000L
        val limiter = RollingWindowLimiter<String>(limit = 3, windowMillis = 60_000, clock = { now })
        assertNull(limiter.tryAcquire("a"))
        now += 10_000
        assertNull(limiter.tryAcquire("a"))
        now += 10_000
        assertNull(limiter.tryAcquire("a"))
        assertEquals(40, limiter.tryAcquire("a"), "the first call leaves the window 40 s from now")
        assertNull(limiter.tryAcquire("b"), "another key has its own window")
        now += 39_999
        assertEquals(1, limiter.tryAcquire("a"), "never less than a second")
        now += 1
        assertNull(limiter.tryAcquire("a"), "the oldest call left; the refusals above spent nothing")
        assertEquals(10, limiter.tryAcquire("a"))
        now += 600_000
        assertNull(limiter.tryAcquire("a"), "an idle key starts afresh")
    }

    @Test
    fun `many one-off keys never accumulate`() {
        var now = 0L
        val limiter = RollingWindowLimiter<Int>(limit = 1, windowMillis = 1_000, clock = { now })
        repeat(5_000) {
            assertNull(limiter.tryAcquire(it))
            now += 1_001
        }
        assertNull(limiter.tryAcquire(-1))
    }

    @Test
    fun `over 110 calls in a minute the client answers RATE_LIMITED with the wait and sends nothing`() = runBlocking {
        FakeToadie().use { fake ->
            val http = buildGuardedToadieHttpClient(Origin("http", "127.0.0.1", fake.port), SelfManagedHosts.NONE, developmentMode = true)
            http.use {
                assertEquals(110, TOADIE_MAX_CALLS_PER_MINUTE)
                var now = 5_000_000L
                val budget = RollingWindowLimiter<Unit>(limit = 3, windowMillis = 60_000, clock = { now })
                val client = HttpToadieClient(http, fake.baseUrl, "test-key", TOADIE_MAX_RESPONSE_BYTES, TOADIE_PERMIT_WAIT_MILLIS, budget)
                repeat(3) { assertIs<ToadieResult.Ok<*>>(client.getSummary("ADR-0042")) }
                now += 20_000
                assertEquals(ToadieResult.Failed(ToadieFailure.RATE_LIMITED, 40), client.preview("MATCH (s) RETURN s", 0))
                assertEquals(ToadieResult.Failed(ToadieFailure.RATE_LIMITED, 40), client.getRecords("ADR-0042", null, null, 1, 20))
                assertEquals(3, fake.requests.size, "the refused calls were never sent")
                now += 40_000
                assertIs<ToadieResult.Ok<*>>(client.getSummary("ADR-0042"))
                assertTrue(fake.requests.size == 4)
            }
        }
    }
}
