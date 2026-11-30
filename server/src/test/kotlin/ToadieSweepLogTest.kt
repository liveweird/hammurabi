package ch.nokillswit

import ch.nokillswit.toadie.RuleResponse
import ch.nokillswit.toadie.ToadieFailure
import ch.nokillswit.toadie.ToadieResult
import ch.nokillswit.toadie.WaiverInput
import ch.nokillswit.toadie.WaiverSetDocument
import ch.nokillswit.toadie.WaiverSource
import ch.nokillswit.toadie.WaiversResponse
import ch.qos.logback.classic.spi.ILoggingEvent
import io.ktor.server.testing.testApplication
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The outbox sweep's lines carry ids, revisions and failure CODES only (`observability.md`): never the API key, the scope query, the
 * manual instructions, an amendment's reason, a URL or Toadie's answer. The ROOT and the audit loggers are captured over a delivery,
 * every failure kind and a refusal, and every key, value and throwable text of every event is searched for the markers.
 */
class ToadieSweepLogTest {
    private fun ILoggingEvent.everything(): String = buildString {
        append(formattedMessage).append(' ').append(message).append(' ').append(loggerName)
        keyValuePairs?.forEach { append(' ').append(it.key).append('=').append(it.value) }
        generateSequence(throwableProxy) { it.cause }.forEach { append(' ').append(it.className).append(' ').append(it.message) }
    }

