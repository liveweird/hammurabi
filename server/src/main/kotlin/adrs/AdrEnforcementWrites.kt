package ch.nokillswit.adrs

import ch.nokillswit.authz.CallerPrincipal
import ch.nokillswit.authz.ForbiddenException
import ch.nokillswit.infra.db.FieldChange
import ch.nokillswit.infra.db.nameOnlyChange
import ch.nokillswit.infra.db.nowMillis
import ch.nokillswit.infra.db.scalarChange
import ch.nokillswit.infra.revision.requireRevision
import io.ktor.server.plugins.BadRequestException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update

/** The statuses whose scope Toadie has to accept before it stands: a scope edited here is checked on the PUT itself. */
private val CHECKED_STATUSES = setOf(AdrStatus.IN_REVIEW, AdrStatus.ACTIVE)

/** A scope that is NEW to an ADR already in review or in force: pre-active ADRs are checked once, entering review (`AdrTransitions.kt`). */
private fun scopeNeedsCheck(before: AdrRecord, request: AdrEnforcementRequest): Boolean =
    request.scopeQuery != null && request.scopeQuery != before.scopeQuery && before.status in CHECKED_STATUSES

/**
 * Every refusal the enforcement PUT can answer, in the order it answers them (`authorization.md`), as the typed exceptions: the coarse
 * guard (403), a terminal ADR (409 `adr-frozen`), the stale revision (409), the per-status verdict (403: [canEditEnforcement]), the
 * reason an `ACTIVE` ADR's amendment needs (400), a scope an `ACTIVE` ADR cannot lose and a scope with no enforcement in review or in
 * force (400), and last a deployment without the integration (typed 503: it never holds a rule). Null = it would be accepted. The PUT
 * runs it unlocked (to decide whether to call Toadie at all) and again under the row lock.
 */
private fun AdrService.enforcementRefusal(
    before: AdrRecord,
    standing: AdrStanding,
    expectedRevision: Long,
    request: AdrEnforcementRequest,
): Exception? = firstRefusal(
    { requireMayEdit(standing) },
    { before.status.requireWritable() },
    { requireRevision(expectedRevision, before.revision) },
    {
        if (!canEditEnforcement(standing, before.status)) {
            throw ForbiddenException(
                if (before.status == AdrStatus.ACTIVE) {
                    "Only the Approver or an administrator may amend the scope of a decision in force"
                } else {
                    "Your role on this ADR does not allow editing its scope and enforcement"
                },
            )
        }
    },
    {
        if (before.status == AdrStatus.ACTIVE && request.reason == null) {
            throw BadRequestException("A reason is required to amend a decision in force")
        }
    },
    {
        if (before.status == AdrStatus.ACTIVE && before.scopeQuery != null && request.scopeQuery == null) {
            throw BadRequestException("The scope of a decision in force cannot be cleared: withdraw or supersede the ADR instead")
        }
        if (request.scopeQuery != null && request.enforcement == null && before.status in CHECKED_STATUSES) {
            throw BadRequestException("A scope needs its enforcement: missing enforcement")
        }
    },
    { if (request.scopeQuery != null && !conformance.enabled) throw conformanceUnavailable(ConformanceFailure.DISABLED) },
)

/**
 * The enforcement PUT under `X-Expected-Revision` (`adr-model.md` "Applies to and enforcement"). A scope that is new to an ADR in review
 * or in force is first asked of Toadie OUTSIDE any lock ([checkedScope]: an unlocked peek, the call only if [enforcementRefusal] would
 * pass); then, under the row lock, the refusals again in order, the verdict re-checked against the locked revision, and the write.
 * A real change bumps the revision and records `ENFORCEMENT_CHANGED` (and `SCOPE_AMENDED` with the reason while `ACTIVE`); nothing
 * changed answers null and writes nothing.
 */
suspend fun AdrService.replaceEnforcement(
    id: UInt,
    caller: CallerPrincipal,
    expectedRevision: Long,
    raw: AdrEnforcementRequest,
): AdrEnforcementChange? {
    val request = normalizedEnforcementRequest(raw)
    val checked = checkedScope(id, caller) { peeked ->
        request.scopeQuery.takeIf {
            scopeNeedsCheck(peeked.record, request) &&
                enforcementRefusal(peeked.record, peeked.standing, expectedRevision, request) == null
        }
    }
    return suspendTransaction(database) {
        val (before, standing) = lockedActive(id, caller)
        enforcementRefusal(before, standing, expectedRevision, request)?.let { throw it }
        request.scopeQuery?.takeIf { scopeNeedsCheck(before, request) }?.let { requireChecked(checked, before.revision, it) }
        val changes = enforcementChanges(before, request)
        if (changes.isEmpty()) return@suspendTransaction null
        val stamp = nowMillis()
        val revision = before.revision + 1
        AdrService.Adrs.update({ AdrService.Adrs.id eq id }) {
            it[scopeQuery] = request.scopeQuery
            it[enforcement] = request.enforcement?.toStored()
            it[overrides] = request.overrides.toStored()
            it[AdrService.Adrs.revision] = revision
            it[updatedAt] = stamp
        }
        val amended = before.status == AdrStatus.ACTIVE
        val amendment = request.reason?.takeIf { amended }?.let(::adrScopeAmendedEvent)
        events.recordAll(id, caller.userId, listOfNotNull(adrEnforcementChangedEvent(changes), amendment), stamp)
        // A scope added to a decision in force is where its rule is first owed to Toadie; every later amendment is owed too.
        AdrRuleOutbox.announce(id, before.ruleActivatedAt, amended && request.scopeQuery != null, stamp)
        AdrEnforcementChange(id, before.number, revision, changes.map { it.field }, amended)
    }
}

/**
 * The fields of [after] that differ from [before], in a fixed order: the scope and the instructions by NAME only, the short fields
 * (mode, checkId, freshnessDays, cadenceDays, complyBy) with their sides (an absent side = unset), the overrides as a count when it moved.
 */
internal fun enforcementChanges(before: AdrRecord, after: AdrEnforcementRequest): List<FieldChange> {
    val was = before.enforcement
    val now = after.enforcement
    return listOfNotNull(
        nameOnlyChange("scopeQuery", before.scopeQuery, after.scopeQuery),
        scalarChange("mode", was?.mode?.name, now?.mode?.name),
        scalarChange("checkId", was?.automated?.checkId, now?.automated?.checkId),
        scalarChange("freshnessDays", was?.automated?.freshnessDays?.toString(), now?.automated?.freshnessDays?.toString()),
        scalarChange("cadenceDays", was?.manual?.cadenceDays?.toString(), now?.manual?.cadenceDays?.toString()),
        nameOnlyChange("instructions", was?.manual?.instructions, now?.manual?.instructions),
        scalarChange("complyBy", was?.complyBy, now?.complyBy),
        overridesChange(before.overrides, after.overrides),
    )
}

private fun overridesChange(before: List<AdrOverride>, after: List<AdrOverride>): FieldChange? = when {
    before == after -> null
    before.size != after.size -> FieldChange("overrides", from = before.size.toString(), to = after.size.toString())
    else -> FieldChange("overrides")
}
