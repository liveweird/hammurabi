package ch.nokillswit

import ch.nokillswit.auth.sso.GuardedSsoHttp
import ch.nokillswit.auth.sso.MAX_SSO_HTTP_BODY_BYTES
import ch.nokillswit.auth.sso.SsoHttpException
import ch.nokillswit.auth.sso.SsoHttpResponse
import ch.nokillswit.auth.sso.clientSecretBasic
import ch.nokillswit.infra.outbound.BlockedHostException
import ch.nokillswit.infra.outbound.Origin
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.measureTimeMillis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener

/**
 * The SSO provider client (`auth/sso/SsoHttp.kt`; `.claude/docs/security.md` "Outbound HTTP calls"): the production wiring of
 * `guardedOkHttpClient` for the issuer's origin, driven through the real OkHttp engine against a loopback stub. Shaped like
 * `ToadieOutboundGuardTest`; the address rules are tested on the lookup the client actually makes (a resolver seam), never on "nothing
 * listens there".
 */
class SsoHttpTest {
    private val loopback = InetAddress.getByName("127.0.0.1")
    private fun ip(literal: String): InetAddress = InetAddress.getByName(literal)

    /** A loopback HTTP server with a thread per request (the blocking-call tests park several). */
    private class Stub : AutoCloseable {
        val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        private val pool = Executors.newCachedThreadPool()

        init {
            server.executor = pool
        }

        val port: Int get() = server.address.port
        fun url(path: String) = "http://localhost:$port$path"
        fun start() = server.start()

        fun reply(path: String, status: Int = 200, body: String = "{}") = server.createContext(path) { exchange ->
            exchange.respond(status, body)
        }

        override fun close() {
            server.stop(0)
            pool.shutdownNow()
        }
    }

    /** The development client for [stub]: `localhost` resolves (through the seam) to loopback, which only development admits. */
    private fun developmentClient(
        stub: Stub,
        resolver: (String) -> List<InetAddress> = { listOf(loopback) },
        listener: EventListener = EventListener.NONE,
        maxInFlight: Int = 4,
        permitWaitMillis: Long = 2_000,
    ) = GuardedSsoHttp(Origin("http", "localhost", stub.port), true, resolver, listener, maxInFlight, permitWaitMillis)

    private fun blocked(audit: LogCapture, host: String) =
        audit.events.filter { it.message == "outbound.blocked" && it.hasKeyValue("host", host) }

    // --- a call and its answer ---

