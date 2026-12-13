package ch.nokillswit

import ch.nokillswit.adrs.AdrParticipantRequest
import ch.nokillswit.adrs.AdrResponse
import ch.nokillswit.adrs.AdrRole
import ch.nokillswit.adrs.AdrStatus
import ch.nokillswit.infra.ProblemTypes
import ch.nokillswit.plugins.ProblemDetail
import io.ktor.client.call.body
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.sql.Connection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 0.7.0 "who holds the Approver seat" (`adr-model.md` "Participants", `authorization.md`): nobody but ADMIN makes themselves the
 * Approver, and from `IN_REVIEW` on only the current Approver or ADMIN changes who holds the seat. Without it the Driver could hand
 * themselves the seat in a participants PUT and then approve or withdraw their own ADR.
 */
class AdrApproverSeatTest {
    private fun roster(vararg seats: Pair<AdrActor, AdrRole>) = seats.map { (who, role) -> AdrParticipantRequest(who.id, role) }

    /** A second connection holding a row lock the test releases on purpose (`AdrRowLockTest`'s shape). */
    private class OpenTransaction : AutoCloseable {
        private val connection: Connection = PostgresTestSupport.connect().also { it.autoCommit = false }

        fun execute(sql: String) = connection.createStatement().use { it.execute(sql) }

        override fun close() {
            // Best-effort: the rollback of a connection that is already gone is not worth masking the test's own failure.
            val _ = runCatching { connection.rollback() }
            connection.close()
        }
    }

    /**
     * Runs [first] and then [second], both queued on the ADR's row lock that another transaction holds, in THAT order (the second only
     * starts once the first waits, and it queues behind the first on the lock and on the actor's budget row); releases the lock and
     * answers both. The order of the two writes is decided by the test, not by the scheduler.
     */
    private suspend fun <A, B> queued(adrId: UInt, first: suspend () -> A, second: suspend () -> B): Pair<A, B> =
        OpenTransaction().use { holder ->
            holder.execute("SELECT id FROM adrs WHERE id = $adrId FOR NO KEY UPDATE")
            coroutineScope {
                val one = async(Dispatchers.Default) { first() }
                awaitLockWait("", sessions = 1)
                val two = async(Dispatchers.Default) { second() }
                awaitLockWait("", sessions = 2)
                assertFalse(one.isCompleted || two.isCompleted, "both wait while another transaction holds the row")
                holder.close()
                withContext(Dispatchers.Default) { withTimeout(15_000) { one.await() to two.await() } }
            }
        }

