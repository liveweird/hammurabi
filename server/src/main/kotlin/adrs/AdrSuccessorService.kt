package ch.nokillswit.adrs

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.infra.ProblemTypes
import ch.nokillswit.infra.db.active
import io.ktor.server.plugins.BadRequestException
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.alias
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.exists
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.notExists
import org.jetbrains.exposed.v1.core.notInList
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.r2dbc.R2dbcTransaction
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.selectAll

/**
 * The advisory lock every successor-link write (set, detach, accept) and every ending that replaces nothing (cancel, withdraw, the sweep's
 * expiry) takes right after the budget reservation (`pg_advisory_xact_lock`, the single-`bigint` form): the ASCII bytes of
 * "ADRLINKS". A cycle spans several ADRs, none of which one row lock can cover, so two concurrent links (A replaces B, B replaces A) would
 * both pass the cycle check; this lock serialises them. Taken BEFORE the ADR row lock, and by nothing that holds a row lock already, so it
 * cannot deadlock with the activation path (which takes row locks only). Transaction-scoped. `persistence.md` "ADRs (V10...)".
 */
internal const val ADR_LINK_LOCK_KEY = 0x4144524C494E4B53L

/** What a link write changed: the predecessor before and after (null = none); the audit line and the events read it. */
data class SuccessorChange(val from: AdrRef?, val to: AdrRef?)

/** A successor as its predecessor reads it: the ADR ([ref]) and whether the predecessor's Approver (or ADMIN) accepted the link. */
data class SuccessorLink(val ref: AdrRef, val accepted: Boolean)

/** The statuses a predecessor may be in when a link is made: in force, or still on its way (a terminal one has nothing left to replace). */
private val LINKABLE_PREDECESSORS: Set<AdrStatus> = AdrStatus.entries.filter { !it.terminal }.toSet()

/** The statuses a successor may end in WITHOUT having superseded anything: it was cancelled or withdrawn before it became `ACTIVE`. */
private val NEVER_ACTIVE: List<String> = listOf(AdrStatus.CANCELLED.name, AdrStatus.WITHDRAWN.name)

/** The statuses that end an ADR without a successor having replaced it ([endedUnreplaced]), as the stored names. */
private val ENDED_UNREPLACED: List<String> = AdrStatus.entries.filter { it.endedUnreplaced }.map { it.name }

/**
 * A successor "in play or in effect": any status but cancelled or withdrawn, OR a withdrawn one that DID activate first (0.7.0: an
 * `ACTIVE` decision can be withdrawn, after which its predecessor stays `SUPERSEDED` and must keep pointing at it). The activation
 * is told apart by its `SUCCESSOR_ACTIVATED` event on the successor, written in the same transaction as the supersede; a withdrawn
 * successor without it never superseded anything. **And its predecessor has not ended unreplaced** (1.2.0): a successor set to replace
 * an ADR that was since cancelled, withdrawn or expired will replace nothing, so neither end lists it (the link stays on the
 * successor until its Driver removes it, `adr-model.md` "Successors"). Correlated to the `adrs` row of the query it is added to.
 */
internal fun successorInPlayOrInEffect(): Op<Boolean> {
    val adrs = AdrService.Adrs
    val events = AdrEventService.AdrEvents
    val predecessor = adrs.alias("predecessor")
    val activated = exists(
        events.select(events.id).where { (events.ownerId eq adrs.id) and (events.eventType eq AdrEventType.SUCCESSOR_ACTIVATED.name) },
    )
    val predecessorEnded = predecessor.select(predecessor[adrs.id]).where {
        (predecessor[adrs.id] eq adrs.supersedesId) and (predecessor[adrs.status] inList ENDED_UNREPLACED)
    }
    return ((adrs.status notInList NEVER_ACTIVE) or ((adrs.status eq AdrStatus.WITHDRAWN.name) and activated)) and
        notExists(predecessorEnded)
}

/** The statuses in which a successor link is pending: not in effect yet (it takes effect at activation) and still removable. */
private val PRE_ACTIVE: List<String> = AdrStatus.entries.filter { it.contentEditable }.map { it.name }

/**
 * The successor link of an ADR (`adrs.supersedes_id` on the successor, V14). Every function runs in the CALLER's transaction (the ADR
 * write's): the link, its events and the revision bump commit or roll back together. The link is set while the successor is pre-active and
 * takes effect when it becomes `ACTIVE` ([AdrService.transition] supersedes the predecessor then).
 */
class AdrSuccessorService(private val events: AdrEventService) {
    private val adrs = AdrService.Adrs

    private fun ResultRow.toRef() =
        AdrRef(this[adrs.id].value, adrKey(this[adrs.number]), this[adrs.name], AdrStatus.valueOf(this[adrs.status]))

