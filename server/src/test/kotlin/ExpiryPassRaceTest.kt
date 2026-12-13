package ch.nokillswit

import ch.nokillswit.adrs.AdrEventService
import ch.nokillswit.adrs.AdrEventServiceKey
import ch.nokillswit.adrs.AdrEventType
import ch.nokillswit.adrs.AdrExpirySweep
import ch.nokillswit.adrs.AdrResponse
import ch.nokillswit.adrs.AdrStatus
import ch.nokillswit.adrs.AdrWaiverExpiry
import ch.nokillswit.adrs.WaiverResponse
import ch.nokillswit.adrs.WaiverState
import ch.nokillswit.notifications.ExpiryReminders
import ch.nokillswit.notifications.NotificationType
import ch.nokillswit.notifications.WaiverReminders
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.sql.Connection
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

/**
 * Two replicas of every periodic pass over the SAME due row (checkup C-TEST-3): the ADR expiry sweep, the waiver expiry, the expiry
 * reminder and the waiver reminder each promise "safe on several replicas: the candidate scan is only a filter, each ADR is re-read
 * under its row lock". The re-check only runs when a second pass has already read the candidate when the first one commits, so the
 * race is staged, not hoped for: another transaction holds the ADR's row, two passes are started, the test waits until BOTH are queued
 * in a lock wait (a pass takes a lock only for a candidate it has read, so both have), and only then releases the row. The pass that
 * gets the row does the work; the one behind it must find nothing left and write nothing, and the passes' own counts say so (the
 * clocks sit decades from every other test's dates, so the shared database holds no other due row: the counts are exact).
 * The same stage with the ADR changed under the held lock (its date moved out, its status ended) pins the re-check of the facts the
 * scan had seen.
 */
class ExpiryPassRaceTest {
    /** A second connection holding the ADR's row, releasing it on [commit] after the writes it was asked to make. */
    private class OpenTransaction : AutoCloseable {
        private val connection: Connection = PostgresTestSupport.connect().also { it.autoCommit = false }

        fun execute(sql: String) = connection.createStatement().use { it.execute(sql) }

        fun commit() = connection.commit()

        override fun close() {
            // Best-effort: the rollback of a connection that is already gone is not worth masking the test's own failure.
            val _ = runCatching { connection.rollback() }
            connection.close()
        }
    }

    /**
     * Starts two copies of [pass] while another transaction holds [adrId]'s row, waits until both are queued behind it (one on the row,
     * the other behind it on the Approver's budget row), runs [underLock] (a change the passes must re-check) and releases the row.
     * Answers what each pass returned.
     */
    private suspend fun <T> racing(adrId: UInt, underLock: String? = null, pass: suspend () -> T): List<T> =
        OpenTransaction().use { holder ->
            holder.execute("SELECT id FROM adrs WHERE id = $adrId FOR NO KEY UPDATE")
            coroutineScope {
                val passes = List(2) { async(Dispatchers.Default) { pass() } }
                awaitLockWait("", sessions = 2)
                assertFalse(passes.any { it.isCompleted }, "both passes wait while another transaction holds the row")
                underLock?.let { holder.execute(it) }
                holder.commit()
                withContext(Dispatchers.Default) { withTimeout(20_000) { passes.awaitAll() } }
            }
        }

    private fun clockAt(day: LocalDate): Clock = Clock.fixed(day.atTime(9, 0).toInstant(ZoneOffset.UTC), ZoneOffset.UTC)

    // The ADR sweep and the waiver expiry judge "before today": a clock in 1990 and dates in 1989 are due for no other test.
    private val sweepDay = LocalDate.of(1990, 1, 1)
    private val lapsed = "1989-12-31"

    // The reminders judge "within N days from today": a window in 2101, past every other test's (2100 and the real calendar).
    private val remindDay = LocalDate.of(2101, 3, 1)

    private fun sweep() = AdrExpirySweep(
        sharedDatabaseForTests(), AdrEventService(sharedDatabaseForTests(), newNotificationService()), clockAt(sweepDay),
    )

