package ch.nokillswit.adrs

import ch.nokillswit.authz.CallerPrincipal
import ch.nokillswit.authz.ServiceUnavailableException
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

/** The live ADR as the proxies need it: its key's number and whether it has a scope (without one Toadie knows nothing of it). */
private class LiveAdr(val number: Int, val hasScope: Boolean)

/** One summary call in flight for an ADR: its answer, or null when its leader was refused before asking (followers then ask again). */
private class SummaryFlight {
    val answer = CompletableDeferred<ConformanceAnswer<ConformanceSummary?>?>()
}

/**
 * The conformance proxies (`GET /adrs/{id}/conformance`, `.../records`, `POST /adrs/scope/preview`): the signed-in user's ordinary
 * session asks, this deployment's key (which never leaves the process) is what Toadie hears. Every failure is `unavailableRefusal`'s
 * typed `503` / `429` (the review gate's mapping), and a `503` is WARNed by its code alone, at most once a minute per code.
 *
 * **What a call costs, in order:** an ADR without a scope is answered HERE (Toadie knows nothing of it: no call, no charge); a summary is
 * served from memory for 60 s and a records page for 10 s ([ConformanceCache]); concurrent cold reads of one ADR's summary make ONE call
 * (single flight); a call that is really made takes the caller's single in-flight place ([UserFlights]) and one token of their 30-a-minute
 * `toadie-read` budget (the preview: the 20-a-minute `scope-check` budget), and then the client's own reserve and caps apply.
 * A preview is stateless (no memory, no log of the query); the route audits it by who and how many.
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
            gateway.preview(request.query, request.sampleSize).valueOrThrow()
        }
    }

    /** The ADR's conformance summary, or null when there is no such live ADR (`404`). A failure is never cached. */
    suspend fun summary(caller: CallerPrincipal, id: UInt): AdrConformanceResponse? {
        val live = liveAdr(id) ?: return null
        val key = adrKey(live.number)
        if (!live.hasScope) return AdrConformanceResponse(key, pushed = false, summary = null)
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
                val answer = readCall(caller) { gateway.summary(key) }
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
     * One page of the ADR's conformance records, or null when there is no such live ADR. An ADR without a scope, and a rule Toadie never
     * got, are an empty page. Toadie refusing our (validated) filter is a plain `400`, not an outage.
     */
    suspend fun records(caller: CallerPrincipal, id: UInt, filter: RecordsFilter, page: Int, pageSize: Int): ConformanceRecordsPage? {
        val live = liveAdr(id) ?: return null
        val empty = PageResponse<ConformanceRecordRow>(emptyList(), page, pageSize, 0)
        if (!live.hasScope) return empty
        requireEnabled()
        val cacheKey = RecordsKey(id, page, pageSize, filter.status, filter.team)
        cache.page(cacheKey)?.let { return it }
        val snapshot = cache.snapshot()
        val answer = readCall(caller) { gateway.records(adrKey(live.number), filter.status, filter.team, page, pageSize) }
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
        return AdrConformanceResponse(key, pushed = summary != null, summary = summary)
    }

    private fun requireEnabled() {
        if (!gateway.enabled) throw conformanceUnavailable(ConformanceFailure.DISABLED)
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
        AdrService.Adrs.select(AdrService.Adrs.number, AdrService.Adrs.scopeQuery)
            .where { (AdrService.Adrs.id eq id) and AdrService.Adrs.active() }
            .toList().singleOrNull()?.let { LiveAdr(it[AdrService.Adrs.number], it[AdrService.Adrs.scopeQuery] != null) }
    }
}
