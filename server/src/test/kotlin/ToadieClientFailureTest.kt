package ch.nokillswit

import ch.nokillswit.infra.outbound.BlockedHostException
import ch.nokillswit.infra.outbound.Origin
import ch.nokillswit.infra.outbound.SelfManagedHosts
import ch.nokillswit.toadie.DisabledToadieClient
import ch.nokillswit.toadie.HttpToadieClient
import ch.nokillswit.toadie.RuleDocument
import ch.nokillswit.toadie.ToadieFailure
import ch.nokillswit.toadie.ToadieJson
import ch.nokillswit.toadie.ToadiePriority
import ch.nokillswit.toadie.ToadieResult
import ch.nokillswit.toadie.WaiverSetDocument
import ch.nokillswit.toadie.buildGuardedToadieHttpClient
import ch.nokillswit.toadie.classify
import io.ktor.client.HttpClient
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import java.io.IOException
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking

/**
 * What `HttpToadieClient` answers when Toadie does not answer well: every [ToadieFailure] code, `Retry-After` on a `429`, the
 * body bound, the in-flight cap and "never throws" (`ToadieClientContractTest` is the happy path). Against [FakeToadie] and, for the
 * transport faults, a closed port and the real guard.
 */
class ToadieClientFailureTest {
    private lateinit var fake: FakeToadie
    private lateinit var http: HttpClient
    private lateinit var client: HttpToadieClient

    @BeforeTest
    fun start() {
        fake = FakeToadie()
        // One second to connect and one in all: a TIMEOUT case costs a second, not ten.
        http = buildGuardedToadieHttpClient(
            Origin("http", "127.0.0.1", fake.port), SelfManagedHosts.NONE, developmentMode = true,
            connectTimeoutSeconds = 1, requestTimeoutSeconds = 1,
        )
        client = HttpToadieClient(http, fake.baseUrl, "test-key")
    }

    @AfterTest
    fun stop() {
        http.close()
        fake.close()
    }

    private suspend fun summaryWith(status: Int, retryAfter: String? = null): ToadieResult<*> {
        fake.status = status
        fake.retryAfter = retryAfter
        return client.getSummary("ADR-0042")
    }

    @Test
    fun `each status maps to its code`() = runBlocking {
        val expected = mapOf(
            400 to ToadieFailure.BAD_REQUEST, 401 to ToadieFailure.UNAUTHORIZED, 403 to ToadieFailure.FORBIDDEN,
            404 to ToadieFailure.NOT_FOUND, 408 to ToadieFailure.TIMEOUT, 409 to ToadieFailure.BAD_REQUEST,
            413 to ToadieFailure.BAD_REQUEST,
            429 to ToadieFailure.RATE_LIMITED, 500 to ToadieFailure.SERVER_ERROR, 502 to ToadieFailure.SERVER_ERROR,
            503 to ToadieFailure.SERVER_ERROR, 302 to ToadieFailure.SERVER_ERROR,
        )
        for ((status, failure) in expected) {
            assertEquals(ToadieResult.Failed(failure), summaryWith(status), "status $status")
        }
        // The same mapping for the other three calls (one path each: it is one shared function).
        fake.status = 401
        assertEquals(ToadieResult.Failed(ToadieFailure.UNAUTHORIZED), client.preview("MATCH (s) RETURN s", 20))
        assertEquals(ToadieResult.Failed(ToadieFailure.UNAUTHORIZED), client.getRecords("ADR-0042", null, null, 1, 50))
    }

    @Test
    fun `a 429 carries Retry-After when Toadie sent a number of seconds, and null when it sent none or something else`() = runBlocking {
        assertEquals(ToadieResult.Failed(ToadieFailure.RATE_LIMITED, null), summaryWith(429), "today Toadie sends no header")
        assertEquals(ToadieResult.Failed(ToadieFailure.RATE_LIMITED, 7), summaryWith(429, "7"))
        assertEquals(ToadieResult.Failed(ToadieFailure.RATE_LIMITED, 0), summaryWith(429, "0"))
        val httpDate = "Wed, 21 Oct 2026 07:28:00 GMT"
        assertEquals(ToadieResult.Failed(ToadieFailure.RATE_LIMITED, null), summaryWith(429, httpDate), "an HTTP-date is no number")
        assertEquals(ToadieResult.Failed(ToadieFailure.RATE_LIMITED, null), summaryWith(429, "-3"))
        assertEquals(ToadieResult.Failed(ToadieFailure.SERVER_ERROR, null), summaryWith(503, "5"), "only a 429 carries it")
    }

