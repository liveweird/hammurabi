package ch.nokillswit

import ch.nokillswit.adrs.AdrEntityRef
import ch.nokillswit.adrs.AdrResponse
import ch.nokillswit.adrs.WaiverCreateRequest
import ch.nokillswit.adrs.WaiverPageResponse
import ch.nokillswit.adrs.WaiverResponse
import ch.nokillswit.adrs.WaiverState
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpStatusCode
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.assertEquals

const val WAIVERS_BASE = "/api/v1/adrs"

/** A day [days] from today (UTC), as the API spells it. */
fun waiverDay(days: Long = 30): String = LocalDate.now(ZoneOffset.UTC).plusDays(days).toString()

/** A complete request: one asset, a one-line reason and a day in the future. */
fun waiverRequest(
    identifier: String = "legacy-billing",
    blueprint: String = "service",
    reason: String = "Replaced by billing-v2 in Q2",
    requestedUntil: String = waiverDay(),
    entityTitle: String? = null,
) = WaiverCreateRequest(AdrEntityRef(blueprint, identifier), entityTitle, reason, requestedUntil)

/** POSTs a waiver request (any status code). */
suspend fun HttpClient.requestWaiver(adrId: UInt, request: WaiverCreateRequest = waiverRequest()): HttpResponse =
    postJson("$WAIVERS_BASE/$adrId/waivers", request)

/** Requests a waiver, asserting 201. */
suspend fun HttpClient.requestWaiverOk(adrId: UInt, request: WaiverCreateRequest = waiverRequest()): WaiverResponse {
    val response = requestWaiver(adrId, request)
    assertEquals(HttpStatusCode.Created, response.status, "request a waiver: ${response.status}")
    return response.body()
}

suspend fun HttpClient.deleteWaiver(adrId: UInt, waiverId: UInt): HttpResponse = delete("$WAIVERS_BASE/$adrId/waivers/$waiverId")

suspend fun HttpClient.waivers(adrId: UInt, query: String = ""): WaiverPageResponse = get("$WAIVERS_BASE/$adrId/waivers$query").body()

suspend fun HttpClient.waiver(adrId: UInt, waiverId: UInt): WaiverResponse = get("$WAIVERS_BASE/$adrId/waivers/$waiverId").body()

/**
 * An ACTIVE ADR with a scope, as a waiver needs it (the integration must be on too: boot the app with `useToadie`). The scope is written
 * straight into the table after the real activation, so no Toadie check is asked.
 */
suspend fun AdrCast.activeScoped(): AdrResponse = raise().also {
    activate(it)
    forceAdrScope(it.id, SCOPE, automatedEnforcement())
}

/**
 * Forces the stored state of a waiver (no event, no check): the shortcut into a decided waiver, which the decision endpoint of a later
 * commit will make for real. [decidedBy] stamps `decided_by` and `decided_at` together (the pair the table's CHECK keeps).
 */
fun forceWaiverState(id: UInt, state: WaiverState, until: String? = null, decidedBy: UInt? = null) {
    PostgresTestSupport.connect().use { connection ->
        connection.prepareStatement(
            "UPDATE adr_waivers SET state = ?, \"until\" = ?, decided_by = ?, decided_at = ? WHERE id = ?",
        ).use { statement ->
            statement.setString(1, state.name)
            statement.setString(2, until)
            if (decidedBy == null) statement.setNull(3, java.sql.Types.BIGINT) else statement.setLong(3, decidedBy.toLong())
            if (decidedBy == null) statement.setNull(4, java.sql.Types.BIGINT) else statement.setLong(4, System.currentTimeMillis())
            statement.setLong(5, id.toLong())
            assertEquals(1, statement.executeUpdate(), "the waiver to force exists")
        }
    }
}

/** The stored `marked_as_deleted` of a waiver (a withdrawn request keeps its row, as a tombstone). */
fun waiverIsDeleted(id: UInt): Boolean = PostgresTestSupport.connect().use { connection ->
    connection.prepareStatement("SELECT marked_as_deleted FROM adr_waivers WHERE id = ?").use { statement ->
        statement.setLong(1, id.toLong())
        statement.executeQuery().use { rows ->
            check(rows.next()) { "no waiver $id" }
            rows.getBoolean(1)
        }
    }
}

/** What the table holds of a waiver's free text and removal stamp (a tombstone has none of the text but keeps the asset). */
data class StoredWaiverText(
    val blueprint: String,
    val identifier: String,
    val reason: String,
    val entityTitle: String?,
    val deletedAt: Long?,
)

fun storedWaiverText(id: UInt): StoredWaiverText = PostgresTestSupport.connect().use { connection ->
    val sql = "SELECT blueprint, identifier, reason, entity_title, deleted_at FROM adr_waivers WHERE id = ?"
    connection.prepareStatement(sql).use { statement ->
        statement.setLong(1, id.toLong())
        statement.executeQuery().use { rows ->
            check(rows.next()) { "no waiver $id" }
            StoredWaiverText(
                rows.getString(1),
                rows.getString(2),
                rows.getString(3),
                rows.getString(4),
                rows.getLong(5).takeUnless { rows.wasNull() },
            )
        }
    }
}
