package ch.nokillswit.adrs

import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.R2dbcTransaction

/**
 * The waiver requests waiting for the caller's decision (1.8.0, `adr-model.md` "My work"): pending (`REQUESTED`, not withdrawn)
 * requests on live `ACTIVE` ADRs where the caller IS the Approver (an ADMIN too only where they hold that role: the section is a
 * personal queue, the Approver's own), filed by somebody else (nobody decides their own request here). Oldest first, capped like every
 * section. A request whose day has passed, or whose asset already has a waiver in force, is still listed: it can only be rejected, and
 * hiding it would leave the requester waiting for nothing. The reason is never read.
 *
 * The WHERE clause carries the literals of `uq_adr_waivers_requested` (`state = 'REQUESTED' AND NOT marked_as_deleted`), so the planner
 * can use that partial index; the ADR is reached through `idx_adr_participants_user` and its primary key.
 */
internal suspend fun R2dbcTransaction.waiverRequests(callerUserId: UInt, role: AdrRole?): AdrMyWorkWaiverSection {
    if (role != null && role != AdrRole.APPROVER) return AdrMyWorkWaiverSection(emptyList(), hasMore = false)
    val sql = """
        SELECT w.id, a.id AS adr_id, a."number", a.name AS adr_name, a.status, w.blueprint, w.identifier, w.entity_title,
               w.requested_by, requester.name AS requester_name, requester.marked_as_deleted AS requester_deleted,
               w.requested_at, w.requested_until
        FROM adr_participants p
        JOIN adrs a ON a.id = p.adr_id AND NOT a.marked_as_deleted AND a.status = 'ACTIVE'
        JOIN adr_waivers w ON w.adr_id = a.id AND w.state = 'REQUESTED' AND NOT w.marked_as_deleted
        JOIN users requester ON requester.id = w.requested_by
        WHERE p.user_id = ? AND p.role = 'APPROVER' AND w.requested_by <> ?
        ORDER BY w.requested_at, w.id
        LIMIT ?
    """.trimIndent()
    val arguments = listOf(
        LongColumnType() to callerUserId.toLong(),
        LongColumnType() to callerUserId.toLong(),
        IntegerColumnType() to (MY_WORK_SECTION_CAP + 1),
    )
    val rows = exec(sql, arguments, explicitStatementType = StatementType.SELECT) { row ->
        AdrMyWorkWaiverRequest(
            waiverId = row.get("id", Int::class.javaObjectType)!!.toUInt(),
            adr = AdrRef(
                id = row.get("adr_id", Int::class.javaObjectType)!!.toUInt(),
                key = adrKey(row.get("number", Int::class.javaObjectType)!!),
                name = row.get("adr_name", String::class.java)!!,
                status = AdrStatus.valueOf(row.get("status", String::class.java)!!),
            ),
            entity = AdrEntityRef(row.get("blueprint", String::class.java)!!, row.get("identifier", String::class.java)!!),
            entityTitle = row.get("entity_title", String::class.java),
            requestedById = row.get("requested_by", Long::class.javaObjectType)!!.toUInt(),
            requestedByName = row.get("requester_name", String::class.java)!!,
            requestedByDeleted = row.get("requester_deleted", Boolean::class.javaObjectType)!!,
            requestedAt = row.get("requested_at", Long::class.javaObjectType)!!,
            requestedUntil = row.get("requested_until", String::class.java)!!,
        )
    }?.toList().orEmpty().filterNotNull()
    return AdrMyWorkWaiverSection(rows.take(MY_WORK_SECTION_CAP), rows.size > MY_WORK_SECTION_CAP)
}
