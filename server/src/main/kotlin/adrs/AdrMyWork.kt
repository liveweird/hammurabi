package ch.nokillswit.adrs

import kotlinx.serialization.Serializable

/** The fixed number of rows each part of the personal work view may return. */
const val MY_WORK_SECTION_CAP = 12

/** Why an ADR appears in the action or attention queue. */
@Serializable
enum class AdrMyWorkReason { REVIEW, EXPIRING, STALLED_DRAFT, STALLED_REVIEW, RETURNED, ESCALATION }

/** One of the caller's ADRs, carrying their role and the latest meaningful event time used to order the personal list. */
@Serializable
data class AdrMyWorkAdr(
    val id: UInt,
    val key: String,
    val name: String,
    val role: AdrRole,
    val status: AdrStatus,
    val lastActivityAt: Long,
    val expiresOn: String?,
)

@Serializable
data class AdrMyWorkAttention(
    val adr: AdrMyWorkAdr,
    val reason: AdrMyWorkReason,
    /** The relevant event time: submission, return, escalation or last meaningful drafting progress. */
    val since: Long,
    /** The active Approver, when there is one; useful when another role is watching a decision. */
    val approverName: String?,
)

@Serializable
data class AdrMyWorkActivity(val adr: AdrMyWorkAdr, val event: AdrEventResponse)

@Serializable
data class AdrMyWorkAttentionSection(val items: List<AdrMyWorkAttention>, val hasMore: Boolean)

@Serializable
data class AdrMyWorkActivitySection(val items: List<AdrMyWorkActivity>, val hasMore: Boolean)

@Serializable
data class AdrMyWorkAdrSection(val items: List<AdrMyWorkAdr>, val hasMore: Boolean)

/**
 * One pending waiver request waiting for the caller's decision (1.8.0). Identity only: never the reason, never the verdicts (the card
 * the row links to judges them). [adr] is the ADR as the rest of the API names it ([AdrRef]).
 */
@Serializable
data class AdrMyWorkWaiverRequest(
    val waiverId: UInt,
    val adr: AdrRef,
    val entity: AdrEntityRef,
    val entityTitle: String?,
    val requestedById: UInt,
    /** The requester's display name as it is now (kept for a soft-deleted account); [requestedByDeleted] marks the account. */
    val requestedByName: String,
    val requestedByDeleted: Boolean,
    val requestedAt: Long,
    /** The day (UTC) the requester asked for; it may already have passed. */
    val requestedUntil: String,
)

@Serializable
data class AdrMyWorkWaiverSection(val items: List<AdrMyWorkWaiverRequest>, val hasMore: Boolean)

@Serializable
data class AdrMyWorkResponse(
    val generatedAt: Long,
    val actions: AdrMyWorkAttentionSection,
    val watching: AdrMyWorkAttentionSection,
    val activity: AdrMyWorkActivitySection,
    val adrs: AdrMyWorkAdrSection,
    val waiverRequests: AdrMyWorkWaiverSection,
)
