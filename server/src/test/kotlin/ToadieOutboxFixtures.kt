package ch.nokillswit

import ch.nokillswit.adrs.AdrResponse
import ch.nokillswit.infra.outbound.OutboundStats
import ch.nokillswit.toadie.RuleDeliveredKey
import ch.nokillswit.toadie.DisabledToadieClient
import ch.nokillswit.toadie.RuleDocument
import ch.nokillswit.toadie.RuleResponse
import ch.nokillswit.toadie.RuleSource
import ch.nokillswit.toadie.RuleSourceKey
import ch.nokillswit.toadie.WaiverSetDocument
import ch.nokillswit.toadie.WaiverSource
import ch.nokillswit.toadie.WaiverSourceKey
import ch.nokillswit.toadie.WaiversResponse
import ch.nokillswit.toadie.ToadieClient
import ch.nokillswit.toadie.ToadiePriority
import ch.nokillswit.toadie.ToadieResult
import ch.nokillswit.toadie.ToadieClientKey
import ch.nokillswit.toadie.ToadieOutbox
import ch.nokillswit.toadie.ToadieSweep
import io.ktor.server.application.Application
import io.ktor.server.testing.ApplicationTestBuilder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import java.util.concurrent.CopyOnWriteArrayList

/** One `toadie_outbox` row as stored (the table is read straight, never through the code under test). */
data class OutboxRow(val generation: Long, val attempts: Int, val enqueuedAt: Long, val nextAttemptAt: Long, val lastError: String?)

/** Empties the outbox so a test sees only its own rows (a fork runs one test at a time, but earlier tests leave rows behind). */
fun clearOutbox() {
    PostgresTestSupport.connect().use { c -> c.createStatement().use { it.executeUpdate("DELETE FROM toadie_outbox") } }
}

/** The ADR's row of one [kind] (`RULE`, or `WAIVERS` since 1.7.0: `UNIQUE (adr_id, kind)`). */
fun rawOutbox(adrId: UInt, kind: String = "RULE"): OutboxRow? = PostgresTestSupport.connect().use { c ->
    val sql = "SELECT generation, attempts, enqueued_at, next_attempt_at, last_error FROM toadie_outbox WHERE adr_id = ? AND kind = ?"
    c.prepareStatement(sql).use { st ->
        st.setInt(1, adrId.toInt())
        st.setString(2, kind)
        st.executeQuery().use { rs ->
            if (rs.next()) OutboxRow(rs.getLong(1), rs.getInt(2), rs.getLong(3), rs.getLong(4), rs.getString(5)) else null
        }
    }
}

/** Sets the stored attempts and due time of an ADR's row of one [kind] (a state a test starts from). */
fun forceOutbox(adrId: UInt, attempts: Int, nextAttemptAt: Long, kind: String = "RULE") {
    PostgresTestSupport.connect().use { c ->
        c.prepareStatement("UPDATE toadie_outbox SET attempts = ?, next_attempt_at = ? WHERE adr_id = ? AND kind = ?").use { st ->
            st.setInt(1, attempts)
            st.setLong(2, nextAttemptAt)
            st.setInt(3, adrId.toInt())
            st.setString(4, kind)
            st.executeUpdate()
        }
    }
}

/** The pushed-once marker, the last revision Toadie acknowledged and the stored revision of an ADR, straight from the table. */
data class RawRule(val activatedAt: Long?, val deliveredRevision: Long?, val revision: Long, val deleted: Boolean)

fun rawRule(adrId: UInt): RawRule = PostgresTestSupport.connect().use { c ->
    c.prepareStatement("SELECT rule_activated_at, rule_delivered_revision, revision, marked_as_deleted FROM adrs WHERE id = ?").use { st ->
        st.setInt(1, adrId.toInt())
        st.executeQuery().use { rs ->
            check(rs.next()) { "no ADR $adrId" }
            RawRule(
                rs.getLong(1).takeUnless { rs.wasNull() }, rs.getLong(2).takeUnless { rs.wasNull() }, rs.getLong(3), rs.getBoolean(4),
            )
        }
    }
}

/** Forces the marker of an ADR (a state a test starts from: pushed once, or never). */
fun forceRuleActivated(adrId: UInt, at: Long?) {
    PostgresTestSupport.connect().use { c ->
        c.prepareStatement("UPDATE adrs SET rule_activated_at = ? WHERE id = ?").use { st ->
            if (at == null) st.setNull(1, java.sql.Types.BIGINT) else st.setLong(1, at)
            st.setInt(2, adrId.toInt())
            st.executeUpdate()
        }
    }
}

/** A complete ADR with [scope] and an automated enforcement, taken to `ACTIVE` through the real lifecycle (the fake answers the gate). */
suspend fun AdrCast.activeRule(scope: String = SCOPE): AdrResponse {
    val adr = raise(complete = true)
    driver.client.saveEnforcement(adr.id, enforcementRequest(scopeQuery = scope))
    activate(adr)
    return driver.client.getAdr(adr.id)
}

/** The rule pushes the fake saw (`PUT .../rules/{key}`), their bodies parsed (the waiver sets are [waiverPushes]). */
fun FakeToadie.pushes(): List<JsonObject> =
    requests.filter { it.method == "PUT" && "/rules/" in it.path && !it.path.endsWith("/waivers") }
        .map { Json.parseToJsonElement(it.body).jsonObject }

