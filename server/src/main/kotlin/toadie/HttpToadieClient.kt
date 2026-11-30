package ch.nokillswit.toadie

import ch.nokillswit.infra.RollingWindowLimiter
import ch.nokillswit.infra.catchingFailures
import ch.nokillswit.infra.json.defaultMaxResponseNodes
import ch.nokillswit.infra.json.jsonCeilingBreach
import ch.nokillswit.infra.outbound.BlockedHostException
import io.ktor.client.HttpClient
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.utils.io.readRemaining
import java.io.InterruptedIOException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** At most this many calls are in flight at once (the contract's bounded concurrency; Toadie holds four query permits in all). */
internal const val TOADIE_MAX_IN_FLIGHT = 2

/** At most this many of the two slots may hold an [ToadiePriority.INTERACTIVE] call at a time: the other stays for background work. */
internal const val TOADIE_INTERACTIVE_SLOTS = 1

/**
 * At most this many of the two slots may hold a [ToadiePriority.BACKGROUND] call at a time, ALL background callers together (the outbox
 * sweep and the conformance report pass): the other stays for a person. Together with [TOADIE_INTERACTIVE_SLOTS] it is
 * [TOADIE_MAX_IN_FLIGHT], so neither kind can ever wait on the other.
 */
internal const val TOADIE_BACKGROUND_SLOTS = 1

/**
 * Each [ToadiePriority] is admitted only while fewer than this many calls OF ITS OWN KIND are in the rolling minute, within the shared
 * [TOADIE_MAX_CALLS_PER_MINUTE]: so each is guaranteed 110 - 80 = 30 whatever the other does.
 */
internal const val TOADIE_CALLS_PER_PRIORITY_PER_MINUTE = 80

/** How long a call waits for one of the two in-flight slots before it is [ToadieFailure.BUSY] (nothing sent). */
internal const val TOADIE_PERMIT_WAIT_MILLIS = 2_000L

/**
 * The most calls this process sends in any rolling minute (110 of Toadie's 120 a minute per integration key, which ALL our traffic
 * shares: the gate and PUT previews, the proxies, the outbox, the resync). Over it (or over a priority's 80) a call is
 * [ToadieFailure.LOCAL_LIMIT] with the seconds until a slot frees and NOTHING sent.
 */
internal const val TOADIE_MAX_CALLS_PER_MINUTE = 110

/** The longest `Retry-After` the client reports: Toadie's header is untrusted input to whatever sleeps on it. */
internal const val MAX_RETRY_AFTER_SECONDS = 3_600L

/** A response body larger than this is refused, read or not (the contract's biggest answer, a 100-row page, is a few tens of KiB). */
internal const val TOADIE_MAX_RESPONSE_BYTES = 1L shl 20

private const val CONTRACT_PATH = "/integration/conformance/v1"
private val RULE_KEY = Regex("ADR-\\d{4,}")
private const val REQUEST_TIMEOUT = 408
private const val TOO_MANY_REQUESTS = 429
private const val BAD_REQUEST = 400

/** The additive problem type Toadie answers a push with while its rule mirror is full. */
internal const val REGISTRY_FULL_PROBLEM = "urn:toadie:conformance-registry-full"

/** A `400`'s problem body is read only up to this much. */
internal const val MAX_PROBLEM_BYTES = 8L * 1024
private val SUCCESS = 200..299

/**
 * The `conformance/v1` client over the guarded transport (`buildGuardedToadieHttpClient`: host, origin and address rules, no
 * redirects, connect 5 s, total 10 s). One bearer key per deployment (`TOADIE_API_KEY`, scope `rules`).
 *
 * **It never throws** (cancellation aside, [catchingFailures]): every outcome is a [ToadieResult], a failure a bare [ToadieFailure]
 * code. Nothing of the request or the answer is logged here: the body carries the scope query and the instructions, a problem body can
 * echo them, and the URL is never printed. The answer is read through `prepareRequest {}.execute {}` so the connection is released
 * when the block returns even if the body was never read (a failing status reads none, but for a `400`, whose first 8 KiB may name the
 * registry-full problem), and at most [maxResponseBytes] of a body are read.
 * At most [TOADIE_MAX_IN_FLIGHT] calls run at once, one per [ToadiePriority] kind: a second caller of the SAME kind waits up to
 * [permitWaitMillis] for the slot and is then [ToadieFailure.BUSY], and a caller of the other kind is never held up by it.
 * A body is also scanned for its structural size and depth before it is decoded (`jsonCeilingBreach`): a breach is
 * [ToadieFailure.MALFORMED_RESPONSE].
 */
class HttpToadieClient internal constructor(
    private val http: HttpClient,
    baseUrl: String,
    private val apiKey: String,
    private val maxResponseBytes: Long,
    private val permitWaitMillis: Long,
    private val callBudget: RollingWindowLimiter<Unit> = RollingWindowLimiter(TOADIE_MAX_CALLS_PER_MINUTE),
    private val priorityBudget: RollingWindowLimiter<ToadiePriority> = RollingWindowLimiter(TOADIE_CALLS_PER_PRIORITY_PER_MINUTE),
) : ToadieClient {
    constructor(http: HttpClient, baseUrl: String, apiKey: String) :
        this(http, baseUrl, apiKey, TOADIE_MAX_RESPONSE_BYTES, TOADIE_PERMIT_WAIT_MILLIS)

    internal constructor(http: HttpClient, baseUrl: String, apiKey: String, maxResponseBytes: Long) :
        this(http, baseUrl, apiKey, maxResponseBytes, TOADIE_PERMIT_WAIT_MILLIS)

    // One slot per kind, so the sum is TOADIE_MAX_IN_FLIGHT and a person never waits on background work (nor the reverse).
    private val slots = mapOf(
        ToadiePriority.INTERACTIVE to Semaphore(TOADIE_INTERACTIVE_SLOTS),
        ToadiePriority.BACKGROUND to Semaphore(TOADIE_BACKGROUND_SLOTS),
    )
    private val apiBase = baseUrl + CONTRACT_PATH

    override suspend fun preview(query: String, sampleSize: Int, priority: ToadiePriority): ToadieResult<PreviewResponse> = call(
        HttpMethod.Post, "/scope/preview", PreviewResponse.serializer(), priority,
        body = ToadieJson.encodeToString(PreviewRequest.serializer(), PreviewRequest(query, sampleSize)),
    )

    override suspend fun putRule(document: RuleDocument, priority: ToadiePriority): ToadieResult<RuleResponse> {
        if (!RULE_KEY.matches(document.key)) return ToadieResult.Failed(ToadieFailure.BAD_REQUEST)
        return call(
            HttpMethod.Put, "/rules/${document.key}", RuleResponse.serializer(), priority,
            body = ToadieJson.encodeToString(RuleDocument.serializer(), document),
        )
    }

    override suspend fun putWaivers(key: String, document: WaiverSetDocument, priority: ToadiePriority): ToadieResult<WaiversResponse> {
        if (!RULE_KEY.matches(key)) return ToadieResult.Failed(ToadieFailure.BAD_REQUEST)
        return call(
            HttpMethod.Put, "/rules/$key/waivers", WaiversResponse.serializer(), priority,
            body = ToadieJson.encodeToString(WaiverSetDocument.serializer(), document),
        )
    }

    override suspend fun getSummary(key: String, priority: ToadiePriority): ToadieResult<SummaryResponse> {
        if (!RULE_KEY.matches(key)) return ToadieResult.Failed(ToadieFailure.BAD_REQUEST)
        return call(HttpMethod.Get, "/rules/$key/summary", SummaryResponse.serializer(), priority)
    }

    override suspend fun getRecords(
        key: String,
        status: String?,
        team: String?,
        page: Int,
        pageSize: Int,
        priority: ToadiePriority,
    ): ToadieResult<RecordsPage> {
        if (!RULE_KEY.matches(key)) return ToadieResult.Failed(ToadieFailure.BAD_REQUEST)
        val query = listOfNotNull(status?.let { "status" to it }, team?.let { "team" to it }) +
            listOf("page" to page.toString(), "pageSize" to pageSize.toString())
        return call(HttpMethod.Get, "/rules/$key/records", RecordsPage.serializer(), priority, query)
    }

    private suspend fun <T> call(
        method: HttpMethod,
        path: String,
        serializer: KSerializer<T>,
        priority: ToadiePriority,
        query: List<Pair<String, String>> = emptyList(),
        body: String? = null,
    ): ToadieResult<T> = withBoundedPermit(priority) {
        // Charged only for a call that is about to be sent (a busy or invalid one spends nothing): the whole 110 first, then the
        // priority's own 80 (a call the second refuses gives the first back).
        callBudget.tryAcquire(Unit)?.let { return@withBoundedPermit ToadieResult.Failed(ToadieFailure.LOCAL_LIMIT, it) }
        priorityBudget.tryAcquire(priority)?.let {
            callBudget.undo(Unit)
            return@withBoundedPermit ToadieResult.Failed(ToadieFailure.LOCAL_LIMIT, it)
        }
        catchingFailures(
            block = {
                http.prepareRequest(apiBase + path) {
                    this.method = method
                    query.forEach { (name, value) -> parameter(name, value) }
                    header(HttpHeaders.Authorization, "Bearer $apiKey")
                    header(HttpHeaders.Accept, "application/json")
                    // The identity encoding, so the byte cap counts the bytes on the wire (OkHttp would otherwise add gzip itself).
                    header(HttpHeaders.AcceptEncoding, "identity")
                    body?.let {
                        contentType(ContentType.Application.Json)
                        setBody(it)
                    }
                }.execute { response -> answer(response, serializer) }
            },
            onFailure = { ToadieResult.Failed(classify(it)) },
        )
    }

    /**
     * A slot of the caller's own kind, waited for at most [permitWaitMillis]: a caller that cannot get one is [ToadieFailure.BUSY] with
     * nothing sent, never parked for as long as the calls ahead of it take (the house pattern of `search-busy` / `export-busy`, with a
     * short wait because the slot is shared by every signed-in user's preview, or by every background caller). Each kind owns exactly one
     * of the two in-flight slots ([TOADIE_INTERACTIVE_SLOTS], [TOADIE_BACKGROUND_SLOTS]), so the outbox and the report pass together
     * hold at most one and a person always has the other. `held` is set in the same non-suspending step that the acquire returns in, so a
     * timeout that fires right after the grant cannot leak the permit.
     */
    private suspend fun <T> withBoundedPermit(priority: ToadiePriority, block: suspend () -> ToadieResult<T>): ToadieResult<T> {
        val slot = checkNotNull(slots[priority])
        if (!slot.acquireWithin()) return ToadieResult.Failed(ToadieFailure.BUSY)
        try {
            return block()
        } finally {
            slot.release()
        }
    }

    private suspend fun Semaphore.acquireWithin(): Boolean {
        var held = false
        withTimeoutOrNull(permitWaitMillis) {
            acquire()
            held = true
        }
        return held
    }

    private suspend fun <T> answer(response: HttpResponse, serializer: KSerializer<T>): ToadieResult<T> {
        val status = response.status.value
        if (status !in SUCCESS) {
            val failure = if (status == BAD_REQUEST && isRegistryFull(response)) ToadieFailure.REGISTRY_FULL else failureFor(status)
            return ToadieResult.Failed(failure, if (status == TOO_MANY_REQUESTS) retryAfter(response) else null)
        }
        val bytes = response.bodyAsChannel().readRemaining(maxResponseBytes + 1).readByteArray()
        if (bytes.size > maxResponseBytes || jsonCeilingBreach(bytes, defaultMaxResponseNodes(maxResponseBytes)) != null) {
            return ToadieResult.Failed(ToadieFailure.MALFORMED_RESPONSE)
        }
        return try {
            ToadieResult.Ok(ToadieJson.decodeFromString(serializer, bytes.decodeToString()))
        } catch (_: SerializationException) {
            ToadieResult.Failed(ToadieFailure.MALFORMED_RESPONSE)
        }
    }

    /**
     * The ONE failing status whose body is read: a `400` may carry Toadie's typed problem `urn:toadie:conformance-registry-full` (its rule
     * mirror is full, which is deployment-wide). At most [MAX_PROBLEM_BYTES] are read, the JSON ceiling applies, and anything else (no
     * body, too much, not JSON, another `type`) is a plain `400`: Toadie's text is never kept, only whether `type` is that URN.
     */
    private suspend fun isRegistryFull(response: HttpResponse): Boolean = catchingFailures(
        block = {
            val bytes = response.bodyAsChannel().readRemaining(MAX_PROBLEM_BYTES + 1).readByteArray()
            bytes.size <= MAX_PROBLEM_BYTES && jsonCeilingBreach(bytes, defaultMaxResponseNodes(MAX_PROBLEM_BYTES)) == null &&
                (ToadieJson.parseToJsonElement(bytes.decodeToString()) as? JsonObject)
                    ?.get("type")?.let { it as? JsonPrimitive }?.takeIf { it.isString }?.content == REGISTRY_FULL_PROBLEM
        },
        onFailure = { false },
    )

    private fun retryAfter(response: HttpResponse): Long? =
        response.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
            ?.coerceAtMost(MAX_RETRY_AFTER_SECONDS)
}

internal fun failureFor(status: Int): ToadieFailure = when (status) {
    401 -> ToadieFailure.UNAUTHORIZED
    403 -> ToadieFailure.FORBIDDEN
    404 -> ToadieFailure.NOT_FOUND
    REQUEST_TIMEOUT -> ToadieFailure.TIMEOUT
    TOO_MANY_REQUESTS -> ToadieFailure.RATE_LIMITED
    in 400..499 -> ToadieFailure.BAD_REQUEST
    else -> ToadieFailure.SERVER_ERROR
}

/**
 * What a thrown failure means. A guard refusal is [BlockedHostException] (an `IOException`, so it must be tested BEFORE the generic
 * branch); a connect timeout is the host being unreachable; a call, read or OkHttp call-timeout that ran out is [ToadieFailure.TIMEOUT];
 * every other failure, a connection error or anything unforeseen, is [ToadieFailure.UNREACHABLE].
 */
internal fun classify(cause: Throwable): ToadieFailure = when (cause) {
    is BlockedHostException -> ToadieFailure.BLOCKED
    is ConnectTimeoutException -> ToadieFailure.UNREACHABLE
    is HttpRequestTimeoutException, is SocketTimeoutException, is InterruptedIOException -> ToadieFailure.TIMEOUT
    else -> ToadieFailure.UNREACHABLE
}