    @Test
    fun `a 2xx whose body is not the contract, or is over the bound, is MALFORMED_RESPONSE`() = runBlocking {
        fake.malformed = true
        assertEquals(ToadieResult.Failed(ToadieFailure.MALFORMED_RESPONSE), client.getSummary("ADR-0042"))
        fake.malformed = false
        fake.oversizeBytes = (1 shl 20) + 10
        assertEquals(ToadieResult.Failed(ToadieFailure.MALFORMED_RESPONSE), client.getSummary("ADR-0042"), "over the 1 MiB bound")
        fake.oversizeBytes = 0
        fake.status = 204
        assertEquals(ToadieResult.Failed(ToadieFailure.MALFORMED_RESPONSE), client.getSummary("ADR-0042"), "an empty 2xx is no document")
    }

    @Test
    fun `Retry-After is clamped to an hour`() = runBlocking {
        assertEquals(ToadieResult.Failed(ToadieFailure.RATE_LIMITED, 3_600), summaryWith(429, "3600"))
        assertEquals(ToadieResult.Failed(ToadieFailure.RATE_LIMITED, 3_600), summaryWith(429, "3601"))
        assertEquals(ToadieResult.Failed(ToadieFailure.RATE_LIMITED, 3_600), summaryWith(429, "999999999999"))
        assertEquals(ToadieResult.Failed(ToadieFailure.RATE_LIMITED, 3_599), summaryWith(429, "3599"))
    }

    @Test
    fun `a call that outruns the total timeout is TIMEOUT`() = runBlocking {
        fake.delayMillis = 3_000
        assertEquals(ToadieResult.Failed(ToadieFailure.TIMEOUT), client.getSummary("ADR-0042"))
    }

    @Test
    fun `a 2xx body that stalls below the cap past the timeout is TIMEOUT`() = runBlocking {
        fake.stallBody = true
        assertEquals(ToadieResult.Failed(ToadieFailure.TIMEOUT), client.getSummary("ADR-0042"))
    }

    // --- the structural ceiling: a body inside the byte cap can still be refused before it is decoded ---

    private fun recordsPageWith(waiver: String): String =
        ConformanceContract.text("records-page.json").replace("\"waiver\": null", "\"waiver\": $waiver")

    @Test
    fun `a body nested deeper than the ceiling is MALFORMED_RESPONSE, and one at the ceiling still decodes`() = runBlocking<Unit> {
        fake.rawBody = recordsPageWith("[".repeat(510) + "]".repeat(510))
        assertEquals(ToadieResult.Failed(ToadieFailure.MALFORMED_RESPONSE), client.getRecords("ADR-0042", null, null, 1, 50))
        // The page's own nesting (object, items, row) counts too: 509 more levels reach the ceiling of 512 exactly.
        fake.rawBody = recordsPageWith("[".repeat(509) + "]".repeat(509))
        assertIs<ToadieResult.Ok<*>>(client.getRecords("ADR-0042", null, null, 1, 50))
    }

    @Test
    fun `a dense body over the node ceiling is MALFORMED_RESPONSE although it is far under the byte cap`() = runBlocking<Unit> {
        // 1 MiB / 8 = 131,072 tokens: 140,000 commas (a ~280 KB body) is a hostile tree, a valid 6.7 page otherwise.
        val dense = "[" + "0,".repeat(140_000) + "0]"
        fake.rawBody = recordsPageWith(dense)
        assertTrue(fake.rawBody.orEmpty().length < (1 shl 20), "the body is inside the byte cap")
        assertEquals(ToadieResult.Failed(ToadieFailure.MALFORMED_RESPONSE), client.getRecords("ADR-0042", null, null, 1, 50))
        fake.rawBody = recordsPageWith("[" + "0,".repeat(100_000) + "0]")
        assertIs<ToadieResult.Ok<*>>(client.getRecords("ADR-0042", null, null, 1, 50))
    }

    // --- bounded concurrency ---

    @Test
    fun `a third call that cannot get a slot within the wait is BUSY and sends nothing`() = runBlocking<Unit> {
        fake.delayMillis = 1_500
        val patient = buildGuardedToadieHttpClient(
            Origin("http", "127.0.0.1", fake.port), SelfManagedHosts.NONE, developmentMode = true,
            connectTimeoutSeconds = 5, requestTimeoutSeconds = 5,
        )
        try {
            val busyClient = HttpToadieClient(patient, fake.baseUrl, "test-key", 1L shl 20, 200)
            // One slot per kind (`ToadiePriorityTest`): a background and an interactive call take both, the second background call is BUSY.
            val priorities = listOf(ToadiePriority.BACKGROUND, ToadiePriority.INTERACTIVE, ToadiePriority.BACKGROUND)
            val results = priorities.map { async { busyClient.getSummary("ADR-0042", it) } }.awaitAll()
            assertEquals(2, results.count { it is ToadieResult.Ok }, results.toString())
            assertEquals(listOf(ToadieResult.Failed(ToadieFailure.BUSY)), results.filterIsInstance<ToadieResult.Failed>())
            assertEquals(2, fake.requests.size, "the refused call never left the process")
            // The slots come back: with the delay gone, the same client serves again.
            fake.delayMillis = 0
            assertIs<ToadieResult.Ok<*>>(busyClient.getSummary("ADR-0042"))
        } finally {
            patient.close()
        }
    }

