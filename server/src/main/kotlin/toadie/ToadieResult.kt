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

    /**
     * `404`: no such rule (never pushed; for the waivers PUT only that, CR-C), or Toadie answers `404` while its integration is
     * disabled.
     */
    NOT_FOUND,

    /** Any other `4xx` (a `400` among them): the request itself is refused, so a retry of the same bytes will not help. */
    BAD_REQUEST,

    /** `429`: Toadie's per-key limit (120 a minute) or a busy query permit. */
    RATE_LIMITED,

    /**
     * OUR OWN cap on calls to Toadie (110 a minute in all, 80 of them per [ToadiePriority]) was spent: nothing was sent, so it is no
     * verdict of Toadie's and costs a push no attempt. [ToadieResult.Failed.retryAfterSeconds] is the wait until a slot frees.
     */
    LOCAL_LIMIT,

    /**
     * `400` whose problem body is Toadie's `urn:toadie:conformance-registry-full`: its rule mirror is full (1000 rules or 64 MiB), which
     * is deployment-wide, not about this rule. Any other `400` stays [BAD_REQUEST].
     */
    REGISTRY_FULL,

    /** `5xx`, or a `3xx` (never followed): Toadie, or what sits in front of it, is failing. */
    SERVER_ERROR,

    /** The outbound guard refused the host, the origin or a resolved address (audited `outbound.blocked`). */
    BLOCKED,

    /** A `2xx` whose body is not the contract's shape, or exceeds the body bound. */
    MALFORMED_RESPONSE,

    /** `TOADIE_ENABLED` is false: no call was made. */
    DISABLED,

    /**
     * The in-flight slot of the caller's own kind (one for people, one for all background work) stayed taken for the bounded wait (2 s);
     * nothing was sent. Transient (a proxy says 429, the outbox retries).
     */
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

/**
 * Who is asking, for the client's reserve, in both directions: of the 110 calls a minute each priority may use at most 80, so each is
 * guaranteed 30 whatever the other does. The two in-flight slots are split the same way: an [INTERACTIVE] call (a person waits: the
 * proxies, the review gate, the enforcement PUT) may hold ONE of them, and all [BACKGROUND] callers TOGETHER (the outbox sweep, the
 * resync and the weekly conformance report pass) may hold the OTHER. A background caller that finds that slot taken is [BUSY] after the
 * bounded wait (the outbox ends its tick without an attempt, the report pass pauses), and a person is never held up by background work.
 * A burst of people can therefore never starve the push of a rule, and a full-speed drain of the outbox can never starve a person.
 */
enum class ToadiePriority { INTERACTIVE, BACKGROUND }

/** The calls Hammurabi makes to Toadie (`ADR-CONFORMANCE-DESIGN.md` 6.3, 6.4, 6.5, 6.6, 6.7); [ToadiePriority.INTERACTIVE] unless said. */
interface ToadieClient {
    suspend fun preview(
        query: String,
        sampleSize: Int,
        priority: ToadiePriority = ToadiePriority.INTERACTIVE,
    ): ToadieResult<PreviewResponse>

    suspend fun putRule(document: RuleDocument, priority: ToadiePriority = ToadiePriority.INTERACTIVE): ToadieResult<RuleResponse>

    /** 6.5: replaces the whole waiver set of rule [key] (`ADR-0042`); `404` only while no rule was ever pushed under it. */
    suspend fun putWaivers(
        key: String,
        document: WaiverSetDocument,
        priority: ToadiePriority = ToadiePriority.INTERACTIVE,
    ): ToadieResult<WaiversResponse>

    suspend fun getSummary(key: String, priority: ToadiePriority = ToadiePriority.INTERACTIVE): ToadieResult<SummaryResponse>

    suspend fun getRecords(
        key: String,
        status: String?,
        team: String?,
        page: Int,
        pageSize: Int,
        priority: ToadiePriority = ToadiePriority.INTERACTIVE,
    ): ToadieResult<RecordsPage>
}

/** What a deployment without `TOADIE_ENABLED` holds: every call answers [ToadieFailure.DISABLED] and nothing leaves the process. */
object DisabledToadieClient : ToadieClient {
    private val disabled = ToadieResult.Failed(ToadieFailure.DISABLED)

    override suspend fun preview(query: String, sampleSize: Int, priority: ToadiePriority) = disabled

    override suspend fun putRule(document: RuleDocument, priority: ToadiePriority) = disabled

    override suspend fun putWaivers(key: String, document: WaiverSetDocument, priority: ToadiePriority) = disabled

    override suspend fun getSummary(key: String, priority: ToadiePriority) = disabled

    override suspend fun getRecords(key: String, status: String?, team: String?, page: Int, pageSize: Int, priority: ToadiePriority) =
        disabled
}
