package ch.nokillswit

import ch.nokillswit.notifications.ConformanceReportsKey
import ch.nokillswit.notifications.ExpiryRemindersKey
import ch.nokillswit.notifications.NotificationSweep
import ch.nokillswit.notifications.NotificationSweepKey
import ch.nokillswit.notifications.WaiverRemindersKey
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The notification sweep (`NotificationSweep.kt`): the digest every tick, the reminders and the retention hourly, one failure never
// stops the next.
class NotificationSweepTest {

    @Test
    fun `the digest and the report run every tick, the reminders and the purge once an hour and on the first tick`() = runBlocking {
        var now = 1_000_000_000L
        var digests = 0
        var reminders = 0
        var waiverReminders = 0
        var reports = 0
        val cutoffs = mutableListOf<Long>()
        val sweep = NotificationSweep(
            retentionMillis = 90 * 86_400_000L,
            clock = { now },
            purge = { cutoffs += it; 7 },
            digest = { digests++ },
            report = { reports++ },
            remind = { reminders++ },
            remindWaivers = { waiverReminders++ },
        )
        assertEquals(7, sweep.tick())
        assertEquals(1 to 1, digests to reminders)
        assertEquals(1, waiverReminders)
        assertEquals(1, reports)
        now += 60_000
        assertNull(sweep.tick(), "no housekeeping inside the hour")
        assertEquals(2 to 1, digests to reminders)
        assertEquals(1, waiverReminders, "the waiver reminders are hourly too")
        assertEquals(2, reports, "the report pass is not hourly: it has its own pacing")
        now += 3_600_000
        assertEquals(7, sweep.tick())
        assertEquals(3 to 2, digests to reminders)
        assertEquals(2, waiverReminders)
        assertEquals(3, reports)
        assertEquals(listOf(1_000_000_000L - 90 * 86_400_000L, now - 90 * 86_400_000L), cutoffs)
    }

    @Test
    fun `a failing digest, report or either reminder pass never stops the next, and a failing purge answers null`() = runBlocking {
        var purged = 0
        var reminded = 0
        var waiverReminded = 0
        val sweep = NotificationSweep(
            retentionMillis = 1,
            clock = { 5L },
            purge = { purged++; 0 },
            digest = { error("smtp down") },
            report = { error("toadie down") },
            remind = { reminded++; error("db down") },
            remindWaivers = { waiverReminded++; error("db down") },
        )
        assertEquals(0, sweep.tick())
        assertEquals(1, purged)
        assertEquals(1, reminded, "the reminders ran after the failed report")
        assertEquals(1, waiverReminded, "the waiver reminders ran after the failed reminders, and the purge after them")
        val failing = NotificationSweep(retentionMillis = 1, clock = { 5L }, purge = { error("db down") })
        assertNull(failing.tick())
    }

    @Test
    fun `the module boots with the sweep on, runs its first pass and publishes the handles`() = testApplication {
        configureApp("notifications.sweepEnabled" to "true", "notifications.sweepIntervalSeconds" to "3600")
        application { }
        startApplication()
        val first = withTimeout(30_000) { application.attributes[NotificationSweepKey].await() }
        assertNotNull(first)
        assertTrue(first >= 0)
        assertNotNull(application.attributes[ExpiryRemindersKey])
        // The integration is off in a test boot: the waiver reminder pass is built and does nothing.
        assertEquals(0, application.attributes[WaiverRemindersKey].run())
        // The integration is off in a test boot: the report pass is built and asks nothing.
        assertEquals(0, application.attributes[ConformanceReportsKey].run())
    }

    @Test
    fun `a malformed or out-of-range notification setting refuses to start, naming the key`() {
        for ((key, values) in listOf(
            "notifications.retentionDays" to listOf("0", "3651", "abc"),
            "notifications.sweepIntervalSeconds" to listOf("9", "3601", "abc"),
            "notifications.email.delaySeconds" to listOf("-1", "86401", "abc"),
            "notifications.email.minIntervalSeconds" to listOf("-1", "86401"),
            "notifications.email.maxPerRun" to listOf("0", "1001"),
            "adrs.expiry.reminderDays" to listOf("-1", "366", "abc"),
            "adrs.waivers.reminderDays" to listOf("-1", "366", "abc"),
            "notifications.conformanceReport.intervalSeconds" to listOf("-1", "1", "59", "2592001", "abc"),
            "notifications.sweepEnabled" to listOf("maybe"),
        )) {
            for (value in values) {
                testApplication {
                    configureApp(key to value)
                    assertStartupFails(key) { startApplication() }
                }
            }
        }
    }

    @Test
    fun `a delay or spacing that with one tick reaches a day is refused - nothing older than a day is mailed`() = testApplication {
        configureApp("notifications.email.delaySeconds" to "86000", "notifications.sweepIntervalSeconds" to "600")
        assertStartupFails("must be under 86400 seconds") { startApplication() }
    }

    @Test
    fun `a conformance report interval of zero, a minute, a week and thirty days is accepted`() {
        for (value in listOf("0", "60", "604800", "2592000")) {
            testApplication {
                configureApp("notifications.conformanceReport.intervalSeconds" to value)
                startApplication()
            }
        }
    }

    @Test
    fun `reminderDays zero is accepted - the pass is off`() = testApplication {
        configureApp("adrs.expiry.reminderDays" to "0")
        startApplication()
    }

    @Test
    fun `the waiver reminderDays defaults to 7 and takes 0 and 365`() {
        for (value in listOf("0", "365")) {
            testApplication {
                configureApp("adrs.waivers.reminderDays" to value)
                startApplication()
            }
        }
        testApplication {
            configureApp()
            startApplication()
            assertEquals("7", application.environment.config.property("adrs.waivers.reminderDays").getString())
        }
    }
}
