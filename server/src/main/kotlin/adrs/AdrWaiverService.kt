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
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.booleanLiteral
import org.jetbrains.exposed.v1.core.dao.id.UIntIdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.stringLiteral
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

/**
 * What a decision did (null from [AdrWaiverService.decide] = the waiver was already in that state, nothing written). [until] is the
 * granted last day of an approval (null otherwise); [waiverRevision] the ADR's new waiver-set revision, null when the decision left the
 * pushed set alone (a rejection, or a revocation on an ADR that is no longer `ACTIVE`).
 */
data class WaiverDecided(val number: Int, val from: WaiverState, val to: WaiverState, val until: String?, val waiverRevision: Long?)

/**
 * The waiver a route is about to write, resolved BEFORE anything else is judged so the guard runs on a row that exists: who filed it and
 * the caller's standing on its ADR.
 */
data class WaiverTarget(val requestedById: UInt, val standing: AdrStanding)

/** A user's display name as it is now (kept for a soft-deleted account) and whether the account is deleted. */
private data class WaiverPerson(val name: String, val deleted: Boolean)

/** The ADR row as a waiver write or a verdict judges it (locked `FOR NO KEY UPDATE` on a write). */
private data class WaiverAdr(val number: Int, val status: AdrStatus, val hasScope: Boolean, val expiresOn: String?)

/** Everything a response's verdicts depend on besides the row: who asks, their role, the ADR as it is, and today (UTC). */
private class WaiverViewer(val standing: AdrStanding, val adr: WaiverAdr, val integrationEnabled: Boolean, val today: LocalDate)

/**
 * The waivers (`adr_waivers`, V26). Every write is ONE transaction. One that can make notices (the request, the decision) takes the
 * actor's mail-budget row first (`AdrEventService.reserveNotices`, the lock order); every write then takes the ADR row `FOR NO KEY UPDATE`
 * (like every ADR write: it serialises the waiver with a lifecycle move) and judges under it; no row of `adr_waivers` is ever locked,
 * because the ADR row already serialises its waivers (and the "one in force per asset" rule rests on that lock: there is no unique index
 * for it). A waiver write never bumps the ADR's `revision`: waivers are not part of the document; a change of the set of APPROVED waivers
 * bumps `adrs.waiver_revision` instead and owes Toadie the set ([AdrWaiverOutbox]). Reads are any-authenticated and see every live
 * waiver in every ADR status; a deleted waiver is a `404`.
 */
