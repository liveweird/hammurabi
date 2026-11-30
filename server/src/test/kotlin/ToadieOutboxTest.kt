package ch.nokillswit

import ch.nokillswit.adrs.AdrEventService
import ch.nokillswit.adrs.AdrExpirySweep
import ch.nokillswit.adrs.AdrStatus
import ch.nokillswit.adrs.DiscussionKind
import ch.nokillswit.toadie.OUTBOX_LEASE_MILLIS
import io.ktor.client.request.delete
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.time.Clock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What is OWED to Toadie and when (`adr-model.md` "Applies to and enforcement" > "Delivery"): the outbox row is written in the same
 * transaction as every change Toadie sees, only for an ADR that was once ACTIVE with a scope (`rule_activated_at`), and a second change
 * of a waiting rule raises its generation and resets its attempts. Nothing here sends: `ToadieOutboxSweepTest` does.
 */
class ToadieOutboxTest {
    private val amendment = "The check name changed"

    @Test
    fun `an ADR is owed to Toadie only once it is ACTIVE with a scope - drafts, reviews and plain ADRs never are`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val draft = cast.raise(complete = true)
            cast.driver.client.saveEnforcement(draft.id, enforcementRequest())
            assertNull(rawOutbox(draft.id), "a scoped draft")
            cast.driver.client.moveAdrNow(draft.id, AdrStatus.IN_REVIEW)
            assertNull(rawOutbox(draft.id), "in review (Toadie only checked the query)")
            assertNull(rawRule(draft.id).activatedAt)