    @Test
    fun `GET returns status and body, sends no ambient credentials and never follows a redirect`() = Stub().use<Stub, Unit> { stub ->
        val headers = AtomicReference<Map<String, List<String>>>()
        val requests = AtomicInteger()
        stub.server.createContext("/json") { exchange ->
            requests.incrementAndGet()
            headers.set(exchange.requestHeaders.toMap())
            exchange.respond(200, "{\"ready\":true}")
        }
        stub.server.createContext("/redirect") { exchange ->
            requests.incrementAndGet()
            exchange.responseHeaders.add("Location", "/json")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        stub.reply("/missing", status = 404, body = "{\"error\":\"no\"}")
        stub.start()
        var resolved = 0
        val http = developmentClient(stub, resolver = { resolved++; listOf(loopback) })
        runBlocking {
            val response = http.getJson(stub.url("/json"))
            assertEquals(200, response.status)
            assertEquals("{\"ready\":true}", response.body)
            assertEquals("SsoHttpResponse(status=200)", response.toString(), "the body never reaches a log line")
            val received = headers.get().mapKeys { it.key.lowercase() }
            assertEquals("application/json", received.getValue("accept").single())
            assertEquals("identity", received.getValue("accept-encoding").single())
            assertFalse("cookie" in received || "authorization" in received, received.keys.toString())
            assertEquals(302, http.getJson(stub.url("/redirect")).status)
            assertEquals(2, requests.get(), "the redirect was returned, not followed")
            assertEquals(404, http.getJson(stub.url("/missing")).status)
            assertEquals("{\"error\":\"no\"}", http.getJson(stub.url("/missing")).body)
        }
        assertTrue(resolved >= 1, "the connection was made through the resolver seam")
    }

    @Test
    fun `POST sends the form and the form-encoded client credentials`() = Stub().use<Stub, Unit> { stub ->
        val method = AtomicReference<String>()
        val contentType = AtomicReference<String>()
        val credentials = AtomicReference<String>()
        val form = AtomicReference<String>()
        stub.server.createContext("/token") { exchange ->
            method.set(exchange.requestMethod)
            contentType.set(exchange.requestHeaders.getFirst("Content-Type"))
            credentials.set(exchange.requestHeaders.getFirst("Authorization"))
            form.set(exchange.requestBody.bufferedReader().readText())
            exchange.respond(201, "{\"id_token\":\"signed\"}")
        }
        stub.start()
        runBlocking {
            val response = developmentClient(stub).postForm(
                stub.url("/token"),
                linkedMapOf("grant_type" to "authorization_code", "code" to "a+b c", "redirect_uri" to "https://h.test/cb"),
                "client id" to "s:secret/+é",
            )
            assertEquals(201, response.status)
            assertTrue("id_token" in response.body)
        }
        assertEquals("POST", method.get())
        assertTrue(contentType.get().startsWith("application/x-www-form-urlencoded"), contentType.get())
        assertEquals(clientSecretBasic("client id", "s:secret/+é"), credentials.get())
        assertEquals("Basic " + Base64.getEncoder().encodeToString("client+id:s%3Asecret%2F%2B%C3%A9".toByteArray()), credentials.get())
        val parsed = form.get().split('&').associate {
            it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8)
        }
        assertEquals(mapOf("grant_type" to "authorization_code", "code" to "a+b c", "redirect_uri" to "https://h.test/cb"), parsed)
    }

    // --- the origin rule ---

    @Test
    fun `a URL off the issuer's origin or carrying credentials is refused before anything is resolved`() = Stub().use<Stub, Unit> { stub ->
        stub.start()
        var resolved = 0
        val http = developmentClient(stub, resolver = { resolved++; listOf(loopback) })
        val foreign = listOf(
            "http://localhost:${stub.port + 1}/x" to "localhost",
            "https://localhost:${stub.port}/x" to "localhost",
            "http://other.example.net:${stub.port}/x" to "other.example.net",
            "http://user:secret@localhost:${stub.port}/x" to "localhost",
            "http://localhost:${stub.port}/x#fragment" to "localhost",
            "not a url" to null,
            "http://[::1" to null,
            "//localhost:${stub.port}/x" to "localhost",
        )
        runBlocking {
            withAuditCapture { audit ->
                for ((url, host) in foreign) {
                    val before = audit.events.count { it.message == "outbound.blocked" }
                    val failure = assertFailsWith<SsoHttpException>(url) { http.getJson(url) }
                    assertEquals(host, failure.host, url)
                    assertEquals("SSO provider request failed", failure.message, "no URL, host or provider text in the message")
                    assertFailsWith<SsoHttpException>(url) { http.postForm(url, mapOf("a" to "b"), "id" to "secret") }
                    // Each refusal is audited `outbound.blocked`, scheme and host ONLY (the guard's interceptor never sees these).
                    val events = audit.events.filter { it.message == "outbound.blocked" }.drop(before)
                    assertEquals(2, events.size, url)
                    for (event in events) {
                        assertEquals(setOf("scheme", "host"), event.keyValuePairs.map { it.key }.toSet(), url)
                        assertTrue(event.hasKeyValue("host", host), url)
                        val rendered = event.keyValuePairs.joinToString { "${it.key}=${it.value}" }
                        assertFalse("secret" in rendered || "fragment" in rendered || "/x" in rendered, "never the URL: $rendered")
                    }
                }
            }
        }
        assertEquals(0, resolved)
    }

