package ch.nokillswit

import ch.nokillswit.adrs.AdrResponse
import ch.nokillswit.adrs.WaiverResponse
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The 6.5 waivers of one pushed set, in order (`waivers` of the body the fake saw). */
fun JsonObject.waivers(): List<JsonObject> = (getValue("waivers") as JsonArray).map { it.jsonObject }

fun JsonObject.waiverIds(): List<Long> = waivers().map { it.getValue("waiverId").jsonPrimitive.content.toLong() }

/** The text of a JSON string member (a quoted value read back without its quotes). */
fun JsonObject.text(name: String): String = getValue(name).jsonPrimitive.content

/** One waiver, requested by a stranger and APPROVED by the Approver for [days] more days: the set Toadie is owed grows by it. */
suspend fun AdrCast.approvedWaiver(
    adrId: UInt,
    asset: String,
    days: Long = 10,
    reason: String = "Replaced by billing-v2 in Q2",
): WaiverResponse {
    val requested = stranger.client.requestWaiverOk(adrId, waiverRequest(asset, reason = reason))
    return approver.client.approveWaiver(adrId, requested.id, waiverDay(days)).waiverOk()
}

/** An ACTIVE ADR with a scope whose rule Toadie ACKNOWLEDGED through [rig] (the rows of the shared outbox must have been cleared first). */
internal suspend fun AdrCast.deliveredRule(rig: SweepRig): AdrResponse {
    val adr = activeRule()
    val tick = rig.sweep.tick()
    check(tick.delivered >= 1 && rawRule(adr.id).deliveredRevision != null) { "the rule was not delivered: $tick" }
    return adr
}

/** Removes ADR [adrId]'s outbox row of [kind] (a state a test starts from: the rule's row gone, the set's still owed). */
fun dropOutbox(adrId: UInt, kind: String) {
    PostgresTestSupport.connect().use { c ->
        c.prepareStatement("DELETE FROM toadie_outbox WHERE adr_id = ? AND kind = ?").use { st ->
            st.setInt(1, adrId.toInt())
            st.setString(2, kind)
            st.executeUpdate()
        }
    }
}

/** Sets the stored failure code of an ADR's outbox row of [kind] (what a past failure left behind). */
fun forceOutboxError(adrId: UInt, kind: String, code: String?) {
    PostgresTestSupport.connect().use { c ->
        c.prepareStatement("UPDATE toadie_outbox SET last_error = ? WHERE adr_id = ? AND kind = ?").use { st ->
            st.setString(1, code)
            st.setInt(2, adrId.toInt())
            st.setString(3, kind)
            st.executeUpdate()
        }
    }
}

/** Sets the stored waiver-set revision of an ADR (a state a test starts from). */
fun forceWaiverRevision(adrId: UInt, revision: Long) {
    PostgresTestSupport.connect().use { c ->
        c.prepareStatement("UPDATE adrs SET waiver_revision = ? WHERE id = ?").use { st ->
            st.setLong(1, revision)
            st.setInt(2, adrId.toInt())
            st.executeUpdate()
        }
    }
}

/** Overwrites a waiver's stored reason (the way to plant a value the API would never have stored). */
fun forceWaiverReason(id: UInt, reason: String) {
    PostgresTestSupport.connect().use { c ->
        c.prepareStatement("UPDATE adr_waivers SET reason = ? WHERE id = ?").use { st ->
            st.setString(1, reason)
            st.setLong(2, id.toLong())
            st.executeUpdate()
        }
    }
}

/** Renames a user (the approver's display name is what the set carries as `approvedBy`). */
fun forceUserName(id: UInt, name: String) {
    PostgresTestSupport.connect().use { c ->
        c.prepareStatement("UPDATE users SET name = ? WHERE id = ?").use { st ->
            st.setString(1, name)
            st.setLong(2, id.toLong())
            st.executeUpdate()
        }
    }
}

/** [count] approved waivers of [adrId] with a reason of 2000 three-byte letters each: 6 MB of text, over the 4 MiB body bound. */
fun seedWideWaivers(adrId: UInt, count: Int, decidedBy: UInt, until: String) {
    PostgresTestSupport.connect().use { c ->
        val sql = """
            INSERT INTO adr_waivers (adr_id, blueprint, identifier, entity_key, reason, requested_until, state, requested_by, requested_at,
                                     decided_by, decided_at, until)
            SELECT ?, 'service', 'wide-' || g, 'service wide-' || g, repeat(chr(8364), 2000), ?, 'APPROVED', ?, 1, ?, 1, ?
            FROM generate_series(1, ?) g
        """.trimIndent()
        c.prepareStatement(sql).use { st ->
            st.setInt(1, adrId.toInt())
            st.setString(2, until)
            st.setLong(3, decidedBy.toLong())
            st.setLong(4, decidedBy.toLong())
            st.setString(5, until)
            st.setInt(6, count)
            st.executeUpdate()
        }
    }
}

/** Sets (or clears, with null) the last rule revision Toadie acknowledged for an ADR: a set waits for its rule while it is null. */
fun forceRuleDeliveredRevision(adrId: UInt, revision: Long?) {
    PostgresTestSupport.connect().use { c ->
        c.prepareStatement("UPDATE adrs SET rule_delivered_revision = ? WHERE id = ?").use { st ->
            if (revision == null) st.setNull(1, java.sql.Types.BIGINT) else st.setLong(1, revision)
            st.setInt(2, adrId.toInt())
            st.executeUpdate()
        }
    }
}
