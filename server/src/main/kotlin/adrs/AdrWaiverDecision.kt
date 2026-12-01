package ch.nokillswit.adrs

import ch.nokillswit.infra.validation.sanitizeMultiLine
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.Serializable
import java.time.LocalDate

/**
 * The decision on a waiver (1.7.0, `.claude/docs/adr-model.md` "Waivers"): the Approver or an ADMIN approves a request up to a day,
 * rejects it, or revokes an approval; since 1.8.0 they also extend an approval in force to a later day. The pure rules (the bodies, the
 * move map, the day bounds, the events); the verdicts on WHO are in
 * `AdrWaiverAccess.kt`, the transaction in `AdrWaiverService.kt`.
 */

/** The note of a decision (`adr_waivers.decision_note`, CHECK at 2,000). */
const val MAX_WAIVER_NOTE_LENGTH = 2_000

/** At most this many approved waivers are in force on one ADR: the most one push to Toadie carries (contract 6.5). */
const val MAX_WAIVERS_IN_FORCE = 1_000

/**
 * The target state of a decision. [until] is the LAST exempt day (UTC) and rides `APPROVED` only (required there, refused on any other
 * state); [note] is an optional free-text note of the decision.
 */
@Serializable
data class WaiverStateRequest(val state: WaiverState, val until: String? = null, val note: String? = null)

/** The states a person may move a waiver to; `REQUESTED` is how it starts and `EXPIRED` is the sweep's alone. */
private val DECIDABLE_STATES: Set<WaiverState> = setOf(WaiverState.APPROVED, WaiverState.REJECTED, WaiverState.REVOKED)

/**
 * The decision body as it is stored: the state one a person may set, `until` required with `APPROVED` and a real calendar day (its bounds
 * against the request, the ADR and today are judged under the lock: [requireApprovalDay]) and refused with any other state, the note
 * sanitised (multi-line text, at most 2,000, blank = none). Idempotent, so the route and the service both run it (`400`).
 */
fun normalizedWaiverDecision(raw: WaiverStateRequest): WaiverStateRequest {
    if (raw.state !in DECIDABLE_STATES) {
        throw BadRequestException("state must be ${WaiverState.APPROVED}, ${WaiverState.REJECTED} or ${WaiverState.REVOKED}")
    }
    val until = raw.until?.trim()
    if (raw.state == WaiverState.APPROVED) {
        if (until.isNullOrEmpty()) throw BadRequestException("until is required to approve a waiver")
        parseWaiverDay(until, "until")
    } else if (until != null) {
        throw BadRequestException("until is given only when approving a waiver")
    }
    return WaiverStateRequest(raw.state, until, normalizedWaiverNote(raw.note))
}

/** A decision's or an extension's note: multi-line text of at most [MAX_WAIVER_NOTE_LENGTH] (`400`), sanitised; blank = none (null). */
private fun normalizedWaiverNote(raw: String?): String? {
    val note = raw?.let { sanitizeMultiLine(it, "note") }?.takeIf { it.isNotEmpty() }
    if (note != null && note.length > MAX_WAIVER_NOTE_LENGTH) {
        throw BadRequestException("note must be at most $MAX_WAIVER_NOTE_LENGTH characters")
    }
    return note
}

/**
 * The extension of a waiver in force (1.8.0): the new LAST exempt day [until] (UTC) and an optional [note] of this extension (blank or
 * omitted = none). It is stored as the waiver's extension note and never touches the approval's decision note.
 */
@Serializable
data class WaiverExtendRequest(val until: String, val note: String? = null)

/**
 * The extension body as it is stored: [WaiverExtendRequest.until] a real calendar day (its bounds against the current day and the ADR's
 * expiry date are judged under the lock: [requireExtensionDay]), the note sanitised. Idempotent, so the route and the service both run it
 * (`400`).
 */
fun normalizedWaiverExtension(raw: WaiverExtendRequest): WaiverExtendRequest {
    val until = raw.until.trim()
    parseWaiverDay(until, "until")
    return WaiverExtendRequest(until, normalizedWaiverNote(raw.note))
}

/**
 * The move map: a request is approved or rejected, an approval is revoked (the sweep's `EXPIRED` is no person's move); every other state
 * is final. A move the map refuses is the typed `409 waiver-settled`.
 */
fun WaiverState.canMoveTo(target: WaiverState): Boolean = when (this) {
    WaiverState.REQUESTED -> target == WaiverState.APPROVED || target == WaiverState.REJECTED
    WaiverState.APPROVED -> target == WaiverState.REVOKED
    WaiverState.REJECTED, WaiverState.REVOKED, WaiverState.EXPIRED -> false
}

/**
 * The latest day an approval may grant: the day the requester asked for, and the ADR's expiry date when it has one (ISO days sort as
 * text). ONE rule behind the `400` at the approval and the `canApprove` verdict.
 */
fun waiverLastDay(requestedUntil: String, adrExpiresOn: String?): String =
    if (adrExpiresOn != null && adrExpiresOn < requestedUntil) adrExpiresOn else requestedUntil

