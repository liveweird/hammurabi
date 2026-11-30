package ch.nokillswit.adrs

import ch.nokillswit.authz.CallerPrincipal
import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.ForbiddenException
import ch.nokillswit.authz.ServiceUnavailableException
import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.infra.ProblemTypes
import ch.nokillswit.infra.RollingWindowLimiter
import ch.nokillswit.infra.revision.RevisionConflictException
import io.ktor.server.plugins.BadRequestException
import java.util.concurrent.ConcurrentHashMap
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * What the ADR side needs of the conformance service (Toadie), as an interface it OWNS so `adrs/` never names `toadie/`
 * (`PackageBoundaryTest`): the composition root adapts the real client to it (`ToadieConformanceGateway`,
 * `infra/db/ToadieConformanceGateway.kt`).
 * A call may be slow (up to its 10 s budget), so NO caller holds a transaction or a lock across it: peek, call, then lock and
 * re-check ([AdrService.checkedScope]).
 */
interface ConformanceGateway {
    /** `TOADIE_ENABLED`: false means no call is ever made and a rule is never held. */
    val enabled: Boolean

    /** Toadie's check of a scope query (`POST .../scope/preview`, a sample of none): clean, refused with diagnostics, or no verdict. */
    suspend fun checkScope(query: String): ScopeCheck

    /** The preview proxy (6.3): the counts and a sample of what [query] matches, its diagnostics passed through as data. */
    suspend fun preview(query: String, sampleSize: Int): ConformanceAnswer<ScopePreviewResponse>

    /**
     * The summary proxy (6.6) of the rule [key]: `Ok(null)` is Toadie's 404, a rule never pushed. [background] is the weekly report pass
     * (nobody waits: the client's BACKGROUND priority, which may hold both of its slots); a person's read is interactive.
     */
    suspend fun summary(key: String, background: Boolean = false): ConformanceAnswer<ConformanceSummary?>

    /**
     * The rule [key]'s page in Toadie's web app (6.12), or null: no `TOADIE_BROWSER_URL`, or a [key] that is not one of our own ADR keys.
     * Pure string work, never a call; the origin is this deployment's configuration, never an answer of Toadie.
     */
    fun ruleUrl(key: String): String?

    /** The records proxy (6.7) of the rule [key], one page; `Ok(null)` is Toadie's 404, a rule never pushed. */
    suspend fun records(key: String, status: String?, team: String?, page: Int, pageSize: Int): ConformanceAnswer<ConformanceRecordsPage?>
}

/** One answer of a proxied call: the value, or why Toadie gave none (a [ConformanceFailure] code, and its `Retry-After` for a limit). */
sealed interface ConformanceAnswer<out T> {
    data class Ok<T>(val value: T) : ConformanceAnswer<T>

    data class Unavailable(val failure: ConformanceFailure, val retryAfterSeconds: Long? = null) : ConformanceAnswer<Nothing>
}

/** Why the conformance service gave no answer: the codes of the client's `ToadieFailure`, one for one (the adapter maps by name). */
enum class ConformanceFailure {
    DISABLED, UNREACHABLE, TIMEOUT, UNAUTHORIZED, FORBIDDEN, NOT_FOUND, BAD_REQUEST, RATE_LIMITED, LOCAL_LIMIT, REGISTRY_FULL,
    SERVER_ERROR, BLOCKED, MALFORMED_RESPONSE, BUSY,

    /** Ours alone (no `ToadieFailure` twin): Toadie answered `404` for a rule this deployment DELIVERED, so it no longer holds it. */
    RULE_LOST,
}

/** The call left the process (a busy slot, our own cap, a disabled integration and the guard's refusal did not). */
internal val ConformanceFailure.sent: Boolean
    get() = this != ConformanceFailure.BUSY && this != ConformanceFailure.LOCAL_LIMIT && this != ConformanceFailure.DISABLED &&
        this != ConformanceFailure.BLOCKED

/** One finding of Toadie's query check, reduced to a code and a position: its message text is never kept. */
data class ScopeDiagnostic(val code: String, val line: Int?, val column: Int?)

sealed interface ScopeCheck {
    /** No diagnostics: the query is valid. */
    data object Clean : ScopeCheck

    /** The query is refused; every finding, code and position only. */
    data class Diagnostics(val findings: List<ScopeDiagnostic>) : ScopeCheck

    /** No verdict: [failure], and Toadie's own `Retry-After` for a rate limit when it sent one. */
    data class Unavailable(val failure: ConformanceFailure, val retryAfterSeconds: Long? = null) : ScopeCheck
}

/** The preview ran against exactly this `(revision, scope)` of an ADR, outside any lock: the write re-checks both under the row lock. */
internal class CheckedScope(val revision: Long, val scope: String)

