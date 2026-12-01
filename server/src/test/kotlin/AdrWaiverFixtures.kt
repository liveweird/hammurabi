package ch.nokillswit

import ch.nokillswit.adrs.AdrEntityRef
import ch.nokillswit.adrs.AdrResponse
import ch.nokillswit.adrs.WaiverCreateRequest
import ch.nokillswit.adrs.WaiverExtendRequest
import ch.nokillswit.adrs.WaiverPageResponse
import ch.nokillswit.adrs.WaiverResponse
import ch.nokillswit.adrs.WaiverState
import ch.nokillswit.adrs.WaiverStateRequest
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

/** PUTs a decision (any status code). */
suspend fun HttpClient.decideWaiver(adrId: UInt, waiverId: UInt, request: WaiverStateRequest): HttpResponse =
    putJson("$WAIVERS_BASE/$adrId/waivers/$waiverId/state", request)

suspend fun HttpClient.approveWaiver(adrId: UInt, waiverId: UInt, until: String = waiverDay(10), note: String? = null): HttpResponse =
    decideWaiver(adrId, waiverId, WaiverStateRequest(WaiverState.APPROVED, until, note))

suspend fun HttpClient.rejectWaiver(adrId: UInt, waiverId: UInt, note: String? = null): HttpResponse =
    decideWaiver(adrId, waiverId, WaiverStateRequest(WaiverState.REJECTED, null, note))

suspend fun HttpClient.revokeWaiver(adrId: UInt, waiverId: UInt, note: String? = null): HttpResponse =
    decideWaiver(adrId, waiverId, WaiverStateRequest(WaiverState.REVOKED, null, note))

/** PUTs an extension (any status code): the new last day and an optional note. */
suspend fun HttpClient.extendWaiver(adrId: UInt, waiverId: UInt, until: String, note: String? = null): HttpResponse =
    putJson("$WAIVERS_BASE/$adrId/waivers/$waiverId/until", WaiverExtendRequest(until, note))

/** A decision that must be a `200`; answers the waiver. */
suspend fun HttpResponse.waiverOk(): WaiverResponse {
    assertEquals(HttpStatusCode.OK, status, "decide a waiver: $status")
    return body()
}

/**
 * Forces the stored state of a waiver (no event, no check): the shortcut into a state the endpoint cannot reach (a day in the past, a
 * state without its event). [decidedBy] stamps `decided_by` and `decided_at` together (the pair the table's CHECK keeps).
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

/** The ADR's stored waiver-set revision (`adrs.waiver_revision`), straight from the table. */
fun rawWaiverRevision(adrId: UInt): Long = PostgresTestSupport.connect().use { connection ->
    connection.prepareStatement("SELECT waiver_revision FROM adrs WHERE id = ?").use { statement ->
        statement.setInt(1, adrId.toInt())
        statement.executeQuery().use { rows ->
            check(rows.next()) { "no ADR $adrId" }
            rows.getLong(1)
        }
    }
}

/** The stored `waiver_revision` of an ADR and the stored state of a waiver: what a test pins against the response. */
fun rawWaiverState(id: UInt): String = PostgresTestSupport.connect().use { connection ->
    connection.prepareStatement("SELECT state FROM adr_waivers WHERE id = ?").use { statement ->
        statement.setLong(1, id.toLong())
        statement.executeQuery().use { rows ->
            check(rows.next()) { "no waiver $id" }
            rows.getString(1)
        }
    }
}

/** The ADR's `WAIVERS` outbox row (`rawOutbox` is the rule's): null when nothing is owed. */
fun waiversOutbox(adrId: UInt): OutboxRow? = rawOutbox(adrId, kind = "WAIVERS")

/** Waiver events of an ADR's history, oldest first. */
suspend fun HttpClient.waiverEvents(adrId: UInt) = adrEventsOldestFirst(adrId).filter { it.type.name.startsWith("WAIVER_") }

/** [count] approved waivers for [adrId], each its own asset (`bulk-N`), straight into the table: the cap's starting state. */
fun seedApprovedWaivers(adrId: UInt, count: Int, decidedBy: UInt, until: String) {
    PostgresTestSupport.connect().use { connection ->
        val sql = """
            INSERT INTO adr_waivers (adr_id, blueprint, identifier, entity_key, reason, requested_until, state, requested_by, requested_at,
                                     decided_by, decided_at, until)
            SELECT ?, 'service', 'bulk-' || g, 'service bulk-' || g, 'seeded', ?, 'APPROVED', ?, 1, ?, 1, ? FROM generate_series(1, ?) g
        """.trimIndent()
        connection.prepareStatement(sql).use { statement ->
            statement.setInt(1, adrId.toInt())
            statement.setString(2, until)
            statement.setLong(3, decidedBy.toLong())
            statement.setLong(4, decidedBy.toLong())
            statement.setString(5, until)
            statement.setInt(6, count)
            assertEquals(count, statement.executeUpdate())
        }
    }
}

/**
 * Runs [block] while any UPDATE of a waiver whose identifier is [identifier] fails in the database (a trigger, dropped afterwards): the
 * way to make ONE ADR's transaction fail on purpose. The identifier is a lower-case name, spliced into the trigger's text.
 */
suspend fun <T> failUpdatesOf(identifier: String, block: suspend () -> T): T {
    require(Regex("[a-z0-9-]+").matches(identifier)) { "a plain name only" }
    PostgresTestSupport.connect().use { connection ->
        connection.createStatement().use {
            it.execute(
                "CREATE OR REPLACE FUNCTION fail_waiver_update() RETURNS trigger AS \$\$ BEGIN " +
                    "IF NEW.identifier = '$identifier' THEN RAISE EXCEPTION 'on purpose'; END IF; RETURN NEW; END \$\$ LANGUAGE plpgsql",
            )
            it.execute(
                "CREATE TRIGGER trg_fail_waiver_update BEFORE UPDATE ON adr_waivers FOR EACH ROW EXECUTE FUNCTION fail_waiver_update()",
            )
        }
    }
    try {
        return block()
    } finally {
        PostgresTestSupport.connect().use { connection ->
            connection.createStatement().use {
                it.execute("DROP TRIGGER IF EXISTS trg_fail_waiver_update ON adr_waivers")
                it.execute("DROP FUNCTION IF EXISTS fail_waiver_update()")
            }
        }
    }
}

/** What the table holds of a waiver's decision and extension: the approval's pair and the last extension's pair (V27). */
data class StoredWaiverDecision(
    val until: String?,
    val decidedBy: Long?,
    val decidedAt: Long?,
    val decisionNote: String?,
    val extendedBy: Long?,
    val extendedAt: Long?,
    val extensionNote: String?,
)

fun storedWaiverDecision(id: UInt): StoredWaiverDecision = PostgresTestSupport.connect().use { connection ->
    val sql = "SELECT \"until\", decided_by, decided_at, decision_note, extended_by, extended_at, extension_note " +
        "FROM adr_waivers WHERE id = ?"
    connection.prepareStatement(sql).use { statement ->
        statement.setLong(1, id.toLong())
        statement.executeQuery().use { rows ->
            check(rows.next()) { "no waiver $id" }
            fun long(column: Int) = rows.getLong(column).takeUnless { rows.wasNull() }
            StoredWaiverDecision(rows.getString(1), long(2), long(3), rows.getString(4), long(5), long(6), rows.getString(7))
        }
    }
}
