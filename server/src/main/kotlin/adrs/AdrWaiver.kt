package ch.nokillswit.adrs

import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.infra.validation.isBidiMark
import ch.nokillswit.infra.validation.isValidEntityBlueprint
import ch.nokillswit.infra.validation.isValidEntityIdentifier
import ch.nokillswit.infra.validation.sanitizeSingleLine
import io.ktor.server.plugins.BadRequestException
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
import java.time.LocalDate

/**
 * The waivers (V26, `.claude/docs/adr-model.md` "Waivers"; Covenant's one-open-request shape): a person asks that one asset be exempt from
 * an ADR's rule until a day, the ADR's Approver (or ADMIN) decides. Any signed-in user requests and reads.
 */
const val MAX_WAIVER_REASON_LENGTH = 2_000

/**
 * The most pending (`REQUESTED`) waiver requests one person may hold on one ADR: the 21st is the typed `409 waiver-request-limit`. A
 * request is a row, two history events' worth of notices to the leads and a place in the Approver's list, and any signed-in user may
 * file one, so the bound is per requester and ADR (counted under the ADR row lock). Withdrawing or having one decided makes room.
 */
const val MAX_PENDING_WAIVER_REQUESTS = 20

/** The label a requester may attach to the asset (the title Toadie's records showed): never trusted, never used to match. */
const val MAX_WAIVER_TITLE_LENGTH = 200

/**
 * The persisted states (`adr_waivers.state`, frozen: a name is never renamed or removed; the Kotlin enum is the whitelist, no CHECK). A
 * request is `REQUESTED` and goes to `APPROVED` or `REJECTED`; an approved waiver to `REVOKED` (a person) or `EXPIRED` (the sweep).
 */
@Serializable
enum class WaiverState { REQUESTED, APPROVED, REJECTED, REVOKED, EXPIRED }

@Serializable
data class WaiverCreateRequest(
    val entity: AdrEntityRef,
    /** Optional label of the asset; blank = none. */
    val entityTitle: String? = null,
    val reason: String,
    /** The day (UTC, `YYYY-MM-DD`) the requester wants the exemption to last until: today or later. */
    val requestedUntil: String,
)

/**
 * One waiver as the API shows it. `inForce` is the server's judgement (`APPROVED`, its `until` not passed and the ADR still `ACTIVE`) and
 * `canDelete`, `canApprove`, `canReject` and `canRevoke` are THIS caller's verdicts now, so the SPA never re-derives any of them from its
 * own clock or its own roles.
 */
@Serializable
data class WaiverResponse(
    val id: UInt,
    val adrId: UInt,
    val entity: AdrEntityRef,
    val entityTitle: String?,
    val reason: String,
    val requestedUntil: String,
    val state: WaiverState,
    val requestedById: UInt,
    /** The requester's display name as it is now (kept for a soft-deleted account); [requestedByDeleted] marks the account as deleted. */
    val requestedByName: String,
    val requestedByDeleted: Boolean,
    val requestedAt: Long,
    val decidedById: UInt?,
    val decidedByName: String?,
    /** False when nobody decided. */
    val decidedByDeleted: Boolean,
    val decidedAt: Long?,
    val decisionNote: String?,
    /** The last exempt day (UTC) an approval granted, or the latest extension moved it to; null until a waiver is approved. */
    val until: String?,
    /** Who made the LAST extension of the day (1.8.0; the approval stays in [decidedById]); null when it was never extended. */
    val extendedById: UInt?,
    val extendedByName: String?,
    /** False when it was never extended. */
    val extendedByDeleted: Boolean,
    val extendedAt: Long?,
    /** The note of that last extension (1.8.0), never the approval's [decisionNote]; null when it gave none. */
    val extensionNote: String?,
    val inForce: Boolean,
    val canDelete: Boolean,
    /**
     * The caller may approve it now: still `REQUESTED`, they decide (Approver or ADMIN, never their own request unless ADMIN), a day is
     * left to grant (today <= the requested day and the ADR's expiry date) and the window is open.
     */
    val canApprove: Boolean,
    /** The caller may reject it now: still `REQUESTED` and they decide. */
    val canReject: Boolean,
    /** The caller may revoke it now: `APPROVED` (a lapsed one the sweep has not marked yet included) and they decide. */
    val canRevoke: Boolean,
    /**
     * The caller may extend it now (1.8.0): it is in force (`APPROVED`, its day not passed), they decide (Approver or ADMIN, never their
     * own request unless ADMIN), the window is open and a later day is left (the ADR's expiry date is after the current last day).
     */
    val canExtend: Boolean,
)

typealias WaiverPageResponse = PageResponse<WaiverResponse>

data class WaiverListResult(val items: List<WaiverResponse>, val total: Long)

