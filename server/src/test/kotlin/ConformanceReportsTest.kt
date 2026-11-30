package ch.nokillswit

import ch.nokillswit.adrs.AdrResponse
import ch.nokillswit.adrs.AdrStatus
import ch.nokillswit.adrs.ConformanceAnswer
import ch.nokillswit.adrs.ConformanceFailure
import ch.nokillswit.adrs.ConformanceGateway
import ch.nokillswit.notifications.ConformanceReports
import ch.nokillswit.notifications.NotificationType
import ch.nokillswit.notifications.REPORT_BATCH
import ch.nokillswit.notifications.reportPeriodStart
import io.ktor.server.testing.testApplication
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout

private const val HOUR = 3_600_000L
private const val MINUTE = 60_000L
private const val REPORT = "adr.conformance_reported"

/** The answers where nothing was sent (the client's one background slot, its own budget): they end the pass and pause nothing. */
private val LOCAL_ANSWERS = setOf(ConformanceFailure.BUSY, ConformanceFailure.LOCAL_LIMIT)

/**
 * The weekly conformance report (`notifications/ConformanceReports.kt`, V25): once per ADR per period, to the Driver and the Approver, by
 * the system, only when something is owed; Toadie not answering sends nothing and pauses the pass (a LOCAL answer, BUSY or
 * LOCAL_LIMIT, ends it without a pause); an answer about one rule alone holds that ADR back. The gateway is a recording fake and
 * the clock is a settable Monday of 2100, far from every other test's. The shared container holds other tests' delivered ADRs, so each
 * test parks them first ([parkOtherReports]) and asserts by its OWN ids.
 */
class ConformanceReportsTest {
    private fun reports(
        gateway: ConformanceGateway,
        intervalSeconds: Long = REPORT_WEEK_SECONDS,
        afterRead: suspend (UInt) -> Unit = {},
        clock: () -> Long,
    ) = ConformanceReports(sharedDatabaseForTests(), newNotificationService(), gateway, intervalSeconds, clock, afterRead)

    /** A complete ADR taken to ACTIVE whose rule Toadie holds. */
    private suspend fun AdrCast.deliveredAdr(): AdrResponse {
        val adr = raise()
        activate(adr)
        forceRuleDelivered(adr.id)
        return adr
    }

    /** The stored report notices of [userId] about [adrId] (the role and status notices of the ADR's own history are not these). */
    private suspend fun rawReports(userId: UInt, adrId: UInt) =
        rawNotices(userId).filter { it.adrId == adrId && it.type == "CONFORMANCE_REPORT" }

    private suspend fun AdrCast.reportsTo(who: AdrActor, adr: AdrResponse) =
        who.client.noticesOf(NotificationType.CONFORMANCE_REPORT, adr.id)