    // --- LOW-3, ported from Flow: every attempt releases its OkHttp connection, even on repeated failures ---

    /** Counts OkHttp's own connection-pool checkout/checkin events: the leak signal. */
    private class CountingEventListener : EventListener() {
        val acquired = AtomicInteger(0)
        val released = AtomicInteger(0)
        override fun connectionAcquired(call: Call, connection: Connection) {
            acquired.incrementAndGet()
        }
        override fun connectionReleased(call: Call, connection: Connection) {
            released.incrementAndGet()
        }
    }

    @Test
    fun `every attempt releases its OkHttp connection back to the pool, even on repeated failures`() = runBlocking {
        // A body large enough that OkHttp must STREAM it off the socket: only then does an unread body keep the connection
        // checked out long enough to be observed.
        fake.status = 503
        fake.statusBodyBytes = 2 * 1024 * 1024
        val listener = CountingEventListener()
        val counted = buildGuardedToadieHttpClient(
            Origin("http", "127.0.0.1", fake.port), SelfManagedHosts.NONE, developmentMode = true, eventListener = listener,
        )
        try {
            val countedClient = HttpToadieClient(counted, fake.baseUrl, "test-key")
            repeat(4) { assertEquals(ToadieResult.Failed(ToadieFailure.SERVER_ERROR), countedClient.getSummary("ADR-0042")) }
            assertTrue(listener.acquired.get() >= 4, "one connection per attempt: ${listener.acquired.get()}")
            assertEquals(
                listener.acquired.get(), listener.released.get(),
                "every acquired connection must be released: no leaked connections after repeated failures",
            )
        } finally {
            counted.close()
        }
    }

    @Test
    fun `a refused connection is UNREACHABLE`() = runBlocking {
        val closedPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val dead = buildGuardedToadieHttpClient(Origin("http", "127.0.0.1", closedPort), SelfManagedHosts.NONE, developmentMode = true)
        try {
            assertEquals(
                ToadieResult.Failed(ToadieFailure.UNREACHABLE),
                HttpToadieClient(dead, "http://127.0.0.1:$closedPort", "k").getSummary("ADR-0042"),
            )
        } finally {
            dead.close()
        }
    }

    @Test
    fun `a host the guard refuses is BLOCKED and audited, whatever the cause`() = runBlocking<Unit> {
        val hosts = parseToadieHosts("toadie.example.com", "")
        val guarded = buildGuardedToadieHttpClient(
            Origin("https", "toadie.example.com", 443), hosts, developmentMode = false,
            resolver = { listOf(InetAddress.getByName("127.0.0.1")) },
        )
        try {
            withAuditCapture { audit ->
                val result = HttpToadieClient(guarded, "https://toadie.example.com", "k").getSummary("ADR-0042")
                assertEquals(ToadieResult.Failed(ToadieFailure.BLOCKED), result)
                assertTrue(audit.events.any { it.message == "outbound.blocked" && it.hasKeyValue("host", "toadie.example.com") })
            }
        } finally {
            guarded.close()
        }
    }

    @Test
    fun `classify reads each kind of thrown failure`() {
        assertEquals(ToadieFailure.BLOCKED, classify(BlockedHostException("https", "h")))
        assertEquals(ToadieFailure.UNREACHABLE, classify(ConnectTimeoutException("connect")))
        assertEquals(ToadieFailure.TIMEOUT, classify(SocketTimeoutException("read")))
        assertEquals(ToadieFailure.TIMEOUT, classify(InterruptedIOException("timeout")))
        assertEquals(ToadieFailure.TIMEOUT, classify(HttpRequestTimeoutException("http://h/", 1)))
        assertEquals(ToadieFailure.UNREACHABLE, classify(IOException("reset")))
        assertEquals(ToadieFailure.UNREACHABLE, classify(IllegalStateException("unforeseen")))
    }

