package ch.nokillswit.adrs

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.CallerPrincipal
import ch.nokillswit.authz.ServiceUnavailableException
import ch.nokillswit.infra.catchingFailures
import ch.nokillswit.infra.db.active
import ch.nokillswit.infra.paging.PageResponse
import io.ktor.server.plugins.BadRequestException
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

val AdrConformanceServiceKey = AttributeKey<AdrConformanceService>("AdrConformanceService")

private val log = LoggerFactory.getLogger("ch.nokillswit.adrs.AdrConformanceService")

/** A WARN for a failure code at most this often: a down Toadie must not write one line per refused read. */
private const val FAILURE_WARN_INTERVAL_MILLIS = 60_000L

/**
 * The live ADR as the proxies need it: its key's number, whether its rule was ever owed to Toadie ([pushed]: it was ACTIVE with a scope;
 * until then Toadie knows nothing of it) and whether Toadie ever ACKNOWLEDGED a push of it ([delivered]: its absence is then an outage).
 */
private class LiveAdr(val number: Int, val pushed: Boolean, val delivered: Boolean)

/** One summary call in flight for an ADR: its answer, or null when its leader was refused before asking (followers then ask again). */
private class SummaryFlight {
    val answer = CompletableDeferred<ConformanceAnswer<ConformanceSummary?>?>()
}

/**
 * The conformance proxies (`GET /adrs/{id}/conformance`, `.../records`, `POST /adrs/scope/preview`): the signed-in user's ordinary
 * session asks, this deployment's key (which never leaves the process) is what Toadie hears. Every failure is `unavailableRefusal`'s
 * typed `503` / `429` (the review gate's mapping), and a `503` is WARNed by its code alone, at most once a minute per code.
 *
 * **What a call costs, in order:** an ADR whose rule was never owed to Toadie (it was never ACTIVE with a scope) is answered HERE (Toadie
 * knows nothing of it: no call, no charge); a summary is
 * served from memory for 60 s and a records page for 10 s ([ConformanceCache]); concurrent cold reads of one ADR's summary make ONE call
 * (single flight); a call that is really made takes the caller's single in-flight place ([UserFlights]) and one token of their 30-a-minute
 * `toadie-read` budget (the preview: the 20-a-minute `scope-check` budget), and then the client's own reserve and caps apply.
 * A preview is stateless (no memory, no log of the query); every preview that was SENT to Toadie is audited here
 * (`adr.scope_previewed`: who, and the outcome), never the query.
 */
class AdrConformanceService(private val adrs: AdrService, clock: () -> Long = System::currentTimeMillis) {
    private val gateway: ConformanceGateway get() = adrs.conformance
    private val cache = ConformanceCache(clock)
    private val warnedAt = ConcurrentHashMap<ConformanceFailure, Long>()
    private val flights = ConcurrentHashMap<UInt, SummaryFlight>()
    private val now = clock

    /** Drops an ADR's cached summary and pages (the push of its rule was delivered: the next read sees Toadie's new state). */
    fun invalidate(adrId: UInt) = cache.invalidate(adrId)

    /**
     * Toadie's preview of [request] (6.3). A deployment without the integration is the typed `503` and spends nothing; otherwise the call
     * takes the caller's in-flight place and spends their `scope-check` budget (20 a minute, shared with the review gate), a typed `429`
     * beyond either.
     */
    suspend fun preview(caller: CallerPrincipal, request: ScopePreviewRequest): ScopePreviewResponse {
        requireEnabled()
        return adrs.toadieFlights.single(caller.userId) {
            adrs.scopeChecks.requireSlot(caller.userId)
            val answer = gateway.preview(request.query, request.sampleSize)
            auditSent(caller, answer)
            answer.valueOrThrow()
        }
    }

    /**
     * `adr.scope_previewed` for a preview that was SENT: who ran it and the `outcome` (`answered`, or the failure code), with the counts
     * of an answer. A preview the client refused before sending (a busy slot, its own cap, the guard) is not audited; the query never is.
     */
    private fun auditSent(caller: CallerPrincipal, answer: ConformanceAnswer<ScopePreviewResponse>) {
        when (answer) {
            is ConformanceAnswer.Ok -> audit(
                "adr.scope_previewed", "byUserId" to caller.userId.toLong(), "outcome" to "answered",
                "total" to answer.value.total, "diagnostics" to answer.value.diagnostics.size,
            )
            is ConformanceAnswer.Unavailable ->
                if (answer.failure.sent) {
                    audit("adr.scope_previewed", "byUserId" to caller.userId.toLong(), "outcome" to answer.failure.name)
                }
        }
    }

    /** The ADR's conformance summary, or null when there is no such live ADR (`404`). A failure is never cached. */
    suspend fun summary(caller: CallerPrincipal, id: UInt): AdrConformanceResponse? {
        val live = liveAdr(id) ?: return null
        val key = adrKey(live.number)
        if (!live.pushed) return AdrConformanceResponse(key, pushed = false, summary = null)
        requireEnabled()
        while (true) {
            cache.summary(id)?.let { return it }
            val mine = SummaryFlight()
            val leader = flights.putIfAbsent(id, mine)
            if (leader != null) {
                // Another read of this ADR is already asking Toadie: share its answer instead of making a call of our own.
                leader.answer.await()?.let { return answered(key, it) }
                continue
            }
            try {
                val snapshot = cache.snapshot()
                val answer = readCall(caller) { gateway.summary(key).orLost(live.delivered) }
                healIfLost(id, answer)
                mine.answer.complete(answer)
                return answered(key, answer).also { cache.putSummary(id, it, snapshot) }
            } catch (refused: Throwable) {
                mine.answer.complete(null)
                throw refused
            } finally {
                flights.remove(id, mine)
            }
        }
    }