    @Test
    fun `a caller-set Host header cannot reach the wire, the guard refuses and audits the real host`() = Stub().use<Stub, Unit> { stub ->
        stub.reply("/ok")
        stub.start()
        // `SsoHttp` offers no way to set a header, so drive the guarded OkHttp client itself: it is what a future call would use.
        val http = developmentClient(stub)
        val request = okhttp3.Request.Builder().url(stub.url("/ok")).header("Host", "evil.example.net").build()
        runBlocking {
            withAuditCapture { audit ->
                assertFailsWith<BlockedHostException> { http.client.newCall(request).execute() }
                assertEquals(1, blocked(audit, "localhost").size)
                assertTrue(blocked(audit, "evil.example.net").isEmpty())
            }
        }
    }

    // --- the address rules ---

    @Test
    fun `development reaches loopback and private addresses of the issuer host but never link-local, metadata or reserved ones`() =
        Stub().use<Stub, Unit> { stub ->
            stub.reply("/ok")
            stub.start()
            runBlocking {
                assertEquals(200, developmentClient(stub).getJson(stub.url("/ok")).status)
                for (literal in listOf(
                    "169.254.169.254", "169.254.0.1", "100.100.100.200", "168.63.129.16", "fd00:ec2::254", "fe80::1",
                    "240.0.0.1", "255.255.255.255", "0.0.0.0", "224.0.0.1", "::ffff:169.254.169.254",
                )) {
                    var resolved = 0
                    val http = developmentClient(stub, resolver = { resolved++; listOf(ip(literal)) })
                    withAuditCapture { audit ->
                        assertFailsWith<SsoHttpException>(literal) { http.getJson(stub.url("/ok")) }
                        assertEquals(1, resolved, "$literal: refused on the first lookup, never retried")
                        val event = assertNotNull(blocked(audit, "localhost").singleOrNull(), literal)
                        assertTrue(event.hasKeyValue("scheme", "http"))
                        assertEquals(setOf("scheme", "host"), event.keyValuePairs.map { it.key }.toSet(), "scheme and host ONLY")
                    }
                }
            }
        }

    @Test
    fun `production admits public addresses only, audits every refusal and a mixed answer is refused as a whole`() = runBlocking<Unit> {
        val origin = Origin("https", "idp.example.com", 443)
        val admitted = GuardedSsoHttp(origin, development = false, resolver = { listOf(ip("203.0.113.10")) })
        try {
            assertEquals(listOf(ip("203.0.113.10")), admitted.client.dns.lookup("idp.example.com"))
        } finally {
            admitted.close()
        }
        val refused = listOf(
            listOf(ip("127.0.0.1")), listOf(ip("10.0.0.5")), listOf(ip("192.168.1.1")), listOf(ip("169.254.169.254")),
            listOf(ip("::1")), listOf(ip("fd12:3456::1")), listOf(ip("100.64.0.1")),
            listOf(ip("203.0.113.10"), ip("127.0.0.1")), listOf(ip("10.0.0.5"), ip("203.0.113.10")),
        )
        for (answer in refused) {
            var resolved = 0
            val http = GuardedSsoHttp(origin, development = false, resolver = { resolved++; answer })
            try {
                withAuditCapture { audit ->
                    val failure = assertFailsWith<SsoHttpException>(answer.toString()) {
                        http.getJson("https://idp.example.com/.well-known/openid-configuration")
                    }
                    assertEquals("idp.example.com", failure.host)
                    assertEquals(1, resolved, "$answer: refused on the first lookup")
                    val event = assertNotNull(blocked(audit, "idp.example.com").singleOrNull(), answer.toString())
                    assertTrue(event.hasKeyValue("scheme", "https"))
                    assertEquals(setOf("scheme", "host"), event.keyValuePairs.map { it.key }.toSet(), "scheme and host ONLY")
                }
            } finally {
                http.close()
            }
        }
        // The issuer's host is the only host the lookup serves, and the request check judges the port and scheme.
        val http = GuardedSsoHttp(origin, development = false, resolver = { error("must not resolve") })
        try {
            for (url in listOf("https://idp.example.com:8443/x", "http://idp.example.com/x", "https://idp.example.net/x")) {
                assertFailsWith<SsoHttpException>(url) { http.getJson(url) }
            }
            assertFailsWith<BlockedHostException> { http.client.dns.lookup("idp.example.net") }
        } finally {
            http.close()
        }
    }