/** The waiver sets the fake saw (`PUT .../rules/{key}/waivers`), as (the rule key in the path, the body parsed). */
fun FakeToadie.waiverPushes(): List<Pair<String, JsonObject>> =
    requests.filter { it.method == "PUT" && it.path.endsWith("/waivers") }
        .map { it.path.removeSuffix("/waivers").substringAfterLast('/') to Json.parseToJsonElement(it.body).jsonObject }

fun JsonObject.revision(): Long = getValue("revision").jsonPrimitive.content.toLong()

fun JsonObject.adrId(): Long = getValue("adrId").jsonPrimitive.content.toLong()

/**
 * The outbox sweep as the boot builds it, over the booted app's own source, client and cache callback, with a clock the test moves
 * ([now]; it starts ten minutes ahead of the wall clock so every row the app enqueued is due) and a fixed jitter of 1.0, so a delay is
 * exact. [delivered] collects the ADR ids the cache callback was called with.
 */
internal class SweepRig(
    app: Application,
    client: ToadieClient? = null,
    deliveredTo: ((Long) -> Unit)? = null,
    source: RuleSource? = null,
    waivers: WaiverSource? = null,
    outboxDatabase: R2dbcDatabase? = null,
) {
    var now: Long = System.currentTimeMillis() + TEN_MINUTES
    val delivered = CopyOnWriteArrayList<Long>()
    val stats = OutboundStats()
    val outbox = ToadieOutbox(outboxDatabase ?: sharedDatabaseForTests())
    val sweep = ToadieSweep(
        outbox = outbox,
        client = client ?: app.attributes[ToadieClientKey],
        source = source ?: app.attributes[RuleSourceKey],
        waivers = waivers ?: app.attributes[WaiverSourceKey],
        appUrl = "https://localhost:8090",
        stats = stats,
        onDelivered = { id ->
            delivered += id
            (deliveredTo ?: app.attributes[RuleDeliveredKey])(id)
        },
        clock = { now },
        random = { 0.5 },
    )

    private companion object {
        const val TEN_MINUTES = 600_000L
    }
}

internal fun ApplicationTestBuilder.sweepRig(
    client: ToadieClient? = null,
    source: RuleSource? = null,
    waivers: WaiverSource? = null,
): SweepRig = SweepRig(application, client, source = source, waivers = waivers)

/**
 * Owes the rule (or, with [kind] `WAIVERS`, the waiver set) of [adrId] straight in the table (a row the API would not write: a resync's,
 * or one for an ADR a test closed first).
 */
fun forceEnqueue(adrId: UInt, resync: Boolean = false, nextAttemptAt: Long = 0, kind: String = "RULE") {
    PostgresTestSupport.connect().use { c ->
        c.prepareStatement(
            "INSERT INTO toadie_outbox (adr_id, kind, enqueued_at, next_attempt_at, resync) VALUES (?, ?, 1, ?, ?) " +
                "ON CONFLICT (adr_id, kind) DO NOTHING",
        ).use { st ->
            st.setInt(1, adrId.toInt())
            st.setString(2, kind)
            st.setLong(3, nextAttemptAt)
            st.setBoolean(4, resync)
            st.executeUpdate()
        }
    }
}

/**
 * A client that answers every rule push from [answer], every waivers push from [waiversAnswer] (`{key, revision, applied}` echoing the
 * set it was sent unless the test says otherwise) and every other call as disabled: a Toadie that does what the test says.
 */
internal class StubToadie(
    private val waiversAnswer: (String, WaiverSetDocument) -> ToadieResult<WaiversResponse> = { key, set ->
        ToadieResult.Ok(WaiversResponse(key, set.revision, applied = true))
    },
    private val answer: (RuleDocument) -> ToadieResult<RuleResponse>,
) : ToadieClient {
    val pushed = CopyOnWriteArrayList<RuleDocument>()

    /** The waiver sets pushed, each with the rule key it went under. */
    val pushedWaivers = CopyOnWriteArrayList<Pair<String, WaiverSetDocument>>()

    override suspend fun putWaivers(key: String, document: WaiverSetDocument, priority: ToadiePriority): ToadieResult<WaiversResponse> {
        pushedWaivers += key to document
        return waiversAnswer(key, document)
    }

    override suspend fun putRule(document: RuleDocument, priority: ToadiePriority): ToadieResult<RuleResponse> {
        pushed += document
        return answer(document)
    }

    override suspend fun preview(query: String, sampleSize: Int, priority: ToadiePriority) = DisabledToadieClient.preview(query, sampleSize)

    override suspend fun getSummary(key: String, priority: ToadiePriority) = DisabledToadieClient.getSummary(key)

    override suspend fun getRecords(key: String, status: String?, team: String?, page: Int, pageSize: Int, priority: ToadiePriority) =
        DisabledToadieClient.getRecords(key, status, team, page, pageSize)
}

/** Waits (no sleeps of a guessed length) until the fake has recorded [count] rule pushes: the call under test is on the wire. */
suspend fun FakeToadie.awaitPushes(count: Int) {
    kotlinx.coroutines.withTimeout(AWAIT_MILLIS) { while (pushes().size < count) kotlinx.coroutines.delay(POLL_MILLIS) }
}

private const val AWAIT_MILLIS = 20_000L
private const val POLL_MILLIS = 5L
