package ch.nokillswit

import ch.nokillswit.adrs.AdrStatus
import ch.nokillswit.toadie.OUTBOX_LEASE_MILLIS
import ch.nokillswit.toadie.OutboxBackoff
import ch.nokillswit.toadie.RuleInput
import ch.nokillswit.toadie.RuleSource
import ch.nokillswit.toadie.ToadieFailure
import ch.nokillswit.toadie.ToadieResult
import io.ktor.client.request.delete
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The outbox sweep's less common outcomes (`toadie/ToadieSweep.kt`): a Toadie that holds the rule at another revision (DIVERGED), the
 * refusals that concern the whole deployment (they end the tick and pause the sweep), our own busy slot and cap (no attempt), an ADR
 * that cannot be read (isolated to its row), `Retry-After: 0`, the order of the lease, the resync's self-repair, and what a CLOSING
 * push carries.
 */
class ToadieOutboxFailureTest {
    private val registryFull = """{"type":"urn:toadie:conformance-registry-full","title":"The registry is full"}"""

    // ---- divergence ------------------------------------------------------------------------------------------------------------

    @Test
    fun `applied false at a HIGHER revision is DIVERGED - audited, counted, parked at the cap and never settled`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val active = adrCast().activeRule()
            fake.rawBody = """{"key":"${active.key}","revision":${active.revision + 5},"applied":false}"""
            val rig = sweepRig()
            withAuditCapture { audit ->
                val tick = rig.sweep.tick()
                assertEquals(1, tick.diverged)
                assertEquals(0, tick.delivered)
                val line = assertNotNull(audit.awaitEvent { it.message == "toadie.push_diverged" })
                assertTrue(line.hasKeyValue("adrId", active.id.toLong()) && line.hasKeyValue("key", active.key))
                assertTrue(line.hasKeyValue("sentRevision", active.revision))
                assertTrue(line.hasKeyValue("acknowledgedRevision", active.revision + 5))
                assertTrue(audit.events.none { it.message == "toadie.rule_pushed" })
            }
            val row = assertNotNull(rawOutbox(active.id), "not settled")
            assertEquals("DIVERGED", row.lastError)
            assertEquals(rig.now + OutboxBackoff.CAP_MILLIS, row.nextAttemptAt)
            val figures = rig.stats.snapshot().getValue("toadie")
            assertEquals(listOf(1L, 0L, 0L, 0L), listOf(figures.diverged, figures.delivered, figures.failed, figures.rejected))
            assertTrue(rig.delivered.isEmpty(), "the cache entry stays: nothing changed on Toadie")
        }
    }

    @Test
    fun `an answer under another key is DIVERGED too, and does not mark the rule delivered`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val active = adrCast().activeRule()
            fake.rawBody = """{"key":"ADR-9999","revision":${active.revision},"applied":true}"""
            val rig = sweepRig()
            assertEquals(1, rig.sweep.tick().diverged)
            assertNull(rawRule(active.id).deliveredRevision)
            assertEquals("DIVERGED", assertNotNull(rawOutbox(active.id)).lastError)
        }
    }

    // ---- deployment-wide refusals --------------------------------------------------------------------------------------------

    private suspend fun FakeToadie.refuse(case: String) {
        statusJson = if (case == "REGISTRY_FULL") registryFull else null
        status = when (case) {
            "UNAUTHORIZED" -> 401
            "FORBIDDEN" -> 403
            "NOT_FOUND" -> 404
            else -> 400
        }
    }

    @Test
    fun `a deployment-wide refusal parks one row, ends the tick, pauses the sweep and wakes the parked rows after a push goes through`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                val cast = adrCast()
                for ((case, event) in listOf(
                    "UNAUTHORIZED" to "toadie.auth_rejected", "FORBIDDEN" to "toadie.auth_rejected", "NOT_FOUND" to "toadie.push_rejected",
                )) {
                    clearOutbox()
                    val rules = List(2) { cast.activeRule() }
                    val rig = sweepRig()
                    fake.requests.clear()
                    fake.refuse(case)
                    withAuditCapture { audit ->
                        val tick = rig.sweep.tick()
                        assertTrue(tick.endedEarly, case)
                        assertEquals(1, fake.requests.size, "$case: the second row was not tried")
                        assertEquals(1, audit.events.count { it.message == event }, "$case: one audit line per tick")
                    }
                    val parked = rules.map { assertNotNull(rawOutbox(it.id)) }
                    assertEquals(1, parked.count { it.lastError == case && it.nextAttemptAt == rig.now + OutboxBackoff.CAP_MILLIS }, case)
                    assertEquals(
                        listOf(0), parked.filter { it.lastError == null }.map { it.attempts },
                        "$case: the rest keeps its lease and no attempt",
                    )
                    // The whole sweep backs off, whatever is due.
                    assertTrue(rig.sweep.tick().paused, "$case: paused")
                    assertEquals(1, fake.requests.size)
                    assertFalse(rig.stats.snapshot().getValue("toadie").registryFull, case)
                    // Toadie takes a push again: the parked row is due at once and the flag clears.
                    fake.status = null
                    fake.statusJson = null
                    rig.now += OUTBOX_LEASE_MILLIS + 1
                    assertEquals(1, rig.sweep.tick().delivered, "$case: the unparked row")
                    val woken = parked.indexOfFirst { it.lastError == case }
                    assertTrue(assertNotNull(rawOutbox(rules[woken].id)).nextAttemptAt <= rig.now, "$case: due again")
                    assertFalse(rig.stats.snapshot().getValue("toadie").registryFull, case)
                    assertEquals(1, rig.sweep.tick().delivered, "$case: and the woken one goes out")
                    assertNull(rawOutbox(rules[woken].id), "$case: settled")
                }
            }
        }

    @Test
    fun `a rule answered registry-full is parked for the hour - no pause, the tick goes on, no delivery wakes it, the flag is raised`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                clearOutbox()
                val cast = adrCast()
                val full = List(2) { cast.activeRule() }
                val rig = sweepRig()
                fake.requests.clear()
                fake.refuse("REGISTRY_FULL")
                withAuditCapture { audit ->
                    val tick = rig.sweep.tick()
                    assertEquals(2, tick.rejected, "both rows were tried: a full registry does not end the tick")
                    assertFalse(tick.endedEarly)
                    assertFalse(tick.paused)
                    assertEquals(2, audit.events.count { it.message == "toadie.registry_full" })
                }
                assertEquals(2, fake.requests.size)
                for (rule in full) {
                    val row = assertNotNull(rawOutbox(rule.id))
                    assertEquals("REGISTRY_FULL", row.lastError)
                    assertEquals(rig.now + OutboxBackoff.CAP_MILLIS, row.nextAttemptAt, "parked for the hour")
                }
                assertTrue(rig.stats.snapshot().getValue("toadie").registryFull, "the panel's flag")
                assertFalse(rig.sweep.tick().paused, "the sweep is not paused")

                // Another ADR's delivery neither wakes the parked rows nor leaves the flag up.
                fake.status = null
                fake.statusJson = null
                val other = cast.activeRule()
                assertEquals(1, rig.sweep.tick().delivered)
                assertNull(rawOutbox(other.id))
                for (rule in full) {
                    val row = assertNotNull(rawOutbox(rule.id))
                    assertEquals(rig.now + OutboxBackoff.CAP_MILLIS, row.nextAttemptAt, "still parked after a delivery")
                    assertEquals("REGISTRY_FULL", row.lastError)
                }
                assertTrue(
                    rig.stats.snapshot().getValue("toadie").registryFull,
                    "a delivery does not clear the flag while rows stay parked as registry-full",
                )
                assertEquals(0, rig.sweep.tick().delivered, "nothing is due until the hour has passed")
                assertTrue(rig.stats.snapshot().getValue("toadie").registryFull)

                // After the hour they are tried again, Toadie has room, and with none left parked the flag clears.
                rig.now += OutboxBackoff.CAP_MILLIS + 1
                assertEquals(2, rig.sweep.tick().delivered)
                assertFalse(rig.stats.snapshot().getValue("toadie").registryFull, "no row is parked as registry-full any more")
            }
        }

    @Test
    fun `a 400 without the registry-full type stays a plain refusal of its row and the tick goes on`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val rules = List(2) { cast.activeRule() }
            val rig = sweepRig()
            fake.requests.clear()
            fake.status = 400
            fake.statusJson = """{"type":"urn:toadie:something-else"}"""
            val tick = rig.sweep.tick()
            assertEquals(2, tick.rejected)
            assertEquals(2, fake.requests.size)
            assertTrue(rules.all { assertNotNull(rawOutbox(it.id)).lastError == "BAD_REQUEST" })
            assertFalse(rig.stats.snapshot().getValue("toadie").registryFull)
        }
    }

    @Test
    fun `the client tells the registry-full problem from any other 400 by its type alone, reading at most 8 KiB`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val client = application.attributes[ch.nokillswit.toadie.ToadieClientKey]
            fake.status = 400
            val bodies = mapOf(
                registryFull to ToadieFailure.REGISTRY_FULL,
                """{"type":"urn:toadie:conformance-registry-full"}""" to ToadieFailure.REGISTRY_FULL,
                """{"type":"urn:toadie:other","detail":"urn:toadie:conformance-registry-full"}""" to ToadieFailure.BAD_REQUEST,
                """{"type":7}""" to ToadieFailure.BAD_REQUEST,
                """["urn:toadie:conformance-registry-full"]""" to ToadieFailure.BAD_REQUEST,
                "not json" to ToadieFailure.BAD_REQUEST,
                // The right type, but a body past 8 KiB is not read: a plain 400.
                """{"type":"urn:toadie:conformance-registry-full","pad":"${"x".repeat(9_000)}"}""" to ToadieFailure.BAD_REQUEST,
            )
            for ((body, expected) in bodies) {
                fake.statusJson = body
                assertEquals(ToadieResult.Failed(expected), client.getSummary("ADR-0042"), body.take(60))
            }
            // Without a body at all (what Toadie sends today) and on another status: unchanged.
            fake.statusJson = null
            assertEquals(ToadieResult.Failed(ToadieFailure.BAD_REQUEST), client.getSummary("ADR-0042"))
            fake.status = 500
            fake.statusJson = registryFull
            assertEquals(ToadieResult.Failed(ToadieFailure.SERVER_ERROR), client.getSummary("ADR-0042"), "only a 400 is read")
        }
    }

    // ---- local refusals, isolation, Retry-After ------------------------------------------------------------------------------

    @Test
    fun `our own busy slot or cap adds no attempt and no backoff, and ends the tick`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val rules = List(2) { cast.activeRule() }
            for (failure in listOf(ToadieFailure.BUSY, ToadieFailure.LOCAL_LIMIT, ToadieFailure.DISABLED)) {
                val stub = StubToadie { ToadieResult.Failed(failure, 30) }
                val rig = sweepRig(stub)
                forceOutbox(rules[0].id, attempts = 0, nextAttemptAt = rig.now)
                forceOutbox(rules[1].id, attempts = 0, nextAttemptAt = rig.now)
                val tick = rig.sweep.tick()
                assertEquals(1, stub.pushed.size, "$failure: the tick ended")
                assertTrue(tick.endedEarly && tick.failed == 0 && tick.rejected == 0, "$failure: $tick")
                for (rule in rules) {
                    val row = assertNotNull(rawOutbox(rule.id))
                    assertEquals(0, row.attempts, "$failure")
                    assertNull(row.lastError)
                    assertEquals(rig.now + OUTBOX_LEASE_MILLIS, row.nextAttemptAt, "$failure: only the lease")
                }
                val figures = rig.stats.snapshot().getValue("toadie")
                assertEquals(0L, figures.failed + figures.rejected)
            }
        }
    }

    @Test
    fun `an exception while reading ONE ADR reschedules that row as LOAD_FAILED and the batch goes on - the log names the class only`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                clearOutbox()
                val cast = adrCast()
                val broken = cast.activeRule()
                val fine = cast.activeRule()
                val real = application.attributes[ch.nokillswit.toadie.RuleSourceKey]
                val throwing = object : RuleSource {
                    override suspend fun load(adrId: Long): RuleInput? =
                        if (adrId == broken.id.toLong()) error("LOAD-MESSAGE-31c9 with a value") else real.load(adrId)

                    override suspend fun markDelivered(adrId: Long, revision: Long) = real.markDelivered(adrId, revision)
                }
                val rig = sweepRig(source = throwing)
                val root = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
                try {
                    val tick = rig.sweep.tick()
                    assertEquals(1, tick.failed)
                    assertEquals(1, tick.delivered)
                    val row = assertNotNull(rawOutbox(broken.id))
                    assertEquals("LOAD_FAILED", row.lastError)
                    assertEquals(1, row.attempts)
                    assertEquals(rig.now + OutboxBackoff.BASE_MILLIS, row.nextAttemptAt)
                    assertNull(rawOutbox(fine.id))
                    val line = assertNotNull(root.events.firstOrNull { "could not read ADR" in it.formattedMessage })
                    assertTrue("${broken.id}" in line.formattedMessage && "IllegalStateException" in line.formattedMessage)
                    assertTrue(root.events.none { "LOAD-MESSAGE-31c9" in it.formattedMessage }, "the message is never logged")
                } finally {
                    root.detach()
                }
            }
        }

    @Test
    fun `Retry-After 0 makes the row due at the next tick`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val active = adrCast().activeRule()
            val rig = sweepRig()
            fake.status = 429
            fake.retryAfter = "0"
            fake.requests.clear()
            assertEquals(1, rig.sweep.tick().failed)
            assertEquals(rig.now, assertNotNull(rawOutbox(active.id)).nextAttemptAt)
            assertEquals(1, rig.sweep.tick().failed, "due at once: the next tick sends it again")
            assertEquals(2, fake.requests.size)
        }
    }

    // ---- order, self-repair, closing pushes --------------------------------------------------------------------------------

    @Test
    fun `a change enqueued after a 100-row resync is leased before every resync row`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val changed = cast.activeRule()
            repeat(100) { forceRuleActivated(cast.driver.client.createAdr().id, 1L) }
            clearOutbox() // the activation's own row is gone: the resync alone owes every rule below
            val rig = sweepRig()
            assertTrue(rig.sweep.resync() >= 101)
            assertEquals(true, rawOutboxResync(changed.id), "the resync owed it")
            val amended = enforcementRequest(enforcement = automatedEnforcement(freshnessDays = 9), reason = "A real change")
            assertEquals(HttpStatusCode.NoContent, cast.approver.client.saveEnforcement(changed.id, amended).status)
            assertEquals(false, rawOutboxResync(changed.id), "a real change takes the row over")
            val first = rig.outbox.lease(rig.now, 1, OUTBOX_LEASE_MILLIS).single()
            assertEquals(changed.id.toLong(), first.adrId)
        }
    }

    @Test
    fun `the resync marks an unmarked ACTIVE, EXPIRED or SUPERSEDED ADR with a scope - and never a WITHDRAWN one`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val rig = sweepRig()
            val states = mapOf(
                AdrStatus.ACTIVE to true, AdrStatus.EXPIRED to true, AdrStatus.SUPERSEDED to true, AdrStatus.WITHDRAWN to false,
            ).map { (status, marked) ->
                val adr = cast.raise(complete = true)
                forceAdrScope(adr.id, SCOPE, automatedEnforcement())
                forceAdrStatus(adr.id, status)
                Triple(status, adr.id, marked)
            }
            rig.sweep.resync()
            for ((status, id, marked) in states) {
                assertEquals(marked, rawRule(id).activatedAt != null, "$status")
                assertEquals(marked, rawOutbox(id) != null, "$status")
            }
        }
    }

    @Test
    fun `a closing push carries no overrides, and a SUPERSEDED rule still names a successor that was deleted since`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val withOverride = cast.raise(complete = true)
            cast.driver.client.saveEnforcement(withOverride.id, enforcementRequest(overrides = listOf(manualOverride("legacy-billing"))))
            cast.activate(withOverride)
            val rig = sweepRig()
            assertEquals(1, rig.sweep.tick().delivered)
            assertEquals(1, fake.pushes().last().getValue("overrides").jsonArray.size, "the rule in force carries its override")
            cast.approver.client.moveAdrNow(withOverride.id, AdrStatus.WITHDRAWN, "Retired")
            rig.now += 120_000
            assertEquals(1, rig.sweep.tick().delivered)
            assertEquals(JsonArray(emptyList()), fake.pushes().last().getValue("overrides"), "closing never depends on a body")

            val old = cast.activeRule()
            val next = cast.raise(complete = true)
            cast.driver.client.setSupersedes(next.id, old.id)
            cast.approver.client.acceptSuccessorOk(old.id, next.id)
            cast.activate(next)
            cast.admin.client.delete("/api/v1/adrs/${next.id}")
            clearOutbox()
            forceEnqueue(old.id)
            assertEquals(1, rig.sweep.tick().delivered)
            val push = fake.pushes().last()
            assertEquals(old.id.toLong(), push.adrId())
            val named = push.getValue("supersededBy").toString().trim('"')
            assertEquals(next.key, named, "the link is immutable: a deleted successor still counts")
        }
    }

    private fun rawOutboxResync(adrId: UInt): Boolean = PostgresTestSupport.connect().use { c ->
        c.prepareStatement("SELECT resync FROM toadie_outbox WHERE adr_id = ? AND kind = 'RULE'").use { st ->
            st.setInt(1, adrId.toInt())
            st.executeQuery().use { rs ->
                check(rs.next()) { "no outbox row for $adrId" }
                rs.getBoolean(1)
            }
        }
    }
}
