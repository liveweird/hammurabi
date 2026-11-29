package ch.nokillswit

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.runBlocking

/** The `conformance/v1` contract fixtures (`src/test/resources/conformance-contract/v1/`), read-only: a change is a contract change. */
object ConformanceContract {
    fun text(name: String): String =
        checkNotNull(ConformanceContract::class.java.classLoader.getResourceAsStream("conformance-contract/v1/$name")) {
            "fixture $name not found"
        }.use { it.readBytes().decodeToString() }
}

/** One request the fake saw: what a test asserts on (the key is in [authorization] only; it is a test key). */
data class SeenRequest(
    val method: String,
    val path: String,
    val query: String,
    val authorization: String?,
    val contentType: String?,
    val body: String,
    val acceptEncoding: String? = null,
    val httpVersion: String = "",
)

/**
 * An in-process fake Toadie (`ADR-CONFORMANCE-DESIGN.md` 6.3, 6.4, 6.6, 6.7): a real Netty server on a free loopback port that
 * answers each call with its contract fixture, records every request, and has switches for the failure cases. Not a Toadie: it keeps
 * no state and checks nothing the contract tests do not (the shape of what it RECEIVED is asserted from [requests]).
 *
 * Switches (all `@Volatile`, set before the call): [status] answers every call with that status and an empty body, [location] adds a
 * `Location` header (a redirect), [retryAfter] a `Retry-After` header, [delayMillis] holds every answer, [malformed] answers `200` with a
 * body that is not JSON, [oversizeBytes] answers `200` with that many bytes of padding, [statusBodyBytes] gives the [status] answer a
 * body of that many bytes (a large failing answer: the client must release the connection without reading it), [stallBody] answers
 * `200` with a declared length it never delivers (a few bytes, then silence), [rawBody] answers `200` with exactly that text.
 * [hold] is a latch: while it is set and incomplete every call is recorded and then WAITS for it (a test releases it, so no sleep
 * guesses how long a "slow Toadie" lasts). [maxInFlight] is the most calls the fake ever
 * served at the same moment (the client's concurrency cap).
 */
class FakeToadie : AutoCloseable {
    val requests = CopyOnWriteArrayList<SeenRequest>()

    @Volatile var status: Int? = null

    @Volatile var location: String? = null

    @Volatile var retryAfter: String? = null

    @Volatile var delayMillis: Long = 0

    @Volatile var hold: CompletableDeferred<Unit>? = null

    @Volatile var malformed: Boolean = false

    @Volatile var oversizeBytes: Int = 0

    @Volatile var statusBodyBytes: Int = 0

    @Volatile var stallBody: Boolean = false

    @Volatile var rawBody: String? = null

    /** The fixture the records endpoint answers with (`records-page-manual.json` for a MANUAL row). */
    @Volatile var recordsFixture: String = "records-page.json"

    /** The JSON body (`application/problem+json`) of a forced [status] answer, instead of the padding of [statusBodyBytes]. */
    @Volatile var statusJson: String? = null

    private val inFlight = AtomicInteger()
    private val highWater = AtomicInteger()
    val maxInFlight: Int get() = highWater.get()

    private val server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration> =
        embeddedServer(Netty, port = 0, host = "127.0.0.1") {
            routing {
                post("/integration/conformance/v1/scope/preview") { handle(call, "preview-response.json") }
                put("/integration/conformance/v1/rules/{key}") { handle(call, "rule-response.json") }
                get("/integration/conformance/v1/rules/{key}/summary") { handle(call, "summary.json") }
                get("/integration/conformance/v1/rules/{key}/records") { handle(call, recordsFixture) }
            }
        }.also { it.start(wait = false) }

    val port: Int = runBlocking { server.engine.resolvedConnectors().first().port }

    /** The configured base URL: the development form (`http`, an address literal) the in-process fake is reached by. */
    val baseUrl: String get() = "http://127.0.0.1:$port"

    private suspend fun handle(call: ApplicationCall, fixture: String) {
        val now = inFlight.incrementAndGet()
        highWater.accumulateAndGet(now) { a, b -> maxOf(a, b) }
        try {
            requests += SeenRequest(
                method = call.request.httpMethod.value,
                path = call.request.local.uri.substringBefore('?'),
                query = call.request.local.uri.substringAfter('?', ""),
                authorization = call.request.headers[HttpHeaders.Authorization],
                contentType = call.request.headers[HttpHeaders.ContentType],
                body = call.receiveText(),
                acceptEncoding = call.request.headers[HttpHeaders.AcceptEncoding],
                httpVersion = call.request.local.version,
            )
            if (delayMillis > 0) delay(delayMillis)
            hold?.await()
            retryAfter?.let { call.response.header(HttpHeaders.RetryAfter, it) }
            location?.let { call.response.header(HttpHeaders.Location, it) }
            val forced = status
            when {
                forced != null && statusJson != null -> call.respondText(
                    statusJson.orEmpty(), ContentType.parse("application/problem+json"), HttpStatusCode.fromValue(forced),
                )
                forced != null -> call.respondText("x".repeat(statusBodyBytes), status = HttpStatusCode.fromValue(forced))
                stallBody -> call.respondBytesWriter(
                    ContentType.Application.Json, HttpStatusCode.OK, contentLength = STALL_DECLARED_BYTES,
                ) {
                    writeStringUtf8("{\"key\"")
                    flush()
                    delay(STALL_MILLIS)
                }
                rawBody != null -> call.respondText(rawBody.orEmpty(), ContentType.Application.Json)
                malformed -> call.respondText("this is not json", ContentType.Application.Json)
                oversizeBytes > 0 -> call.respondText(" ".repeat(oversizeBytes) + "{}", ContentType.Application.Json)
                // The rule key of the answer is the one asked for (Toadie answers for the rule in the path).
                else -> call.respondText(
                    ConformanceContract.text(fixture).replace("ADR-0042", call.parameters["key"] ?: "ADR-0042"),
                    ContentType.Application.Json,
                )
            }
        } finally {
            inFlight.decrementAndGet()
        }
    }

    private companion object {
        const val STALL_DECLARED_BYTES = 1_000L
        const val STALL_MILLIS = 4_000L
    }

    override fun close() {
        server.stop(gracePeriodMillis = 0, timeoutMillis = 500)
    }
}
