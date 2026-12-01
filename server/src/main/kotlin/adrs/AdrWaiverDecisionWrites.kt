package ch.nokillswit.adrs

import ch.nokillswit.authz.CallerPrincipal
import ch.nokillswit.authz.ConflictException
import ch.nokillswit.infra.ProblemTypes
import ch.nokillswit.infra.db.nowMillis
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update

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
suspend fun AdrWaiverService.decide(adrId: UInt, waiverId: UInt, caller: CallerPrincipal, raw: WaiverStateRequest): WaiverDecided? {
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
private suspend fun AdrWaiverService.requireApprovable(adrId: UInt, adr: WaiverAdr, row: ResultRow, until: String) {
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