class AdrWaiverService(
    private val database: R2dbcDatabase,
    private val participants: AdrParticipantService,
    private val events: AdrEventService,
    /** `TOADIE_ENABLED`: a waiver is only worth something to Toadie, so a deployment without it takes none. */
    private val integrationEnabled: Boolean,
    private val clock: Clock = Clock.systemUTC(),
    /** The length of the configured `mail.appUrl`: the link of every entry of the set Toadie is sent starts with it (the size estimate). */
    private val appUrlLength: Int = DEFAULT_APP_URL_LENGTH,
) {
    object AdrWaivers : UIntIdTable("adr_waivers"), SoftDeletable {
        val adrId = reference("adr_id", AdrService.Adrs)
        val blueprint = varchar("blueprint", length = 100)
        val identifier = varchar("identifier", length = 200)

        /** [waiverEntityKey] (PostgreSQL's `lower()`): written by the service only; the identity the unique index judges. */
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

    private fun ResultRow.toWaiverAdr() =
        WaiverAdr(this[adrs.number], AdrStatus.valueOf(this[adrs.status]), this[adrs.scopeQuery] != null, this[adrs.expiresOn])

    /** The ADR's number, status, scope and expiry date, locked `FOR NO KEY UPDATE`; a missing or deleted ADR is a 404. */
    private suspend fun lockedAdr(adrId: UInt): WaiverAdr =
        adrs.select(adrs.number, adrs.status, adrs.scopeQuery, adrs.expiresOn).where { (adrs.id eq adrId) and adrs.active() }
            .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate).toList().singleOrNull()?.toWaiverAdr()
            ?: throw NotFoundException("ADR not found")

    /** The same facts, unlocked (a read, or a verdict before the lock); null for a missing or deleted ADR. */
    private suspend fun readAdr(adrId: UInt): WaiverAdr? =
        adrs.select(adrs.number, adrs.status, adrs.scopeQuery, adrs.expiresOn).where { (adrs.id eq adrId) and adrs.active() }
            .toList().singleOrNull()?.toWaiverAdr()

    private suspend fun standingOf(adrId: UInt, caller: CallerPrincipal) = AdrStanding(caller, participants.roleOf(adrId, caller.userId))

    private suspend fun viewerOf(adrId: UInt, caller: CallerPrincipal, adr: WaiverAdr) =
        WaiverViewer(standingOf(adrId, caller), adr, integrationEnabled, today())

    /**
     * The index predicate of `idx_adr_waivers_approved` / `idx_adr_waivers_expiry`, spelled as LITERALS: a bound parameter would leave a
     * prepared (generic) plan unable to prove the partial index (`persistence.md`). [approvedOf] is one ADR's approved waivers.
     */
    private fun approved(): Op<Boolean> =
        (waivers.state eq stringLiteral(WaiverState.APPROVED.name)) and (waivers.markedAsDeleted eq booleanLiteral(false))

    private fun approvedOf(adrId: UInt) = (waivers.adrId eq adrId) and approved()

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

    /**
     * The row as the API shows it. `inForce` is the server's judgement (`APPROVED`, its `until` not passed - ISO days compare as text - and
     * the ADR still `ACTIVE`: Toadie is told `[]` when an ADR leaves it) and the verdicts are THIS caller's now, so the SPA never
     * re-derives any of them from its own clock or its own roles.
     */
    private fun ResultRow.toResponse(names: Map<UInt, WaiverPerson>, viewer: WaiverViewer, inForceKeys: List<String>?): WaiverResponse {
        val requesterId = this[waivers.requestedBy].value
        val decider = this[waivers.decidedBy]?.value
        val state = WaiverState.valueOf(this[waivers.state])
        val until = this[waivers.until]
        val requestedUntil = this[waivers.requestedUntil]
        val standing = viewer.standing
        val adr = viewer.adr
        val pending = state == WaiverState.REQUESTED
        val mayDecide = mayDecideWaiver(standing)
        return WaiverResponse(
            id = this[waivers.id].value,
            adrId = this[waivers.adrId].value,
            entity = AdrEntityRef(this[waivers.blueprint], this[waivers.identifier]),
            entityTitle = this[waivers.entityTitle],
            reason = this[waivers.reason],
            requestedUntil = requestedUntil,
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
            inForce = state == WaiverState.APPROVED && until != null && until >= viewer.today.toString() && adr.status == AdrStatus.ACTIVE,
            canDelete = pending && mayDeleteWaiver(standing.caller, requesterId),
            canApprove = pending && mayDecide && mayApproveWaiverOf(standing, requesterId) &&
                waiverWindowOpen(adr.status, adr.hasScope, viewer.integrationEnabled, adr.expiresOn, viewer.today) &&
                waiverApprovable(requestedUntil, adr.expiresOn, viewer.today) && approvalHasRoom(this[waivers.entityKey], inForceKeys),
            canReject = pending && mayDecide,
            canRevoke = state == WaiverState.APPROVED && mayDecide,
        )
    }

    /**
     * The entity keys of the approvals in force on the ADR (`APPROVED`, `until` not before today), one per approval: what the approval's
     * "one in force per asset" and "at most 1,000 in force" rules judge (the same read as [requireApprovable]'s).
     */
    private suspend fun inForceKeys(adrId: UInt, today: LocalDate): List<String> =
        waivers.select(waivers.entityKey).where { approvedOf(adrId) and (waivers.until greaterEq today.toString()) }
            .map { it[waivers.entityKey] }.toList()

    /**
     * The in-force part of `canApprove`, ONE rule with the approval's `409`s: no approval of this asset in force (`waiver-duplicate`) and
     * room under [MAX_WAIVERS_IN_FORCE]. [inForce] is null when the page was not read (the caller cannot decide, so the verdict is false
     * anyway). The size of the set Toadie accepts is not folded in: its estimate needs the approval's own text, so only an approval
     * judges it.
     */
    private fun approvalHasRoom(entityKey: String, inForce: List<String>?): Boolean =
        inForce != null && entityKey !in inForce && inForce.size < MAX_WAIVERS_IN_FORCE

    /** One read per page, and none when no row is pending or the caller cannot decide anything (their `canApprove` is false regardless). */
    private suspend fun toResponses(adrId: UInt, rows: List<ResultRow>, viewer: WaiverViewer): List<WaiverResponse> {
        val names = usersOf(rows.flatMap { row -> listOfNotNull(row[waivers.requestedBy].value, row[waivers.decidedBy]?.value) })
        val pending = rows.any { it[waivers.state] == WaiverState.REQUESTED.name }
        val inForce = if (pending && mayDecideWaiver(viewer.standing)) inForceKeys(adrId, viewer.today) else null
        return rows.map { it.toResponse(names, viewer, inForce) }
    }

    /** One page of an ADR's live waivers, or null when there is no such ADR. */
    suspend fun list(adrId: UInt, caller: CallerPrincipal, state: WaiverState?, paging: PageRequest): WaiverListResult? =
        suspendTransaction(database) {
            val adr = readAdr(adrId) ?: return@suspendTransaction null
            val predicate = (waivers.adrId eq adrId).and(waivers.active())
                .let { op -> state?.let { op and (waivers.state eq it.name) } ?: op }
            val total = waivers.selectAll().where { predicate }.count()
            val rows = waivers.selectAll().where { predicate }.applyPaging(paging, sortColumns).toList()
            WaiverListResult(toResponses(adrId, rows, viewerOf(adrId, caller, adr)), total)
        }

    /** One live waiver, or null when the ADR or the waiver does not exist (one of another ADR, or a deleted one, does not). */
    suspend fun read(adrId: UInt, waiverId: UInt, caller: CallerPrincipal): WaiverResponse? = suspendTransaction(database) {
        val adr = readAdr(adrId) ?: return@suspendTransaction null
        val row = waivers.selectAll().where { (waivers.id eq waiverId) and (waivers.adrId eq adrId) and waivers.active() }.toList()
            .singleOrNull() ?: return@suspendTransaction null
        toResponses(adrId, listOf(row), viewerOf(adrId, caller, adr)).single()
    }

    /**
     * The waiver a write is about (404 for a missing ADR, a missing or deleted waiver, or one of another ADR), with who filed it and the
     * caller's standing: what the route's guard judges before the body.
     */
    suspend fun target(adrId: UInt, waiverId: UInt, caller: CallerPrincipal): WaiverTarget = suspendTransaction(database) {
        readAdr(adrId) ?: throw NotFoundException("ADR not found")
        WaiverTarget(liveWaiver(adrId, waiverId)[waivers.requestedBy].value, standingOf(adrId, caller))
    }

    /**
     * Files a request: the body is judged first (400, [normalizedWaiverRequest] and the day against the clock), then under the lock the
     * window (409 `waiver-closed`), the asset's pending request (409 `waiver-duplicate`) and the requester's pending requests on the ADR
     * (409 `waiver-request-limit`, at most [MAX_PENDING_WAIVER_REQUESTS], counted under the lock), then the row and its
     * `WAIVER_REQUESTED` event. The unique index is the backstop of the duplicate check.
     */
    suspend fun request(adrId: UInt, caller: CallerPrincipal, raw: WaiverCreateRequest): WaiverRequested {
        val request = normalizedWaiverRequest(raw)
        requireNotPast(request.requestedUntil, today(), "requestedUntil")
        return suspendTransaction(database) {
            events.reserveNotices(caller.userId, adrId) // the budget row before the ADR row
            val adr = lockedAdr(adrId)
            requireWaiverWindow(adr.status, adr.hasScope, integrationEnabled, adr.expiresOn, today())
            val key = waiverEntityKey(request.entity)
            // Both reads spell the predicate of `uq_adr_waivers_requested` as LITERALS: the partial index is provable (`persistence.md`).
            val pending = waivers.select(waivers.id).where {
                (waivers.adrId eq adrId) and (waivers.entityKey eq key) and
                    (waivers.state eq stringLiteral(WaiverState.REQUESTED.name)) and (waivers.markedAsDeleted eq booleanLiteral(false))
            }.toList()
            if (pending.isNotEmpty()) {
                throw ConflictException("This asset already has a waiver request pending on this ADR", ProblemTypes.WAIVER_DUPLICATE)
            }
            val holding = waivers.selectAll().where {
                (waivers.adrId eq adrId) and (waivers.requestedBy eq caller.userId) and
                    (waivers.state eq stringLiteral(WaiverState.REQUESTED.name)) and (waivers.markedAsDeleted eq booleanLiteral(false))
            }.count()
            if (holding >= MAX_PENDING_WAIVER_REQUESTS) {
                throw ConflictException(
                    "You already have $MAX_PENDING_WAIVER_REQUESTS waiver requests pending on this ADR", ProblemTypes.WAIVER_REQUEST_LIMIT,
                )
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
     * Decides a waiver, in ONE transaction. After the body (400, [normalizedWaiverDecision]) and the budget row (the lock order), under
     * the ADR row lock: the guard again (403), no self-approval (403: a non-ADMIN cannot approve a request they filed; they may still
     * reject or withdraw it), the move map (409 `waiver-settled`; the state the waiver is already in, with the same `until`, is a no-op:
     * null, nothing written), and for an approval the window (409 `waiver-closed`, also an expiry date already before today: the sweep
     * has not yet run), the day's bounds against the locked rows (400: today <= until <= the requested day and the ADR's expiry date),
     * then one in force per asset (409 `waiver-duplicate`), at most [MAX_WAIVERS_IN_FORCE] in force on the ADR (a plain 409) and a set
     * that still fits Toadie's 4 MiB ([estimatedWaiverSetBytes], a plain 409).
     * **In force** means `APPROVED` and `until` not before today: an approval whose day has passed but which the sweep
     * has not yet marked `EXPIRED` is NOT in force, so it blocks neither a new approval of its
     * asset nor the cap (it is left to the sweep, which writes its `WAIVER_EXPIRED` event). Then the decision (who, when, the note), its
     * history event and, when the set Toadie holds changes (an approval, or a revocation while the ADR is `ACTIVE`), the set's revision
     * and the push owed ([AdrWaiverOutbox.announce]). A rejection owes nothing. Open in every ADR status except the approval's window.
     */
    suspend fun decide(adrId: UInt, waiverId: UInt, caller: CallerPrincipal, raw: WaiverStateRequest): WaiverDecided? {
        val request = normalizedWaiverDecision(raw)
        return suspendTransaction(database) {
            events.reserveNotices(caller.userId, adrId) // the budget row before the ADR row
            val adr = lockedAdr(adrId)
            val row = liveWaiver(adrId, waiverId)
            val standing = standingOf(adrId, caller)
            requireMayDecideWaiver(standing)
            val requesterId = row[waivers.requestedBy].value
            if (request.state == WaiverState.APPROVED) requireMayApproveWaiverOf(standing, requesterId)
            val from = WaiverState.valueOf(row[waivers.state])
            if (from == request.state && (from != WaiverState.APPROVED || request.until == row[waivers.until])) {
                return@suspendTransaction null
            }
            if (!from.canMoveTo(request.state)) {
                throw ConflictException("A waiver that is $from cannot become ${request.state}", ProblemTypes.WAIVER_SETTLED)
            }
            if (request.state == WaiverState.APPROVED) {
                requireApprovable(adrId, adr, row, checkNotNull(request.until))
            }
            val stamp = nowMillis()
            waivers.update({ waivers.id eq waiverId }) {
                it[state] = request.state.name
                it[decidedBy] = caller.userId
                it[decidedAt] = stamp
                it[decisionNote] = request.note
                request.until?.let { day -> it[until] = day }
            }
            val entity = AdrEntityRef(row[waivers.blueprint], row[waivers.identifier])
            val event = adrWaiverDecidedEvent(request.state, waiverId, entity, requesterId, request.until)
            events.record(adrId, caller.userId, event, stamp)
            // What Toadie holds changes with an approval, and with a revocation while the ADR is ACTIVE (it was sent [] otherwise).
            val revoked = request.state == WaiverState.REVOKED
            val revision = if (request.state == WaiverState.APPROVED || (revoked && adr.status == AdrStatus.ACTIVE)) {
                AdrWaiverOutbox.announce(adrId, stamp)
            } else {
                null
            }
            val concerns = request.until ?: row[waivers.until].takeIf { revoked }
            WaiverDecided(adr.number, from, request.state, concerns, revision)
        }
    }

    /**
     * The approval's checks under the lock, in order: the window (409, an expired date included), the day (400), one in force for the
     * asset (409), the cap (409), the size of the set (409).
     */
    private suspend fun requireApprovable(adrId: UInt, adr: WaiverAdr, row: ResultRow, until: String) {
        val today = today()
        requireWaiverWindow(adr.status, adr.hasScope, integrationEnabled, adr.expiresOn, today)
        requireApprovalDay(until, row[waivers.requestedUntil], adr.expiresOn, today)
        val inForce = inForceKeys(adrId, today)
        if (row[waivers.entityKey] in inForce) {
            throw ConflictException("This asset already has an approved waiver in force on this ADR", ProblemTypes.WAIVER_DUPLICATE)
        }
        if (inForce.size >= MAX_WAIVERS_IN_FORCE) {
            throw ConflictException("An ADR holds at most $MAX_WAIVERS_IN_FORCE waivers in force")
        }
        if (!fitsWaiverSetBudget(estimatedWaiverSetBytes(adrId, today, row[waivers.id].value, appUrlLength))) {
            throw ConflictException("The ADR's waivers would exceed what Toadie accepts")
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