/** The sortable whitelist of the waivers list (`id` is creation order, so it is also "newest first"). */
val WAIVER_SORT_FIELDS: Set<String> = setOf("id", "requestedAt")

/** Folds the two names with PostgreSQL's `lower()`, in the same statement that will compare and store them (the parameters are cast). */
private const val FOLD_ENTITY_KEY = "SELECT lower(CAST(? AS varchar)) || ' ' || lower(CAST(? AS varchar))"

/**
 * The key one asset has whatever its spelling: the blueprint and the identifier folded by the DATABASE's `lower()` and joined by a space,
 * which neither grammar admits. It is `lower()` and never Kotlin's `lowercase()` because Toadie keeps "one waiver per asset" by the
 * same `lower()` (its `foldIdentities`): Kotlin writes a Greek FINAL sigma and a dotted capital I differently, so two spellings that
 * Kotlin keeps apart but `lower()` folds together would be two waivers here and one entity there, which Toadie answers `400` for good.
 * `lower()` follows the database's `LC_CTYPE`, so this matches Toadie's fold only while both databases fold the same way (the same
 * image and locale); under a different locale the push can still meet a duplicate Toadie folds and we do not.
 * Runs in the CALLER's transaction; the key is stored (`adr_waivers.entity_key`) and compared as stored.
 */
suspend fun waiverEntityKey(entity: AdrEntityRef): String = TransactionManager.current().exec(
    FOLD_ENTITY_KEY, listOf(TextColumnType() to entity.blueprint, TextColumnType() to entity.identifier),
    explicitStatementType = StatementType.SELECT,
) { it.get(0, String::class.java) }?.toList().orEmpty().filterNotNull().single()

/**
 * The create body as it is stored: every text sanitised and judged (`400`), the asset in Toadie's identity grammar (the one the overrides
 * use, `EntityGrammar.kt`; a repository is not an identity here), the reason one line of 1 to 2,000 characters, the requested day a real
 * calendar day. Idempotent, so the route and the service both run it. That the day is not in the past needs the clock: [requireNotPast].
 */
fun normalizedWaiverRequest(raw: WaiverCreateRequest): WaiverCreateRequest {
    val entity = AdrEntityRef(
        waiverEntityPart(raw.entity.blueprint, "entity.blueprint", ::isValidEntityBlueprint),
        waiverEntityPart(raw.entity.identifier, "entity.identifier", ::isValidEntityIdentifier),
    )
    val title = raw.entityTitle?.let { sanitizeSingleLine(it, "entityTitle") }?.takeIf { it.isNotEmpty() }
    if (title != null && title.length > MAX_WAIVER_TITLE_LENGTH) {
        throw BadRequestException("entityTitle must be at most $MAX_WAIVER_TITLE_LENGTH characters")
    }
    val reason = sanitizeSingleLine(raw.reason, "reason")
    if (reason.isEmpty() || reason.length > MAX_WAIVER_REASON_LENGTH) {
        throw BadRequestException("reason must be 1-$MAX_WAIVER_REASON_LENGTH characters")
    }
    // An approved reason is stored by Toadie, which refuses the three bidirectional marks the shared predicate leaves to RTL names.
    if (reason.any(::isBidiMark)) throw BadRequestException("reason must not contain control characters")
    val requestedUntil = raw.requestedUntil.trim()
    parseWaiverDay(requestedUntil, "requestedUntil")
    return WaiverCreateRequest(entity, title, reason, requestedUntil)
}

private fun waiverEntityPart(raw: String, field: String, valid: (String) -> Boolean): String {
    val part = sanitizeSingleLine(raw, field)
    if (!valid(part)) throw BadRequestException("$field is not a name Toadie accepts: see the pattern in the API description")
    return part
}

/** `YYYY-MM-DD` as a real calendar day (the shape [parseExpiresOn] judges), the field named in the `400`. */
internal fun parseWaiverDay(value: String, field: String): LocalDate =
    try {
        parseExpiresOn(value)
    } catch (_: BadRequestException) {
        throw BadRequestException("$field must be a date as YYYY-MM-DD")
    }

/** A day before [today] is a `400`: a waiver asked for a day that has passed would never be in force. */
internal fun requireNotPast(day: String, today: LocalDate, field: String) {
    if (parseWaiverDay(day, field).isBefore(today)) throw BadRequestException("$field must not be in the past")
}

/** The request event: the actor is the requester; `{waiverId, blueprint, identifier}`, never the reason or the title. */
fun adrWaiverRequestedEvent(waiverId: UInt, entity: AdrEntityRef) = AdrEventDescriptor(
    AdrEventType.WAIVER_REQUESTED,
    mapOf("waiverId" to waiverId.toString(), "blueprint" to entity.blueprint, "identifier" to entity.identifier),
)
