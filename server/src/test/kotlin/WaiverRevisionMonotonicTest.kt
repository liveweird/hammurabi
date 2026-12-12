package ch.nokillswit

import ch.nokillswit.adrs.AdrEventService
import ch.nokillswit.adrs.AdrEventServiceKey
import ch.nokillswit.adrs.AdrExpirySweep
import ch.nokillswit.adrs.AdrStatus
import ch.nokillswit.adrs.AdrWaiverExpiry
import ch.nokillswit.adrs.WaiverState
import io.ktor.client.request.delete
import io.ktor.http.HttpStatusCode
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The waiver SET has its own revision (`adrs.waiver_revision`, V26) that Toadie's last-writer-wins compares (the sweep sends it,
 * `ToadieWaiverSweepTest`), so it must only grow, by one, exactly when the set Toadie holds changes, under the ADR row lock
 * (`persistence.md` "Waivers (V26)"). The sibling of `RuleRevisionMonotonicTest`: every trigger of the table in `adr-model.md`
 * "Waivers" bumps and owes the `WAIVERS` row, or does not. Nothing here sends.
 */
class WaiverRevisionMonotonicTest {
    /** A raw JDBC transaction standing in for another writer of the ADR row (`AdrRowLockTest`'s); rolled back when closed. */
    private class OpenTransaction : AutoCloseable {
        private val connection: Connection = PostgresTestSupport.connect().also { it.autoCommit = false }

        fun execute(sql: String) = connection.createStatement().use { it.execute(sql) }

        override fun close() {
            // Best-effort: the rollback of a connection that is already gone is not worth masking the test's own failure.
            val _ = runCatching { connection.rollback() }
            connection.close()
        }
    }

    private fun today(): LocalDate = LocalDate.now(ZoneOffset.UTC)

    private suspend fun AdrCast.approved(adr: UInt, asset: String, days: Long = 3): UInt =
        stranger.client.requestWaiverOk(adr, waiverRequest(asset))
            .also { approver.client.approveWaiver(adr, it.id, waiverDay(days)).waiverOk() }.id