    @Test
    fun `a malformed rule key is refused before any call`() = runBlocking {
        val bad = ToadieJson.decodeFromString(
            RuleDocument.serializer(),
            ConformanceContract.text("rule.json").replace("\"ADR-0042\"", "\"adr-42\""),
        )
        assertEquals(ToadieResult.Failed(ToadieFailure.BAD_REQUEST), client.putRule(bad))
        for (key in listOf("adr-0042", "ADR-42", "ADR-0042/summary", "ADR-0042?x=1", "")) {
            assertEquals(ToadieResult.Failed(ToadieFailure.BAD_REQUEST), client.getSummary(key), key)
            assertEquals(ToadieResult.Failed(ToadieFailure.BAD_REQUEST), client.getRecords(key, null, null, 1, 10), key)
        }
        assertTrue(fake.requests.isEmpty(), "nothing left the process")
    }

    private val waivers = WaiverSetDocument(12, emptyList())

    @Test
    fun `the waivers PUT maps each status to its code - 404 NOT_FOUND, 413 and a plain 400 BAD_REQUEST, registry-full 400 REGISTRY_FULL`() =
        runBlocking {
            val expected = mapOf(
                400 to ToadieFailure.BAD_REQUEST, 401 to ToadieFailure.UNAUTHORIZED, 403 to ToadieFailure.FORBIDDEN,
                404 to ToadieFailure.NOT_FOUND, 408 to ToadieFailure.TIMEOUT, 413 to ToadieFailure.BAD_REQUEST,
                429 to ToadieFailure.RATE_LIMITED, 500 to ToadieFailure.SERVER_ERROR, 503 to ToadieFailure.SERVER_ERROR,
            )
            for ((status, failure) in expected) {
                fake.status = status
                assertEquals(ToadieResult.Failed(failure), client.putWaivers("ADR-0042", waivers), "status $status")
            }
            fake.status = 400
            fake.statusJson = """{"type":"urn:toadie:conformance-registry-full","detail":"the waiver text is capped at 64 MiB"}"""
            assertEquals(ToadieResult.Failed(ToadieFailure.REGISTRY_FULL), client.putWaivers("ADR-0042", waivers))
            fake.statusJson = """{"type":"urn:toadie:other"}"""
            assertEquals(ToadieResult.Failed(ToadieFailure.BAD_REQUEST), client.putWaivers("ADR-0042", waivers))
            fake.status = null
            fake.statusJson = null
            fake.malformed = true
            assertEquals(ToadieResult.Failed(ToadieFailure.MALFORMED_RESPONSE), client.putWaivers("ADR-0042", waivers))
            fake.malformed = false
            fake.rawBody = """{"key":"ADR-0042","revision":"twelve","applied":true}"""
            val malformed = ToadieResult.Failed(ToadieFailure.MALFORMED_RESPONSE)
            assertEquals(malformed, client.putWaivers("ADR-0042", waivers), "a revision that is no number")
        }

    @Test
    fun `a malformed rule key is refused before a waivers call too`() = runBlocking {
        for (key in listOf("adr-0042", "ADR-42", "ADR-0042/waivers", "ADR-0042?x=1", "")) {
            assertEquals(ToadieResult.Failed(ToadieFailure.BAD_REQUEST), client.putWaivers(key, waivers), key)
        }
        assertTrue(fake.requests.isEmpty(), "nothing left the process")
    }

    @Test
    fun `at most two calls are in flight at once`() = runBlocking {
        fake.delayMillis = 300
        // Three of each kind: each kind has one slot, so the calls queue behind their own kind and two are on the wire at most.
        val results = (1..6).map {
            async { client.getSummary("ADR-0042", if (it % 2 == 0) ToadiePriority.BACKGROUND else ToadiePriority.INTERACTIVE) }
        }.awaitAll()
        assertTrue(results.all { it is ToadieResult.Ok }, results.toString())
        assertEquals(6, fake.requests.size)
        assertEquals(2, fake.maxInFlight, "one client never has more than two calls on the wire")
    }

    @Test
    fun `the disabled client answers DISABLED to every call and sends nothing`() = runBlocking {
        val disabled = ToadieResult.Failed(ToadieFailure.DISABLED)
        assertEquals(disabled, DisabledToadieClient.preview("q", 1))
        assertEquals(disabled, DisabledToadieClient.getSummary("ADR-0042"))
        assertEquals(disabled, DisabledToadieClient.getRecords("ADR-0042", null, null, 1, 1))
        val rule = ToadieJson.decodeFromString(RuleDocument.serializer(), ConformanceContract.text("rule.json"))
        assertEquals(disabled, DisabledToadieClient.putRule(rule))
        assertEquals(disabled, DisabledToadieClient.putWaivers("ADR-0042", waivers))
        assertTrue(fake.requests.isEmpty())
    }

    @Test
    fun `a cancelled call is cancelled, not turned into a failure code`() = runBlocking<Unit> {
        fake.delayMillis = 2_000
        val job = async { client.getSummary("ADR-0042") }
        kotlinx.coroutines.delay(200)
        job.cancel()
        assertFailsWith<CancellationException> { job.await() }
    }
}
