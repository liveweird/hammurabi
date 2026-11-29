package ch.nokillswit

import ch.nokillswit.adrs.AdrConformanceServiceKey
import ch.nokillswit.adrs.AdrStatus
import ch.nokillswit.infra.ProblemTypes
import ch.nokillswit.plugins.ProblemDetail
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * One account cannot starve the others (`security.md` "Rate limits"): a records page is never a cache hit and a summary has many ids, so
 * the 60-a-minute request bucket alone would let one user take the client's whole 110 a minute and both slots. The per-user `toadie-read`
 * budget (30 a minute), the one-call-in-flight rule and single flight are what stop that; the cache's generation is what keeps a read in
 * flight from caching the state before a push.
 */
class AdrConformanceBudgetTest {

    @Test
    fun `one account at its toadie-read limit leaves another user's read and the review gate working`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.scoped()
            val greedy = adrActor("starve").client
            // 30 distinct pages: none is a cache hit, each is a call.
            repeat(30) { assertEquals(HttpStatusCode.OK, greedy.get("$CF_ADRS/${adr.id}/conformance/records?pageSize=${it + 1}").status) }
            assertEquals(30, fake.requests.size)
            val over = greedy.get("$CF_ADRS/${adr.id}/conformance/records?pageSize=31")
            assertEquals(HttpStatusCode.TooManyRequests, over.status)
            assertEquals(ProblemTypes.TOADIE_BUSY, over.body<ProblemDetail>().type)
            val wait = over.headers["Retry-After"]?.toIntOrNull()
            assertTrue(wait != null && wait in 1..120, "Retry-After says when: $wait")
            assertEquals(30, fake.requests.size, "the refused read was never sent")
            // A cached answer costs nothing, so the same account still reads what it already has ...
            assertEquals(HttpStatusCode.OK, greedy.get("$CF_ADRS/${adr.id}/conformance/records?pageSize=1").status)
            // ... and another user's read, and the review gate of an ADR with a scope, are untouched.
            assertEquals(HttpStatusCode.OK, adrActor("calm").client.get("$CF_ADRS/${adr.id}/conformance").status)
            val draft = cast.raise()
            cast.driver.client.saveEnforcement(draft.id, enforcementRequest())
            val fresh = cast.driver.client.getAdr(draft.id)
            assertEquals(HttpStatusCode.OK, cast.driver.client.moveAdr(fresh.id, fresh.revision, AdrStatus.IN_REVIEW).status)
        }
    }

    @Test
    fun `a second call of a user while the first is in flight is toadie-busy for 5 seconds and is never sent`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val cast = adrCast()
            val adr = cast.scoped()
            val draft = cast.raise()
            cast.driver.client.saveEnforcement(draft.id, enforcementRequest())
            val ready = cast.driver.client.getAdr(draft.id)
            val client = cast.driver.client
            val latch = CompletableDeferred<Unit>()
            fake.hold = latch
            coroutineScope {
                val first = async(Dispatchers.Default) { client.previewScope() }
                try {
                    withTimeout(15_000) { while (fake.requests.isEmpty()) delay(20) }
                    val others: List<Pair<String, suspend () -> HttpResponse>> = listOf(
                        "a summary" to { client.get("$CF_ADRS/${adr.id}/conformance") },
                        "a records page" to { client.get("$CF_ADRS/${adr.id}/conformance/records") },
                        "another preview" to { client.previewScope() },
                        "the review gate" to { client.moveAdr(ready.id, ready.revision, AdrStatus.IN_REVIEW) },
                    )
                    for ((name, call) in others) {
                        val refused = call()
                        assertEquals(HttpStatusCode.TooManyRequests, refused.status, name)
                        assertEquals(ProblemTypes.TOADIE_BUSY, refused.body<ProblemDetail>().type, name)
                        assertEquals("5", refused.headers["Retry-After"], name)
                    }
                    assertEquals(1, fake.requests.size, "none of them reached Toadie")
                    assertEquals(HttpStatusCode.NotFound, client.get("$CF_ADRS/2000000000/conformance").status, "a 404 needs no call")
                } finally {
                    latch.complete(Unit)
                }
                withTimeout(15_000) { assertEquals(HttpStatusCode.OK, first.await().status) }
            }
            fake.hold = null
            // The place is free again, and the refused ones spent no budget: the gate now passes.
            assertEquals(HttpStatusCode.OK, client.moveAdr(ready.id, ready.revision, AdrStatus.IN_REVIEW).status)
        }
    }

    @Test
    fun `concurrent cold reads of one ADR's summary make one call to Toadie between them`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val adr = adrCast().scoped()
            val readers = (1..5).map { adrActor("sf$it").client }
            val latch = CompletableDeferred<Unit>()
            fake.hold = latch
            coroutineScope {
                val leader = async(Dispatchers.Default) { readers[0].get("$CF_ADRS/${adr.id}/conformance") }
                try {
                    withTimeout(15_000) { while (fake.requests.isEmpty()) delay(20) }
                    val path = "$CF_ADRS/${adr.id}/conformance"
                    val followers = readers.drop(1).map { reader -> async(Dispatchers.Default) { reader.get(path) } }
                    delay(300) // the followers have joined the flight (one that came late would find the cache: the count is the same)
                    latch.complete(Unit)
                    val answers = withTimeout(15_000) { (listOf(leader) + followers).map { it.await() } }
                    assertEquals(List(5) { HttpStatusCode.OK }, answers.map { it.status })
                    assertEquals(1, answers.map { it.jsonBody() }.distinct().size, "the same answer for everyone")
                } finally {
                    latch.complete(Unit)
                }
            }
            assertEquals(1, fake.requests.size)
        }
    }

    @Test
    fun `a leader refused before it asks does not take its followers down - they ask for themselves`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val adr = adrCast().scoped()
            val spent = adrActor("sfa").client
            // Spend the leader's 30 toadie-read calls on other pages (each a call).
            repeat(30) { spent.get("$CF_ADRS/${adr.id}/conformance/records?pageSize=${it + 1}") }
            val before = fake.requests.size
            assertEquals(HttpStatusCode.TooManyRequests, spent.get("$CF_ADRS/${adr.id}/conformance").status)
            assertEquals(HttpStatusCode.OK, adrActor("sfb").client.get("$CF_ADRS/${adr.id}/conformance").status)
            assertEquals(before + 1, fake.requests.size)
        }
    }

    @Test
    fun `a read already on its way when a push lands does not cache the state before it`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val adr = adrCast().scoped()
            val client = adrActor("race").client
            val service = application.attributes[AdrConformanceServiceKey]
            val latch = CompletableDeferred<Unit>()
            fake.hold = latch
            coroutineScope {
                val read = async(Dispatchers.Default) { client.get("$CF_ADRS/${adr.id}/conformance") }
                try {
                    withTimeout(15_000) { while (fake.requests.isEmpty()) delay(20) }
                    service.invalidate(adr.id) // the outbox delivered a push while Toadie was still answering the read
                } finally {
                    latch.complete(Unit)
                }
                assertEquals(HttpStatusCode.OK, withTimeout(15_000) { read.await() }.status, "the read itself is answered")
            }
            fake.hold = null
            assertEquals(HttpStatusCode.OK, client.get("$CF_ADRS/${adr.id}/conformance").status)
            assertEquals(2, fake.requests.size, "its answer was not kept: the next read asks again")
            client.get("$CF_ADRS/${adr.id}/conformance")
            assertEquals(2, fake.requests.size, "and that one is")
            assertNull(fake.requests.firstOrNull { it.method != "GET" })
        }
    }
}
