package ch.nokillswit

import ch.nokillswit.adrs.AdrResponse
import ch.nokillswit.adrs.AdrStatus
import ch.nokillswit.adrs.WaiverResponse
import ch.nokillswit.adrs.WaiverState
import ch.nokillswit.infra.time.MILLIS_PER_DAY
import ch.nokillswit.notifications.NotificationType
import ch.nokillswit.notifications.REMINDER_BATCH
import ch.nokillswit.notifications.WaiverReminders
import io.ktor.client.request.delete
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The waiver expiry reminder (`notifications/WaiverReminders.kt`, `adr-model.md` "Notifications", 1.8.0): a waiver in force whose last
 * exempt day falls within `reminderDays` tells its requester alone, once per waiver and day; an extension re-arms it (at most once a UTC
 * day). Built with a pinned clock far from the other tests' dates: a waiver is approved through the API (a real day) and its `until` is
 * then moved into the window with a raw update, the way `ExpiryRemindersTest` forces an ADR's date. The mail budget's side
 * (the Approver is charged, the reservation comes first) is `NotificationEmailBudgetTest`.
 */
class WaiverRemindersTest {
    private val today = LocalDate.of(2100, 3, 1)
    private val type = NotificationType.WAIVER_EXPIRY_REMINDER

    private fun clockAt(day: LocalDate, hour: Int = 9, minute: Int = 0, second: Int = 0) =
        Clock.fixed(day.atTime(hour, minute, second).toInstant(ZoneOffset.UTC), ZoneOffset.UTC)

    private fun remindersAt(day: LocalDate, days: Int = 7, integration: Boolean = true, clock: Clock = clockAt(day)) =
        WaiverReminders(sharedDatabaseForTests(), newNotificationService(), days, integration, clock)

