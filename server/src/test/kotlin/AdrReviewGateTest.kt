package ch.nokillswit

import ch.nokillswit.adrs.AdrResponse
import ch.nokillswit.adrs.AdrStatus
import ch.nokillswit.adrs.DiscussionKind
import ch.nokillswit.infra.ProblemTypes
import ch.nokillswit.plugins.ProblemDetail
import io.ktor.client.call.body
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.ktor.client.statement.HttpResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.sql.Connection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The review gate (`adr-model.md` "Applies to and enforcement"): entering `IN_REVIEW` with a scope needs Toadie to accept the query and
 * the enforcement to be there; the call is made outside any lock and only for a move that would otherwise pass; a failure is a typed 503
 * or a 429 and never echoes Toadie's text. The same check guards a scope that is new to an ADR in review or in force on the PUT.
 */
class AdrReviewGateTest {

    /** A complete, scoped, enforced draft raised by the cast's Driver (the scope was written pre-active, so Toadie has not seen it). */
    private suspend fun AdrCast.scopedDraft(enforced: Boolean = true): AdrResponse {
        val adr = raise(complete = true)
        driver.client.saveEnforcement(adr.id, enforcementRequest(enforcement = if (enforced) automatedEnforcement() else null))
        return driver.client.getAdr(adr.id)
    }