    /** The live ADR [id], or null when it is missing or soft-deleted. */
    suspend fun refOf(id: UInt?): AdrRef? {
        if (id == null) return null
        return adrs.selectAll().where { (adrs.id eq id) and adrs.active() }.toList().singleOrNull()?.toRef()
    }

    /** The live ADRs among [ids] by id, in ONE query (the bulk export's predecessors). */
    suspend fun refsOf(ids: Collection<UInt>): Map<UInt, AdrRef> {
        if (ids.isEmpty()) return emptyMap()
        return adrs.selectAll().where { (adrs.id inList ids.distinct()) and adrs.active() }.toList()
            .associate { it[adrs.id].value to it.toRef() }
    }

    private fun ResultRow.toLink(): SuccessorLink {
        val accepted = this[adrs.supersedesAcceptedId]?.value
        return SuccessorLink(toRef(), accepted != null && accepted == this[adrs.supersedesId]?.value)
    }

    /** [successorOf] for every ADR in [ids] in ONE query: the predecessor's id to its lowest-id successor in play or in effect. */
    suspend fun successorsOf(ids: Collection<UInt>): Map<UInt, SuccessorLink> {
        if (ids.isEmpty()) return emptyMap()
        return adrs.selectAll()
            .where { (adrs.supersedesId inList ids.distinct()) and adrs.active() and successorInPlayOrInEffect() }
            .orderBy(adrs.id).toList()
            .groupBy { checkNotNull(it[adrs.supersedesId]).value }
            .mapValues { (_, rows) -> rows.first().toLink() }
    }

    /** The ADR [id] whatever its state, soft-deleted included (the old end of a link being removed still deserves its event). */
    private suspend fun refOfAny(id: UInt?): AdrRef? {
        if (id == null) return null
        return adrs.selectAll().where { adrs.id eq id }.toList().singleOrNull()?.toRef()
    }

    /**
     * The ADR replacing [id]: its successor still in play, or the one that replaced it once it is `SUPERSEDED` - never one that was
     * cancelled or withdrawn before it activated. At most one exists (the unique index, and a superseded ADR takes no new link).
     */
    suspend fun successorOf(id: UInt): SuccessorLink? = adrs.selectAll()
        .where { (adrs.supersedesId eq id) and adrs.active() and successorInPlayOrInEffect() }
        .orderBy(adrs.id).limit(1).toList().singleOrNull()?.toLink()

    /** The id of [id]'s successor that is still pre-active (a pending link, not yet in effect), or null: a plain read, no lock. */
    suspend fun pendingSuccessorIdOf(id: UInt): UInt? = adrs.select(adrs.id)
        .where { (adrs.supersedesId eq id) and adrs.active() and (adrs.status inList PRE_ACTIVE) }
        .orderBy(adrs.id).limit(1).toList().singleOrNull()?.get(adrs.id)?.value

    /** The ADR [id] replaces, as the cycle walk reads it: none for a missing, deleted, cancelled or withdrawn ADR (a dead link). */
    private suspend fun linkedPredecessorOf(id: UInt): UInt? = adrs.select(adrs.supersedesId, adrs.status)
        .where { (adrs.id eq id) and adrs.active() }.toList().singleOrNull()
        ?.takeIf { it[adrs.status] !in NEVER_ACTIVE }?.get(adrs.supersedesId)?.value

    /** The predecessor id stored on [id] (a plain read, no lock): the activation reads it to lock both rows in id order. */
    suspend fun predecessorIdOf(id: UInt): UInt? =
        adrs.select(adrs.supersedesId).where { adrs.id eq id }.toList().singleOrNull()?.get(adrs.supersedesId)?.value

    /** Serialises the link writers ([ADR_LINK_LOCK_KEY]); call it first, before the ADR row lock. */
    suspend fun lockLinkWrites(transaction: R2dbcTransaction) {
        val lock = "SELECT pg_advisory_xact_lock($ADR_LINK_LOCK_KEY)"
        transaction.exec(lock, explicitStatementType = StatementType.SELECT) { true }?.toList()
    }

