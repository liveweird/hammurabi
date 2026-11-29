package ch.nokillswit

import ch.nokillswit.infra.RollingWindowLimiter
import ch.nokillswit.infra.outbound.Origin
import ch.nokillswit.infra.outbound.SelfManagedHosts
import ch.nokillswit.toadie.HttpToadieClient
import ch.nokillswit.toadie.TOADIE_CALLS_PER_PRIORITY_PER_MINUTE
import ch.nokillswit.toadie.TOADIE_MAX_CALLS_PER_MINUTE
import ch.nokillswit.toadie.TOADIE_MAX_RESPONSE_BYTES
import ch.nokillswit.toadie.ToadieFailure
import ch.nokillswit.toadie.ToadiePriority
import ch.nokillswit.toadie.ToadieResult
import ch.nokillswit.toadie.buildGuardedToadieHttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * The client's reserve for each priority (`ToadiePriority`), in both directions: of the 110 calls a minute each priority may use at most
 * 80 of its own kind, so each keeps 30 whatever the other does; a person holds one of the two slots at a time, the outbox may use both.
 */
class ToadiePriorityTest {
    private fun client(fake: FakeToadie, permitWaitMillis: Long = 150): Pair<HttpToadieClient, AutoCloseable> {
        val now = { 1_000_000L }
        val http = buildGuardedToadieHttpClient(Origin("http", "127.0.0.1", fake.port), SelfManagedHosts.NONE, developmentMode = true)
        val budget = RollingWindowLimiter<Unit>(TOADIE_MAX_CALLS_PER_MINUTE, 60_000, now)
        val perPriority = RollingWindowLimiter<ToadiePriority>(TOADIE_CALLS_PER_PRIORITY_PER_MINUTE, 60_000, now)
        val client = HttpToadieClient(http, fake.baseUrl, "test-key", TOADIE_MAX_RESPONSE_BYTES, permitWaitMillis, budget, perPriority)
        return client to AutoCloseable { http.close() }
    }

    private val capped = ToadieResult.Failed(ToadieFailure.LOCAL_LIMIT, 60)

    @Test
    fun `a person's calls stop at 80 of the 110 a minute and the other 30 stay for the outbox`() = runBlocking<Unit> {
        FakeToadie().use { fake ->
            val (client, closer) = client(fake)
            closer.use {
                repeat(80) { assertIs<ToadieResult.Ok<*>>(client.getSummary("ADR-0042"), "interactive call ${it + 1}") }
                assertEquals(capped, client.getSummary("ADR-0042"), "the 81st interactive call, with the wait")
                assertEquals(capped, client.preview("q", 0))
                assertEquals(80, fake.requests.size, "the refused ones were never sent")
                // Background work still has its 30, and then the whole 110 is the ceiling for everybody.
                repeat(30) {
                    assertIs<ToadieResult.Ok<*>>(client.getSummary("ADR-0042", ToadiePriority.BACKGROUND), "background call ${it + 1}")
                }
                assertEquals(capped, client.getSummary("ADR-0042", ToadiePriority.BACKGROUND))
                assertEquals(110, fake.requests.size)
            }
        }
    }

    @Test
    fun `a full-speed drain of the outbox leaves a person their 30 - the reserve works in both directions`() = runBlocking<Unit> {
        FakeToadie().use { fake ->
            val (client, closer) = client(fake)
            closer.use {
                // The outbox drains as fast as it can: it stops at its own 80, however many rows are due.
                repeat(80) { assertIs<ToadieResult.Ok<*>>(client.getSummary("ADR-0042", ToadiePriority.BACKGROUND), "drain ${it + 1}") }
                assertEquals(capped, client.getSummary("ADR-0042", ToadiePriority.BACKGROUND), "the drain is held to 80")
                // A person is admitted all the same, 30 times, and then the shared 110 is spent.
                repeat(30) { assertIs<ToadieResult.Ok<*>>(client.getSummary("ADR-0042"), "interactive call ${it + 1} during the drain") }
                assertEquals(capped, client.getSummary("ADR-0042"))
                assertEquals(110, fake.requests.size)
            }
        }
    }

    @Test
    fun `a refused call spends nothing of either budget`() = runBlocking<Unit> {
        FakeToadie().use { fake ->
            val (client, closer) = client(fake)
            closer.use {
                repeat(80) { client.getSummary("ADR-0042") }
                repeat(5) { assertEquals(capped, client.getSummary("ADR-0042")) }
                // The five refusals took nothing from the shared minute: background still has its full 30 left of the 110.
                repeat(30) {
                    assertIs<ToadieResult.Ok<*>>(client.getSummary("ADR-0042", ToadiePriority.BACKGROUND), "background ${it + 1}")
                }
                assertEquals(110, fake.requests.size)
            }
        }
    }

    @Test
    fun `a person holds one of the two slots, so the second is the outbox's`() = runBlocking<Unit> {
        FakeToadie().use { fake ->
            val (client, closer) = client(fake)
            closer.use {
                val latch = CompletableDeferred<Unit>()
                fake.hold = latch
                try {
                    val first = async(Dispatchers.Default) { client.getSummary("ADR-0001") }
                    withTimeout(15_000) { while (fake.requests.size < 1) delay(10) }
                    // A second person: the interactive slot is taken, so it waits the bounded time and is BUSY, never sent.
                    assertEquals(ToadieResult.Failed(ToadieFailure.BUSY), client.getSummary("ADR-0002"))
                    assertEquals(1, fake.requests.size)
                    // The outbox takes the other slot at once ...
                    val background = async(Dispatchers.Default) { client.getSummary("ADR-0003", ToadiePriority.BACKGROUND) }
                    withTimeout(15_000) { while (fake.requests.size < 2) delay(10) }
                    // ... and a third caller of either kind finds both slots busy.
                    assertEquals(ToadieResult.Failed(ToadieFailure.BUSY), client.getSummary("ADR-0004", ToadiePriority.BACKGROUND))
                    assertEquals(ToadieResult.Failed(ToadieFailure.BUSY), client.getSummary("ADR-0005"))
                    assertEquals(2, fake.requests.size)
                    latch.complete(Unit)
                    assertIs<ToadieResult.Ok<*>>(withTimeout(15_000) { first.await() })
                    assertIs<ToadieResult.Ok<*>>(withTimeout(15_000) { background.await() })
                } finally {
                    latch.complete(Unit)
                }
                // Both slots came back, the interactive one included.
                fake.hold = null
                assertIs<ToadieResult.Ok<*>>(client.getSummary("ADR-0006"))
            }
        }
    }

    @Test
    fun `two background calls can use both slots at once`() = runBlocking<Unit> {
        FakeToadie().use { fake ->
            val (client, closer) = client(fake)
            closer.use {
                val latch = CompletableDeferred<Unit>()
                fake.hold = latch
                try {
                    val calls = (1..2).map { async(Dispatchers.Default) { client.getSummary("ADR-000$it", ToadiePriority.BACKGROUND) } }
                    withTimeout(15_000) { while (fake.requests.size < 2) delay(10) }
                    assertEquals(2, fake.maxInFlight)
                    latch.complete(Unit)
                    calls.forEach { assertIs<ToadieResult.Ok<*>>(withTimeout(15_000) { it.await() }) }
                } finally {
                    latch.complete(Unit)
                }
            }
        }
    }
}