            val plain = cast.raise(complete = true)
            cast.activate(plain)
            assertNull(rawOutbox(plain.id), "an ADR without a scope is an ordinary ADR")
            assertNull(rawRule(plain.id).activatedAt)
            cast.admin.client.delete("/api/v1/adrs/${plain.id}")
            assertNull(rawOutbox(plain.id), "and its delete owes nothing either")
        }
    }

    @Test
    fun `activation with a scope marks the rule once, owes it, and an amendment never moves the marker`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val active = cast.activeRule()
            val marked = assertNotNull(rawRule(active.id).activatedAt, "the marker is set in the activation")
            val row = assertNotNull(rawOutbox(active.id))
            assertEquals(1, row.generation)
            assertEquals(0, row.attempts)
            assertNull(row.lastError)
            assertTrue(row.nextAttemptAt >= marked - 5_000, "due at once")

            cast.approver.client.saveEnforcement(
                active.id, enforcementRequest(enforcement = automatedEnforcement(checkId = "other-check"), reason = amendment),
            )
            assertEquals(marked, rawRule(active.id).activatedAt, "the marker never resets")
        }
    }

    @Test
    fun `an amendment of a decision in force owes it again with the attempts reset - a no-op or a stale save does not`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                val cast = adrCast()
                val active = cast.activeRule()
                val first = assertNotNull(rawOutbox(active.id))
                forceOutbox(active.id, attempts = 5, nextAttemptAt = Long.MAX_VALUE / 2)
                val before = cast.approver.client.getAdr(active.id)
                val amended = enforcementRequest(enforcement = automatedEnforcement(freshnessDays = 14), reason = amendment)

                val stale = cast.approver.client.putEnforcement(active.id, before.revision - 1, amended)
                assertEquals(HttpStatusCode.Conflict, stale.status)
                assertEquals(1, assertNotNull(rawOutbox(active.id)).generation, "a refused write owes nothing")

                assertEquals(HttpStatusCode.NoContent, cast.approver.client.putEnforcement(active.id, before.revision, amended).status)
                val row = assertNotNull(rawOutbox(active.id))
                assertEquals(2, row.generation)
                assertEquals(first.enqueuedAt, row.enqueuedAt, "the age of the oldest owed change survives a re-enqueue")
                assertEquals(0, row.attempts)
                assertTrue(row.nextAttemptAt < Long.MAX_VALUE / 4, "due again now")

                val same = cast.approver.client.putEnforcement(active.id, before.revision + 1, amended)
                assertEquals(HttpStatusCode.NoContent, same.status)
                assertEquals(2, assertNotNull(rawOutbox(active.id)).generation, "a save that changes nothing owes nothing")
            }
        }

    @Test
    fun `a change Toadie cannot see owes nothing - the expiry date and an issue`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val active = cast.activeRule()
            val expiry = java.time.LocalDate.now(java.time.ZoneOffset.UTC).plusDays(90).toString()
            val dated = cast.approver.client.saveAdr(active.id, active.revision, active.asUpdate().copy(expiresOn = expiry))
            assertEquals(HttpStatusCode.NoContent, dated.status)
            assertEquals(HttpStatusCode.Created, cast.contributor.client.postEntry(active.id, DiscussionKind.ISSUE).status)
            assertEquals(1, assertNotNull(rawOutbox(active.id)).generation)
        }
    }

    @Test
    fun `withdrawing a decision in force owes its new status`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val active = cast.activeRule()
            val withdrawn = cast.approver.client.moveAdrNow(active.id, AdrStatus.WITHDRAWN, "No longer wanted")
            assertEquals(AdrStatus.WITHDRAWN, withdrawn.status)
            assertEquals(2, assertNotNull(rawOutbox(active.id)).generation)
        }
    }

    @Test
    fun `superseding a decision owes the PREDECESSOR (the successor has no scope and owes nothing)`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val old = cast.activeRule()
            val next = cast.raise(complete = true)
            assertEquals(HttpStatusCode.NoContent, cast.driver.client.setSupersedes(next.id, old.id).status)
            cast.approver.client.acceptSuccessorOk(old.id, next.id)
            cast.activate(next)
            assertEquals(AdrStatus.SUPERSEDED, cast.stranger.client.getAdr(old.id).status)
            assertEquals(2, assertNotNull(rawOutbox(old.id)).generation, "the predecessor's move to SUPERSEDED")
            assertNull(rawOutbox(next.id), "the successor was never ACTIVE with a scope")
        }
    }

    @Test
    fun `the expiry sweep owes a rule it expires`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val active = cast.activeRule()
            forceAdrExpiry(active.id, "2001-01-01")
            AdrExpirySweep(sharedDatabaseForTests(), AdrEventService(sharedDatabaseForTests()), Clock.systemUTC()).sweep()
            assertEquals(AdrStatus.EXPIRED, cast.stranger.client.getAdr(active.id).status)
            assertEquals(2, assertNotNull(rawOutbox(active.id)).generation)
        }
    }

    @Test
    fun `the lease serves both kinds - changes first, oldest due, a rule before a set at one moment, resyncs last - and no other`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                clearOutbox()
                val cast = adrCast()
                val ids = List(5) { cast.raise(complete = true).id }
                val rig = sweepRig()
                val now = rig.now
                forceEnqueue(ids[0], kind = "WAIVERS", nextAttemptAt = now - 100)
                forceEnqueue(ids[1], kind = "RULE", nextAttemptAt = now - 100)
                forceEnqueue(ids[1], kind = "WAIVERS", nextAttemptAt = now - 100)
                forceEnqueue(ids[2], kind = "WAIVERS", nextAttemptAt = now - 200)
                forceEnqueue(ids[3], kind = "RULE", resync = true, nextAttemptAt = now - 300)
                forceEnqueue(ids[3], kind = "WAIVERS", resync = true, nextAttemptAt = now - 300)
                forceEnqueue(ids[4], kind = "OTHER", nextAttemptAt = now - 400)
                assertEquals(6L, rig.outbox.pending(), "the gauge counts both kinds and nothing else")

                val leased = rig.outbox.lease(now, 20, OUTBOX_LEASE_MILLIS)
                val order = leased.map { (it.adrId.toUInt() to it.kind) }
                assertEquals(
                    listOf(
                        ids[2] to "WAIVERS", // the oldest real change
                        ids[1] to "RULE", // the same moment: the rule before the sets
                        ids[0] to "WAIVERS", // then by row id
                        ids[1] to "WAIVERS",
                        ids[3] to "RULE", // the resync's rows come last, the rule first
                        ids[3] to "WAIVERS",
                    ),
                    order,
                )
                assertTrue(leased.take(4).none { it.resync } && leased.drop(4).all { it.resync })
                assertEquals(now + OUTBOX_LEASE_MILLIS, assertNotNull(waiversOutbox(ids[2])).nextAttemptAt, "leased")
                val other = assertNotNull(rawOutbox(ids[4], "OTHER"))
                assertEquals(now - 400, other.nextAttemptAt, "a kind this build does not send is left alone")
            }
        }

    @Test
    fun `a soft delete bumps the revision and owes the delete - a rule that was never pushed owes nothing`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val active = cast.activeRule()
            val revision = rawRule(active.id).revision
            assertEquals(HttpStatusCode.NoContent, cast.admin.client.delete("/api/v1/adrs/${active.id}").status)
            val after = rawRule(active.id)
            assertTrue(after.deleted)
            assertEquals(revision + 1, after.revision, "the delete push must win on Toadie's last-writer-wins")
            assertEquals(2, assertNotNull(rawOutbox(active.id)).generation)

            val draft = cast.raise(complete = true)
            cast.driver.client.saveEnforcement(draft.id, enforcementRequest())
            assertEquals(HttpStatusCode.NoContent, cast.admin.client.delete("/api/v1/adrs/${draft.id}").status)
            assertNull(rawOutbox(draft.id))
            assertEquals(HttpStatusCode.NotFound, cast.admin.client.delete("/api/v1/adrs/${draft.id}").status)
        }
    }

    @Test
    fun `a scope added to a decision in force starts its rule`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val plain = cast.raise(complete = true)
            cast.activate(plain)
            assertNull(rawRule(plain.id).activatedAt)
            val response = cast.approver.client.saveEnforcement(plain.id, enforcementRequest(reason = "It applies to services after all"))
            assertEquals(HttpStatusCode.NoContent, response.status)
            assertNotNull(rawRule(plain.id).activatedAt)
            assertEquals(1, assertNotNull(rawOutbox(plain.id)).generation)
        }
    }
}