    /** A booted app with the Toadie integration on (a waiver needs it), a cast and an ACTIVE ADR with a scope. */
    private fun scene(block: suspend ApplicationTestBuilder.(AdrCast, AdrResponse) -> Unit) = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            block(cast, cast.activeScoped())
        }
    }

    /** An approved waiver of [asset] by [by] (the stranger unless given); its last day is forced to [until] (the API takes a real day). */
    private suspend fun AdrCast.inForce(
        adrId: UInt,
        asset: String,
        until: LocalDate,
        by: AdrActor = stranger,
        decider: AdrActor = approver,
    ): WaiverResponse {
        val asked = by.client.requestWaiverOk(adrId, waiverRequest(asset))
        val approved = decider.client.approveWaiver(adrId, asked.id, waiverDay(10)).waiverOk()
        execRaw("UPDATE adr_waivers SET \"until\" = '$until' WHERE id = ${approved.id}")
        return approved
    }

    /** The waivers [capture] holds audit lines for on [adrId], summed (the pass's own total is global: other tests' leftovers count). */
    private suspend fun auditedCount(capture: LogCapture, adrId: UInt, atLeast: Int): Int {
        fun sum() = capture.events.filter { it.message == "adr.waiver_expiry_reminded" && it.hasKeyValue("adrId", adrId.toLong()) }
            .sumOf { event -> event.keyValuePairs.orEmpty().single { it.key == "count" }.value as Int }
        repeat(100) {
            if (sum() >= atLeast) return sum()
            kotlinx.coroutines.delay(50)
        }
        return sum()
    }

    /** What the account's mail budget has admitted today (the share of the day's row a test measures by its delta). */
    private fun admittedToday(actor: UInt): Int = PostgresTestSupport.connect().use { connection ->
        connection.prepareStatement("SELECT admitted FROM notification_email_budget WHERE actor_id = ? AND day = ?").use { statement ->
            statement.setLong(1, actor.toLong())
            statement.setInt(2, (System.currentTimeMillis() / MILLIS_PER_DAY).toInt())
            statement.executeQuery().use { rows -> if (rows.next()) rows.getInt(1) else 0 }
        }
    }

    private fun millis(day: LocalDate) = day.atTime(12, 0).toInstant(ZoneOffset.UTC).toEpochMilli()

    /** The notices of [type] a person holds, by the day they name, oldest first. */
    private suspend fun AdrActor.days(adrId: UInt? = null) = client.noticesOf(type, adrId).map { it.detail }.sortedBy { it }

    private fun markerUntil(waiverId: UInt): String? = PostgresTestSupport.connect().use { connection ->
        connection.prepareStatement("SELECT until FROM adr_waiver_reminders WHERE waiver_id = ?").use { statement ->
            statement.setInt(1, waiverId.toInt())
            statement.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        }
    }

    @Test
    fun `the requester alone is reminded, once, by the system, and the audit counts the waivers and the notices`() = scene { cast, adr ->
        val waiver = cast.inForce(adr.id, "alone", today.plusDays(5))
        withAuditCapture { capture ->
            assertTrue(remindersAt(today).run() >= 1)
            val audit = capture.awaitEvent { it.message == "adr.waiver_expiry_reminded" && it.hasKeyValue("adrId", adr.id.toLong()) }
            assertNotNull(audit)
            assertTrue(audit.hasKeyValue("count", 1) && audit.hasKeyValue("recipients", 1), "one waiver, one notice")
            assertTrue(audit.keyValuePairs.orEmpty().any { it.key == "number" }, "the ADR's number is audited")
            assertTrue(audit.keyValuePairs.orEmpty().none { it.key == "byUserId" || it.key == "waiverId" }, "the system acts; ids only")
        }
        val notice = cast.stranger.client.noticesOf(type, adr.id).single()
        assertEquals(today.plusDays(5).toString(), notice.detail, "the detail is the last exempt day")
        assertNull(notice.actorId, "a system notice")
        for (who in listOf(cast.driver, cast.approver, cast.contributor, cast.informed, cast.admin)) {
            assertEquals(emptyList(), who.client.noticesOf(type, adr.id), "only the requester: the decider and the leads are not told")
        }
        assertEquals(today.plusDays(5).toString(), markerUntil(waiver.id), "the marker holds the day reminded for")
        remindersAt(today).run()
        remindersAt(today.plusDays(3)).run()
        assertEquals(1, cast.stranger.client.noticesOf(type, adr.id).size, "once per waiver and day")
    }

    @Test
    fun `only the window counts - today to reminderDays ahead inclusive, in UTC`() = scene { cast, adr ->
        cast.inForce(adr.id, "lapsed", today.minusDays(1))
        cast.inForce(adr.id, "first-day", today)
        cast.inForce(adr.id, "last-day", today.plusDays(7))
        cast.inForce(adr.id, "beyond", today.plusDays(8))
        // The last second of the day: the window is still [today, today + 7].
        remindersAt(today, clock = clockAt(today, 23, 59, 59)).run()
        assertEquals(listOf(today.toString(), today.plusDays(7).toString()), cast.stranger.days(adr.id))
        // The first second of the next UTC day: the window moved, the day that passed is behind it.
        remindersAt(today, clock = clockAt(today.plusDays(1), 0, 0, 0)).run()
        assertEquals(
            listOf(today.toString(), today.plusDays(7).toString(), today.plusDays(8).toString()), cast.stranger.days(adr.id),
            "the next day the 8th is within 7",
        )
        assertEquals(0, remindersAt(today.plusDays(1), days = 0).run(), "0 is off")
    }

    @Test
    fun `reminderDays zero and an integration that is off make the pass do nothing`() = scene { cast, adr ->
        val waiver = cast.inForce(adr.id, "quiet", today.plusDays(2))
        assertEquals(0, remindersAt(today, days = 0).run())
        assertEquals(0, remindersAt(today, integration = false).run())
        assertEquals(emptyList(), cast.stranger.client.noticesOf(type, adr.id))
        assertNull(markerUntil(waiver.id), "nothing was stamped")
        assertTrue(remindersAt(today).run() >= 1, "and the same pass with both on does remind")
        assertEquals(1, cast.stranger.client.noticesOf(type, adr.id).size)
    }

    @Test
    fun `an ADR that ends on or before the waiver's day is not reminded about it, one that ends after is`() = scene { cast, first ->
        val second = cast.activeScoped()
        val sameDay = cast.inForce(first.id, "ends-first", today.plusDays(5))
        val before = cast.inForce(second.id, "ends-after", today.plusDays(5))
        forceAdrExpiry(first.id, today.plusDays(5).toString())
        forceAdrExpiry(second.id, today.plusDays(6).toString())
        remindersAt(today).run()
        assertEquals(emptyList(), cast.stranger.client.noticesOf(type, first.id), "the ADR's last day is the waiver's: its notices tell")
        assertNull(markerUntil(sameDay.id))
        assertEquals(1, cast.stranger.client.noticesOf(type, second.id).size, "the waiver ends a day before its ADR")
        assertNotNull(markerUntil(before.id))
        forceAdrExpiry(first.id, today.plusDays(4).toString())
        remindersAt(today).run()
        assertEquals(emptyList(), cast.stranger.client.noticesOf(type, first.id), "an ADR ending before the waiver's day, either")
    }

    @Test
    fun `a day granted inside the window is skipped, a day granted before it - or extended before it - is reminded`() = scene { cast, adr ->
        val approver = cast.approver.id
        suspend fun grant(waiver: WaiverResponse, decided: LocalDate?, extended: LocalDate? = null) = execRaw(
            "UPDATE adr_waivers SET decided_at = ${decided?.let(::millis) ?: 1}, " +
                "extended_by = ${if (extended == null) "NULL" else approver}, extended_at = ${extended?.let(::millis) ?: "NULL"} " +
                "WHERE id = ${waiver.id}",
        )
        // Granted on the day D-2, 7 days of window: the 5th day was already inside it then (named by the approval's notice), the 6th not.
        grant(cast.inForce(adr.id, "edge-in", today.plusDays(5)), today.minusDays(2))
        grant(cast.inForce(adr.id, "edge-out", today.plusDays(6)), today.minusDays(2))
        // An extension granted today to a day inside the window: its own notice named it. One granted a day earlier, to the 7th, did not.
        grant(cast.inForce(adr.id, "extended-in", today.plusDays(7), by = cast.contributor), null, extended = today)
        grant(cast.inForce(adr.id, "extended-out", today.plusDays(7)), null, extended = today.minusDays(1))
        remindersAt(today).run()
        assertEquals(listOf(today.plusDays(6).toString(), today.plusDays(7).toString()), cast.stranger.days(adr.id))
        assertEquals(emptyList(), cast.contributor.days(adr.id), "the grant itself is the notice")
    }

    @Test
    fun `a requester whose account was deleted is told nothing, and the others still are`() = scene { cast, adr ->
        val gone = cast.inForce(adr.id, "gone", today.plusDays(3))
        cast.inForce(adr.id, "kept", today.plusDays(3), by = cast.contributor)
        TestUsers.softDelete(cast.stranger.id)
        remindersAt(today).run()
        assertEquals(emptyList(), rawNotices(cast.stranger.id).filter { it.type == type.name })
        assertNull(markerUntil(gone.id), "no marker either: nobody was owed")
        assertEquals(1, cast.contributor.client.noticesOf(type, adr.id).size)
    }

    @Test
    fun `one notice per requester, ADR and day - three waivers ending together, one on another day`() = scene { cast, adr ->
        val together = listOf("one", "two", "three").map { cast.inForce(adr.id, it, today.plusDays(4)) }
        cast.inForce(adr.id, "later", today.plusDays(6))
        withAuditCapture { capture ->
            remindersAt(today).run()
            assertEquals(4, auditedCount(capture, adr.id, atLeast = 4), "this ADR's four waivers were reminded")
            val audit = capture.awaitEvent { it.message == "adr.waiver_expiry_reminded" && it.hasKeyValue("adrId", adr.id.toLong()) }
            assertNotNull(audit)
            assertTrue(audit.hasKeyValue("count", 4) && audit.hasKeyValue("recipients", 2), "four markers, two notices")
        }
        assertEquals(listOf(today.plusDays(4).toString(), today.plusDays(6).toString()), cast.stranger.days(adr.id))
        assertTrue(together.all { markerUntil(it.id) == today.plusDays(4).toString() })
        remindersAt(today).run()
        assertEquals(2, cast.stranger.client.noticesOf(type, adr.id).size, "nothing is left for the next pass")
    }

    @Test
    fun `an extension re-arms the reminder, at most once a UTC day, and the same day again does not`() = scene { cast, adr ->
        val waiver = cast.inForce(adr.id, "extended", today.plusDays(5))
        remindersAt(today).run()
        // Extended (through the API: the day moves on the same row) to a day beyond today's window: nothing yet.
        val newDay = today.plusDays(9)
        cast.approver.client.extendWaiver(adr.id, waiver.id, newDay.toString()).waiverOk()
        remindersAt(today).run()
        assertEquals(listOf(today.plusDays(5).toString()), cast.stranger.days(adr.id), "beyond the window: not yet")
        // In the window three days later, but the marker was stamped on this UTC day: re-armed at most once a day, so not yet.
        remindersAt(today.plusDays(3)).run()
        assertEquals(1, cast.stranger.client.noticesOf(type, adr.id).size, "re-armed at most once a UTC day")
        assertEquals(today.plusDays(5).toString(), markerUntil(waiver.id), "the marker keeps the day it was reminded for")
        // The next UTC day (the marker's stamp moved back a day): the new day is reminded, once.
        execRaw("UPDATE adr_waiver_reminders SET sent_at = sent_at - 86400000 WHERE waiver_id = ${waiver.id}")
        remindersAt(today.plusDays(3)).run()
        assertEquals(listOf(today.plusDays(5).toString(), newDay.toString()), cast.stranger.days(adr.id))
        assertEquals(newDay.toString(), markerUntil(waiver.id))
        remindersAt(today.plusDays(3)).run()
        remindersAt(today.plusDays(4)).run()
        assertEquals(2, cast.stranger.client.noticesOf(type, adr.id).size, "and not again for the same day")
    }

    @Test
    fun `nothing is made after a revoke or an expiry, for a request, or once the ADR ended or was deleted`() = scene { cast, adr ->
        val revoked = cast.inForce(adr.id, "revoked", today.plusDays(3))
        cast.approver.client.revokeWaiver(adr.id, revoked.id).waiverOk()
        val expired = cast.inForce(adr.id, "expired", today.plusDays(3))
        forceWaiverState(expired.id, WaiverState.EXPIRED, today.plusDays(3).toString(), cast.approver.id)
        cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("pending", requestedUntil = waiverDay(3)))
        val withdrawn = cast.activeScoped().also { cast.inForce(it.id, "withdrawn", today.plusDays(3)) }
        forceAdrStatus(withdrawn.id, AdrStatus.WITHDRAWN)
        val deleted = cast.activeScoped().also { cast.inForce(it.id, "deleted", today.plusDays(3)) }
        cast.admin.client.delete("/api/v1/adrs/${deleted.id}")
        val live = cast.activeScoped().also { cast.inForce(it.id, "live", today.plusDays(3)) }
        remindersAt(today).run()
        assertEquals(listOf(today.plusDays(3).toString()), cast.stranger.days(), "only the live ADR's approval in force")
        assertEquals(1, cast.stranger.client.noticesOf(type, live.id).size)
    }

    @Test
    fun `a recipient who switched the bell off is skipped, and the audit counts the notices really made`() = scene { cast, adr ->
        cast.inForce(adr.id, "switched-off", today.plusDays(3))
        execRaw(PREFS_INSERT + "(${cast.stranger.id}, 'WAIVER_EXPIRY_REMINDER', 'IN_APP')")
        withAuditCapture { capture ->
            remindersAt(today).run()
            val audit = capture.awaitEvent { it.message == "adr.waiver_expiry_reminded" && it.hasKeyValue("adrId", adr.id.toLong()) }
            assertNotNull(audit)
            assertTrue(audit.hasKeyValue("count", 1) && audit.hasKeyValue("recipients", 0), "the waiver was reminded, nobody was told")
        }
        assertEquals(emptyList(), rawNotices(cast.stranger.id).filter { it.type == type.name })
    }

    @Test
    fun `a requester who is also the ADR's Approver is still reminded, and the notice is charged to themselves`() = scene { cast, adr ->
        // An ADMIN decides (nobody approves their own request): the Approver filed it.
        cast.inForce(adr.id, "own", today.plusDays(3), by = cast.approver, decider = cast.admin)
        val before = admittedToday(cast.approver.id)
        remindersAt(today).run()
        val notice = cast.approver.client.noticesOf(type, adr.id).single()
        assertEquals(today.plusDays(3).toString(), notice.detail)
        assertNull(notice.actorId, "the system's")
        assertEquals(before + 1, admittedToday(cast.approver.id), "charged to the Approver, who is also the recipient")
    }

    @Test
    fun `one ADR failing is logged by class alone and does not stop the next`() = scene { cast, adr ->
        val other = cast.activeScoped()
        val doomed = cast.inForce(adr.id, "doomed", today.plusDays(2))
        cast.inForce(other.id, "fine", today.plusDays(4))
        val capture = LogCapture("ch.nokillswit.notifications.WaiverReminders")
        execRaw(
            "CREATE OR REPLACE FUNCTION fail_waiver_reminder() RETURNS trigger AS \$\$ BEGIN " +
                "IF NEW.until = '${today.plusDays(2)}' THEN RAISE EXCEPTION 'leaked-detail'; END IF; RETURN NEW; END \$\$ LANGUAGE plpgsql",
        )
        execRaw(
            "CREATE TRIGGER trg_fail_waiver_reminder BEFORE INSERT ON adr_waiver_reminders " +
                "FOR EACH ROW EXECUTE FUNCTION fail_waiver_reminder()",
        )
        try {
            remindersAt(today).run()
        } finally {
            execRaw("DROP TRIGGER IF EXISTS trg_fail_waiver_reminder ON adr_waiver_reminders")
            execRaw("DROP FUNCTION IF EXISTS fail_waiver_reminder()")
            // Retired: left approved it would stay due for every later pass of this JVM at the same pinned day.
            forceWaiverState(doomed.id, WaiverState.EXPIRED, today.plusDays(2).toString(), cast.approver.id)
            capture.detach()
        }
        assertEquals(emptyList(), cast.stranger.client.noticesOf(type, adr.id), "the failed ADR's transaction rolled back whole")
        assertEquals(1, cast.stranger.client.noticesOf(type, other.id).size, "the next ADR was still reminded")
        val warning = capture.events.single { "Could not remind about the waivers of ADR ${adr.id}" in it.formattedMessage }
        assertTrue("leaked-detail" !in warning.formattedMessage, "the class name only, never the database's text")
    }

    @Test
    fun `an ADR holding more than one batch is reminded in several transactions and the pass ends`() = scene { cast, adr ->
        seedApprovedWaivers(adr.id, REMINDER_BATCH + 1, cast.approver.id, today.plusDays(5).toString())
        withAuditCapture { capture ->
            remindersAt(today).run()
            assertEquals(REMINDER_BATCH + 1, auditedCount(capture, adr.id, atLeast = REMINDER_BATCH + 1))
            remindersAt(today).run()
            assertEquals(REMINDER_BATCH + 1, auditedCount(capture, adr.id, atLeast = 0), "every one is marked: no more")
        }
        assertEquals(2, rawNotices(cast.approver.id).count { it.type == type.name && it.adrId == adr.id }, "one notice per batch")
    }
}
