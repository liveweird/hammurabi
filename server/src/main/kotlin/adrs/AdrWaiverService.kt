package ch.nokillswit.adrs

import ch.nokillswit.authz.CallerPrincipal
import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.infra.ProblemTypes
import ch.nokillswit.infra.db.SoftDeletable
import ch.nokillswit.infra.db.active
import ch.nokillswit.infra.db.nowMillis
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.applyPaging
import ch.nokillswit.users.UserService
import io.ktor.util.AttributeKey
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.UIntIdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update
import java.time.Clock
import java.time.LocalDate

val AdrWaiverServiceKey = AttributeKey<AdrWaiverService>("AdrWaiverService")

/** What a request created: the id (the route reads the waiver back) and the ADR number the audit line carries. */
data class WaiverRequested(val id: UInt, val number: Int)

/** What a withdrawal removed. */
data class WaiverDeleted(val number: Int, val byAdmin: Boolean)

/** The waiver a route is about to withdraw, resolved BEFORE anything else is judged so the guard runs on a row that exists. */
data class WaiverTarget(val requestedById: UInt)

/** A user's display name as it is now (kept for a soft-deleted account) and whether the account is deleted. */
private data class WaiverPerson(val name: String, val deleted: Boolean)

/** The ADR row under the write lock: what a waiver write judges. */
private data class LockedWaiverAdr(val number: Int, val status: AdrStatus, val hasScope: Boolean)

/**
 * The waivers (`adr_waivers`, V26). Every write is ONE transaction. One that can make notices (the request) takes the actor's
 * mail-budget row first (`AdrEventService.reserveNotices`, the lock order); every write then takes the ADR row `FOR NO KEY UPDATE` (like
 * every ADR write: it serialises the waiver with a lifecycle move) and judges under it; no row of `adr_waivers` is ever locked, because
 * the ADR row already serialises its waivers. A waiver write never bumps the ADR's `revision`: waivers are not part of the document.
 * Reads are any-authenticated and see every live waiver in every ADR status; a deleted waiver is a `404`.
 */