private const val DEFAULT_RATE_LIMIT_RETRY_SECONDS = 60L
private const val DEFAULT_BUSY_RETRY_SECONDS = 5L
private const val MAX_RETRY_AFTER_SECONDS = 120L
private const val MAX_DIAGNOSTICS_SHOWN = 10

/** Toadie reports its OWN overload as this diagnostic: it says nothing of the query, so it is a retry (503), not a refusal (400). */
private const val DEADLINE_EXCEEDED = "DEADLINE_EXCEEDED"

/** A diagnostic code is Toadie's enum-like token; anything else is not echoed. */
private val DIAGNOSTIC_CODE = Regex("^[A-Z][A-Z0-9_]{0,63}$")

/** The fixed sentence of each failure: ours, never Toadie's text. */
private fun ConformanceFailure.unavailableDetail(): String = when (this) {
    ConformanceFailure.DISABLED -> "Conformance checking is not enabled on this deployment"
    ConformanceFailure.UNREACHABLE -> "The conformance service could not be reached"
    ConformanceFailure.TIMEOUT -> "The conformance service did not answer in time"
    ConformanceFailure.UNAUTHORIZED, ConformanceFailure.FORBIDDEN ->
        "The conformance service rejected this deployment's integration key: an administrator has to check the key and its permissions"
    ConformanceFailure.NOT_FOUND -> "The conformance service is not enabled on its side"
    ConformanceFailure.BAD_REQUEST -> "The conformance service refused the request"
    ConformanceFailure.SERVER_ERROR -> "The conformance service is failing"
    ConformanceFailure.BLOCKED -> "The outbound policy of this deployment refused the call to the conformance service"
    ConformanceFailure.MALFORMED_RESPONSE -> "The conformance service answered with something unexpected"
    ConformanceFailure.RATE_LIMITED, ConformanceFailure.LOCAL_LIMIT, ConformanceFailure.BUSY -> "The conformance service is busy"
    ConformanceFailure.REGISTRY_FULL -> "The conformance service cannot take more rules; an administrator has to make room there"
    ConformanceFailure.RULE_LOST -> "The conformance service no longer holds this rule; it will be sent again"
}

/** The typed 503 of a failure that left no verdict (also what a disabled deployment answers). */
internal fun conformanceUnavailable(failure: ConformanceFailure): ServiceUnavailableException =
    ServiceUnavailableException(failure.unavailableDetail(), ProblemTypes.TOADIE_UNAVAILABLE)

/**
 * The answer of a scope check, or nothing: a clean query returns, a refused one is a `400` naming the diagnostics' codes and positions
 * only, a rate-limited or busy service a `429` with `Retry-After` (Toadie's value, else 60 s / 5 s; at most 120 s), every other failure
 * the typed 503. The one diagnostic that is not about the query, `DEADLINE_EXCEEDED` (Toadie ran out of time), is that 503 too, worded
 * as a retry: `BINDING_LIMIT` and `WORKSPACE_TOO_LARGE` stay the `400` they are.
 */
internal fun ScopeCheck.requireClean() {
    when (this) {
        ScopeCheck.Clean -> Unit
        is ScopeCheck.Diagnostics -> {
            if (findings.any { it.code == DEADLINE_EXCEEDED }) {
                throw ServiceUnavailableException(
                    "The conformance service ran out of time checking the scope query; retry in a moment", ProblemTypes.TOADIE_UNAVAILABLE,
                )
            }
            throw BadRequestException(diagnosticsDetail(findings))
        }
        is ScopeCheck.Unavailable -> throw unavailableRefusal(failure, retryAfterSeconds)
    }
}

/**
 * What a call that gave no answer becomes, for the gate, the PUT and the proxies alike: a rate-limited or busy service a typed `429`
 * ([ProblemTypes.TOADIE_BUSY]) with `Retry-After` (Toadie's value, else 60 s / 5 s; at most 120 s), every other failure the typed `503`.
 */
internal fun unavailableRefusal(failure: ConformanceFailure, retryAfterSeconds: Long?): RuntimeException = when (failure) {
    ConformanceFailure.RATE_LIMITED, ConformanceFailure.LOCAL_LIMIT -> busy(retryAfterSeconds ?: DEFAULT_RATE_LIMIT_RETRY_SECONDS)
    ConformanceFailure.BUSY -> busy(retryAfterSeconds ?: DEFAULT_BUSY_RETRY_SECONDS)
    else -> conformanceUnavailable(failure)
}

private fun busy(retryAfterSeconds: Long) = TooManyRequestsException(
    "The conformance service is busy; retry shortly", ProblemTypes.TOADIE_BUSY,
    retryAfterSeconds.coerceIn(1, MAX_RETRY_AFTER_SECONDS).toInt(),
)