    /**
     * Locks the ADR [id] and its pending successor TOGETHER, `FOR NO KEY UPDATE` in one statement ordered by id (the pair order of the
     * activation, the detach and the acceptance, so two writers of the same pair cannot deadlock). Called by a move that ends [id]
     * unreplaced, right after [lockLinkWrites]: a link written meanwhile either was seen here or finds the ADR terminal (`400`). The
     * successor is a plain read of the link; the lock holds it, and [recordPredecessorEnded] re-reads under it.
     */
    suspend fun lockWithPendingSuccessor(id: UInt) {
        val pending = pendingSuccessorIdOf(id)
        adrs.select(adrs.id).where { adrs.id inList listOfNotNull(id, pending) }.orderBy(adrs.id)
            .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate).toList()
    }

    /**
     * Records `PREDECESSOR_ENDED` on the pending successor of [predecessor], an ADR that has just reached an ending that replaces nothing
     * (its new status is [AdrRef.status]): the successor's Driver and Approver are told through that event's notice, the actor
     * ([byUserId], null for the expiry sweep) excepted. No pending successor = nothing is written (a cancelled, withdrawn or activated
     * one is none). The caller holds the locks of [lockWithPendingSuccessor]; the successor's revision does not move: its document is
     * untouched and the link stays, for its Driver to remove.
     */
    suspend fun recordPredecessorEnded(predecessor: AdrRef, byUserId: UInt?, stamp: Long) {
        val successorId = pendingSuccessorIdOf(predecessor.id) ?: return
        events.record(successorId, byUserId, adrPredecessorEndedEvent(predecessor), stamp)
    }

    /**
     * Validates and records a change of [record]'s predecessor to [requested] (null removes the link). Under the link lock and the
     * successor's row lock; the successor is known pre-active and writable. Unchanged = null (no write, no event). A predecessor must be
     * a live ADR other than this one (400), not terminal (400: a cancelled, withdrawn, expired or superseded decision has nothing left
     * to replace), must not close a cycle (409, [SuccessorGraph]) and must have no other successor in play (409). The caller writes
     * `supersedes_id` and bumps the revision; this records `SUCCESSOR_UNLINKED` for the old end and `SUCCESSOR_LINKED` for the new.
     */
    suspend fun replace(record: AdrRecord, requested: UInt?, byUserId: UInt, stamp: Long): SuccessorChange? {
        if (requested == record.supersedesId) return null
        val target = requested?.let { requireLinkablePredecessor(record, it) }
        val old = refOfAny(record.supersedesId)
        events.recordAll(
            record.id, byUserId,
            listOfNotNull(old?.let { adrSuccessorUnlinkedEvent(it) }, target?.let { adrSuccessorLinkedEvent(it) }),
            stamp,
        )
        return SuccessorChange(old, target)
    }

    /**
     * Records the two `SUCCESSOR_UNLINKED` events of a DETACH (the predecessor's owner removed the pending [successor]): on the successor
     * (`predecessorId`, as for any unlink) and on the [predecessor] (`successorId`). The caller clears `supersedes_id` and bumps the
     * successor's revision.
     */
    suspend fun recordDetached(predecessor: AdrRef, successor: AdrRef, byUserId: UInt, stamp: Long) {
        events.record(successor.id, byUserId, adrSuccessorUnlinkedEvent(predecessor), stamp)
        events.record(predecessor.id, byUserId, adrSuccessorDetachedEvent(successor), stamp)
    }

    /**
     * Records the two `SUCCESSOR_ACCEPTED` events of an ACCEPTANCE (the predecessor's Approver, or ADMIN, accepted the pending
     * [successor]): on the successor (`predecessorId`, the side that notifies its Driver and Approver) and on the [predecessor]
     * (`successorId`). The caller writes the marker; no revision moves.
     */
    suspend fun recordAccepted(predecessor: AdrRef, successor: AdrRef, byUserId: UInt, stamp: Long) {
        events.record(successor.id, byUserId, adrSuccessorAcceptedEvent(predecessor), stamp)
        events.record(predecessor.id, byUserId, adrSuccessorAcceptedOnPredecessorEvent(successor), stamp)
    }

    private suspend fun requireLinkablePredecessor(record: AdrRecord, predecessorId: UInt): AdrRef {
        if (predecessorId == record.id) throw BadRequestException("An ADR cannot supersede itself")
        val predecessor = refOf(predecessorId) ?: throw BadRequestException("Unknown or deleted ADR id: $predecessorId")
        if (predecessor.status !in LINKABLE_PREDECESSORS) {
            throw BadRequestException("${predecessor.key} is ${predecessor.status} and cannot be superseded")
        }
        val link = SupersedesLink(predecessor = predecessorId, successor = record.id)
        SuccessorGraph.cycleClosedBy(link, ::linkedPredecessorOf)?.let { cycle ->
            val keys = adrs.select(adrs.id, adrs.number).where { adrs.id inList cycle.distinct() }.toList()
                .associate { it[adrs.id].value to adrKey(it[adrs.number]) }
            throw ConflictException(
                "This link would close a cycle: ${cycle.joinToString(" -> ") { keys.getValue(it) }}", ProblemTypes.SUCCESSOR_CYCLE,
            )
        }
        val rival = adrs.selectAll().where {
            (adrs.supersedesId eq predecessorId) and adrs.active() and (adrs.id neq record.id) and
                (adrs.status notInList AdrStatus.entries.filter { it.terminal }.map { it.name })
        }.toList().firstOrNull()
        if (rival != null) {
            throw ConflictException("${predecessor.key} already has the successor ${rival.toRef().key}", ProblemTypes.SUCCESSOR_RIVAL)
        }
        return predecessor
    }
}
