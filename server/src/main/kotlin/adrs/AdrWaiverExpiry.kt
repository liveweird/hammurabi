package ch.nokillswit.adrs

import ch.nokillswit.audit.audit
import ch.nokillswit.infra.db.active
import ch.nokillswit.infra.db.nowMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.booleanLiteral
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.stringLiteral
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.LocalDate

private val log = LoggerFactory.getLogger("ch.nokillswit.adrs.AdrWaiverExpiry")

/** The most ADRs one candidate page holds; the pass pages until none is left, each ADR in its own transactions. */
private const val CANDIDATE_PAGE = 100

/** The most waivers one transaction expires (and so the most events one history write carries); an ADR with more takes another turn. */
internal const val EXPIRY_BATCH = 200

/**
 * The expiry of approved waivers (1.7.0, `.claude/docs/adr-model.md` "Waivers"), run by the ADR expiry sweep's loop beside the ADR's own
 * expiry (`AdrExpirySweep.kt`, in its own try/catch): every `APPROVED` waiver whose `until` is BEFORE today (UTC; `until` is the last
 * exempt day) moves to `EXPIRED` with a system-actor `WAIVER_EXPIRED` event. "Today" is the injected [clock]. Idempotent and safe on
 * several replicas, like the ADR's: the candidate scan is only a filter, each ADR is re-read under its row lock.
 *
 * **Only live `ACTIVE` ADRs.** An ADR that has left `ACTIVE` was already told `[]` (its set closed), its approved waivers stay as
 * history and are never swept. **One ADR, one transaction (at most [EXPIRY_BATCH] waivers), one bump:** the lock order is the Approver's
 * mail-budget row first (the expiry notices, `WAIVER_DECIDED`, are charged to the Approver; the event's actor is null), then the ADR row
 * `FOR NO KEY UPDATE`; the set's revision moves by ONE for the whole batch and the set is owed to Toadie once
 * ([AdrWaiverOutbox.announce]).
 */
class AdrWaiverExpiry(
    private val database: R2dbcDatabase,
    private val events: AdrEventService,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val waivers = AdrWaiverService.AdrWaivers
    private val adrs = AdrService.Adrs

    /** What one transaction expired on one ADR: its number (for the audit), how many, and the set's new revision. */
    private data class Expired(val number: Int, val count: Int, val revision: Long)

    /**
     * Expires every lapsed approval at [today] (UTC; the loop passes the SAME day to the ADR sweep, `runExpiryPass`); answers how many
     * waivers THIS call moved. One ADR failing is logged and does not stop the rest.
     */
    suspend fun sweep(today: LocalDate = LocalDate.now(clock)): Int {
        var after = 0u
        var total = 0
        while (true) {
            val ids = candidateIds(after, today)
            if (ids.isEmpty()) return total
            total += ids.sumOf { expireAllQuietly(it, today) }
            after = ids.last()
        }
    }

    /** One ADR's lapsed waivers, a batch per transaction until none is left; a failure is logged (class only) and ends this ADR's turn. */
    private suspend fun expireAllQuietly(adrId: UInt, today: LocalDate): Int {
        var total = 0
        try {
            while (true) {
                val expired = expire(adrId, today) ?: return total
                total += expired.count
                audit(
                    "adr.waivers_expired",
                    "adrId" to adrId.toLong(),
                    "number" to expired.number,
                    "count" to expired.count,
                    "waiverRevision" to expired.revision,
                )
                if (expired.count < EXPIRY_BATCH) return total
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // Not the message: a driver message can carry bound values (observability.md "The 500 line").
            log.warn("Could not expire the waivers of ADR {}: {}", adrId, failure.javaClass.name)
            return total
        }
    }

    /**
     * The scan: the ids of live `ACTIVE` ADRs holding an approval past its day, from `idx_adr_waivers_expiry` (the predicate is spelled as
     * LITERALS so the partial index is provable). Every fact is re-checked under the lock.
     */
    private suspend fun candidateIds(after: UInt, today: LocalDate): List<UInt> = suspendTransaction(database) {
        waivers.innerJoin(adrs).select(waivers.adrId).where {
            (waivers.state eq stringLiteral(WaiverState.APPROVED.name)) and (waivers.markedAsDeleted eq booleanLiteral(false)) and
                (waivers.until less today.toString()) and (waivers.adrId greater after) and
                adrs.active() and (adrs.status eq AdrStatus.ACTIVE.name)
        }.withDistinct().orderBy(waivers.adrId).limit(CANDIDATE_PAGE).map { it[waivers.adrId].value }.toList()
    }

    /** One batch for one ADR in one transaction; null when nothing was left under the lock (the ADR moved, or a replica was first). */
    private suspend fun expire(adrId: UInt, today: LocalDate): Expired? = suspendTransaction(database) {
        events.reserveNotices(null, adrId) // the Approver's budget row before the ADR row, as in a user write
        val adr = adrs.select(adrs.number, adrs.status).where { (adrs.id eq adrId) and adrs.active() }
            .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate).toList().singleOrNull() ?: return@suspendTransaction null
        if (adr[adrs.status] != AdrStatus.ACTIVE.name) return@suspendTransaction null
        val due = waivers.select(waivers.id, waivers.blueprint, waivers.identifier, waivers.requestedBy, waivers.until).where {
            (waivers.adrId eq adrId) and (waivers.state eq stringLiteral(WaiverState.APPROVED.name)) and
                (waivers.markedAsDeleted eq booleanLiteral(false)) and (waivers.until less today.toString())
        }.orderBy(waivers.id).limit(EXPIRY_BATCH).toList()
        if (due.isEmpty()) return@suspendTransaction null
        val stamp = nowMillis()
        waivers.update({ (waivers.id inList due.map { it[waivers.id].value }) and (waivers.state eq WaiverState.APPROVED.name) }) {
            it[state] = WaiverState.EXPIRED.name
        }
        events.recordAll(
            adrId,
            null,
            due.map {
                val entity = AdrEntityRef(it[waivers.blueprint], it[waivers.identifier])
                adrWaiverExpiredEvent(it[waivers.id].value, entity, it[waivers.requestedBy].value, checkNotNull(it[waivers.until]))
            },
            stamp,
        )
        Expired(adr[adrs.number], due.size, AdrWaiverOutbox.announce(adrId, stamp))
    }
}
