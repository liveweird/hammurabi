package ch.nokillswit.adrs

import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.UpdateStatement
import org.jetbrains.exposed.v1.r2dbc.update

/**
 * The ONE UPDATE that bumps an ADR's revision: the revision after [current], `updated_at` [stamp] and, for a move, the new status;
 * [fields] adds the write's own columns to the same statement. Returns the new revision. The caller holds the row lock.
 */
internal suspend fun bumpRevision(
    id: UInt,
    current: Long,
    stamp: Long,
    moveTo: AdrStatus? = null,
    fields: AdrService.Adrs.(UpdateStatement) -> Unit = {},
): Long {
    AdrService.Adrs.update({ AdrService.Adrs.id eq id }) {
        it[revision] = current + 1
        it[updatedAt] = stamp
        if (moveTo != null) {
            it[status] = moveTo.name
            it[statusChangedAt] = stamp
        }
        AdrService.Adrs.fields(it)
    }
    return current + 1
}