    @Test
    fun `a request, rejection and withdrawal change nothing - an approval and a revocation each bump and owe the set`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val first = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("one"))
            val second = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("two"))
            val third = cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("three"))
            cast.stranger.client.deleteWaiver(adr.id, third.id)
            cast.approver.client.rejectWaiver(adr.id, second.id).waiverOk()
            assertEquals(0, rawWaiverRevision(adr.id), "request, rejection and withdrawal: the pushed set did not change")
            assertNull(waiversOutbox(adr.id))

            cast.approver.client.approveWaiver(adr.id, first.id, waiverDay(5)).waiverOk()
            assertEquals(1, rawWaiverRevision(adr.id))
            assertEquals(1L, waiversOutbox(adr.id)?.generation)
            cast.approver.client.revokeWaiver(adr.id, first.id).waiverOk()
            assertEquals(2, rawWaiverRevision(adr.id))
            assertEquals(2L, waiversOutbox(adr.id)?.generation, "the same row, owed again")
            assertNull(rawOutbox(adr.id), "the rule's own row is another kind and is untouched")
        }
    }

    @Test
    fun `an extension bumps and owes the set, a no-op or a refused one changes nothing`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val waiver = cast.approved(adr.id, "extended")
            assertEquals(1, rawWaiverRevision(adr.id))
            assertEquals(HttpStatusCode.BadRequest, cast.approver.client.extendWaiver(adr.id, waiver, waiverDay(2)).status)
            assertEquals(HttpStatusCode.Forbidden, cast.driver.client.extendWaiver(adr.id, waiver, waiverDay(9)).status)
            cast.approver.client.extendWaiver(adr.id, waiver, waiverDay(3)).waiverOk() // the same day: a no-op
            assertEquals(1, rawWaiverRevision(adr.id), "refused and no-op writes change nothing")
            assertEquals(1L, waiversOutbox(adr.id)?.generation)

            cast.approver.client.extendWaiver(adr.id, waiver, waiverDay(9)).waiverOk()
            assertEquals(2, rawWaiverRevision(adr.id))
            assertEquals(2L, waiversOutbox(adr.id)?.generation, "the same row, owed again")
            assertNull(rawOutbox(adr.id), "the rule's own row is another kind and is untouched")
        }
    }

    @Test
    fun `an approval, an extension, a revocation, the expiry pass and every ending push strictly growing revisions`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val seen = mutableListOf<Long>()
            fun note() = seen.add(rawWaiverRevision(adr.id))

            val one = cast.approved(adr.id, "one")
            note()
            cast.approver.client.revokeWaiver(adr.id, one).waiverOk()
            note()
            val two = cast.approved(adr.id, "two")
            note()
            cast.approver.client.extendWaiver(adr.id, two, waiverDay(6)).waiverOk()
            note()
            forceWaiverState(two, WaiverState.APPROVED, until = today().minusDays(1).toString(), decidedBy = cast.approver.id)
            AdrWaiverExpiry(sharedDatabaseForTests(), application.attributes[AdrEventServiceKey], Clock.systemUTC()).sweep()
            assertEquals(WaiverState.EXPIRED.name, rawWaiverState(two))
            note()
            cast.approved(adr.id, "three")
            note()
            cast.approver.client.moveAdrNow(adr.id, AdrStatus.WITHDRAWN, "Retired")
            note()
            assertEquals(HttpStatusCode.NoContent, cast.admin.client.delete("/api/v1/adrs/${adr.id}").status)
            note()

            assertEquals(seen.sorted(), seen)
            assertEquals(seen.size, seen.toSet().size, "strictly: $seen")
            assertEquals(seen.indices.map { it + 1L }, seen, "and by one each: $seen")
            assertEquals(seen.size.toLong(), waiversOutbox(adr.id)?.generation, "owed after every one of them")
        }
    }

    @Test
    fun `an ADR leaving ACTIVE owes the closing set only if it held one - withdrawn, superseded, expired, deleted`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val events = AdrEventService(sharedDatabaseForTests())

            // Never had a waiver approved: every ending owes nothing.
            val bare = cast.activeScoped()
            cast.stranger.client.requestWaiverOk(bare.id)
            cast.approver.client.moveAdrNow(bare.id, AdrStatus.WITHDRAWN, "Retired")
            assertEquals(0, rawWaiverRevision(bare.id))
            assertNull(waiversOutbox(bare.id), "revision 0: nothing to close")
            cast.admin.client.delete("/api/v1/adrs/${bare.id}")
            assertEquals(0, rawWaiverRevision(bare.id))
            assertNull(waiversOutbox(bare.id))

            // Withdrawn after an approval.
            val withdrawn = cast.activeScoped()
            cast.approved(withdrawn.id, "a")
            cast.approver.client.moveAdrNow(withdrawn.id, AdrStatus.WITHDRAWN, "Retired")
            assertEquals(2, rawWaiverRevision(withdrawn.id))
            assertEquals(2L, waiversOutbox(withdrawn.id)?.generation)

            // Superseded: the predecessor leaves ACTIVE when its successor is activated.
            val old = cast.activeScoped()
            cast.approved(old.id, "b")
            val next = cast.raise(complete = true)
            cast.driver.client.setSupersedes(next.id, old.id)
            cast.approver.client.acceptSuccessorOk(old.id, next.id)
            cast.activate(next)
            assertEquals(AdrStatus.SUPERSEDED, cast.stranger.client.getAdr(old.id).status)
            assertEquals(2, rawWaiverRevision(old.id))
            assertEquals(2L, waiversOutbox(old.id)?.generation)
            assertEquals(0, rawWaiverRevision(next.id), "the successor never had one")
            assertNull(waiversOutbox(next.id))

            // Expired by the ADR sweep.
            val expiring = cast.activeScoped()
            cast.approved(expiring.id, "c")
            forceAdrExpiry(expiring.id, "2001-01-01")
            AdrExpirySweep(sharedDatabaseForTests(), events, Clock.systemUTC()).sweep()
            assertEquals(AdrStatus.EXPIRED, cast.stranger.client.getAdr(expiring.id).status)
            assertEquals(2, rawWaiverRevision(expiring.id))
            assertEquals(2L, waiversOutbox(expiring.id)?.generation)

            // Deleted while ACTIVE.
            val deleted = cast.activeScoped()
            cast.approved(deleted.id, "d")
            assertEquals(HttpStatusCode.NoContent, cast.admin.client.delete("/api/v1/adrs/${deleted.id}").status)
            assertEquals(2, rawWaiverRevision(deleted.id))
            assertEquals(2L, waiversOutbox(deleted.id)?.generation)
        }
    }

    @Test
    fun `two concurrent approvals of different assets take two distinct, consecutive revisions`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.activeScoped()
            val asked = (1..2).map { cast.stranger.client.requestWaiverOk(adr.id, waiverRequest("race-$it")) }
            withAuditCapture { capture ->
                val answers = OpenTransaction().use { writer ->
                    // Both approvals are in flight and BLOCKED together (AdrRowLockTest's pattern): they then race for the lock.
                    writer.execute("SELECT id FROM adrs WHERE id = ${adr.id} FOR NO KEY UPDATE")
                    coroutineScope {
                        val pending = asked.map { waiver ->
                            async(Dispatchers.Default) { cast.approver.client.approveWaiver(adr.id, waiver.id, waiverDay(4)) }
                        }
                        awaitLockWait("", sessions = 2) // one waits on the ADR row, the other behind it on the actor's budget row
                        assertTrue(pending.none { it.isCompleted }, "both wait while another transaction holds the row")
                        writer.close()
                        withContext(Dispatchers.Default) { withTimeout(15_000) { pending.awaitAll() } }
                    }
                }
                assertTrue(answers.all { it.status == HttpStatusCode.OK }, answers.map { it.status }.toString())
                assertEquals(2, rawWaiverRevision(adr.id))
                capture.awaitEvent { e -> e.message == "adr.waiver_decided" && e.hasKeyValue("waiverId", asked[0].id.toLong()) }
                capture.awaitEvent { e -> e.message == "adr.waiver_decided" && e.hasKeyValue("waiverId", asked[1].id.toLong()) }
                val revisions = capture.events.filter { it.message == "adr.waiver_decided" && it.hasKeyValue("adrId", adr.id.toLong()) }
                    .mapNotNull { e -> e.keyValuePairs.orEmpty().singleOrNull { it.key == "waiverRevision" }?.value as? Long }
                assertEquals(listOf(1L, 2L), revisions.sorted(), "each decision names its own revision")
            }
            assertEquals(2L, waiversOutbox(adr.id)?.generation)
        }
    }
}
