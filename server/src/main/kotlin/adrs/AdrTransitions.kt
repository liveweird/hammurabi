package ch.nokillswit.adrs

import ch.nokillswit.authz.CallerPrincipal
import ch.nokillswit.authz.ConflictException
import ch.nokillswit.infra.ProblemTypes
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
 * The review gate's call to Toadie (1.4.0): entering `IN_REVIEW` with a scope needs a query that passes Toadie's check. It is made
 * HERE, before and outside the move's transaction (no row lock and no pooled connection is held across a call of up to 10 s), and only
 * when the move would otherwise be accepted for the ADR as an unlocked read sees it: the caller's role, the lifecycle map, the revision,
 * the reason and the requirements (an enforcement still missing is that `400`, not a call). The move then re-checks under its lock that
 * the verdict is for the revision it locks ([requireChecked]). Null = no scope, or no call was due.
 */
private suspend fun AdrService.reviewScopeCheck(
    id: UInt,
    caller: CallerPrincipal,
    expectedRevision: Long,
    to: AdrStatus,
    reason: String?,
): CheckedScope? {
    if (to != AdrStatus.IN_REVIEW) return null
    return checkedScope(id, caller) { peeked ->
        val record = peeked.record
        record.scopeQuery.takeIf {
            firstRefusal(
                { requireMayTransition(peeked.standing) },
                { requireMayRequest(peeked.standing, record.status, to) },
                { record.status.requireTransitionTo(to) },
                { requireRevision(expectedRevision, record.revision) },
                { sanitizedTransitionReason(reason) },
                { requireTransitionRequirements(to, record, peeked.hasApprover, today()) },
            ) == null
        }
    }
}

/**
 * A lifecycle move under `X-Expected-Revision`. Under the lock, in order: the coarse guard (403), the per-target verdict (403: the
 * Driver moves forward and cancels, the Approver activates or withdraws, either sends back, ADMIN any), the lifecycle map (409
 * `illegal-transition`, including a target only the system moves into), the stale revision (409), a successor over a decision in
 * force that was not accepted (409 `successor-not-accepted`), the optional [reason] (400: control characters, over 1000 code points)
 * and the target's requirements (400 naming the missing fields, an enforcement missing from an ADR with a scope among them); then the
 * status, its stamp and the revision are written and one `TRANSITIONED` event recorded (carrying the reason); an ending that replaces
 * nothing also tells the pending successor. Entering `IN_REVIEW` with a scope first asks Toadie ([reviewScopeCheck]) and refuses a
 * query with diagnostics (400), a busy service (429) or no verdict (typed 503).
 */
suspend fun AdrService.transition(
    id: UInt,
    caller: CallerPrincipal,
    expectedRevision: Long,
    to: AdrStatus,
    reason: String? = null,
): AdrTransitionOutcome {
    val checked = reviewScopeCheck(id, caller, expectedRevision, to, reason)
    return suspendTransaction(database) {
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
        // The predecessor whose row was locked with ours is the one the peek named: a link that moved in between would otherwise
        // supersede an ADR this transaction never locked.
        if (to == AdrStatus.ACTIVE && before.supersedesId != peeked) {
            throw ConflictException(
                "The ADR this one replaces changed while the move was made; read the ADR again and retry", ProblemTypes.PREDECESSOR_CHANGED,
            )
        }
        val predecessor = if (to == AdrStatus.ACTIVE) successors.refOf(before.supersedesId) else null
        // The acceptance is read from the row locked above (never a peek), right after the revision, before the 400s.
        requireSuccessorAccepted(before, predecessor)
        val note = sanitizedTransitionReason(reason)
        requireTransitionRequirements(to, before, participants.hasApprover(id), today(), predecessor)
        // Past every other refusal: the verdict of the review gate must be for exactly this revision of the ADR (no call is made here).
        if (to == AdrStatus.IN_REVIEW && before.scopeQuery != null) requireChecked(checked, before.revision, before.scopeQuery)
        val stamp = nowMillis()
        val revision = bumpRevision(id, before.revision, stamp, moveTo = to)
        events.record(id, caller.userId, adrTransitionedEvent(before.status, to, note), stamp)
        // Toadie sees the move of a rule it holds, and an activation with a scope is where the rule is first owed to it.
        AdrRuleOutbox.announce(id, before.ruleActivatedAt, to == AdrStatus.ACTIVE && before.scopeQuery != null, stamp)
        // Every move out of ACTIVE (withdrawn here) closes the waiver set Toadie holds, when this ADR ever had one.
        if (before.status == AdrStatus.ACTIVE) AdrWaiverOutbox.close(id, stamp)
        if (to.endedUnreplaced) successors.recordPredecessorEnded(before.refAs(to), caller.userId, stamp)
        val superseded = predecessor?.let { supersede(it, AdrRef(id, adrKey(before.number), before.name, to), caller.userId, stamp) }
        AdrTransitionOutcome(id, before.number, revision, before.status, to, superseded, note != null)
    }
}

/** Moves the ACTIVE [predecessor] (locked by the caller) to `SUPERSEDED` with its event; a [successor] activation's other half. */
private suspend fun AdrService.supersede(predecessor: AdrRef, successor: AdrRef, byUserId: UInt, stamp: Long): AdrSuperseded {
    val row = AdrService.Adrs.selectAll().where { AdrService.Adrs.id eq predecessor.id }.toList().single()
    val revision = bumpRevision(predecessor.id, row[AdrService.Adrs.revision], stamp, moveTo = AdrStatus.SUPERSEDED)
    AdrRuleOutbox.announce(predecessor.id, row[AdrService.Adrs.ruleActivatedAt], nowActiveWithScope = false, stamp = stamp)
    AdrWaiverOutbox.close(predecessor.id, stamp) // the superseded ADR leaves ACTIVE: its waiver set is closed
    events.record(predecessor.id, byUserId, adrSupersededEvent(successor), stamp)
    events.record(successor.id, byUserId, adrSuccessorActivatedEvent(predecessor), stamp)
    return AdrSuperseded(predecessor.id, row[AdrService.Adrs.number], revision)
}