    private fun expiryReminders() = ExpiryReminders(sharedDatabaseForTests(), newNotificationService(), 14, clockAt(remindDay))

    private suspend fun AdrCast.activeAdr(expiresOn: String): AdrResponse {
        val adr = raise(complete = true)
        activate(adr)
        forceAdrExpiry(adr.id, expiresOn)
        return adr
    }

    /** A booted app with the Toadie integration on (a waiver needs it), a cast and an ACTIVE ADR with a scope. */
    private fun scene(block: suspend ApplicationTestBuilder.(AdrCast, AdrResponse) -> Unit) = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            block(cast, cast.activeScoped())
        }
    }

    /** An approved waiver of [asset] by the stranger whose last day is forced to [until] (the API takes a real day only). */
    private suspend fun AdrCast.inForce(adrId: UInt, asset: String, until: String): WaiverResponse {
        val asked = stranger.client.requestWaiverOk(adrId, waiverRequest(asset))
        val approved = approver.client.approveWaiver(adrId, asked.id, waiverDay(10)).waiverOk()
        execRaw("UPDATE adr_waivers SET \"until\" = '$until' WHERE id = ${approved.id}")
        return approved
    }

    private fun LogCapture.count(message: String, adrId: UInt) =
        events.count { it.message == message && it.hasKeyValue("adrId", adrId.toLong()) }

    @Test
    fun `two ADR sweeps over one lapsed ADR expire it once - one event, one revision, one notice each, one audit line`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.activeAdr(lapsed)
        val before = cast.stranger.client.getAdr(adr.id)
        withAuditCapture { capture ->
            val moved = racing(adr.id) { sweep().sweep(sweepDay) }
            assertEquals(listOf(0, 1), moved.sorted(), "one sweep expired it, the other found it already moved")
            assertNotNull(capture.awaitEvent { it.message == "adr.expired" && it.hasKeyValue("adrId", adr.id.toLong()) })
            assertEquals(1, capture.count("adr.expired", adr.id))
        }
        val after = cast.stranger.client.getAdr(adr.id)
        assertEquals(AdrStatus.EXPIRED, after.status)
        assertEquals(before.revision + 1, after.revision, "one bump")
        assertEquals(1, cast.stranger.client.adrEvents(adr.id).items.count { it.type == AdrEventType.EXPIRED })
        for (who in listOf(cast.driver, cast.approver, cast.contributor, cast.informed)) {
            assertEquals(1, who.client.noticesOf(NotificationType.ADR_EXPIRED, adr.id).size, "one notice each")
        }
    }

    @Test
    fun `two ADR sweeps over an ADR whose date was moved out while they queued expire nothing`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.activeAdr(lapsed)
        val before = cast.stranger.client.getAdr(adr.id)
        val moved = racing(adr.id, "UPDATE adrs SET expires_on = '2100-01-01' WHERE id = ${adr.id}") { sweep().sweep(sweepDay) }
        assertEquals(listOf(0, 0), moved)
        val after = cast.stranger.client.getAdr(adr.id)
        assertEquals(AdrStatus.ACTIVE, after.status, "the date the scan saw is not the date under the lock")
        assertEquals(before.revision, after.revision)
        assertEquals(0, cast.stranger.client.adrEvents(adr.id).items.count { it.type == AdrEventType.EXPIRED })
    }

    @Test
    fun `two ADR sweeps over an ADR that ended while they queued expire nothing`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.activeAdr(lapsed)
        val moved = racing(adr.id, "UPDATE adrs SET status = 'WITHDRAWN' WHERE id = ${adr.id}") { sweep().sweep(sweepDay) }
        assertEquals(listOf(0, 0), moved)
        assertEquals("WITHDRAWN", rawAdrStatus(adr.id))
        assertEquals(0, cast.stranger.client.adrEvents(adr.id).items.count { it.type == AdrEventType.EXPIRED })
        assertEquals(emptyList(), cast.driver.client.noticesOf(NotificationType.ADR_EXPIRED, adr.id))
    }

    @Test
    fun `two expiry reminders over one ADR in the window remind once - one notice each to the Driver and the Approver`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val day = remindDay.plusDays(5).toString()
        val adr = cast.activeAdr(day)
        withAuditCapture { capture ->
            val reminded = racing(adr.id) { expiryReminders().run() }
            assertEquals(listOf(0, 1), reminded.sorted(), "one reminded, the other's marker upsert changed nothing")
            assertNotNull(capture.awaitEvent { it.message == "adr.expiry_reminded" && it.hasKeyValue("adrId", adr.id.toLong()) })
            assertEquals(1, capture.count("adr.expiry_reminded", adr.id))
        }
        for (who in listOf(cast.driver, cast.approver)) {
            assertEquals(listOf(day), who.client.noticesOf(NotificationType.EXPIRY_REMINDER, adr.id).map { it.detail })
        }
        assertEquals(1, rawNotices(cast.driver.id).count { it.type == "EXPIRY_REMINDER" && it.adrId == adr.id }, "one stored row too")
    }

    @Test
    fun `two expiry reminders over an ADR that ended while they queued remind nobody`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.activeAdr(remindDay.plusDays(5).toString())
        val reminded = racing(adr.id, "UPDATE adrs SET status = 'CANCELLED' WHERE id = ${adr.id}") { expiryReminders().run() }
        assertEquals(listOf(0, 0), reminded)
        for (who in listOf(cast.driver, cast.approver)) {
            assertEquals(emptyList(), who.client.noticesOf(NotificationType.EXPIRY_REMINDER, adr.id))
        }
    }

    @Test
    fun `two waiver expiries over one lapsed approval expire it once - one event, one bump, one push`() = scene { cast, adr ->
        val waiver = cast.inForce(adr.id, "lapsing", lapsed)
        val revision = rawWaiverRevision(adr.id)
        val generation = waiversOutbox(adr.id)?.generation
        val events = application.attributes[AdrEventServiceKey]
        withAuditCapture { capture ->
            val expired = racing(adr.id) { AdrWaiverExpiry(sharedDatabaseForTests(), events, clockAt(sweepDay)).sweep(sweepDay) }
            assertEquals(listOf(0, 1), expired.sorted(), "one pass expired it, the other found nothing lapsed under the lock")
            assertNotNull(capture.awaitEvent { it.message == "adr.waivers_expired" && it.hasKeyValue("adrId", adr.id.toLong()) })
            assertEquals(1, capture.count("adr.waivers_expired", adr.id))
        }
        assertEquals(WaiverState.EXPIRED.name, rawWaiverState(waiver.id))
        assertEquals(revision + 1, rawWaiverRevision(adr.id), "one bump of the set")
        assertEquals(generation?.plus(1), waiversOutbox(adr.id)?.generation, "one push owed")
        assertEquals(1, cast.driver.client.waiverEvents(adr.id).count { it.type == AdrEventType.WAIVER_EXPIRED })
        assertEquals(AdrStatus.ACTIVE, cast.stranger.client.getAdr(adr.id).status, "the ADR itself is not touched")
    }

    @Test
    fun `two waiver reminders over one waiver in the window remind its requester once`() = scene { cast, adr ->
        val day = remindDay.plusDays(5)
        cast.inForce(adr.id, "ending", day.toString())
        withAuditCapture { capture ->
            val reminded = racing(adr.id) {
                WaiverReminders(sharedDatabaseForTests(), newNotificationService(), 7, true, clockAt(remindDay)).run()
            }
            assertEquals(listOf(0, 1), reminded.sorted(), "one reminded the waiver, the other's due read is empty under the lock")
            assertNotNull(capture.awaitEvent { it.message == "adr.waiver_expiry_reminded" && it.hasKeyValue("adrId", adr.id.toLong()) })
            assertEquals(1, capture.count("adr.waiver_expiry_reminded", adr.id))
        }
        assertEquals(
            listOf(day.toString()),
            cast.stranger.client.noticesOf(NotificationType.WAIVER_EXPIRY_REMINDER, adr.id).map { it.detail },
            "one notice, not two",
        )
    }
}