class AdrWaiverService(
    private val database: R2dbcDatabase,
    private val events: AdrEventService,
    /** `TOADIE_ENABLED`: a waiver is only worth something to Toadie, so a deployment without it takes none. */
    private val integrationEnabled: Boolean,
    private val clock: Clock = Clock.systemUTC(),
) {
    object AdrWaivers : UIntIdTable("adr_waivers"), SoftDeletable {
        val adrId = reference("adr_id", AdrService.Adrs)
        val blueprint = varchar("blueprint", length = 100)
        val identifier = varchar("identifier", length = 200)

        /** [waiverEntityKey]: written by the service only, the case-insensitive identity the unique index judges. */
        val entityKey = text("entity_key")
        val entityTitle = varchar("entity_title", length = MAX_WAIVER_TITLE_LENGTH).nullable()
        val reason = text("reason")
        val requestedUntil = varchar("requested_until", length = 10)
        val state = varchar("state", length = 10)
        val requestedBy = reference("requested_by", UserService.Users)
        val requestedAt = long("requested_at")
        val decidedBy = reference("decided_by", UserService.Users).nullable()
        val decidedAt = long("decided_at").nullable()
        val decisionNote = text("decision_note").nullable()
        val until = varchar("until", length = 10).nullable()
        override val markedAsDeleted = bool("marked_as_deleted").default(false)
        val deletedAt = long("deleted_at").nullable()
    }

    private val waivers = AdrWaivers
    private val adrs = AdrService.Adrs
    private val sortColumns: Map<String, Expression<*>> = mapOf("id" to waivers.id, "requestedAt" to waivers.requestedAt)

    private fun today(): LocalDate = LocalDate.now(clock)

    /** The ADR's number, status and whether it has a scope, locked `FOR NO KEY UPDATE`; a missing or deleted ADR is a 404. */
    private suspend fun lockedAdr(adrId: UInt): LockedWaiverAdr {
        val row = adrs.select(adrs.number, adrs.status, adrs.scopeQuery).where { (adrs.id eq adrId) and adrs.active() }
            .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate).toList().singleOrNull() ?: throw NotFoundException("ADR not found")
        return LockedWaiverAdr(row[adrs.number], AdrStatus.valueOf(row[adrs.status]), row[adrs.scopeQuery] != null)
    }

    private suspend fun adrExists(adrId: UInt): Boolean =
        adrs.select(adrs.id).where { (adrs.id eq adrId) and adrs.active() }.toList().isNotEmpty()

    private suspend fun liveWaiver(adrId: UInt, waiverId: UInt): ResultRow =
        waivers.selectAll().where { (waivers.id eq waiverId) and (waivers.adrId eq adrId) and waivers.active() }.toList().singleOrNull()
            ?: throw NotFoundException("Waiver not found")

    private suspend fun usersOf(ids: Collection<UInt>): Map<UInt, WaiverPerson> {
        if (ids.isEmpty()) return emptyMap()
        val users = UserService.Users
        return users.select(users.id, users.name, users.markedAsDeleted).where { users.id inList ids.distinct() }
            .map { it[users.id].value to WaiverPerson(it[users.name], it[users.markedAsDeleted]) }
            .toList().toMap()
    }

    private fun ResultRow.toResponse(names: Map<UInt, WaiverPerson>, caller: CallerPrincipal, today: LocalDate): WaiverResponse {
        val requesterId = this[waivers.requestedBy].value
        val decider = this[waivers.decidedBy]?.value
        val state = WaiverState.valueOf(this[waivers.state])
        val until = this[waivers.until]
        return WaiverResponse(
            id = this[waivers.id].value,
            adrId = this[waivers.adrId].value,
            entity = AdrEntityRef(this[waivers.blueprint], this[waivers.identifier]),
            entityTitle = this[waivers.entityTitle],
            reason = this[waivers.reason],
            requestedUntil = this[waivers.requestedUntil],
            state = state,
            requestedById = requesterId,
            requestedByName = names.getValue(requesterId).name,
            requestedByDeleted = names.getValue(requesterId).deleted,
            requestedAt = this[waivers.requestedAt],
            decidedById = decider,
            decidedByName = decider?.let { names.getValue(it).name },
            decidedByDeleted = decider?.let { names.getValue(it).deleted } ?: false,
            decidedAt = this[waivers.decidedAt],
            decisionNote = this[waivers.decisionNote],
            until = until,
            // ISO days compare as text, so "not passed" is a plain comparison against today's.
            inForce = state == WaiverState.APPROVED && until != null && until >= today.toString(),
            canDelete = state == WaiverState.REQUESTED && mayDeleteWaiver(caller, requesterId),
        )
    }

    private suspend fun toResponses(rows: List<ResultRow>, caller: CallerPrincipal): List<WaiverResponse> {
        val names = usersOf(rows.flatMap { row -> listOfNotNull(row[waivers.requestedBy].value, row[waivers.decidedBy]?.value) })
        val today = today()
        return rows.map { it.toResponse(names, caller, today) }
    }

    /** One page of an ADR's live waivers, or null when there is no such ADR. */
    suspend fun list(adrId: UInt, caller: CallerPrincipal, state: WaiverState?, paging: PageRequest): WaiverListResult? =
        suspendTransaction(database) {
            if (!adrExists(adrId)) return@suspendTransaction null
            val predicate = (waivers.adrId eq adrId).and(waivers.active())
                .let { op -> state?.let { op and (waivers.state eq it.name) } ?: op }
            val total = waivers.selectAll().where { predicate }.count()
            val rows = waivers.selectAll().where { predicate }.applyPaging(paging, sortColumns).toList()
            WaiverListResult(toResponses(rows, caller), total)
        }

    /** One live waiver, or null when the ADR or the waiver does not exist (one of another ADR, or a deleted one, does not). */
    suspend fun read(adrId: UInt, waiverId: UInt, caller: CallerPrincipal): WaiverResponse? = suspendTransaction(database) {
        if (!adrExists(adrId)) return@suspendTransaction null
        val row = waivers.selectAll().where { (waivers.id eq waiverId) and (waivers.adrId eq adrId) and waivers.active() }.toList()
            .singleOrNull() ?: return@suspendTransaction null
        toResponses(listOf(row), caller).single()
    }

    /** The waiver a write is about (404 for a missing ADR, a missing or deleted waiver, or one of another ADR). */
    suspend fun target(adrId: UInt, waiverId: UInt): WaiverTarget = suspendTransaction(database) {
        if (!adrExists(adrId)) throw NotFoundException("ADR not found")
        WaiverTarget(liveWaiver(adrId, waiverId)[waivers.requestedBy].value)
    }

    /**
     * Files a request: the body is judged first (400, [normalizedWaiverRequest] and the day against the clock), then under the lock the
     * window (409 `waiver-closed`) and the asset's pending request (409 `waiver-duplicate`), then the row and its `WAIVER_REQUESTED`
     * event. The unique index is the backstop of the duplicate check.
     */
    suspend fun request(adrId: UInt, caller: CallerPrincipal, raw: WaiverCreateRequest): WaiverRequested {
        val request = normalizedWaiverRequest(raw)
        requireNotPast(request.requestedUntil, today(), "requestedUntil")
        val key = waiverEntityKey(request.entity)
        return suspendTransaction(database) {
            events.reserveNotices(caller.userId, adrId) // the budget row before the ADR row
            val adr = lockedAdr(adrId)
            requireWaiverWindow(adr.status, adr.hasScope, integrationEnabled)
            val pending = waivers.select(waivers.id).where {
                (waivers.adrId eq adrId) and (waivers.entityKey eq key) and
                    (waivers.state eq WaiverState.REQUESTED.name) and waivers.active()
            }.toList()
            if (pending.isNotEmpty()) {
                throw ConflictException("This asset already has a waiver request pending on this ADR", ProblemTypes.WAIVER_DUPLICATE)
            }
            val stamp = nowMillis()
            val id = waivers.insert {
                it[waivers.adrId] = adrId
                it[blueprint] = request.entity.blueprint
                it[identifier] = request.entity.identifier
                it[entityKey] = key
                it[entityTitle] = request.entityTitle
                it[reason] = request.reason
                it[requestedUntil] = request.requestedUntil
                it[state] = WaiverState.REQUESTED.name
                it[requestedBy] = caller.userId
                it[requestedAt] = stamp
            }[waivers.id].value
            events.record(adrId, caller.userId, adrWaiverRequestedEvent(id, request.entity), stamp)
            WaiverRequested(id, adr.number)
        }
    }

    /**
     * The requester or an ADMIN withdraws a request: the guard again under the lock (403), then only a request still `REQUESTED` goes
     * (409 `waiver-settled`: an approved waiver is revoked first, a decided one is history). A soft delete that leaves a tombstone, like
     * the discussion's (`ck_adr_waivers_tombstone`): the `reason` and the `entity_title` are wiped from the store, not merely hidden; the
     * blueprint and identifier stay. Open in every ADR status. No history event and no notice (so no mail-budget row is taken, like the
     * discussion's delete): the request was never decided.
     */
    suspend fun delete(adrId: UInt, waiverId: UInt, caller: CallerPrincipal): WaiverDeleted = suspendTransaction(database) {
        val adr = lockedAdr(adrId)
        val row = liveWaiver(adrId, waiverId)
        val requesterId = row[waivers.requestedBy].value
        requireMayDeleteWaiver(caller, requesterId)
        if (row[waivers.state] != WaiverState.REQUESTED.name) {
            throw ConflictException("Only a pending waiver request can be withdrawn", ProblemTypes.WAIVER_SETTLED)
        }
        waivers.update({ waivers.id eq waiverId }) {
            it[markedAsDeleted] = true
            it[deletedAt] = nowMillis()
            it[reason] = ""
            it[entityTitle] = null
        }
        WaiverDeleted(adr.number, byAdmin = !isRequester(caller, requesterId))
    }
}
