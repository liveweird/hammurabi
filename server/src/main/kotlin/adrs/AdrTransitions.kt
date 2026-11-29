package ch.nokillswit.adrs

import ch.nokillswit.authz.CallerPrincipal
import ch.nokillswit.infra.db.nowMillis
import ch.nokillswit.infra.revision.requireRevision
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * The lifecycle moves of an ADR ([transition] and the [supersede] half of an activation), beside [AdrService] because they share its
 * row-lock and revision machinery (the shape of `AdrLinkWrites.kt`).
 */

/**
 * A lifecycle move under `X-Expected-Revision`. Under the lock, in order: the coarse guard (403), the per-target verdict (403: the
 * Driver moves forward and cancels, the Approver activates or withdraws, either sends back, ADMIN any), the lifecycle map (409
 * `illegal-transition`, including a target only the system moves into), the stale revision (409), a successor over a decision in
 * force that was not accepted (409 `successor-not-accepted`), the optional [reason] (400: control characters, over 1000 code points)
 * and the target's requirements (400 naming the missing fields); then the status, its stamp and the revision are written and one
 * `TRANSITIONED` event recorded (carrying the reason); an ending that replaces nothing also tells the pending successor.
 */
suspend fun AdrService.transition(
    id: UInt,
    caller: CallerPrincipal,
    expectedRevision: Long,
    to: AdrStatus,
    reason: String? = null,
): AdrTransitionOutcome =
    suspendTransaction(database) {
        // An activation also moves the ADR it replaces, so both rows are locked together (the peek is a plain read: the revision
        // check below catches a link changed in between, since every link change bumps the revision).
        events.reserveNotices(caller.userId, id)
        val peeked = if (to == AdrStatus.ACTIVE) successors.predecessorIdOf(id) else null
        if (to.endedUnreplaced) { // an ending tells the pending successor: the link lock, then both rows in id order
            successors.lockLinkWrites(this)
            successors.lockWithPendingSuccessor(id)
        }
        val (before, standing) = lockedActive(id, caller, alsoLock = peeked)
        requireMayTransition(standing)
        requireMayRequest(standing, before.status, to)
        before.status.requireTransitionTo(to)
        requireRevision(expectedRevision, before.revision)
        val predecessor = if (to == AdrStatus.ACTIVE) successors.refOf(before.supersedesId) else null
        // The acceptance is read from the row locked above (never a peek), right after the revision, before the 400s.
        requireSuccessorAccepted(before, predecessor)
        val note = sanitizedTransitionReason(reason)
        requireTransitionRequirements(to, before, participants.hasApprover(id), today(), predecessor)
        val stamp = nowMillis()
        val revision = bumpRevision(id, before.revision, stamp, moveTo = to)
        events.record(id, caller.userId, adrTransitionedEvent(before.status, to, note), stamp)
        if (to.endedUnreplaced) successors.recordPredecessorEnded(before.refAs(to), caller.userId, stamp)
        val superseded = predecessor?.let { supersede(it, AdrRef(id, adrKey(before.number), before.name, to), caller.userId, stamp) }
        AdrTransitionOutcome(id, before.number, revision, before.status, to, superseded, note != null)
    }

/** Moves the ACTIVE [predecessor] (locked by the caller) to `SUPERSEDED` with its event; a [successor] activation's other half. */
private suspend fun AdrService.supersede(predecessor: AdrRef, successor: AdrRef, byUserId: UInt, stamp: Long): AdrSuperseded {
    val row = AdrService.Adrs.selectAll().where { AdrService.Adrs.id eq predecessor.id }.toList().single()
    val revision = bumpRevision(predecessor.id, row[AdrService.Adrs.revision], stamp, moveTo = AdrStatus.SUPERSEDED)
    events.record(predecessor.id, byUserId, adrSupersededEvent(successor), stamp)
    events.record(successor.id, byUserId, adrSuccessorActivatedEvent(predecessor), stamp)
    return AdrSuperseded(predecessor.id, row[AdrService.Adrs.number], revision)
}