    @Test
    fun `the two-step exploit - take the Approver seat of an ACTIVE ADR, then withdraw it - is refused at step one`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.raise(complete = true)
        cast.activate(adr)
        val heir = adrActor("heir")
        val active = cast.driver.client.getAdr(adr.id)
        // Step 1: the Driver names themselves Approver (handing the Driver seat to someone else).
        val takeSeat = roster(cast.driver to AdrRole.APPROVER, heir to AdrRole.DRIVER)
        val step1 = cast.driver.client.setParticipants(adr.id, takeSeat, active.revision)
        assertEquals(HttpStatusCode.Forbidden, step1.status)
        // Step 2 has nothing to stand on: the Approver is who it was, and the Driver cannot withdraw.
        assertEquals(HttpStatusCode.Forbidden, cast.driver.client.moveAdr(adr.id, active.revision, AdrStatus.WITHDRAWN).status)
        val after = cast.admin.client.getAdr(adr.id)
        assertEquals(AdrStatus.ACTIVE, after.status)
        assertEquals(active.revision, after.revision, "a refused write bumps nothing")
        assertEquals(cast.approver.id, after.participants.single { it.role == AdrRole.APPROVER }.userId)
    }

    @Test
    fun `a Driver cannot approve their own ADR in review through the participants either`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.raise(complete = true)
        cast.driver.client.moveAdrNow(adr.id, AdrStatus.IN_REVIEW)
        val heir = adrActor("heir")
        val review = cast.driver.client.getAdr(adr.id)
        val takeSeat = roster(cast.driver to AdrRole.APPROVER, heir to AdrRole.DRIVER)
        val taken = cast.driver.client.setParticipants(adr.id, takeSeat, review.revision)
        assertEquals(HttpStatusCode.Forbidden, taken.status)
        // Dropping or replacing the Approver is the Approver's, too.
        val dropped = cast.driver.client.setParticipants(adr.id, roster(cast.driver to AdrRole.DRIVER), review.revision)
        assertEquals(HttpStatusCode.Forbidden, dropped.status)
        val swapSeat = roster(cast.driver to AdrRole.DRIVER, heir to AdrRole.APPROVER)
        val replaced = cast.driver.client.setParticipants(adr.id, swapSeat, review.revision)
        assertEquals(HttpStatusCode.Forbidden, replaced.status)
        assertEquals(review.revision, cast.admin.client.getAdr(adr.id).revision)
    }

    @Test
    fun `self-approval is refused before review too, and the 403 wins over a malformed set and a stale revision`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val draft = cast.driver.client.createAdr()
        val heir = adrActor("heir")
        val self = roster(cast.driver to AdrRole.APPROVER, heir to AdrRole.DRIVER)
        assertEquals(HttpStatusCode.Forbidden, cast.driver.client.setParticipants(draft.id, self, draft.revision).status)
        // No Driver in the set (a 400 for anybody else) and a stale revision (a 409): still the 403.
        val headless = roster(cast.driver to AdrRole.APPROVER)
        assertEquals(HttpStatusCode.Forbidden, cast.driver.client.setParticipants(draft.id, headless, draft.revision).status)
        assertEquals(HttpStatusCode.Forbidden, cast.driver.client.setParticipants(draft.id, self, 99).status)
        // The Driver may name SOMEONE ELSE before review, replace them and drop them.
        val named = cast.driver.client.setParticipants(draft.id, roster(cast.driver to AdrRole.DRIVER, cast.approver to AdrRole.APPROVER))
        assertEquals(HttpStatusCode.NoContent, named.status)
        val replaced = cast.driver.client.setParticipants(draft.id, roster(cast.driver to AdrRole.DRIVER, heir to AdrRole.APPROVER))
        assertEquals(HttpStatusCode.NoContent, replaced.status)
        val dropped = cast.driver.client.setParticipants(draft.id, roster(cast.driver to AdrRole.DRIVER))
        assertEquals(HttpStatusCode.NoContent, dropped.status)
        // A Contributor never reaches the verdict (the coarse guard), an Approver already in the seat keeps it.
        val adr = cast.raise()
        assertEquals(
            HttpStatusCode.NoContent,
            cast.approver.client.setParticipants(
                adr.id,
                roster(cast.driver to AdrRole.DRIVER, cast.approver to AdrRole.APPROVER, heir to AdrRole.CONTRIBUTOR),
            ).status,
        )
    }

    @Test
    fun `the refusal names the rule and is audited as an authz denial`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.raise(complete = true)
        cast.activate(adr)
        val heir = adrActor("heir")
        withAuditCapture { capture ->
            val response = cast.driver.client.setParticipants(adr.id, roster(cast.driver to AdrRole.APPROVER, heir to AdrRole.DRIVER))
            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertNotNull(response.body<ProblemDetail>().detail)
            val path = "/api/v1/adrs/${adr.id}/participants"
            val denied = capture.awaitEvent { it.message == "authz.denied" && it.hasKeyValue("path", path) }
            assertNotNull(denied, "the 403 leaves the denial trail")
            assertTrue(denied.hasKeyValue("byUserId", cast.driver.id.toLong()))
        }
    }

    @Test
    fun `from review on the Approver hands the seat to someone else, in review and when ACTIVE`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.raise(complete = true)
        cast.driver.client.moveAdrNow(adr.id, AdrStatus.IN_REVIEW)
        val second = adrActor("second")
        val third = adrActor("third")
        val team = roster(cast.driver to AdrRole.DRIVER, cast.contributor to AdrRole.CONTRIBUTOR, cast.informed to AdrRole.INFORMED)
        val handOn = team + roster(second to AdrRole.APPROVER)
        assertEquals(HttpStatusCode.NoContent, cast.approver.client.setParticipants(adr.id, handOn).status)
        // The old Approver is out; the new one decides.
        val revision = cast.admin.client.getAdr(adr.id).revision
        assertEquals(HttpStatusCode.Forbidden, cast.approver.client.moveAdr(adr.id, revision, AdrStatus.ACTIVE).status)
        second.client.moveAdrNow(adr.id, AdrStatus.ACTIVE)
        assertEquals(HttpStatusCode.NoContent, second.client.setParticipants(adr.id, team + roster(third to AdrRole.APPROVER)).status)
        val seat = cast.admin.client.getAdr(adr.id).participants.single { it.role == AdrRole.APPROVER }
        assertEquals(third.id, seat.userId)
        third.client.moveAdrNow(adr.id, AdrStatus.WITHDRAWN)
    }

    @Test
    fun `a Driver handover and the other seats still work from review on, the Approver seat unchanged`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.raise(complete = true)
        cast.activate(adr)
        val heir = adrActor("heir")
        val handover = roster(
            heir to AdrRole.DRIVER,
            cast.approver to AdrRole.APPROVER,
            cast.driver to AdrRole.CONTRIBUTOR,
            cast.informed to AdrRole.INFORMED,
        )
        assertEquals(HttpStatusCode.NoContent, cast.driver.client.setParticipants(adr.id, handover).status)
        val after = cast.admin.client.getAdr(adr.id)
        assertEquals(heir.id, after.participants.single { it.role == AdrRole.DRIVER }.userId)
        assertEquals(cast.approver.id, after.participants.single { it.role == AdrRole.APPROVER }.userId)
        // The new Driver, in turn, cannot take the seat either.
        val grab = heir.client.setParticipants(adr.id, roster(heir to AdrRole.APPROVER, cast.driver to AdrRole.DRIVER))
        assertEquals(HttpStatusCode.Forbidden, grab.status)
    }

    @Test
    fun `ADMIN may do anything with the seat, naming themselves included, at any status`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.raise(complete = true)
        cast.activate(adr)
        val heir = adrActor("heir")
        // Replace the Approver when ACTIVE, then take the seat, then clear it.
        assertEquals(
            HttpStatusCode.NoContent,
            cast.admin.client.setParticipants(adr.id, roster(cast.driver to AdrRole.DRIVER, heir to AdrRole.APPROVER)).status,
        )
        assertEquals(
            HttpStatusCode.NoContent,
            cast.admin.client.setParticipants(adr.id, roster(cast.driver to AdrRole.DRIVER, cast.admin to AdrRole.APPROVER)).status,
        )
        assertEquals(HttpStatusCode.NoContent, cast.admin.client.setParticipants(adr.id, roster(cast.driver to AdrRole.DRIVER)).status)
    }

    @Test
    fun `canChangeApprover is served per caller and status`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.raise(complete = true)
        fun seats() = listOf("driver", "approver", "contributor", "stranger", "admin")
        suspend fun flags() = seats().associateWith { cast.everyone.getValue(it).client.getAdr(adr.id).canChangeApprover }
        assertEquals(
            mapOf("driver" to true, "approver" to true, "contributor" to false, "stranger" to false, "admin" to true),
            flags(),
            "before review the Driver and the Approver",
        )
        cast.driver.client.moveAdrNow(adr.id, AdrStatus.IN_REVIEW)
        val inReview = flags()
        assertFalse(inReview.getValue("driver"))
        assertTrue(inReview.getValue("approver"))
        assertTrue(inReview.getValue("admin"))
        cast.approver.client.moveAdrNow(adr.id, AdrStatus.ACTIVE)
        assertEquals(inReview, flags(), "the same once ACTIVE")
        cast.approver.client.moveAdrNow(adr.id, AdrStatus.WITHDRAWN)
        assertTrue(flags().values.none { it }, "a terminal ADR changes nobody")
    }

    @Test
    fun `the send back is no way round the seat - once an ADR has been in review only its Approver or ADMIN changes the Approver`() =
        testApplication {
            usePostgresTestcontainer()
            val cast = adrCast()
            val adr = cast.raise(complete = true)
            cast.driver.client.moveAdrNow(adr.id, AdrStatus.IN_REVIEW)
            val accomplice = adrActor("accomplice")
            // Step 1: the Driver sends it back to draft (allowed, to fix the text).
            val draft = cast.driver.client.moveAdrNow(adr.id, AdrStatus.SOLUTION_DRAFT)
            assertEquals(AdrStatus.SOLUTION_DRAFT, draft.status)
            // Step 2: replacing the Approver in the draft is refused (or the accomplice would activate it after step 3).
            val swap = roster(cast.driver to AdrRole.DRIVER, cast.contributor to AdrRole.CONTRIBUTOR, accomplice to AdrRole.APPROVER)
            assertEquals(HttpStatusCode.Forbidden, cast.driver.client.setParticipants(adr.id, swap, draft.revision).status)
            val dropped = roster(cast.driver to AdrRole.DRIVER)
            assertEquals(HttpStatusCode.Forbidden, cast.driver.client.setParticipants(adr.id, dropped, draft.revision).status)
            // The verdict agrees: no seat for the Driver, one for the Approver and ADMIN.
            assertFalse(cast.driver.client.getAdr(adr.id).canChangeApprover)
            assertTrue(cast.approver.client.getAdr(adr.id).canChangeApprover)
            assertTrue(cast.admin.client.getAdr(adr.id).canChangeApprover)
            // The Driver keeps the rest: a Driver handover with the seat untouched.
            val keep = roster(cast.driver to AdrRole.DRIVER, cast.approver to AdrRole.APPROVER, accomplice to AdrRole.CONTRIBUTOR)
            assertEquals(HttpStatusCode.NoContent, cast.driver.client.setParticipants(adr.id, keep).status)
            // The Approver (and ADMIN) can still hand the seat on in the draft.
            val handOn = roster(cast.driver to AdrRole.DRIVER, accomplice to AdrRole.APPROVER)
            assertEquals(HttpStatusCode.NoContent, cast.approver.client.setParticipants(adr.id, handOn).status)
            val another = adrActor("another")
            val adminSwap = roster(cast.driver to AdrRole.DRIVER, another to AdrRole.APPROVER)
            assertEquals(HttpStatusCode.NoContent, cast.admin.client.setParticipants(adr.id, adminSwap).status)
            assertEquals(another.id, cast.admin.client.getAdr(adr.id).participants.single { it.role == AdrRole.APPROVER }.userId)
        }

    @Test
    fun `a stale editor that did not touch the seat gets the revision conflict, not a false 403`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.raise(complete = true)
        cast.driver.client.moveAdrNow(adr.id, AdrStatus.IN_REVIEW)
        val stale = cast.driver.client.getAdr(adr.id)
        val staleSet = stale.participants.map { AdrParticipantRequest(it.userId, it.role) }
        // Meanwhile the Approver hands the seat to someone else (the revision moves).
        val successor = adrActor("successor")
        val handOn = roster(cast.driver to AdrRole.DRIVER, successor to AdrRole.APPROVER)
        assertEquals(HttpStatusCode.NoContent, cast.approver.client.setParticipants(adr.id, handOn).status)
        // The Driver's editor still lists the old Approver, so against the locked set it looks like a seat change: it is stale first.
        val refused = cast.driver.client.setParticipants(adr.id, staleSet, stale.revision)
        assertEquals(HttpStatusCode.Conflict, refused.status)
        assertEquals(ProblemTypes.REVISION_CONFLICT, refused.body<ProblemDetail>().type)
        // Reloaded, the same Driver is judged on the seat as usual.
        val fresh = cast.driver.client.getAdr(adr.id)
        val again = cast.driver.client.setParticipants(adr.id, staleSet, fresh.revision)
        assertEquals(HttpStatusCode.Forbidden, again.status)
    }

    @Test
    fun `an Approver whose account was deleted cannot be replaced by the Driver, ADMIN fixes it`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.raise(complete = true)
        cast.driver.client.moveAdrNow(adr.id, AdrStatus.IN_REVIEW)
        TestUsers.softDelete(cast.approver.id)
        val heir = adrActor("heir")
        val replace = roster(cast.driver to AdrRole.DRIVER, heir to AdrRole.APPROVER)
        assertEquals(HttpStatusCode.Forbidden, cast.driver.client.setParticipants(adr.id, replace).status)
        assertEquals(HttpStatusCode.Forbidden, cast.driver.client.setParticipants(adr.id, roster(cast.driver to AdrRole.DRIVER)).status)
        // The seat untouched (the deleted Approver stays listed) is not judged.
        val keep = roster(cast.driver to AdrRole.DRIVER, cast.approver to AdrRole.APPROVER, heir to AdrRole.CONTRIBUTOR)
        assertEquals(HttpStatusCode.NoContent, cast.driver.client.setParticipants(adr.id, keep).status)
        assertEquals(HttpStatusCode.NoContent, cast.admin.client.setParticipants(adr.id, replace).status)
        assertEquals(heir.id, cast.admin.client.getAdr(adr.id).participants.single { it.role == AdrRole.APPROVER }.userId)
    }

    @Test
    fun `a seat swap racing the move into review loses to it - the swap is stale, the Approver stays`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.raise(complete = true)
        val heir = adrActor("heir")
        val swap = roster(cast.driver to AdrRole.DRIVER, heir to AdrRole.APPROVER)
        // Both were composed against the same revision; the move gets the row first.
        val (moved, swapped) = queued(
            adr.id,
            { cast.driver.client.moveAdr(adr.id, adr.revision, AdrStatus.IN_REVIEW) },
            { cast.driver.client.setParticipants(adr.id, swap, adr.revision) },
        )
        assertEquals(HttpStatusCode.OK, moved.status)
        assertEquals(HttpStatusCode.Conflict, swapped.status, "the swap can no longer land: the revision moved with the review")
        assertEquals(ProblemTypes.REVISION_CONFLICT, swapped.body<ProblemDetail>().type)
        val after = cast.admin.client.getAdr(adr.id)
        assertEquals(AdrStatus.IN_REVIEW, after.status)
        assertEquals(cast.approver.id, after.participants.single { it.role == AdrRole.APPROVER }.userId)
        // Composed afresh, the same swap is the Driver's no more.
        assertEquals(HttpStatusCode.Forbidden, cast.driver.client.setParticipants(adr.id, swap, after.revision).status)
    }

    @Test
    fun `a seat swap that gets the row before the move is the Driver's to make, and the move is then stale`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.raise(complete = true)
        val heir = adrActor("heir")
        val swap = roster(cast.driver to AdrRole.DRIVER, heir to AdrRole.APPROVER)
        val (swapped, moved) = queued(
            adr.id,
            { cast.driver.client.setParticipants(adr.id, swap, adr.revision) },
            { cast.driver.client.moveAdr(adr.id, adr.revision, AdrStatus.IN_REVIEW) },
        )
        assertEquals(HttpStatusCode.NoContent, swapped.status, "still a draft when the swap got the row")
        assertEquals(HttpStatusCode.Conflict, moved.status)
        assertEquals(ProblemTypes.REVISION_CONFLICT, moved.body<ProblemDetail>().type)
        val after = cast.admin.client.getAdr(adr.id)
        assertEquals(AdrStatus.PROBLEM_RAISED, after.status)
        assertEquals(heir.id, after.participants.single { it.role == AdrRole.APPROVER }.userId)
    }

    @Test
    fun `a Contributor promoted to Approver by the Driver is refused once the ADR has been in review - the Approver may do it`() =
        testApplication {
            usePostgresTestcontainer()
            val cast = adrCast()
            // The Contributor takes the seat and the Approver steps down to Contributor: one Approver before and after.
            val promote = roster(
                cast.driver to AdrRole.DRIVER,
                cast.contributor to AdrRole.APPROVER,
                cast.approver to AdrRole.CONTRIBUTOR,
                cast.informed to AdrRole.INFORMED,
            )
            val stages = mapOf<String, suspend (AdrResponse) -> Unit>(
                "in review" to { adr -> cast.driver.client.moveAdrNow(adr.id, AdrStatus.IN_REVIEW) },
                "ACTIVE" to { adr -> cast.activate(adr) },
                "sent back to draft" to { adr ->
                    cast.driver.client.moveAdrNow(adr.id, AdrStatus.IN_REVIEW)
                    cast.driver.client.moveAdrNow(adr.id, AdrStatus.SOLUTION_DRAFT)
                },
            )
            for ((stage, enter) in stages) {
                val adr = cast.raise(complete = true)
                enter(adr)
                val before = cast.admin.client.getAdr(adr.id)
                val refused = cast.driver.client.setParticipants(adr.id, promote, before.revision)
                assertEquals(HttpStatusCode.Forbidden, refused.status, stage)
                val unchanged = cast.admin.client.getAdr(adr.id)
                assertEquals(before.revision, unchanged.revision, "$stage: a refused write bumps nothing")
                assertEquals(cast.approver.id, unchanged.participants.single { it.role == AdrRole.APPROVER }.userId, stage)
                // The Approver, whose seat it is, may hand it to a Contributor.
                assertEquals(HttpStatusCode.NoContent, cast.approver.client.setParticipants(adr.id, promote, before.revision).status, stage)
                val promoted = cast.admin.client.getAdr(adr.id)
                assertEquals(cast.contributor.id, promoted.participants.single { it.role == AdrRole.APPROVER }.userId, stage)
            }
        }
}