    @Test
    fun `a clean preview lets the ADR into review - one call, no sample, and the scope is stored as written`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.scopedDraft()
            val moved = cast.driver.client.moveAdr(adr.id, adr.revision, AdrStatus.IN_REVIEW)
            assertEquals(HttpStatusCode.OK, moved.status)
            val read = moved.body<AdrResponse>()
            assertEquals(AdrStatus.IN_REVIEW, read.status)
            assertEquals(adr.revision + 1, read.revision)
            val call = fake.requests.single()
            assertEquals("POST", call.method)
            assertEquals("/integration/conformance/v1/scope/preview", call.path)
            assertEquals("""{"query":"$SCOPE","sampleSize":0}""", call.body)
            // `ACTIVE` re-checks completeness only: no second call.
            assertEquals(HttpStatusCode.OK, cast.approver.client.moveAdr(adr.id, read.revision, AdrStatus.ACTIVE).status)
            assertEquals(1, fake.requests.size)
        }
    }

    @Test
    fun `a query with diagnostics is a 400 naming codes and positions only, and the ADR stays a draft`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.scopedDraft()
            fake.rawBody = DIAGNOSTIC_PREVIEW
            val refused = cast.driver.client.moveAdr(adr.id, adr.revision, AdrStatus.IN_REVIEW)
            assertEquals(HttpStatusCode.BadRequest, refused.status)
            val detail = refused.body<ProblemDetail>().detail.orEmpty()
            assertTrue("UNKNOWN_BLUEPRINT at 1:8" in detail, detail)
            val echoed = listOf("LEAKED-TOADIE-TEXT", "suggestion", "service").filter { it in detail }
            assertEquals(emptyList(), echoed, "Toadie's text is never echoed: $detail")
            val after = cast.driver.client.getAdr(adr.id)
            assertEquals(adr.status, after.status)
            assertEquals(adr.revision, after.revision)
        }
    }

    @Test
    fun `a scope without enforcement names it, makes no call, and an ADR without a scope never asks Toadie`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val half = cast.scopedDraft(enforced = false)
            val missing = cast.driver.client.moveAdr(half.id, half.revision, AdrStatus.IN_REVIEW)
            assertEquals(HttpStatusCode.BadRequest, missing.status)
            assertTrue("enforcement" in missing.body<ProblemDetail>().detail.orEmpty())
            // Enforcement alone is no scope: it is data until a scope exists.
            val plain = cast.raise(complete = true)
            cast.driver.client.saveEnforcement(plain.id, enforcementRequest(scopeQuery = null))
            assertEquals(HttpStatusCode.OK, cast.driver.client.moveAdr(plain.id, plain.revision + 1, AdrStatus.IN_REVIEW).status)
            assertTrue(fake.requests.isEmpty(), "no call for either")
        }
    }

    @Test
    fun `no verdict is the typed 503 with a fixed sentence - a failing, an unreachable and a disabled Toadie alike`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.scopedDraft()
            for (status in listOf(500, 502, 401, 403, 404, 400)) {
                fake.status = status
                val response = cast.driver.client.moveAdr(adr.id, adr.revision, AdrStatus.IN_REVIEW)
                assertEquals(HttpStatusCode.ServiceUnavailable, response.status, "Toadie answers $status")
                val problem = response.body<ProblemDetail>()
                assertEquals(ProblemTypes.TOADIE_UNAVAILABLE, problem.type)
                val detail = problem.detail.orEmpty()
                assertFalse(TEST_TOADIE_KEY in detail || "127.0.0.1" in detail, "no key, no address: $detail")
            }
            fake.status = null
            fake.malformed = true
            assertEquals(HttpStatusCode.ServiceUnavailable, cast.driver.client.moveAdr(adr.id, adr.revision, AdrStatus.IN_REVIEW).status)
            assertEquals(adr.revision, cast.driver.client.getAdr(adr.id).revision, "an unchecked scope is never approved")
        }
    }

    @Test
    fun `a Toadie nobody listens to is the same typed 503`() = testApplication {
        configureApp("toadie.enabled" to "true", "toadie.baseUrl" to "http://127.0.0.1:1", "toadie.apiKey" to TEST_TOADIE_KEY)
        startApplication()
        val cast = adrCast()
        val adr = cast.raise(complete = true)
        forceAdrScope(adr.id, SCOPE, automatedEnforcement())
        val response = cast.driver.client.moveAdr(adr.id, adr.revision, AdrStatus.IN_REVIEW)
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
        assertEquals(ProblemTypes.TOADIE_UNAVAILABLE, response.body<ProblemDetail>().type)
        assertEquals(adr.revision, cast.driver.client.getAdr(adr.id).revision)
    }

    @Test
    fun `a disabled deployment holding a scope (it was on once) cannot enter review either`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.raise(complete = true)
        forceAdrScope(adr.id, SCOPE, automatedEnforcement())
        val response = cast.driver.client.moveAdr(adr.id, adr.revision, AdrStatus.IN_REVIEW)
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
        assertEquals(ProblemTypes.TOADIE_UNAVAILABLE, response.body<ProblemDetail>().type)
        // Without a scope nothing changes on a disabled deployment.
        val plain = cast.raise(complete = true)
        assertEquals(HttpStatusCode.OK, cast.driver.client.moveAdr(plain.id, plain.revision, AdrStatus.IN_REVIEW).status)
    }

    @Test
    fun `a busy Toadie is a 429 with Retry-After - Toadie's value, else 60`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.scopedDraft()
            fake.status = 429
            fake.retryAfter = "7"
            val told = cast.driver.client.moveAdr(adr.id, adr.revision, AdrStatus.IN_REVIEW)
            assertEquals(HttpStatusCode.TooManyRequests, told.status)
            assertEquals(ProblemTypes.TOADIE_BUSY, told.body<ProblemDetail>().type, "Toadie's busyness is typed, our own buckets' is not")
            assertEquals("7", told.headers["Retry-After"])
            fake.retryAfter = null
            val silent = cast.driver.client.moveAdr(adr.id, adr.revision, AdrStatus.IN_REVIEW)
            assertEquals(HttpStatusCode.TooManyRequests, silent.status)
            assertEquals("60", silent.headers["Retry-After"])
            assertEquals(adr.revision, cast.driver.client.getAdr(adr.id).revision)
        }
    }

    @Test
    fun `a refused caller or move makes no outbound call - role, map, revision and a missing field`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.scopedDraft()
            for ((role, actor) in cast.everyone) {
                if (role == "driver" || role == "admin") continue
                val response = actor.client.moveAdr(adr.id, adr.revision, AdrStatus.IN_REVIEW)
                assertEquals(HttpStatusCode.Forbidden, response.status, role)
            }
            assertEquals(HttpStatusCode.Conflict, cast.driver.client.moveAdr(adr.id, adr.revision + 3, AdrStatus.IN_REVIEW).status, "stale")
            // A move the Driver may not request (`ACTIVE` is the Approver's) and one that is not the gate's at all (a cancel).
            assertEquals(HttpStatusCode.Forbidden, cast.driver.client.moveAdr(adr.id, adr.revision, AdrStatus.ACTIVE).status)
            assertEquals(HttpStatusCode.OK, cast.driver.client.moveAdr(adr.id, adr.revision, AdrStatus.CANCELLED).status)
            // A draft missing its context is the 400 of the requirements, not a call.
            val thin = cast.raise(complete = false)
            cast.driver.client.saveEnforcement(thin.id, enforcementRequest())
            assertEquals(HttpStatusCode.BadRequest, cast.driver.client.moveAdr(thin.id, thin.revision + 1, AdrStatus.IN_REVIEW).status)
            // A reason that is refused (control character, over 1000 code points) is its documented 400, not a call.
            val reasoned = cast.raise(complete = true).also { cast.driver.client.saveEnforcement(it.id, enforcementRequest()) }
            val current = cast.driver.client.getAdr(reasoned.id).revision
            for (refused in listOf("bad\u0007", "r".repeat(1001))) {
                val response = cast.driver.client.moveAdr(reasoned.id, current, AdrStatus.IN_REVIEW, refused)
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }
            // A terminal ADR is no gate either.
            assertEquals(HttpStatusCode.Conflict, cast.driver.client.moveAdr(adr.id, adr.revision + 1, AdrStatus.IN_REVIEW).status)
            assertTrue(fake.requests.isEmpty(), "not one of those reached Toadie: ${fake.requests.size}")
        }
    }

    @Test
    fun `a scope new to an ADR in review is checked on the PUT too, and a refusal changes nothing`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.scopedDraft()
            val review = cast.driver.client.moveAdr(adr.id, adr.revision, AdrStatus.IN_REVIEW).body<AdrResponse>()
            assertEquals(1, fake.requests.size)
            val other = enforcementRequest(scopeQuery = "$SCOPE LIMIT 10")
            fake.rawBody = DIAGNOSTIC_PREVIEW
            val refused = cast.driver.client.putEnforcement(adr.id, review.revision, other)
            assertEquals(HttpStatusCode.BadRequest, refused.status)
            assertTrue("UNKNOWN_BLUEPRINT at 1:8" in refused.body<ProblemDetail>().detail.orEmpty())
            fake.rawBody = null
            fake.status = 503
            val failing = cast.driver.client.putEnforcement(adr.id, review.revision, other)
            assertEquals(HttpStatusCode.ServiceUnavailable, failing.status)
            assertEquals(ProblemTypes.TOADIE_UNAVAILABLE, failing.body<ProblemDetail>().type)
            fake.status = 429
            val busy = cast.driver.client.putEnforcement(adr.id, review.revision, other)
            assertEquals(HttpStatusCode.TooManyRequests, busy.status)
            assertEquals(ProblemTypes.TOADIE_BUSY, busy.body<ProblemDetail>().type)
            fake.status = null
            assertEquals(SCOPE, cast.driver.client.getAdr(adr.id).scopeQuery, "no refusal stored anything")
            assertEquals(review.revision, cast.driver.client.getAdr(adr.id).revision)
            assertEquals(HttpStatusCode.NoContent, cast.driver.client.putEnforcement(adr.id, review.revision, other).status)
            assertEquals("$SCOPE LIMIT 10", cast.driver.client.getAdr(adr.id).scopeQuery)
        }
    }

    private class OpenTransaction : AutoCloseable {
        private val connection: Connection = PostgresTestSupport.connect().also { it.autoCommit = false }

        fun execute(sql: String) = connection.createStatement().use { it.execute(sql) }

        override fun close() {
            // Best-effort: the rollback of a connection that is already gone is not worth masking the test's own failure.
            val _ = runCatching { connection.rollback() }
            connection.close()
        }
    }

    private suspend fun <T> promptly(block: suspend () -> T): T = withContext(Dispatchers.Default) { withTimeout(15_000) { block() } }

    /**
     * Runs [during] while Toadie holds the gate's preview (the fake records it and waits on a latch the test releases: no timing guess),
     * then lets it answer; answers the move's response. The latch is always released, so a failing assertion never strands the call.
     */
    private suspend fun CoroutineScope.whileToadieHolds(
        fake: FakeToadie,
        move: suspend () -> HttpResponse,
        during: suspend () -> Unit,
    ): HttpResponse {
        val latch = CompletableDeferred<Unit>()
        fake.hold = latch
        val pending = async(Dispatchers.Default) { move() }
        try {
            withTimeout(15_000) { while (fake.requests.isEmpty()) delay(20) }
            assertFalse(pending.isCompleted, "Toadie is still thinking")
            during()
        } finally {
            latch.complete(Unit)
        }
        return promptly { pending.await() }
    }

    @Test
    fun `the call to Toadie holds no lock - the Driver's own write, a read and a row lock go through meanwhile`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.scopedDraft()
            coroutineScope {
                val moved = whileToadieHolds(fake, { cast.driver.client.moveAdr(adr.id, adr.revision, AdrStatus.IN_REVIEW) }) {
                    // The move's transaction takes the DRIVER's mail-budget row first and then the ADR row: a post by the same Driver
                    // queues behind either if the call were made inside it (a stranger's post would not meet the budget row).
                    assertEquals(HttpStatusCode.Created, promptly { cast.driver.client.postEntry(adr.id, DiscussionKind.COMMENT) }.status)
                    assertEquals(adr.revision, promptly { cast.stranger.client.getAdr(adr.id) }.revision)
                    OpenTransaction().use { tx ->
                        // NOWAIT fails at once if the gate's transaction holds the row: it does not, because there is none yet.
                        tx.execute("SELECT id FROM adrs WHERE id = ${adr.id} FOR NO KEY UPDATE NOWAIT")
                    }
                }
                assertEquals(HttpStatusCode.OK, moved.status, "a discussion post never bumps the ADR revision")
            }
            assertNotNull(fake.requests.single())
        }
    }

    @Test
    fun `an ADR that moved while Toadie was being asked is the typed revision 409 and nothing is written`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.scopedDraft()
            coroutineScope {
                val late = whileToadieHolds(fake, { cast.driver.client.moveAdr(adr.id, adr.revision, AdrStatus.IN_REVIEW) }) {
                    // Another write lands during the call: the document PUT bumps the revision.
                    val meanwhile = adr.asUpdate().copy(alternatives = "edited meanwhile")
                    assertEquals(HttpStatusCode.NoContent, promptly { cast.driver.client.saveAdr(adr.id, adr.revision, meanwhile) }.status)
                }
                assertEquals(HttpStatusCode.Conflict, late.status)
                assertEquals(ProblemTypes.REVISION_CONFLICT, late.body<ProblemDetail>().type)
            }
            assertEquals(adr.status, cast.driver.client.getAdr(adr.id).status, "the gate wrote nothing")
        }
    }

    @Test
    fun `with a pool of one the gate's call still holds no connection - another request is served while it waits`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake, "postgres.pool.maxSize" to "1", "postgres.pool.initialSize" to "1")
            val cast = adrCast()
            val adr = cast.scopedDraft()
            coroutineScope {
                val moved = whileToadieHolds(fake, { cast.driver.client.moveAdr(adr.id, adr.revision, AdrStatus.IN_REVIEW) }) {
                    assertEquals(adr.revision, promptly { cast.stranger.client.getAdr(adr.id) }.revision, "the one connection is free")
                }
                assertEquals(HttpStatusCode.OK, moved.status)
            }
        }
    }

    @Test
    fun `the scope-check bucket is charged only where a call is made - 20 a minute a user, then 429`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.scopedDraft()
            assertEquals(HttpStatusCode.OK, cast.driver.client.moveAdr(adr.id, adr.revision, AdrStatus.IN_REVIEW).status)
            // Refused writes and writes without a scope spend nothing: a stranger and an unscoped save in between.
            assertEquals(HttpStatusCode.Forbidden, cast.stranger.client.saveEnforcement(adr.id, enforcementRequest("$SCOPE -- x")).status)
            assertEquals(HttpStatusCode.NoContent, cast.driver.client.saveEnforcement(adr.id, enforcementRequest(scopeQuery = null)).status)
            assertEquals(1, fake.requests.size)
            // 19 more real scope changes: 20 calls in the minute.
            repeat(19) { n ->
                val status = cast.driver.client.saveEnforcement(adr.id, enforcementRequest("$SCOPE LIMIT ${n + 1}")).status
                assertEquals(HttpStatusCode.NoContent, status, "call ${n + 2}")
            }
            assertEquals(20, fake.requests.size)
            val over = cast.driver.client.saveEnforcement(adr.id, enforcementRequest("$SCOPE LIMIT 99"))
            assertEquals(HttpStatusCode.TooManyRequests, over.status)
            assertEquals(ProblemTypes.TOADIE_BUSY, over.body<ProblemDetail>().type, "the scope-check budget is Toadie's shared limit")
            val wait = over.headers["Retry-After"]?.toIntOrNull()
            assertTrue(wait != null && wait in 1..120, "Retry-After says when: $wait")
            assertEquals(20, fake.requests.size, "the refused one was not sent")
            // The bucket is the user's: ADMIN may amend and is asked of Toadie. The move without a scope is free for the Driver.
            assertEquals(HttpStatusCode.NoContent, cast.admin.client.saveEnforcement(adr.id, enforcementRequest("$SCOPE LIMIT 100")).status)
            assertEquals(21, fake.requests.size)
            val other = cast.raise(complete = true)
            assertEquals(HttpStatusCode.OK, cast.driver.client.moveAdr(other.id, other.revision, AdrStatus.IN_REVIEW).status)
        }
    }

    @Test
    fun `Toadie running out of time is a retry (503), a binding limit or a huge workspace a 400 like any bad query`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.scopedDraft()
            fun answering(code: String) = DIAGNOSTIC_PREVIEW.replace("UNKNOWN_BLUEPRINT", code)
            fake.rawBody = answering("DEADLINE_EXCEEDED")
            val retry = cast.driver.client.moveAdr(adr.id, adr.revision, AdrStatus.IN_REVIEW)
            assertEquals(HttpStatusCode.ServiceUnavailable, retry.status)
            val problem = retry.body<ProblemDetail>()
            assertEquals(ProblemTypes.TOADIE_UNAVAILABLE, problem.type)
            assertTrue("retry" in problem.detail.orEmpty() && "LEAKED-TOADIE-TEXT" !in problem.detail.orEmpty(), problem.detail.orEmpty())
            for (code in listOf("BINDING_LIMIT", "WORKSPACE_TOO_LARGE")) {
                fake.rawBody = answering(code)
                val refused = cast.driver.client.moveAdr(adr.id, adr.revision, AdrStatus.IN_REVIEW)
                assertEquals(HttpStatusCode.BadRequest, refused.status, code)
                assertTrue("$code at 1:8" in refused.body<ProblemDetail>().detail.orEmpty())
            }
            assertEquals(adr.revision, cast.driver.client.getAdr(adr.id).revision)
        }
    }
}