    @Test
    fun `no key, query, instruction, reason or URL reaches a sweep log or audit line`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val query = "MATCH (s:service) WHERE s.name = 'QUERY-MARKER-91c3' RETURN s"
            val enforcement = manualEnforcement(instructions = "INSTRUCTIONS-MARKER-5b27")
            val cast = adrCast()
            val adr = cast.raise(complete = true)
            cast.driver.client.saveEnforcement(adr.id, enforcementRequest(scopeQuery = query, enforcement = enforcement))
            cast.activate(adr)
            val amended = enforcement.copy(complyBy = "2031-01-01")
            cast.approver.client.saveEnforcement(
                adr.id, enforcementRequest(scopeQuery = query, enforcement = amended, reason = "REASON-MARKER-0e8d"),
            )
            val rig = sweepRig()
            val root = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
            val audit = LogCapture("ch.nokillswit.audit")
            try {
                for (status in listOf(500, 429, 401, 400, 404, null)) {
                    fake.status = status
                    fake.statusBodyBytes = 32
                    rig.now += OUTBOX_WAIT
                    forceOutbox(adr.id, attempts = 0, nextAttemptAt = rig.now)
                    rig.sweep.tick()
                }
                assertTrue(fake.pushes().isNotEmpty())
                val lines = root.events + audit.events
                assertTrue(lines.any { it.message == "toadie.rule_pushed" }, "the delivery was audited")
                assertTrue(lines.any { it.message == "toadie.push_rejected" }, "the refusal was audited")
                assertTrue(lines.any { it.message == "toadie.auth_rejected" })
                val markers = listOf(
                    TEST_TOADIE_KEY, "QUERY-MARKER-91c3", "INSTRUCTIONS-MARKER-5b27", "REASON-MARKER-0e8d", fake.baseUrl, "localhost:8090",
                )
                for (event in lines) {
                    val text = event.everything()
                    assertEquals(emptyList(), markers.filter { it in text }, "a sweep line leaked: ${event.formattedMessage}")
                }
                assertFalse(lines.isEmpty())
            } finally {
                root.detach()
                audit.detach()
            }
        }
    }

    @Test
    fun `no waiver reason, approver name, asset, link or key reaches a log or audit line of a waiver push`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            forceUserName(cast.approver.id, "APPROVER-MARKER-3d9e")
            val rig = sweepRig()
            val adr = cast.deliveredRule(rig)
            val waiver = cast.approvedWaiver(adr.id, "asset-marker-a41b", reason = "WAIVER-REASON-MARKER-6f24")
            val root = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
            val audit = LogCapture("ch.nokillswit.audit")
            try {
                suspend fun pushOnce() {
                    rig.now += OUTBOX_WAIT
                    forceEnqueue(adr.id, nextAttemptAt = rig.now, kind = "WAIVERS") // a delivery settled the row: owe the set again
                    forceOutbox(adr.id, attempts = 0, nextAttemptAt = rig.now, kind = "WAIVERS")
                    rig.sweep.tick()
                }
                fake.statusBodyBytes = 32
                for (status in listOf(500, 429, 401, 400, 404, null)) {
                    fake.waiversStatus = status
                    pushOnce()
                }
                // A set Toadie holds at a higher revision (repaired), then the delivery of the lifted one.
                fake.waiversStored = 900
                pushOnce()
                pushOnce()
                // A reason Toadie would refuse is refused here, without a word of it.
                forceWaiverReason(waiver.id, "WAIVER-REASON-MARKER-6f24" + 7.toChar())
                pushOnce()
                assertTrue(fake.waiverPushes().isNotEmpty())
                val lines = root.events + audit.events
                val audited = listOf("toadie.waivers_pushed", "toadie.waivers_rejected", "toadie.waivers_diverged", "toadie.auth_rejected")
                for (event in audited) assertTrue(lines.any { it.message == event }, "$event was audited")
                val markers = listOf(
                    TEST_TOADIE_KEY, "APPROVER-MARKER-3d9e", "WAIVER-REASON-MARKER-6f24", "asset-marker-a41b", fake.baseUrl,
                    "localhost:8090", "/waivers/${waiver.id}",
                )
                for (event in lines) {
                    val text = event.everything()
                    assertEquals(emptyList(), markers.filter { it in text }, "a waiver line leaked: ${event.formattedMessage}")
                }
            } finally {
                root.detach()
                audit.detach()
            }
        }
    }

    /** A [WaiverSource] over the real one that can fail its read or its lift, with a message that carries every marker. */
    private class SwitchSource(private val real: WaiverSource, private val message: String) : WaiverSource {
        var failLoad = false
        var failLift = false
        var rewrite: (WaiverInput) -> WaiverInput = { it }

        override suspend fun load(adrId: Long, today: LocalDate): WaiverInput? =
            if (failLoad) error(message) else real.load(adrId, today)?.let(rewrite)

        override suspend fun lift(adrId: Long, acknowledged: Long, now: Long) =
            if (failLift) error(message) else real.lift(adrId, acknowledged, now)
    }

    @Test
    fun `no marker reaches a log or audit line whatever a waiver push comes to - failures, odd answers, unbuildable sets, failing steps`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                clearOutbox()
                val cast = adrCast()
                forceUserName(cast.approver.id, APPROVER)
                val thrown = "THROWN-MARKER-2b6a $REASON $APPROVER $ASSET $ANSWER_KEY ${TEST_TOADIE_KEY}"
                var answer: (String, WaiverSetDocument) -> ToadieResult<WaiversResponse> = { key, set ->
                    ToadieResult.Ok(WaiversResponse(key, set.revision, applied = true))
                }
                val stub = StubToadie(waiversAnswer = { key, set -> answer(key, set) }, answer = {
                    ToadieResult.Ok(RuleResponse(it.key, it.revision, applied = true))
                })
                val source = SwitchSource(application.attributes[ch.nokillswit.toadie.WaiverSourceKey], thrown)
                val rig = sweepRig(client = stub, waivers = source)
                val settleFails = FailingStatements(thrown) { it.startsWith("DELETE FROM toadie_outbox") }
                val rescheduleFails = FailingStatements(thrown) { it.contains("UPDATE toadie_outbox SET attempts") }
                val failingSettle = SweepRig(application, stub, waivers = source, outboxDatabase = settleFails.database)
                val failingReschedule = SweepRig(application, stub, waivers = source, outboxDatabase = rescheduleFails.database)
                val adr = cast.deliveredRule(rig)
                val waiver = cast.approvedWaiver(adr.id, ASSET, reason = REASON)
                val tooMany = cast.deliveredRule(rig).also { cast.approvedWaiver(it.id, ASSET, reason = REASON) }
                val tooBig = cast.deliveredRule(rig).also { cast.approvedWaiver(it.id, ASSET, reason = REASON) }
                seedApprovedWaivers(tooMany.id, 1000, cast.approver.id, waiverDay(10))
                seedWideWaivers(tooBig.id, 999, cast.approver.id, waiverDay(10)) // 1000 with its own: over 4 MiB, not over the count
                val root = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
                val audit = LogCapture("ch.nokillswit.audit")
                try {
                    suspend fun pushOnce(on: SweepRig = rig, id: UInt = adr.id) {
                        val moment = maxOf(rig.now, failingSettle.now, failingReschedule.now) + OUTBOX_WAIT
                        listOf(rig, failingSettle, failingReschedule).forEach { it.now = moment }
                        forceEnqueue(id, nextAttemptAt = on.now, kind = "WAIVERS") // a delivery settled the row: owe the set again
                        forceOutbox(id, attempts = 0, nextAttemptAt = on.now, kind = "WAIVERS")
                        forceOutboxError(id, "WAIVERS", null)
                        on.sweep.tick()
                    }
                    // Every failure the client can answer with.
                    for (failure in ToadieFailure.entries) {
                        answer = { _, _ -> ToadieResult.Failed(failure, if (failure == ToadieFailure.RATE_LIMITED) 5L else null) }
                        pushOnce()
                    }
                    // Answers that are 2xx and odd: applied, applied false at an equal revision, another key, a key carrying text,
                    // a higher revision (lifted), the same again with a failing lift, a revision nobody can hold.
                    answer = { key, set -> ToadieResult.Ok(WaiversResponse(key, set.revision, applied = false)) }
                    pushOnce()
                    answer = { _, set -> ToadieResult.Ok(WaiversResponse("ADR-9999", set.revision, applied = true)) }
                    pushOnce()
                    answer = { _, set -> ToadieResult.Ok(WaiversResponse(ANSWER_KEY, set.revision, applied = true)) }
                    pushOnce()
                    answer = { key, set -> ToadieResult.Ok(WaiversResponse(key, set.revision + 40, applied = false)) }
                    pushOnce()
                    source.failLift = true
                    pushOnce()
                    source.failLift = false
                    answer = { key, _ -> ToadieResult.Ok(WaiversResponse(key, Long.MAX_VALUE, applied = false)) }
                    pushOnce()
                    answer = { key, set -> ToadieResult.Ok(WaiversResponse(key, set.revision, applied = true)) }
                    // A throwing read, a set that waits for its rule, a set that cannot be built (identity, count, size).
                    source.failLoad = true
                    pushOnce()
                    source.failLoad = false
                    val delivered = assertNotNull(rawRule(adr.id).deliveredRevision)
                    forceRuleDeliveredRevision(adr.id, null)
                    pushOnce()
                    forceRuleDeliveredRevision(adr.id, delivered)
                    source.rewrite = { it.copy(key = "ADR-12") }
                    pushOnce()
                    source.rewrite = { it }
                    pushOnce(id = tooMany.id)
                    pushOnce(id = tooBig.id)
                    // A failing settle and a failing reschedule of a push that did go through, and of one that did not.
                    pushOnce(failingSettle)
                    answer = { _, _ -> ToadieResult.Failed(ToadieFailure.TIMEOUT) }
                    pushOnce(failingReschedule)

                    val lines = root.events + audit.events
                    val rejected = lines.filter { it.message == "toadie.waivers_rejected" }
                        .mapNotNull { event -> event.keyValuePairs?.firstOrNull { it.key == "code" }?.value }.toSet()
                    val expected = setOf("UNBUILDABLE", "BAD_REQUEST", "REGISTRY_FULL", "MALFORMED_RESPONSE")
                    assertTrue(expected.all { it in rejected }, "$rejected")
                    for (event in listOf("toadie.waivers_pushed", "toadie.waivers_diverged", "toadie.auth_rejected")) {
                        assertTrue(lines.any { it.message == event }, "$event was audited")
                    }
                    for (text in listOf("could not read ADR", "could not settle a push", "waits for its rule", "found no rule")) {
                        assertTrue(lines.any { text in it.formattedMessage }, "$text was logged")
                    }
                    val markers = listOf(
                        TEST_TOADIE_KEY, APPROVER, REASON, ASSET, ANSWER_KEY, "THROWN-MARKER-2b6a", fake.baseUrl, "localhost:8090",
                        "/waivers/${waiver.id}",
                    )
                    for (event in lines) {
                        val text = event.everything()
                        assertEquals(emptyList(), markers.filter { it in text }, "a waiver line leaked: ${event.formattedMessage}")
                    }
                } finally {
                    root.detach()
                    audit.detach()
                }
            }
        }

    private companion object {
        const val OUTBOX_WAIT = 4_000_000L
        const val APPROVER = "APPROVER-MARKER-3d9e"
        const val REASON = "WAIVER-REASON-MARKER-6f24"
        const val ASSET = "asset-marker-a41b"
        const val ANSWER_KEY = "ANSWER-MARKER-7c1e"
    }
}