    @Test
    fun `production never builds a client for an address-literal issuer, so the guarded DNS is never bypassed`() {
        for (host in listOf("127.0.0.1", "10.0.0.5", "169.254.169.254", "203.0.113.10", "::1", "2130706433", "0x7f.1")) {
            val failure = assertFailsWith<IllegalArgumentException>(host) {
                GuardedSsoHttp(Origin("https", host, 443), development = false)
            }
            assertFalse(host in failure.message.orEmpty(), "the host never reaches the message")
        }
    }

    @Test
    fun `a development literal issuer is never resolved, and the request check is what judges it`() = Stub().use<Stub, Unit> { stub ->
        stub.reply("/ok")
        stub.start()
        val http = GuardedSsoHttp(Origin("http", "127.0.0.1", stub.port), true, { error("a literal is never resolved") })
        runBlocking {
            assertEquals(200, http.getJson("http://127.0.0.1:${stub.port}/ok").status)
            assertFailsWith<SsoHttpException> { http.getJson("http://127.0.0.2:${stub.port}/ok") }
            assertFailsWith<SsoHttpException> { http.getJson("http://localhost:${stub.port}/ok") }
        }
    }

    // --- bounds ---

    @Test
    fun `an answer over the cap is refused, declared or streamed, and its connection is released`() = Stub().use<Stub, Unit> { stub ->
        val oversized = ByteArray(MAX_SSO_HTTP_BODY_BYTES + 1) { 'x'.code.toByte() }
        stub.server.createContext("/declared") { exchange ->
            exchange.sendResponseHeaders(200, oversized.size.toLong())
            exchange.close()
        }
        stub.server.createContext("/streamed") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            // The client abandons the stream once it is over the cap, so the write is expected to fail part-way.
            val _ = runCatching { exchange.responseBody.use { it.write(oversized) } }
        }
        stub.server.createContext("/exact") { exchange ->
            exchange.sendResponseHeaders(200, MAX_SSO_HTTP_BODY_BYTES.toLong())
            exchange.responseBody.use { it.write(ByteArray(MAX_SSO_HTTP_BODY_BYTES) { 'y'.code.toByte() }) }
        }
        stub.start()
        val acquired = AtomicInteger()
        val released = AtomicInteger()
        val listener = object : EventListener() {
            override fun connectionAcquired(call: Call, connection: Connection) {
                acquired.incrementAndGet()
            }

            override fun connectionReleased(call: Call, connection: Connection) {
                released.incrementAndGet()
            }
        }
        val http = developmentClient(stub, listener = listener)
        runBlocking {
            for (path in listOf("/declared", "/streamed")) {
                val failure = assertFailsWith<SsoHttpException>(path) { http.getJson(stub.url(path)) }
                assertEquals("localhost", failure.host)
            }
            assertEquals(MAX_SSO_HTTP_BODY_BYTES, http.getJson(stub.url("/exact")).body.length, "exactly the cap is readable")
        }
        assertTrue(acquired.get() >= 3, "the listener seam saw the connections")
        assertEquals(acquired.get(), released.get(), "no connection is left held by a refused answer")
    }

    @Test
    fun `calls in flight are bounded, a waiter gives up and a failed call gives its slot back`() = Stub().use<Stub, Unit> { stub ->
        val release = CountDownLatch(1)
        val inside = CountDownLatch(2)
        val slow = AtomicInteger()
        stub.server.createContext("/slow") { exchange ->
            slow.incrementAndGet()
            inside.countDown()
            release.await(10, TimeUnit.SECONDS)
            exchange.respond(200, "{}")
        }
        stub.server.createContext("/drop") { exchange -> exchange.close() }
        stub.reply("/ok")
        stub.start()
        val http = developmentClient(stub, maxInFlight = 2, permitWaitMillis = 200)
        runBlocking {
            val running = List(2) { async(Dispatchers.IO) { http.getJson(stub.url("/slow")) } }
            assertTrue(inside.await(10, TimeUnit.SECONDS), "both slots are held")
            val waited = measureTimeMillis { assertFailsWith<SsoHttpException> { http.getJson(stub.url("/ok")) } }
            assertTrue(waited >= 150, "the third call waited for its slot: $waited ms")
            assertEquals(2, slow.get(), "the refused call sent nothing")
            release.countDown()
            running.awaitAll().forEach { assertEquals(200, it.status) }
            // Slots are back, and a call that dies on the wire gives its slot back too (three failures, two slots).
            repeat(3) { assertFailsWith<SsoHttpException> { http.getJson(stub.url("/drop")) } }
            assertEquals(200, http.getJson(stub.url("/ok")).status)
        }
    }

    @Test
    fun `an unreachable provider is a bare failure without the URL or any provider text`() = Stub().use<Stub, Unit> { stub ->
        val http = developmentClient(stub, resolver = { throw java.net.UnknownHostException("detail-marker") })
        runBlocking {
            val failure = assertFailsWith<SsoHttpException> { http.getJson(stub.url("/path?token=marker-secret")) }
            assertEquals("localhost", failure.host)
            assertEquals("SSO provider request failed", failure.message)
            assertFalse("marker" in failure.toString())
            assertFalse("secret-body" in SsoHttpResponse(200, "secret-body").toString())
        }
    }

    @Test
    fun `close shuts the client's dispatcher down`() = Stub().use<Stub, Unit> { stub ->
        val http = developmentClient(stub)
        assertFalse(http.client.dispatcher.executorService.isShutdown)
        http.close()
        assertTrue(http.client.dispatcher.executorService.isShutdown)
    }

    // --- the one place a guarded transport is built ---

    @Test
    fun `only the Toadie and SSO clients build a guarded transport, and nothing builds an unguarded one`() {
        val sourceRoot = File(System.getProperty("repo.root") ?: "..", "server/src/main/kotlin")
        assertTrue(sourceRoot.isDirectory, "${sourceRoot.absolutePath} not found")
        fun File.code() = readLines().filterNot { line ->
            line.trimStart().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") }
        }
        val sources = sourceRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        fun users(pattern: Regex) = sources.filter { file -> file.code().any(pattern::containsMatchIn) }
            .map { it.relativeTo(sourceRoot).invariantSeparatorsPath }.sorted()
        assertEquals(
            listOf("auth/sso/SsoHttp.kt", "toadie/ToadieHttp.kt"),
            users(Regex("""(?<!fun )\bguardedOkHttpClient\(""")),
            "a new outbound caller needs its own origin rule: add it here deliberately",
        )
        assertEquals(listOf("infra/outbound/OutboundGuard.kt"), users(Regex("""\bOkHttpClient\.Builder\(""")))
        assertEquals(listOf("infra/outbound/GuardedKtorClient.kt"), users(Regex("""\bHttpClient\(OkHttp\)""")))
        assertTrue(sources.none { file -> file.code().any { "java.net.http" in it || "HttpURLConnection" in it } }, "no JDK HTTP client")
    }
}

private fun HttpExchange.respond(status: Int, body: String) {
    val bytes = body.toByteArray()
    sendResponseHeaders(status, bytes.size.toLong())
    responseBody.use { it.write(bytes) }
}