    /**
     * One page of the ADR's conformance records, or null when there is no such live ADR. An ADR whose rule was never owed to Toadie, and
     * a rule Toadie never got, are an empty page; a rule it ACKNOWLEDGED and now says it does not know is the typed `503`. Toadie refusing
     * our (validated) filter is a plain `400`, not an outage.
     */
    suspend fun records(caller: CallerPrincipal, id: UInt, filter: RecordsFilter, page: Int, pageSize: Int): ConformanceRecordsPage? {
        val live = liveAdr(id) ?: return null
        val empty = PageResponse<ConformanceRecordRow>(emptyList(), page, pageSize, 0)
        if (!live.pushed) return empty
        requireEnabled()
        val cacheKey = RecordsKey(id, page, pageSize, filter.status, filter.team)
        cache.page(cacheKey)?.let { return it }
        val snapshot = cache.snapshot()
        val answer = readCall(caller) {
            gateway.records(adrKey(live.number), filter.status, filter.team, page, pageSize).orLost(live.delivered)
        }
        healIfLost(id, answer)
        if (answer is ConformanceAnswer.Unavailable && answer.failure == ConformanceFailure.BAD_REQUEST) {
            throw BadRequestException("The conformance service did not accept this filter")
        }
        return (answer.valueOrThrow() ?: empty).also { cache.putPage(cacheKey, it, snapshot) }
    }

    /** A call to Toadie for a read: the caller's single in-flight place, then their `toadie-read` budget, then the call. */
    private suspend fun <T> readCall(caller: CallerPrincipal, call: suspend () -> T): T = adrs.toadieFlights.single(caller.userId) {
        adrs.toadieReads.requireSlot(caller.userId)
        call()
    }

    private fun answered(key: String, answer: ConformanceAnswer<ConformanceSummary?>): AdrConformanceResponse {
        val summary = answer.valueOrThrow()
        return AdrConformanceResponse(key, pushed = summary != null, summary = summary, ruleUrl = summary?.let { gateway.ruleUrl(key) })
    }

    private fun requireEnabled() {
        if (!gateway.enabled) throw conformanceUnavailable(ConformanceFailure.DISABLED)
    }

    /**
     * Toadie's `404` for a rule this deployment DELIVERED is not "never pushed": Toadie lost it, so it is an outage
     * ([ConformanceFailure.RULE_LOST]: the typed `503` with its own sentence, uncached, WARNed by its code), never an empty answer that
     * would read as "no assets". [healIfLost] owes the rule again so the next sweep tick sends it.
     */
    private fun <T> ConformanceAnswer<T?>.orLost(delivered: Boolean): ConformanceAnswer<T?> =
        if (delivered && this is ConformanceAnswer.Ok && value == null) {
            ConformanceAnswer.Unavailable(ConformanceFailure.RULE_LOST)
        } else {
            this
        }

    /** A rule Toadie lost is queued again (unless it is already waiting), so it heals at the next tick and not at the next resync. */
    private suspend fun healIfLost(id: UInt, answer: ConformanceAnswer<*>) {
        if (answer !is ConformanceAnswer.Unavailable || answer.failure != ConformanceFailure.RULE_LOST) return
        catchingFailures(
            block = { AdrRuleOutbox.requeue(adrs.database, id, now()) },
            // Not the message: a driver message can carry bound values (observability.md "The 500 line").
            onFailure = { log.warn("Could not queue the lost rule of ADR {} again: {}", id, it.javaClass.name) },
        )
    }

    private fun <T> ConformanceAnswer<T>.valueOrThrow(): T = when (this) {
        is ConformanceAnswer.Ok -> value
        is ConformanceAnswer.Unavailable -> throw unavailableRefusal(failure, retryAfterSeconds).also { warn(failure, it) }
    }

    /** A `503` is worth a line (an operator must look); a `429` is the service working as designed. The code only. */
    private fun warn(failure: ConformanceFailure, refusal: RuntimeException) {
        if (refusal !is ServiceUnavailableException) return
        val stamp = now()
        var due = false
        warnedAt.compute(failure) { _, last ->
            if (last == null || stamp - last >= FAILURE_WARN_INTERVAL_MILLIS) {
                due = true
                stamp
            } else {
                last
            }
        }
        if (due) log.warn("The conformance service gave no answer to a proxied call: {}", failure)
    }

    private suspend fun liveAdr(id: UInt): LiveAdr? = suspendTransaction(adrs.database) {
        val adrs = AdrService.Adrs
        adrs.select(adrs.number, adrs.ruleActivatedAt, adrs.ruleDeliveredRevision).where { (adrs.id eq id) and adrs.active() }
            .toList().singleOrNull()
            ?.let { LiveAdr(it[adrs.number], it[adrs.ruleActivatedAt] != null, it[adrs.ruleDeliveredRevision] != null) }
    }
}
