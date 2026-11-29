package ch.nokillswit

import ch.nokillswit.adrs.AdrConformanceServiceKey
import ch.nokillswit.infra.ProblemTypes
import ch.nokillswit.plugins.ProblemDetail
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive

/**
 * What the conformance proxies cost and how they fail: the 60 s summary cache (two reads, one call; a failure is never cached; a delivered
 * push drops the entry), Toadie's own 429, a busy slot and the `scope-check` budget as the typed `toadie-busy`, the per-user `conformance`
 * bucket as a plain 429, and a log that never carries the query, the team or the key (`security.md` "Per-process state", "Rate limits").
 */
class AdrConformanceLimitsTest {

    private fun HttpResponse.retryAfter(): Int? = headers["Retry-After"]?.toIntOrNull()

    @Test
    fun `two reads of a summary make one call to Toadie, a records page is held 10 s, and a delivered push drops both`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val adr = adrCast().scoped()
            val client = adrActor("c1").client
            repeat(2) { assertEquals(HttpStatusCode.OK, client.get("$CF_ADRS/${adr.id}/conformance").status) }
            assertEquals(1, fake.requests.size, "the second read came from memory")
            // Another user reads the same entry: the cache is per ADR, not per caller.
            assertEquals(HttpStatusCode.OK, adrActor("c1b").client.get("$CF_ADRS/${adr.id}/conformance").status)
            assertEquals(1, fake.requests.size)
            // The outbox's hook: after a delivered push the next read asks Toadie again.
            application.attributes[AdrConformanceServiceKey].invalidate(adr.id)
            assertEquals(HttpStatusCode.OK, client.get("$CF_ADRS/${adr.id}/conformance").status)
            assertEquals(2, fake.requests.size)
            // Another ADR has its own entry; a records page is held 10 s per page, and a push drops it with the summary.
            val other = adrCast().scoped()
            client.get("$CF_ADRS/${other.id}/conformance")
            repeat(2) { client.get("$CF_ADRS/${adr.id}/conformance/records?page=1") }
            assertEquals(4, fake.requests.size, "the second read of a page came from memory")
            client.get("$CF_ADRS/${adr.id}/conformance/records?page=2")
            client.get("$CF_ADRS/${adr.id}/conformance/records?page=1&team=a")
            assertEquals(6, fake.requests.size, "another page, another filter: another call")
            application.attributes[AdrConformanceServiceKey].invalidate(adr.id)
            client.get("$CF_ADRS/${adr.id}/conformance/records?page=1")
            assertEquals(7, fake.requests.size, "invalidated together with the summary")
        }
    }

    @Test
    fun `a failure is never cached - the next read asks again - but a never-pushed answer is`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val adr = adrCast().scoped()
            val client = adrActor("c2").client
            fake.status = 500
            repeat(2) { assertEquals(HttpStatusCode.ServiceUnavailable, client.get("$CF_ADRS/${adr.id}/conformance").status) }
            assertEquals(2, fake.requests.size, "a failure is asked again")
            fake.status = 429
            assertEquals(HttpStatusCode.TooManyRequests, client.get("$CF_ADRS/${adr.id}/conformance").status)
            assertEquals(3, fake.requests.size)
            fake.status = null
            assertEquals(HttpStatusCode.OK, client.get("$CF_ADRS/${adr.id}/conformance").status)
            assertEquals(4, fake.requests.size)

            val never = adrCast().scoped()
            fake.status = 404
            repeat(2) { assertEquals(JsonPrimitive(false), client.get("$CF_ADRS/${never.id}/conformance").jsonBody().getValue("pushed")) }
            assertEquals(5, fake.requests.size, "Toadie's 404 is an answer and is held like one")
            fake.status = 500
            assertEquals(HttpStatusCode.OK, client.get("$CF_ADRS/${never.id}/conformance").status, "still the held answer")
            assertEquals(5, fake.requests.size)
            application.attributes[AdrConformanceServiceKey].invalidate(never.id)
            val afterPush = client.get("$CF_ADRS/${never.id}/conformance")
            assertEquals(HttpStatusCode.ServiceUnavailable, afterPush.status, "and a push would have changed it")
        }
    }

    @Test
    fun `Toadie's own 429 is the typed toadie-busy on all three routes - its Retry-After, else 60`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val adr = adrCast().scoped()
            val client = adrActor("c3").client
            for ((name, call) in client.conformanceProxies(adr.id)) {
                fake.status = 429
                fake.retryAfter = "7"
                val told = call()
                assertEquals(HttpStatusCode.TooManyRequests, told.status, name)
                assertEquals(ProblemTypes.TOADIE_BUSY, told.body<ProblemDetail>().type, name)
                assertEquals(7, told.retryAfter(), name)
                fake.retryAfter = null
                assertEquals(60, call().retryAfter(), "$name: Toadie sent none")
                fake.retryAfter = "86400"
                assertEquals(120, call().retryAfter(), "$name: never over two minutes")
                fake.retryAfter = null
            }
        }
    }

    @Test
    fun `a busy Toadie - the one interactive slot taken for the wait - is toadie-busy with 5 seconds, and the held call still finishes`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                val first = adrActor("c4a").client
                val second = adrActor("c4b").client
                val latch = CompletableDeferred<Unit>()
                fake.hold = latch
                coroutineScope {
                    val held = async(Dispatchers.Default) { first.previewScope() }
                    try {
                        withTimeout(15_000) { while (fake.requests.isEmpty()) delay(20) }
                        // Another person's call: the client lets an interactive call hold ONE of its two slots (the other is the outbox's).
                        val busy = withContext(Dispatchers.Default) { withTimeout(15_000) { second.previewScope() } }
                        assertEquals(HttpStatusCode.TooManyRequests, busy.status)
                        assertEquals(ProblemTypes.TOADIE_BUSY, busy.body<ProblemDetail>().type)
                        assertEquals(5, busy.retryAfter())
                        assertEquals(1, fake.requests.size, "the second call was never sent")
                    } finally {
                        latch.complete(Unit)
                    }
                    withTimeout(15_000) { assertEquals(HttpStatusCode.OK, held.await().status) }
                }
            }
        }

    @Test
    fun `the 21st preview of a minute is a toadie-busy 429 that is never sent, and another user is not touched`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val client = adrActor("c5").client
            repeat(20) { assertEquals(HttpStatusCode.OK, client.previewScope().status, "call ${it + 1}") }
            val over = client.previewScope()
            assertEquals(HttpStatusCode.TooManyRequests, over.status)
            assertEquals(ProblemTypes.TOADIE_BUSY, over.body<ProblemDetail>().type)
            val wait = over.retryAfter()
            assertTrue(wait != null && wait in 1..120, "Retry-After says when: $wait")
            assertEquals(20, fake.requests.size)
            assertEquals(HttpStatusCode.OK, adrActor("c5b").client.previewScope().status, "the budget is the user's")
            // The reads ride their own bucket: the exhausted preview budget does not touch them.
            val adr = adrCast().scoped()
            assertEquals(HttpStatusCode.OK, client.get("$CF_ADRS/${adr.id}/conformance").status)
        }
    }

    @Test
    fun `the two reads share one conformance bucket of 60 a minute - a plain 429 - and the preview and other users are not in it`() =
        testApplication {
            FakeToadie().use { fake ->
                useToadie(fake)
                val adr = adrCast().scoped()
                val client = adrActor("c6").client
                withAuditCapture { capture ->
                    // The summary is cached after the first call, so 60 reads cost Toadie one call (the bucket counts requests).
                    repeat(60) { assertEquals(HttpStatusCode.OK, client.get("$CF_ADRS/${adr.id}/conformance").status, "read ${it + 1}") }
                    assertEquals(1, fake.requests.size)
                    val tails = listOf("${adr.id}/conformance", "${adr.id}/conformance/records", "2000000000/conformance")
                    val paths = tails.map { "$CF_ADRS/$it" }
                    for (path in paths) {
                        val over = client.get(path)
                        assertEquals(HttpStatusCode.TooManyRequests, over.status, path)
                        assertEquals("about:blank", over.body<ProblemDetail>().type, "our own bucket is not Toadie's busyness")
                        assertNotNull(over.headers["Retry-After"])
                    }
                    assertEquals(1, fake.requests.size, "a refused read reaches nobody")
                    val event = capture.awaitEvent { it.message == "rate_limit.exceeded" && it.hasKeyValue("bucket", "conformance") }
                    assertNotNull(event)
                    assertEquals(HttpStatusCode.OK, client.previewScope().status, "the preview has its own budget")
                    assertEquals(HttpStatusCode.OK, adrActor("c6b").client.get("$CF_ADRS/${adr.id}/conformance/records").status)
                }
            }
        }

    @Test
    fun `no query, team or key reaches any log line, and a failure is one WARN per code a minute with the code alone`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val adr = adrCast().scoped()
            val client = adrActor("c7").client
            val marker = "MARKER-${UUID.randomUUID()}"
            val root = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
            try {
                val query = "MATCH (s:service) WHERE s.name = '$marker' RETURN s"
                assertEquals(HttpStatusCode.OK, client.previewScope(query).status)
                fake.rawBody = DIAGNOSTIC_PREVIEW
                assertEquals(HttpStatusCode.OK, client.previewScope(query).status)
                fake.rawBody = null
                fake.status = 500
                repeat(3) { assertEquals(HttpStatusCode.ServiceUnavailable, client.previewScope(query).status) }
                assertEquals(HttpStatusCode.ServiceUnavailable, client.get("$CF_ADRS/${adr.id}/conformance/records?team=$marker").status)
                fake.status = 401
                assertEquals(HttpStatusCode.ServiceUnavailable, client.previewScope(query).status)
                fake.status = 429
                assertEquals(HttpStatusCode.TooManyRequests, client.previewScope(query).status)
                fake.status = null
                assertEquals(HttpStatusCode.OK, client.get("$CF_ADRS/${adr.id}/conformance/records?team=$marker").status)
                assertEquals(HttpStatusCode.OK, client.get("$CF_ADRS/${adr.id}/conformance").status)
                assertTrue(fake.requests.any { marker in it.body || marker in it.query }, "the marker did go to Toadie")

                val secrets = listOf(marker, TEST_TOADIE_KEY, "LEAKED-TOADIE-TEXT")
                val leaks = root.events.filter { event -> secrets.any { it in event.everything() } }
                assertEquals(emptyList(), leaks.map { it.formattedMessage }, "query, team, Toadie's text and key are in no line")
                val warnings = root.events.filter { it.loggerName == "ch.nokillswit.adrs.AdrConformanceService" && it.level == Level.WARN }
                val lines = warnings.map { it.formattedMessage }
                assertEquals(2, warnings.size, "SERVER_ERROR once for the four 500s, UNAUTHORIZED once, a 429 none: $lines")
                assertTrue("SERVER_ERROR" in warnings[0].formattedMessage && "UNAUTHORIZED" in warnings[1].formattedMessage)
                assertNull(warnings.firstOrNull { it.throwableProxy != null }, "a code, not a stack")
            } finally {
                root.detach()
            }
        }
    }

    private fun ILoggingEvent.everything(): String = buildString {
        append(formattedMessage).append(' ').append(message).append(' ').append(loggerName)
        keyValuePairs?.forEach { append(' ').append(it.key).append('=').append(it.value) }
        generateSequence(throwableProxy) { it.cause }.forEach { append(' ').append(it.className).append(' ').append(it.message) }
    }

    @Test
    fun `the reads audit nothing, and a preview that was sent only by who and its outcome`() = testApplication {
        FakeToadie().use { fake ->
            useToadie(fake)
            val adr = adrCast().scoped()
            val client = adrActor("c8").client
            withAuditCapture { capture ->
                client.get("$CF_ADRS/${adr.id}/conformance")
                client.get("$CF_ADRS/${adr.id}/conformance/records")
                fake.status = 500
                client.previewScope()
                val lines = capture.events.filter { it.message == "adr.scope_previewed" }
                assertEquals(listOf("adr.scope_previewed"), capture.events.map { it.message }, "the two reads audit nothing")
                assertTrue(lines.single().hasKeyValue("outcome", "SERVER_ERROR"), lines.single().keyValuePairs.toString())
            }
        }
    }
}