/** Whether some day is left to grant: the latest day is not before [today]. */
fun waiverApprovable(requestedUntil: String, adrExpiresOn: String?, today: LocalDate): Boolean =
    waiverLastDay(requestedUntil, adrExpiresOn) >= today.toString()

/**
 * The approval's day bounds, judged under the lock AFTER the window ([requireWaiverWindow], which already refuses an `ACTIVE` ADR whose
 * expiry date is before today with `409 waiver-closed`): `400` unless today <= [until] <= the requested day and the ADR's expiry date.
 */
fun requireApprovalDay(until: String, requestedUntil: String, adrExpiresOn: String?, today: LocalDate) {
    requireNotPast(until, today, "until")
    if (until > requestedUntil) throw BadRequestException("until must not be after the requested day ($requestedUntil)")
    if (adrExpiresOn != null && until > adrExpiresOn) {
        throw BadRequestException("until must not be after the ADR's expiry date ($adrExpiresOn)")
    }
}

/**
 * Whether a waiver is in force on [today] on its own terms: `APPROVED` and its `until` not before [today] (ISO days sort as text). The ADR
 * being `ACTIVE` is the window's business ([waiverWindowOpen]); the verdict `inForce` adds it. A lapsed approval the sweep has not yet
 * marked `EXPIRED` is NOT in force.
 */
fun waiverHoldsOn(state: WaiverState, until: String?, today: LocalDate): Boolean =
    state == WaiverState.APPROVED && until != null && until >= today.toString()

/** Whether some later day is left to grant: the day is before [LAST_WAIVER_DAY] and the ADR has no expiry date or it is after it. */
fun waiverExtendable(currentUntil: String, adrExpiresOn: String?): Boolean =
    currentUntil < LAST_WAIVER_DAY && (adrExpiresOn == null || adrExpiresOn > currentUntil)

/** The last day a four-digit year spells (ISO days sort as text): no day can follow it, so a waiver ending on it cannot be extended. */
const val LAST_WAIVER_DAY = "9999-12-31"

/**
 * The extension's day bounds, judged under the lock AFTER the state and the window: `400` unless [until] is strictly after the waiver's
 * current last day and, when the ADR has an expiry date, not after it. The requested day is NOT a bound (the Approver may grant more than
 * was asked for); no other cap.
 */
fun requireExtensionDay(until: String, currentUntil: String, adrExpiresOn: String?) {
    if (until <= currentUntil) throw BadRequestException("until must be after the waiver's current last day ($currentUntil)")
    if (adrExpiresOn != null && until > adrExpiresOn) {
        throw BadRequestException("until must not be after the ADR's expiry date ($adrExpiresOn)")
    }
}

private fun decidedParams(waiverId: UInt, entity: AdrEntityRef, requesterId: UInt) =
    mapOf("waiverId" to waiverId.toString(), "blueprint" to entity.blueprint, "identifier" to entity.identifier) +
        ("requesterId" to requesterId.toString())

/**
 * A decision's event: `{waiverId, blueprint, identifier, requesterId}` (never the reason, the title or the note) and, for an approval,
 * the granted last day `until`. The actor is whoever decided.
 */
fun adrWaiverDecidedEvent(to: WaiverState, waiverId: UInt, entity: AdrEntityRef, requesterId: UInt, until: String?): AdrEventDescriptor {
    val type = when (to) {
        WaiverState.APPROVED -> AdrEventType.WAIVER_APPROVED
        WaiverState.REJECTED -> AdrEventType.WAIVER_REJECTED
        WaiverState.REVOKED -> AdrEventType.WAIVER_REVOKED
        else -> error("$to is not a decision")
    }
    val params = decidedParams(waiverId, entity, requesterId)
    return AdrEventDescriptor(type, if (to == WaiverState.APPROVED) params + ("until" to checkNotNull(until)) else params)
}

/** The sweep's event (no actor): the same params and the `until` that passed. */
fun adrWaiverExpiredEvent(waiverId: UInt, entity: AdrEntityRef, requesterId: UInt, until: String) =
    AdrEventDescriptor(AdrEventType.WAIVER_EXPIRED, decidedParams(waiverId, entity, requesterId) + ("until" to until))

/**
 * An extension's event (1.8.0): `{waiverId, blueprint, identifier, requesterId, from, until, noted}` (never the reason, the title or the
 * note's text), `from` the last day the waiver had, `until` the new one and `noted` whether the extension gave a note ("true"/"false").
 * The actor is whoever extended it.
 */
fun adrWaiverExtendedEvent(waiverId: UInt, entity: AdrEntityRef, requesterId: UInt, from: String, until: String, noted: Boolean) =
    AdrEventDescriptor(
        AdrEventType.WAIVER_EXTENDED,
        decidedParams(waiverId, entity, requesterId) + ("from" to from) + ("until" to until) + ("noted" to noted.toString()),
    )
