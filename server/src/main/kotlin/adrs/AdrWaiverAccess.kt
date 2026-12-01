package ch.nokillswit.adrs

import ch.nokillswit.authz.CallerPrincipal
import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.ForbiddenException
import ch.nokillswit.authz.isAdmin
import ch.nokillswit.infra.ProblemTypes
import java.time.LocalDate

/**
 * The waiver verdicts (`.claude/docs/adr-model.md` "Waivers"). Pure, like `AdrDiscussionAccess.kt`. Anyone signed in reads and requests (an
 * open decision log: no guard on a request); the requester or an ADMIN withdraws a request that is still pending; the ADR's Approver or an
 * ADMIN decides (approves, rejects, revokes), and only an ADMIN approves a request of their own.
 */

/**
 * Whether the ADR takes a waiver request now: it is `ACTIVE`, it has a scope (a waiver exempts an asset from a rule), its expiry date, when
 * it has one, is not before [today] (UTC: an `ACTIVE` ADR past its date is only waiting for the expiry sweep, and a waiver asked of it
 * would lapse unseen), and the conformance integration is on (a waiver is only ever worth something to Toadie). A disabled deployment is
 * folded in, so the waiver routes have no `503`. The SPA reads the same verdict as `canRequestWaiver`.
 */
fun waiverWindowOpen(status: AdrStatus, hasScope: Boolean, integrationEnabled: Boolean, expiresOn: String?, today: LocalDate): Boolean =
    integrationEnabled && hasScope && status == AdrStatus.ACTIVE && (expiresOn == null || expiresOn >= today.toString())

/** The typed `waiver-closed` 409 for a request, an approval or an extension the ADR does not take (judged under the ADR row lock). */
fun requireWaiverWindow(status: AdrStatus, hasScope: Boolean, integrationEnabled: Boolean, expiresOn: String?, today: LocalDate) {
    if (!waiverWindowOpen(status, hasScope, integrationEnabled, expiresOn, today)) {
        throw ConflictException(
            "A waiver can be requested, approved or extended only while the ADR is ${AdrStatus.ACTIVE}, has a scope, its expiry date " +
                "has not passed, and the conformance integration is on",
            ProblemTypes.WAIVER_CLOSED,
        )
    }
}

fun isRequester(caller: CallerPrincipal, requesterId: UInt): Boolean = caller.userId == requesterId

/** The requester or an ADMIN withdraws a request (the moderation path); who else cannot, whatever the state. */
fun mayDeleteWaiver(caller: CallerPrincipal, requesterId: UInt): Boolean = isRequester(caller, requesterId) || caller.isAdmin()

fun requireMayDeleteWaiver(caller: CallerPrincipal, requesterId: UInt) {
    if (!mayDeleteWaiver(caller, requesterId)) {
        throw ForbiddenException("Only the requester or an administrator may withdraw this waiver request")
    }
}

/** The Approver or an ADMIN decides a waiver (approves, rejects, revokes): the verdict behind the `403` and `canReject` / `canRevoke`. */
fun mayDecideWaiver(standing: AdrStanding): Boolean = standing.holds(AdrRole.APPROVER)

fun requireMayDecideWaiver(standing: AdrStanding) {
    if (!mayDecideWaiver(standing)) throw ForbiddenException("Only the Approver or an administrator may decide a waiver")
}

/**
 * No self-approval: a non-ADMIN may not APPROVE a request they filed themselves (they may still reject or withdraw it, and an ADMIN may
 * approve their own). Judged under the lock, after the guard.
 */
fun mayApproveWaiverOf(standing: AdrStanding, requesterId: UInt): Boolean = standing.isAdmin || !isRequester(standing.caller, requesterId)

fun requireMayApproveWaiverOf(standing: AdrStanding, requesterId: UInt) {
    if (!mayApproveWaiverOf(standing, requesterId)) throw ForbiddenException("Only an administrator may approve their own waiver request")
}

/**
 * Extending a waiver in force (1.8.0) is the Approver's or an ADMIN's, with the same "no self" rule as an approval: a non-ADMIN may not
 * extend a waiver they requested themselves (an ADMIN may). Judged under the lock, after the guard.
 */
fun mayExtendWaiverOf(standing: AdrStanding, requesterId: UInt): Boolean = mayApproveWaiverOf(standing, requesterId)

fun requireMayExtendWaiverOf(standing: AdrStanding, requesterId: UInt) {
    if (!mayExtendWaiverOf(standing, requesterId)) throw ForbiddenException("Only an administrator may extend their own waiver")
}