    @Test
    fun `the Driver and the Approver are told once a period, by the system, and nobody else`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.deliveredAdr()
        val now = REPORT_MONDAY + 9 * HOUR
        val toadie = answering(summaryOf(nonCompliant = 3, stale = 2))
        parkOtherReports(listOf(adr.id), now)
        val pass = reports(toadie) { now }
        withAuditCapture { capture ->
            assertEquals(1, pass.run())
            val audit = capture.awaitEvent { it.message == REPORT && it.hasKeyValue("adrId", adr.id.toLong()) }
            assertNotNull(audit)
            assertTrue(audit.hasKeyValue("number", adr.number) && audit.hasKeyValue("nonCompliant", 3) && audit.hasKeyValue("stale", 2))
            assertTrue(audit.hasKeyValue("recipients", 2))
            assertTrue(audit.keyValuePairs.orEmpty().none { it.key == "byUserId" }, "the system acts")
        }
        assertEquals(listOf(adr.key), toadie.asked)
        assertEquals(listOf(true), toadie.background, "nobody waits: the background priority")
        for (who in listOf(cast.driver, cast.approver)) {
            val notice = cast.reportsTo(who, adr).single()
            assertEquals("3,2", notice.detail)
            assertNull(notice.actorId)
        }
        for (who in listOf(cast.contributor, cast.informed, cast.stranger, cast.admin)) assertEquals(emptyList(), cast.reportsTo(who, adr))
        assertEquals(reportPeriodStart(now, REPORT_WEEK_SECONDS), reportMarker(adr.id)?.periodStart)
        assertEquals(REPORT_MONDAY, reportMarker(adr.id)?.periodStart)
        assertEquals(0L, reportMarker(adr.id)?.retryAt)
        assertEquals(0, pass.run(), "the same period again reads nothing")
        assertEquals(1, toadie.asked.size)
    }

    @Test
    fun `a period runs Monday to Monday - the next one reports again, the rest of the week does not`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.deliveredAdr()
        var now = REPORT_MONDAY + 2 * REPORT_DAY + 9 * HOUR
        val toadie = answering(summaryOf(1, 0))
        val pass = reports(toadie) { now }
        parkOtherReports(listOf(adr.id), now)
        assertEquals(1, pass.run())
        now = REPORT_MONDAY + 6 * REPORT_DAY + 23 * HOUR + 59 * MINUTE
        assertEquals(0, pass.run(), "Sunday night is still the same week")
        assertEquals(1, cast.reportsTo(cast.driver, adr).size)
        now = REPORT_MONDAY + REPORT_WEEK
        parkOtherReports(listOf(adr.id), now)
        assertEquals(1, pass.run(), "Monday 00:00 is the next period")
        assertEquals(2, cast.reportsTo(cast.driver, adr).size)
        assertEquals(2, cast.reportsTo(cast.approver, adr).size)
        assertEquals(REPORT_MONDAY + REPORT_WEEK, reportMarker(adr.id)?.periodStart)
    }

    @Test
    fun `a short interval gives short buckets on the same Monday anchor`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.deliveredAdr()
        var now = REPORT_MONDAY + 10_000
        val toadie = answering(summaryOf(0, 4))
        val pass = reports(toadie, intervalSeconds = 60) { now }
        parkOtherReports(listOf(adr.id), now, 60)
        assertEquals(1, pass.run())
        now += 30_000
        assertEquals(0, pass.run(), "inside the minute")
        now = REPORT_MONDAY + 70_000
        parkOtherReports(listOf(adr.id), now, 60)
        assertEquals(1, pass.run(), "the next minute")
        assertEquals(listOf("0,4", "0,4"), cast.reportsTo(cast.approver, adr).map { it.detail })
        assertEquals(REPORT_MONDAY + MINUTE, reportMarker(adr.id)?.periodStart)
    }

    @Test
    fun `the period is a whole number of intervals counted from a Monday 00 00 UTC`() {
        val week = REPORT_WEEK_SECONDS
        assertEquals(REPORT_MONDAY, reportPeriodStart(REPORT_MONDAY, week))
        assertEquals(REPORT_MONDAY, reportPeriodStart(REPORT_MONDAY + 3 * REPORT_DAY + 5 * HOUR, week), "a Thursday")
        assertEquals(REPORT_MONDAY, reportPeriodStart(REPORT_MONDAY + REPORT_WEEK - 1, week), "the last millisecond of Sunday")
        assertEquals(REPORT_MONDAY + REPORT_WEEK, reportPeriodStart(REPORT_MONDAY + REPORT_WEEK, week))
        val thursdayPeriod = reportPeriodStart(REPORT_MONDAY + 5 * REPORT_DAY, week)
        assertEquals(DayOfWeek.MONDAY, Instant.ofEpochMilli(thursdayPeriod).atZone(ZoneOffset.UTC).dayOfWeek)
        assertEquals(345_600_000L, reportPeriodStart(345_600_000L + 1, week), "the first Monday of the epoch is the anchor")
        assertEquals(-259_200_000L, reportPeriodStart(0, week), "the epoch itself is a Thursday of the week before")
        assertEquals(REPORT_MONDAY + 7 * MINUTE, reportPeriodStart(REPORT_MONDAY + 7 * MINUTE + 25_000, 60))
        assertEquals(REPORT_MONDAY + 90_000, reportPeriodStart(REPORT_MONDAY + 100_000, 90))
        assertEquals(REPORT_MONDAY, reportPeriodStart(REPORT_MONDAY + 89_999, 90))
    }

    @Test
    fun `nothing owed stamps the marker without a notice or an audit line, a later period with something owed reports`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.deliveredAdr()
        var now = REPORT_MONDAY + HOUR
        var owed = summaryOf(0, 0)
        val toadie = RecordingConformance { ConformanceAnswer.Ok(owed) }
        val pass = reports(toadie) { now }
        parkOtherReports(listOf(adr.id), now)
        withAuditCapture { capture ->
            assertEquals(1, pass.run(), "stamped")
            assertTrue(capture.events.none { it.message == REPORT && it.hasKeyValue("adrId", adr.id.toLong()) })
        }
        assertEquals(REPORT_MONDAY, reportMarker(adr.id)?.periodStart)
        assertEquals(emptyList(), rawReports(cast.driver.id, adr.id))
        assertEquals(emptyList(), rawReports(cast.approver.id, adr.id))
        assertEquals(0, pass.run(), "and not read again this period")
        assertEquals(1, toadie.asked.size)
        now += REPORT_WEEK
        owed = summaryOf(1, 0)
        parkOtherReports(listOf(adr.id), now)
        assertEquals(1, pass.run())
        assertEquals(listOf("1,0"), cast.reportsTo(cast.driver, adr).map { it.detail })
    }

    @Test
    fun `only a live ACTIVE ADR whose rule was delivered, not yet reported this period and not held back is read`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val now = REPORT_MONDAY + 9 * HOUR
        val candidate = cast.deliveredAdr()
        val draft = cast.raise().also { forceRuleDelivered(it.id) }
        val undelivered = cast.raise().also { cast.activate(it) }
        val cancelled = cast.deliveredAdr().also { forceAdrStatus(it.id, AdrStatus.CANCELLED) }
        val deleted = cast.deliveredAdr().also { execRaw("UPDATE adrs SET marked_as_deleted = true WHERE id = ${it.id}") }
        val reported = cast.deliveredAdr().also {
            execRaw("INSERT INTO adr_conformance_reports (adr_id, period_start, reported_at) VALUES (${it.id}, $REPORT_MONDAY, $now)")
        }
        val held = cast.deliveredAdr().also {
            execRaw("INSERT INTO adr_conformance_reports (adr_id, period_start, reported_at, retry_at) " +
                "VALUES (${it.id}, 0, 0, ${now + HOUR})")
        }
        val toadie = answering(summaryOf(1, 1))
        parkOtherReports(listOf(candidate.id, draft.id, undelivered.id, cancelled.id, deleted.id, reported.id, held.id), now)
        assertEquals(1, reports(toadie) { now }.run())
        assertEquals(listOf(candidate.key), toadie.asked)
        // A hold that has passed makes the ADR a candidate again, and an older period too.
        assertEquals(1, reports(toadie) { now + HOUR }.run())
        assertEquals(listOf(candidate.key, held.key), toadie.asked)
        parkOtherReports(listOf(reported.id), now + REPORT_WEEK)
        assertEquals(1, reports(toadie) { now + REPORT_WEEK }.run())
        assertEquals(listOf(candidate.key, held.key, reported.key), toadie.asked)
    }

    @Test
    fun `an ADR that left ACTIVE or was deleted between the read and the lock is not reported or stamped`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val now = REPORT_MONDAY + 9 * HOUR
        val cancelled = cast.deliveredAdr()
        val deleted = cast.deliveredAdr()
        val kept = cast.deliveredAdr()
        parkOtherReports(listOf(cancelled.id, deleted.id, kept.id), now)
        val toadie = answering(summaryOf(5, 5))
        val pass = reports(
            toadie,
            afterRead = { id ->
                when (id) {
                    cancelled.id -> forceAdrStatus(id, AdrStatus.CANCELLED)
                    deleted.id -> execRaw("UPDATE adrs SET marked_as_deleted = true WHERE id = $id")
                }
            },
        ) { now }
        assertEquals(1, pass.run(), "only the ADR that stayed")
        assertEquals(setOf(cancelled.key, deleted.key, kept.key), toadie.asked.toSet())
        for (gone in listOf(cancelled, deleted)) {
            assertNull(reportMarker(gone.id), "${gone.key} is not stamped")
            assertEquals(emptyList(), rawReports(cast.driver.id, gone.id))
            assertEquals(emptyList(), rawReports(cast.approver.id, gone.id))
        }
        assertEquals(1, rawNotices(cast.driver.id).count { it.adrId == kept.id && it.type == "CONFORMANCE_REPORT" })
    }

    @Test
    fun `an ADR whose rule is no longer delivered at the lock is not stamped`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val now = REPORT_MONDAY + 9 * HOUR
        val adr = cast.deliveredAdr()
        parkOtherReports(listOf(adr.id), now)
        val pass = reports(
            answering(summaryOf(1, 1)),
            afterRead = { execRaw("UPDATE adrs SET rule_delivered_revision = NULL WHERE id = $it") },
        ) { now }
        assertEquals(0, pass.run())
        assertNull(reportMarker(adr.id))
    }

    @Test
    fun `Toadie giving no answer sends nothing, ends the pass after one call and pauses it - only a 5xx or a timeout holds the ADR`() =
        testApplication {
            usePostgresTestcontainer()
            val cast = adrCast()
            val now = REPORT_MONDAY + 9 * HOUR
            val first = cast.deliveredAdr()
            val second = cast.deliveredAdr()
            parkOtherReports(listOf(first.id, second.id), now)
            val rulesAlone = setOf(
                ConformanceFailure.BAD_REQUEST, ConformanceFailure.MALFORMED_RESPONSE, ConformanceFailure.NOT_FOUND,
                ConformanceFailure.RULE_LOST,
            )
            val holding = setOf(ConformanceFailure.SERVER_ERROR, ConformanceFailure.TIMEOUT)
            for (failure in ConformanceFailure.entries - rulesAlone - LOCAL_ANSWERS) {
                execRaw("DELETE FROM adr_conformance_reports WHERE adr_id IN (${first.id}, ${second.id})")
                val toadie = failing(failure)
                assertEquals(0, reports(toadie) { now }.run(), "$failure")
                assertEquals(1, toadie.asked.size, "$failure: the pass ended after the first failed call")
                // Nothing is stamped as reported; a deployment-wide failure holds nobody, a 5xx or a timeout holds the ADR it met.
                assertEquals(
                    if (failure in holding) ReportMarker(0, 0, now + HOUR) else null, reportMarker(first.id), "$failure: the ADR it met",
                )
                assertNull(reportMarker(second.id), "$failure: the one behind it is untouched")
                for (adr in listOf(first, second)) assertEquals(emptyList(), rawReports(cast.driver.id, adr.id), "$failure: nothing sent")
            }
        }

    @Test
    fun `a busy slot or a spent local budget ends the pass without a pause, a stamp or a hold, and the next pass reads again`() =
        testApplication {
            usePostgresTestcontainer()
            val cast = adrCast()
            val now = REPORT_MONDAY + 9 * HOUR
            val first = cast.deliveredAdr()
            val second = cast.deliveredAdr()
            parkOtherReports(listOf(first.id, second.id), now)
            for (failure in LOCAL_ANSWERS) {
                execRaw("DELETE FROM adr_conformance_reports WHERE adr_id IN (${first.id}, ${second.id})")
                var answer: ConformanceAnswer<ch.nokillswit.adrs.ConformanceSummary?> = ConformanceAnswer.Unavailable(failure)
                val toadie = RecordingConformance { answer }
                // The clock never moves: a pause would keep the second pass from asking at all.
                val pass = reports(toadie) { now }
                assertEquals(0, pass.run(), "$failure")
                assertEquals(listOf(first.key), toadie.asked, "$failure: the pass ended after the first call")
                assertNull(reportMarker(first.id), "$failure: nothing stamped or held")
                assertNull(reportMarker(second.id), "$failure")
                assertEquals(0, pass.run(), "$failure: still busy")
                assertEquals(listOf(first.key, first.key), toadie.asked, "$failure: no pause, the same ADR is read again")
                answer = ConformanceAnswer.Ok(summaryOf(1, 0))
                assertEquals(2, pass.run(), "$failure: the next pass reads both and reports them")
                assertEquals(listOf(first.key, first.key, first.key, second.key), toadie.asked, "$failure")
                assertEquals(REPORT_MONDAY, reportMarker(first.id)?.periodStart, "$failure")
                assertEquals(REPORT_MONDAY, reportMarker(second.id)?.periodStart, "$failure")
            }
        }

    @Test
    fun `an ADR whose rule always fails with a 5xx or a timeout does not starve the ADRs behind it`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val now = REPORT_MONDAY + 9 * HOUR
        val sick = cast.deliveredAdr()
        val healthy = cast.deliveredAdr()
        parkOtherReports(listOf(sick.id, healthy.id), now)
        for (failure in listOf(ConformanceFailure.SERVER_ERROR, ConformanceFailure.TIMEOUT)) {
            execRaw("DELETE FROM adr_conformance_reports WHERE adr_id IN (${sick.id}, ${healthy.id})")
            var at = now
            val toadie = RecordingConformance { key ->
                if (key == sick.key) ConformanceAnswer.Unavailable(failure) else ConformanceAnswer.Ok(summaryOf(1, 0))
            }
            val pass = reports(toadie) { at }
            assertEquals(0, pass.run(), "$failure: the first ADR failed and the pass paused")
            assertEquals(listOf(sick.key), toadie.asked, "$failure")
            assertEquals(0, pass.run(), "$failure: still paused")
            assertEquals(1, toadie.asked.size)
            at = now + 16 * MINUTE
            assertEquals(1, pass.run(), "$failure: the pause is over, the sick ADR is held, the healthy one is read")
            assertEquals(listOf(sick.key, healthy.key), toadie.asked, "$failure: the sick one was not asked again")
            assertEquals(REPORT_MONDAY, reportMarker(healthy.id)?.periodStart, "$failure")
            assertEquals(ReportMarker(0, 0, now + HOUR), reportMarker(sick.id), "$failure: held, never reported")
            assertEquals(listOf("1,0"), cast.reportsTo(cast.driver, healthy).map { it.detail }.takeLast(1), "$failure")
            at = now + HOUR + MINUTE
            parkOtherReports(listOf(sick.id), at)
            assertEquals(0, pass.run(), "$failure: the hour is over; asked again, fails again, holds again")
            assertEquals(ReportMarker(0, 0, at + HOUR), reportMarker(sick.id), "$failure")
        }
    }

    @Test
    fun `the pause is fifteen minutes, or the interval when that is shorter, and the pass then asks again`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.deliveredAdr()
        var now = REPORT_MONDAY + 9 * HOUR
        val toadie = failing(ConformanceFailure.UNREACHABLE)
        val weekly = reports(toadie) { now }
        parkOtherReports(listOf(adr.id), now)
        assertEquals(0, weekly.run())
        assertEquals(1, toadie.asked.size)
        now += 14 * MINUTE
        weekly.run()
        assertEquals(1, toadie.asked.size, "still paused after 14 minutes")
        now += 2 * MINUTE
        weekly.run()
        assertEquals(2, toadie.asked.size, "16 minutes: asked again")

        val quick = failing(ConformanceFailure.UNREACHABLE)
        var later = REPORT_MONDAY + 10 * HOUR
        val short = reports(quick, intervalSeconds = 90) { later }
        parkOtherReports(listOf(adr.id), later, 90)
        short.run()
        later += 80_000
        short.run()
        assertEquals(1, quick.asked.size, "the pause of a 90 s interval is 90 s")
        later += 11_000
        parkOtherReports(listOf(adr.id), later, 90)
        short.run()
        assertEquals(2, quick.asked.size)
    }

    @Test
    fun `an answer about one rule alone holds that ADR back for an hour and the pass goes on`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val bad = cast.deliveredAdr()
        val good = cast.deliveredAdr()
        val now = REPORT_MONDAY + 9 * HOUR
        parkOtherReports(listOf(bad.id, good.id), now)
        val ofRulesAlone = listOf<ConformanceAnswer<ch.nokillswit.adrs.ConformanceSummary?>>(
            ConformanceAnswer.Ok(null),
            ConformanceAnswer.Unavailable(ConformanceFailure.BAD_REQUEST),
            ConformanceAnswer.Unavailable(ConformanceFailure.MALFORMED_RESPONSE),
            ConformanceAnswer.Unavailable(ConformanceFailure.NOT_FOUND),
            ConformanceAnswer.Unavailable(ConformanceFailure.RULE_LOST),
            ConformanceAnswer.Ok(summaryOf(4, 4, lastReconciledAt = null)),
        )
        for (answer in ofRulesAlone) {
            execRaw("DELETE FROM adr_conformance_reports WHERE adr_id IN (${bad.id}, ${good.id})")
            val toadie = RecordingConformance { key -> if (key == bad.key) answer else ConformanceAnswer.Ok(summaryOf(1, 0)) }
            assertEquals(1, reports(toadie) { now }.run(), "$answer: the good one was stamped")
            assertEquals(listOf(bad.key, good.key), toadie.asked, "$answer: the pass went on")
            assertEquals(ReportMarker(0, 0, now + HOUR), reportMarker(bad.id), "$answer: held back, never reported")
            assertEquals(REPORT_MONDAY, reportMarker(good.id)?.periodStart)
            assertEquals(emptyList(), rawReports(cast.driver.id, bad.id), "$answer: no notice")
        }
        // The hold: not asked inside the hour, asked again after it, and an answer then clears it.
        var later = now + 30 * MINUTE
        var answer: ConformanceAnswer<ch.nokillswit.adrs.ConformanceSummary?> = ConformanceAnswer.Ok(null)
        val toadie = RecordingConformance { answer }
        val pass = reports(toadie) { later }
        assertEquals(0, pass.run())
        assertEquals(emptyList(), toadie.asked, "30 minutes in")
        later = now + HOUR + MINUTE
        assertEquals(0, pass.run())
        assertEquals(listOf(bad.key), toadie.asked, "an hour on")
        assertEquals(later + HOUR, reportMarker(bad.id)?.retryAt, "held back again")
        answer = ConformanceAnswer.Ok(summaryOf(2, 1))
        later += HOUR
        assertEquals(1, pass.run())
        assertEquals(ReportMarker(REPORT_MONDAY, later, 0), reportMarker(bad.id))
        assertEquals(listOf("2,1"), cast.reportsTo(cast.driver, bad).map { it.detail })
    }

    @Test
    fun `a rule Toadie has not reconciled yet is held back, not stamped as nothing owed, then reported`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.deliveredAdr()
        val now = REPORT_MONDAY + 9 * HOUR
        parkOtherReports(listOf(adr.id), now)
        var answer = summaryOf(2, 1, lastReconciledAt = null)
        val toadie = RecordingConformance { ConformanceAnswer.Ok(answer) }
        var at = now
        val pass = reports(toadie) { at }
        assertEquals(0, pass.run(), "no counts yet: nothing stamped")
        assertEquals(ReportMarker(0, 0, now + HOUR), reportMarker(adr.id), "held back for an hour, not reported for the period")
        assertEquals(emptyList(), rawReports(cast.driver.id, adr.id))
        at = now + 30 * MINUTE
        assertEquals(0, pass.run())
        assertEquals(1, toadie.asked.size, "not asked inside the hour")
        answer = summaryOf(2, 1)
        at = now + HOUR + MINUTE
        assertEquals(1, pass.run(), "Toadie has reconciled: the report is made, in the same period")
        assertEquals(listOf("2,1"), cast.reportsTo(cast.driver, adr).map { it.detail })
        assertEquals(REPORT_MONDAY, reportMarker(adr.id)?.periodStart)
    }

    @Test
    fun `a disabled integration or an interval of zero makes no query at all`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.deliveredAdr()
        val now = REPORT_MONDAY + 9 * HOUR
        val dark = answering(summaryOf(9, 9), enabled = false)
        assertEquals(0, reports(dark) { now }.run())
        assertEquals(emptyList(), dark.asked)
        val off = answering(summaryOf(9, 9))
        assertEquals(0, reports(off, intervalSeconds = 0) { now }.run())
        assertEquals(emptyList(), off.asked)
        assertNull(reportMarker(adr.id))
        assertEquals(emptyList(), cast.reportsTo(cast.driver, adr))
    }

    @Test
    fun `one tick reads at most ten ADRs, the next tick the rest`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val mine = (1..REPORT_BATCH + 2).map { cast.deliveredAdr() }
        val now = REPORT_MONDAY + 9 * HOUR
        parkOtherReports(mine.map { it.id }, now)
        val toadie = answering(summaryOf(1, 0))
        val pass = reports(toadie) { now }
        assertEquals(REPORT_BATCH, pass.run())
        assertEquals(REPORT_BATCH, toadie.asked.size)
        assertEquals(2, pass.run())
        assertEquals(REPORT_BATCH + 2, toadie.asked.size)
        assertEquals(mine.map { it.key }, toadie.asked, "in id order, each once")
        assertEquals(0, pass.run())
        assertEquals(REPORT_BATCH + 2, toadie.asked.size)
    }

    @Test
    fun `two passes racing for one ADR make one notice`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.deliveredAdr()
        val now = REPORT_MONDAY + 9 * HOUR
        parkOtherReports(listOf(adr.id), now)
        val arrived = AtomicInteger()
        val gate = CompletableDeferred<Unit>()
        // Both passes have READ the ADR before either takes its lock: the marker's upsert alone must decide.
        val meet: suspend (UInt) -> Unit = {
            if (arrived.incrementAndGet() == 2) gate.complete(Unit)
            withTimeout(20_000) { gate.await() }
        }
        val first = reports(answering(summaryOf(1, 1)), afterRead = meet) { now }
        val second = reports(answering(summaryOf(1, 1)), afterRead = meet) { now }
        withAuditCapture { capture ->
            val stamped = coroutineScope {
                listOf(async(Dispatchers.Default) { first.run() }, async(Dispatchers.Default) { second.run() }).awaitAll()
            }
            assertEquals(1, stamped.sum(), "one of them stamped")
            capture.awaitEvent { it.message == REPORT && it.hasKeyValue("adrId", adr.id.toLong()) }
            assertEquals(1, capture.events.count { it.message == REPORT && it.hasKeyValue("adrId", adr.id.toLong()) })
        }
        assertEquals(1, cast.reportsTo(cast.driver, adr).size)
        assertEquals(1, cast.reportsTo(cast.approver, adr).size)
    }

    @Test
    fun `a recipient who switched the bell off gets none and the marker is still stamped`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.deliveredAdr()
        val now = REPORT_MONDAY + 9 * HOUR
        execRaw(PREFS_INSERT + "(${cast.driver.id}, 'CONFORMANCE_REPORT', 'IN_APP')")
        parkOtherReports(listOf(adr.id), now)
        withAuditCapture { capture ->
            assertEquals(1, reports(answering(summaryOf(2, 0))) { now }.run())
            val audit = capture.awaitEvent { it.message == REPORT && it.hasKeyValue("adrId", adr.id.toLong()) }
            assertNotNull(audit)
            assertTrue(audit.hasKeyValue("recipients", 1), "the Driver switched the bell off")
        }
        assertEquals(emptyList(), cast.reportsTo(cast.driver, adr))
        assertEquals(1, cast.reportsTo(cast.approver, adr).size)
        assertEquals(REPORT_MONDAY, reportMarker(adr.id)?.periodStart)
    }

    @Test
    fun `a failure of one ADR's transaction is logged, leaves its marker alone and does not stop the rest`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val broken = cast.deliveredAdr()
        val fine = cast.deliveredAdr()
        val now = REPORT_MONDAY + 9 * HOUR
        parkOtherReports(listOf(broken.id, fine.id), now)
        val pass = reports(
            answering(summaryOf(1, 0)),
            afterRead = { if (it == broken.id) error("the database went away") },
        ) { now }
        assertEquals(1, pass.run())
        assertNull(reportMarker(broken.id))
        assertEquals(REPORT_MONDAY, reportMarker(fine.id)?.periodStart)
    }
}
