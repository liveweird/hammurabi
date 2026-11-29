package ch.nokillswit.toadie

/**
 * Why a call to Toadie did not produce an answer: a CODE only, never a message, a body or a URL (a problem body can echo what was
 * sent, and the request carries the scope query and the API key). The outbox (C5) decides retries by code; the proxies (C4) map a
 * code to their typed answer.
 */
enum class ToadieFailure {
    /** The connection failed (refused, reset, no route, a DNS failure) or the connect timeout ran out. */
    UNREACHABLE,

    /** The call, or a read of it, outran the 10 s total budget, or Toadie answered `408` (its own request deadline passed): transient. */
    TIMEOUT,

    /** `401`: the API key is wrong, revoked or the integration is off on Toadie's side. */
    UNAUTHORIZED,

    /** `403`: the key's scope does not include `rules`. */
    FORBIDDEN,

    /** `404`: no such rule (never pushed), or Toadie answers `404` while its integration is disabled. */
    NOT_FOUND,

    /** Any other `4xx` (a `400` among them): the request itself is refused, so a retry of the same bytes will not help. */
    BAD_REQUEST,

    /** `429`: Toadie's per-key limit (120 a minute) or a busy query permit. */
    RATE_LIMITED,

    /** `5xx`, or a `3xx` (never followed): Toadie, or what sits in front of it, is failing. */
    SERVER_ERROR,

    /** The outbound guard refused the host, the origin or a resolved address (audited `outbound.blocked`). */
    BLOCKED,

    /** A `2xx` whose body is not the contract's shape, or exceeds the body bound. */
    MALFORMED_RESPONSE,

    /** `TOADIE_ENABLED` is false: no call was made. */
    DISABLED,

    /** Both in-flight slots stayed taken for the bounded wait (2 s); nothing was sent. Transient (a proxy says 429, the outbox retries). */
    BUSY,
}

/** The result of one call: the contract's answer, or a [ToadieFailure] (never a thrown exception, cancellation aside). */
sealed interface ToadieResult<out T> {
    data class Ok<T>(val value: T) : ToadieResult<T>

    /**
     * [retryAfterSeconds] is Toadie's `Retry-After` on a [ToadieFailure.RATE_LIMITED] answer, and null when it sent none
     * (today it sends none) or a value that is not a number of seconds.
     */
    data class Failed(val failure: ToadieFailure, val retryAfterSeconds: Long? = null) : ToadieResult<Nothing>
}

/** The four calls P1 makes to Toadie (`ADR-CONFORMANCE-DESIGN.md` 6.3, 6.4, 6.6, 6.7). */
interface ToadieClient {
    suspend fun preview(query: String, sampleSize: Int): ToadieResult<PreviewResponse>

    suspend fun putRule(document: RuleDocument): ToadieResult<RuleResponse>

    suspend fun getSummary(key: String): ToadieResult<SummaryResponse>

    suspend fun getRecords(key: String, status: String?, team: String?, page: Int, pageSize: Int): ToadieResult<RecordsPage>
}

/** What a deployment without `TOADIE_ENABLED` holds: every call answers [ToadieFailure.DISABLED] and nothing leaves the process. */
object DisabledToadieClient : ToadieClient {
    private val disabled = ToadieResult.Failed(ToadieFailure.DISABLED)

    override suspend fun preview(query: String, sampleSize: Int) = disabled

    override suspend fun putRule(document: RuleDocument) = disabled

    override suspend fun getSummary(key: String) = disabled

    override suspend fun getRecords(key: String, status: String?, team: String?, page: Int, pageSize: Int) = disabled
}
