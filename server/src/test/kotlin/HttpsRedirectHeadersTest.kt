package ch.nokillswit

import ch.qos.logback.classic.Level
import io.ktor.server.netty.EngineMain
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Socket
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Production's `HttpsRedirect` (plugins/Http.kt) answers a plain-http request with a 301 in the Plugins phase. The security headers used to
 * be added by a Plugins-phase interceptor installed AFTER it, so the 301 left without them and, on the real Netty engine, the late append
 * threw `UnsupportedOperationException` (two ERROR traces per plain-http request). They are appended in the Setup phase now. Only the real
 * engine shows the throw (`testApplication` has no sent-response guard), so the request is written by hand against it, the technique of
 * `RawForwardedForLinesTest`.
 */
class HttpsRedirectHeadersTest {
    @Test
    fun `the https redirect 301 carries the whole security header set and logs no error`() {
        val everything = LogCapture("ROOT")
        val server = EngineMain.createServer(
            arrayOf(
                "-port=0",
                "-P:ktor.development=false",
                "-P:postgres.jdbcUrl=${PostgresTestSupport.jdbcUrl}",
                "-P:postgres.r2dbcUrl=${PostgresTestSupport.r2dbcUrl}",
                "-P:postgres.user=${PostgresTestSupport.user}",
                "-P:postgres.password=${PostgresTestSupport.password}",
                "-P:bootstrap.adminInitialPassword=rotated-${UUID.randomUUID()}",
                "-P:jwt.secret=${strongJwtSecret()}",
                "-P:security.encryption.key=${strongEncryptionKey()}",
                "-P:mail.transport=disabled",
                "-P:telemetry.enabled=false",
                // The suite's sweep switches (TestEnvironment.configureApp): no live loop against the SHARED container.
                "-P:adrs.expiry.enabled=false",
                "-P:notifications.sweepEnabled=false",
                "-P:toadie.outbox.enabled=false",
            ),
        )
        try {
            runBlocking {
                withSeedRestored {
                    server.start(wait = false)
                    try {
                        val port = server.engine.resolvedConnectors().first().port
                        val (status, headers) = rawGet(port, "/api/v1/health")
                        assertEquals(301, status)
                        assertTrue(headers["location"].orEmpty().startsWith("https://"), "redirects to https: ${headers["location"]}")
                        assertEquals("nosniff", headers["x-content-type-options"])
                        assertEquals("DENY", headers["x-frame-options"])
                        assertEquals("no-referrer", headers["referrer-policy"])
                        assertEquals("same-origin", headers["cross-origin-opener-policy"])
                        assertEquals("same-origin", headers["cross-origin-resource-policy"])
                        assertNotNull(headers["permissions-policy"])
                        assertTrue("script-src 'self'" in headers["content-security-policy"].orEmpty(), "the strict CSP")
                        // The client has its answer; a late append would log from the handler thread a moment later. A best-effort
                        // negative window: it can only miss an error (a false pass), never invent one.
                        Thread.sleep(500)
                        // Netty's macOS-only native DNS resolver notice is an ERROR on a developer machine, never on Linux CI.
                        val errors = everything.events
                            .filter { it.level == Level.ERROR && !it.loggerName.startsWith("io.netty.resolver.dns") }
                            .map { it.renderedForLeakCheck().take(300) }
                        assertEquals(emptyList(), errors, "no ERROR line for a plain-http request")
                    } finally {
                        server.stop(gracePeriodMillis = 100, timeoutMillis = 1_000)
                    }
                }
            }
        } finally {
            everything.detach()
        }
    }

    /** One HTTP/1.1 GET over a raw socket, no `X-Forwarded-Proto`: the status and the lower-cased response headers. */
    private fun rawGet(port: Int, path: String): Pair<Int, Map<String, String>> =
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 10_000
            val request = "GET $path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
            socket.getOutputStream().flush()
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val status = reader.readLine().split(" ")[1].toInt()
            val lines = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }
                .map { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }.toList()
            val repeated = lines.groupingBy { it.first }.eachCount().filter { (name, count) -> name in SECURITY_HEADERS && count > 1 }
            assertEquals(emptyMap(), repeated, "each security header exactly once")
            status to lines.toMap()
        }

    private companion object {
        val SECURITY_HEADERS = setOf(
            "x-content-type-options", "x-frame-options", "referrer-policy", "cross-origin-opener-policy",
            "cross-origin-resource-policy", "permissions-policy", "content-security-policy",
        )
    }
}
