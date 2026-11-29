package ch.nokillswit

import ch.nokillswit.adrs.AdrEventService
import ch.nokillswit.adrs.AdrExpirySweep
import ch.nokillswit.adrs.AdrStatus
import io.ktor.client.request.delete
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.time.Clock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Toadie applies a push only if its `revision` is newer than the one it holds (last-writer-wins), and the revision sent is the ADR's own:
 * so every change Toadie can see, the soft delete included, must carry a STRICTLY higher one (`AdrService.delete` bumps it for this).
 * The lifecycle is driven end to end and each step is pushed by the real sweep; the revisions the fake received must only grow, and
 * each must be the stored revision at that moment.
 */
class RuleRevisionMonotonicTest {
    private suspend fun SweepRig.pushOne(fake: FakeToadie, adr: UInt): Long {
        now += 120_000
        val before = fake.pushes().size
        assertEquals(1, sweep.tick().delivered, "one push owed")
        val pushes = fake.pushes()
        assertEquals(before + 1, pushes.size)
        assertEquals(adr.toLong(), pushes.last().adrId())
        assertEquals(rawRule(adr).revision, pushes.last().revision(), "the push carries the stored revision")
        return pushes.last().revision()
    }

    @Test
    fun `activate, amend, withdraw and delete push strictly growing revisions`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val active = cast.activeRule()
            val rig = sweepRig()
            val revisions = mutableListOf(rig.pushOne(fake, active.id))

            val amended = enforcementRequest(enforcement = automatedEnforcement(freshnessDays = 10), reason = "Tighter")
            assertEquals(HttpStatusCode.NoContent, cast.approver.client.saveEnforcement(active.id, amended).status)
            revisions += rig.pushOne(fake, active.id)

            cast.approver.client.moveAdrNow(active.id, AdrStatus.WITHDRAWN, "Retired")
            revisions += rig.pushOne(fake, active.id)

            assertEquals(HttpStatusCode.NoContent, cast.admin.client.delete("/api/v1/adrs/${active.id}").status)
            revisions += rig.pushOne(fake, active.id)

            assertEquals(revisions.sorted(), revisions)
            assertEquals(4, revisions.toSet().size, "strictly: $revisions")
            assertEquals("true", fake.pushes().last().getValue("deleted").toString())
        }
    }

    @Test
    fun `a supersede, an expiry and their deletes also grow`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            clearOutbox()
            val cast = adrCast()
            val rig = sweepRig()

            val old = cast.activeRule()
            val pushedActive = rig.pushOne(fake, old.id)
            val next = cast.raise(complete = true)
            cast.driver.client.setSupersedes(next.id, old.id)
            cast.approver.client.acceptSuccessorOk(old.id, next.id)
            cast.activate(next)
            val pushedSuperseded = rig.pushOne(fake, old.id)
            cast.admin.client.delete("/api/v1/adrs/${old.id}")
            val pushedDeleted = rig.pushOne(fake, old.id)
            val grown = pushedActive < pushedSuperseded && pushedSuperseded < pushedDeleted
            assertTrue(grown, "$pushedActive $pushedSuperseded $pushedDeleted")

            val expiring = cast.activeRule()
            val first = rig.pushOne(fake, expiring.id)
            forceAdrExpiry(expiring.id, "2001-01-01")
            AdrExpirySweep(sharedDatabaseForTests(), AdrEventService(sharedDatabaseForTests()), Clock.systemUTC()).sweep()
            val expired = rig.pushOne(fake, expiring.id)
            cast.admin.client.delete("/api/v1/adrs/${expiring.id}")
            val deleted = rig.pushOne(fake, expiring.id)
            assertTrue(first < expired && expired < deleted, "$first $expired $deleted")
        }
    }
}