/**
 * At most ONE call to Toadie in flight per signed-in user, across the review gate, the enforcement PUT, the preview and the two proxy
 * reads: a second one while the first runs is a typed `toadie-busy` `429` (5 s) and is never sent, so one account cannot hold the
 * client's two slots with parallel requests. Per process, bounded by the users with a call running now.
 */
class UserFlights {
    private val running = ConcurrentHashMap.newKeySet<UInt>()

    suspend fun <T> single(userId: UInt, block: suspend () -> T): T {
        if (!running.add(userId)) throw busy(DEFAULT_BUSY_RETRY_SECONDS)
        try {
            return block()
        } finally {
            running.remove(userId)
        }
    }
}

/**
 * Charges one call of [userId] to the per-user `scope-check` budget (`RateLimits.SCOPE_CHECK`) or refuses it: a typed `429`
 * ([ProblemTypes.TOADIE_BUSY], the call would spend Toadie's shared limit) with the seconds until a slot frees.
 */
internal fun RollingWindowLimiter<UInt>.requireSlot(userId: UInt) {
    tryAcquire(userId)?.let { wait ->
        throw TooManyRequestsException(
            "Too many scope checks; retry shortly", ProblemTypes.TOADIE_BUSY, wait.coerceIn(1, MAX_RETRY_AFTER_SECONDS).toInt(),
        )
    }
}

private fun diagnosticsDetail(findings: List<ScopeDiagnostic>): String {
    val shown = findings.take(MAX_DIAGNOSTICS_SHOWN).joinToString(", ") { finding ->
        val code = finding.code.takeIf { DIAGNOSTIC_CODE.matches(it) } ?: "UNKNOWN"
        if (finding.line != null && finding.column != null) "$code at ${finding.line}:${finding.column}" else code
    }
    val more = findings.size - MAX_DIAGNOSTICS_SHOWN
    return "The scope query is not valid: $shown" + if (more > 0) " and $more more" else ""
}

/**
 * The first refusal of an ordered list of checks (each throws the typed exception of its answer), or null when all pass. The write path
 * runs the same list twice: unlocked, to decide whether the call to Toadie is worth making ("a refused caller makes no outbound
 * call"), and under the row lock, where the first refusal is thrown.
 */
internal fun firstRefusal(vararg checks: () -> Unit): Exception? {
    for (check in checks) {
        try {
            check()
        } catch (refusal: ForbiddenException) {
            return refusal
        } catch (refusal: ConflictException) {
            return refusal
        } catch (refusal: BadRequestException) {
            return refusal
        } catch (refusal: RevisionConflictException) {
            return refusal
        } catch (refusal: ServiceUnavailableException) {
            return refusal
        }
    }
    return null
}

/** An unlocked look at an ADR: the record, the caller's standing and whether an active Approver is seated (for the review requirements). */
internal class Peeked(val record: AdrRecord, val standing: AdrStanding, val hasApprover: Boolean)

/** The live ADR as one short plain read sees it (NO lock), or null when there is none. */
internal suspend fun AdrService.peek(id: UInt, caller: CallerPrincipal): Peeked? = suspendTransaction(database) {
    activeRecord(id)?.let { Peeked(it, AdrStanding(caller, participants.roleOf(id, caller.userId)), participants.hasApprover(id)) }
}

/**
 * Toadie's scope check for a write, made OUTSIDE any transaction or lock. [scopeToCheck] looks at the ADR as an unlocked [peek] sees it and
 * answers the query that must be checked, or null when no check is due: the write needs none, or it would be refused anyway (a refused
 * caller, a stale revision or a move the map forbids costs no outbound call). A refused query, a rate limit or a missing verdict throws
 * here; a clean one returns the token the write must match under its lock ([requireChecked]). Null = no call was made.
 */
internal suspend fun AdrService.checkedScope(id: UInt, caller: CallerPrincipal, scopeToCheck: (Peeked) -> String?): CheckedScope? {
    val peeked = peek(id, caller) ?: return null
    val scope = scopeToCheck(peeked) ?: return null
    // The per-user `scope-check` bucket (RateLimits.SCOPE_CHECK), charged exactly here: a call is about to be made.
    toadieFlights.single(caller.userId) {
        scopeChecks.requireSlot(caller.userId)
        conformance.checkScope(scope).requireClean()
    }
    return CheckedScope(peeked.record.revision, scope)
}

/**
 * Under the lock: the preview must have judged THIS [revision] and THIS [scope], or the ADR moved while Toadie was asked (the typed
 * `409` `revision-conflict`, reload and retry): a verdict is never trusted for a state it did not see.
 */
internal fun requireChecked(checked: CheckedScope?, revision: Long, scope: String) {
    if (checked == null || checked.revision != revision || checked.scope != scope) {
        throw ConflictException(
            "The ADR changed while its scope was being checked; reload it and retry", ProblemTypes.REVISION_CONFLICT,
        )
    }
}
