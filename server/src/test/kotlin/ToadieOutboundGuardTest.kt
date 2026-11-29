package ch.nokillswit

import ch.nokillswit.infra.outbound.BlockedHostException
import ch.nokillswit.infra.outbound.GuardedDns
import ch.nokillswit.infra.outbound.Origin
import ch.nokillswit.infra.outbound.isDevelopmentReachable
import ch.nokillswit.toadie.buildGuardedToadieHttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Toadie's outbound guard (`toadie/ToadieHttp.kt` `buildGuardedToadieHttpClient`, `infra/outbound/OutboundGuard.kt`,
 * `SelfManagedHosts.kt`; `.claude/docs/security.md` "Outbound HTTP calls"): the SAME production builder, driven through the real
 * OkHttp engine. Ported from Flow's `GitLabOutboundGuardTest`; the development stub is [FakeToadie] on loopback instead of WireMock.
 */
class ToadieOutboundGuardTest {
    private lateinit var fake: FakeToadie

    private val loopback = InetAddress.getByName("127.0.0.1")
    private fun ip(literal: String): InetAddress = InetAddress.getByName(literal)

    private val hosts = parseToadieHosts("toadie.example.com", "10.20.0.0/16")
    private val production = Origin("https", "toadie.example.com", 443)

    @BeforeTest
    fun startFake() {
        fake = FakeToadie()
    }

    @AfterTest
    fun stopFake() {
        fake.close()
    }

    private fun blocked(audit: LogCapture, host: String) =
        audit.events.filter { it.message == "outbound.blocked" && it.hasKeyValue("host", host) }

    /** The dev origin of the fake: its host NAME resolves (through the test resolver) to loopback, which only development admits. */
    private fun devOrigin() = Origin("http", "localhost", fake.port)

    // --- DNS: every lookup is checked ---

    @Test
    fun `DNS rebinding - a public answer first and a private one second, each lookup is checked`() = runBlocking<Unit> {
        val answers = ArrayDeque(
            listOf(listOf(ip("203.0.113.10")), listOf(ip("10.21.0.5")), listOf(ip("127.0.0.1")), listOf(ip("10.20.1.5"))),
        )
        val resolved = AtomicInteger()
        val dns = GuardedDns(
            allowedHost = hosts::hostListed,
            resolver = { resolved.incrementAndGet(); answers.removeFirst() },
            addressAllowed = hosts::addressAllowed,
        )
        withAuditCapture { audit ->
            assertEquals(listOf(ip("203.0.113.10")), dns.lookup("toadie.example.com"), "the first answer is public")
            // The host now resolves to a private address OUTSIDE the CIDRs: the second lookup is refused, audited.
            assertFailsWith<BlockedHostException> { dns.lookup("toadie.example.com") }
            // ...and to loopback, which no CIDR can admit.
            assertFailsWith<BlockedHostException> { dns.lookup("toadie.example.com") }
            // ...and to an address inside the CIDRs: allowed again (nothing is cached from the refusals).
            assertEquals(listOf(ip("10.20.1.5")), dns.lookup("toadie.example.com"))
            assertEquals(4, resolved.get(), "every lookup resolved afresh")
            assertEquals(2, blocked(audit, "toadie.example.com").size, "each refusal is audited outbound.blocked")
        }
    }

    @Test
    fun `a listed host answering one good and one bad address is refused as a whole`() = runBlocking<Unit> {
        val dns = GuardedDns(
            allowedHost = hosts::hostListed,
            resolver = { listOf(ip("10.20.1.5"), ip("10.99.0.1")) },
            addressAllowed = hosts::addressAllowed,
        )
        withAuditCapture { audit ->
            assertFailsWith<BlockedHostException> { dns.lookup("toadie.example.com") }
            assertEquals(1, blocked(audit, "toadie.example.com").size)
        }
        val mixedWithLoopback = GuardedDns(
            allowedHost = hosts::hostListed,
            resolver = { listOf(ip("203.0.113.10"), ip("127.0.0.1")) },
            addressAllowed = hosts::addressAllowed,
        )
        assertFailsWith<BlockedHostException> { mixedWithLoopback.lookup("toadie.example.com") }
    }

    @Test
    fun `a listed host inside the CIDRs resolves, an unlisted host never reaches the resolver`() {
        var resolved = 0
        val dns = GuardedDns(
            allowedHost = hosts::hostListed,
            resolver = { resolved++; listOf(ip("10.20.1.5")) },
            addressAllowed = hosts::addressAllowed,
        )
        assertEquals(listOf(ip("10.20.1.5")), dns.lookup("toadie.example.com"))
        assertFailsWith<BlockedHostException> { dns.lookup("other.example.com") }
        assertEquals(1, resolved, "the unlisted host was refused before resolution")
    }

    @Test
    fun `a DNS failure for a listed host is a plain UnknownHostException, not a block`() = runBlocking<Unit> {
        val dns = GuardedDns(
            allowedHost = hosts::hostListed,
            resolver = { throw UnknownHostException("detail") },
            addressAllowed = hosts::addressAllowed,
        )
        withAuditCapture { audit ->
            val failure = assertFailsWith<UnknownHostException> { dns.lookup("toadie.example.com") }
            assertFalse(failure is BlockedHostException)
            assertTrue(blocked(audit, "toadie.example.com").isEmpty())
        }
    }

    // --- the production client ---

    @Test
    fun `an unlisted host is refused without resolving and audits outbound_blocked with scheme and host only`() = runBlocking<Unit> {
        var resolved = 0
        val client = buildGuardedToadieHttpClient(
            production, hosts, developmentMode = false, resolver = { resolved++; listOf(ip("10.20.1.5")) },
        )
        try {
            withAuditCapture { audit ->
                assertFailsWith<BlockedHostException> {
                    client.get("https://evil.example.net/integration/conformance/v1/rules?key=marker-secret-value") {
                        header(HttpHeaders.Authorization, "Bearer marker-secret-value")
                    }
                }
                assertEquals(0, resolved, "an unlisted host never reaches the resolver")
                val event = assertNotNull(blocked(audit, "evil.example.net").singleOrNull())
                assertTrue(event.hasKeyValue("scheme", "https"))
                assertEquals(setOf("scheme", "host"), event.keyValuePairs.map { it.key }.toSet(), "scheme and host ONLY")
                val rendered = event.formattedMessage + event.keyValuePairs.joinToString { "${it.key}=${it.value}" }
                assertFalse("marker-secret" in rendered, rendered)
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun `a listed host that resolves into the forbidden ranges is refused even with CIDRs configured`() = runBlocking<Unit> {
        for (literal in listOf("127.0.0.1", "169.254.169.254", "10.99.0.1")) {
            var resolved = 0
            val client = buildGuardedToadieHttpClient(
                production, hosts, developmentMode = false, resolver = { resolved++; listOf(ip(literal)) },
            )
            try {
                assertFailsWith<BlockedHostException>(literal) { client.get("https://toadie.example.com/integration/conformance/v1/x") }
                assertEquals(1, resolved, "$literal: refused on the first lookup, never retried")
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun `an IP-literal URL is refused even inside the CIDRs, since OkHttp never resolves a literal`() = runBlocking<Unit> {
        val client = buildGuardedToadieHttpClient(
            production, hosts, developmentMode = false, resolver = { error("must not resolve") },
        )
        try {
            withAuditCapture { audit ->
                val urls = listOf(
                    "https://10.20.1.5/x", "https://127.0.0.1/", "https://169.254.169.254/latest/meta-data/", "https://[::1]/",
                )
                for (url in urls) {
                    assertFailsWith<BlockedHostException>(url) { client.get(url) }
                }
                assertTrue(blocked(audit, "10.20.1.5").isNotEmpty())
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun `the configured host is reachable on its configured scheme and port only`() = runBlocking<Unit> {
        val withPort = Origin("https", "toadie.example.com", 8443)
        val client = buildGuardedToadieHttpClient(
            withPort, hosts, developmentMode = false, resolver = { error("must not resolve") },
        )
        try {
            // Refused by the request check before any DNS: the origin means port 8443 over https, not 443 and not any other.
            for (url in listOf("https://toadie.example.com/x", "https://toadie.example.com:9443/x", "http://toadie.example.com:8443/x")) {
                assertFailsWith<BlockedHostException>(url) { client.get(url) }
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun `a redirect from the dev host is returned as a 302 and never followed`() = runBlocking<Unit> {
        fake.status = 302
        fake.location = "https://evil.example.net/landed"
        var resolved = 0
        val client = buildGuardedToadieHttpClient(devOrigin(), hosts, developmentMode = true, resolver = { resolved++; listOf(loopback) })
        try {
            val response = client.get("http://localhost:${fake.port}/integration/conformance/v1/rules/ADR-0001/summary")
            assertEquals(HttpStatusCode.Found, response.status)
            assertEquals("https://evil.example.net/landed", response.headers["Location"])
            assertEquals(1, resolved, "only the original host was ever resolved: nothing followed")
            assertEquals(1, fake.requests.size)
            // A redirect to the dev host's OWN origin is not followed either.
            fake.status = 301
            fake.location = "/integration/conformance/v1/rules/ADR-0001/records"
            val again = client.get("http://localhost:${fake.port}/integration/conformance/v1/rules/ADR-0001/summary")
            assertEquals(HttpStatusCode.MovedPermanently, again.status)
            assertEquals(2, fake.requests.size)
        } finally {
            client.close()
        }
    }

    @Test
    fun `the dev host skips the address check, only on its own origin and only in development`() = runBlocking<Unit> {
        val client = buildGuardedToadieHttpClient(devOrigin(), hosts, developmentMode = true, resolver = { listOf(loopback) })
        try {
            val url = "http://localhost:${fake.port}/integration/conformance/v1/rules/ADR-0001/summary"
            assertTrue(client.get(url).bodyAsText().contains("ADR-0042"))
            // Another port of the dev host is another origin.
            assertFailsWith<BlockedHostException> { client.get("http://localhost:${fake.port + 1}/x") }
            // The skip does not leak to another host: not even a listed one.
            assertFailsWith<BlockedHostException> { client.get("https://toadie.example.com/x") }
            // Production (the same origin, developmentMode = false): loopback is refused for it.
            val prod = buildGuardedToadieHttpClient(devOrigin(), hosts, developmentMode = false, resolver = { listOf(loopback) })
            try {
                assertFailsWith<BlockedHostException> { prod.get(url) }
            } finally {
                prod.close()
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun `a caller-set Host header is refused and audited, even towards the allowed origin`() = runBlocking<Unit> {
        val client = buildGuardedToadieHttpClient(devOrigin(), hosts, developmentMode = true, resolver = { listOf(loopback) })
        try {
            val url = "http://localhost:${fake.port}/integration/conformance/v1/rules/ADR-0001/summary"
            assertTrue(client.get(url).bodyAsText().isNotEmpty(), "the same request without the header goes through")
            withAuditCapture { audit ->
                assertFailsWith<BlockedHostException> { client.get(url) { header(HttpHeaders.Host, "evil.example.net") } }
                // The host audited is the one the request really names, never the header's value.
                val event = assertNotNull(blocked(audit, "localhost").singleOrNull())
                assertTrue(event.hasKeyValue("scheme", "http"))
                assertEquals(setOf("scheme", "host"), event.keyValuePairs.map { it.key }.toSet(), "scheme and host ONLY")
                assertTrue(blocked(audit, "evil.example.net").isEmpty())
            }
            // A lower-case spelling is the same header.
            assertFailsWith<BlockedHostException> { client.get(url) { header("host", "evil.example.net") } }
        } finally {
            client.close()
        }
    }

    @Test
    fun `a configured system proxy is ignored (Proxy_NO_PROXY), against a plain client that honours it`() = runBlocking<Unit> {
        // The JDK exempts `localhost` and `127.*` from `http.proxyHost` (nonProxyHosts), so a localhost target proves nothing: use a
        // name that is NOT exempt and that the guarded DNS resolves to the fake's loopback address.
        val host = "toadie-proxy-probe.test"
        val originalHost = System.getProperty("http.proxyHost")
        val originalPort = System.getProperty("http.proxyPort")
        // A proxy that refuses at once: a client that honoured it would fail; the guarded one goes straight to the fake.
        System.setProperty("http.proxyHost", "127.0.0.1")
        System.setProperty("http.proxyPort", "1")
        val guarded = buildGuardedToadieHttpClient(
            Origin("http", host, fake.port), hosts, developmentMode = true, resolver = { listOf(loopback) },
        )
        try {
            val url = "http://$host:${fake.port}/integration/conformance/v1/rules/ADR-0001/summary"
            assertTrue(guarded.get(url).bodyAsText().contains("ADR-0042"), "the guarded client ignores the proxy")
            // The negative control: the same target through a stock OkHttp client (default ProxySelector) does go to the proxy and fails.
            val plain = okhttp3.OkHttpClient.Builder().dns { listOf(loopback) }.build()
            assertFailsWith<java.io.IOException>("a client that honours the system proxy cannot reach the fake") {
                plain.newCall(okhttp3.Request.Builder().url(url).build()).execute().close()
            }
        } finally {
            guarded.close()
            originalHost?.let { System.setProperty("http.proxyHost", it) } ?: System.clearProperty("http.proxyHost")
            originalPort?.let { System.setProperty("http.proxyPort", it) } ?: System.clearProperty("http.proxyPort")
        }
    }

    @Test
    fun `development still refuses link-local, metadata and reserved addresses for the configured host`() = runBlocking<Unit> {
        for (literal in listOf(
            "169.254.169.254", "169.254.0.1", "100.100.100.200", "168.63.129.16", "fd00:ec2::254", "fe80::1",
            "240.0.0.1", "255.255.255.255", "0.0.0.0", "224.0.0.1", "::ffff:169.254.169.254",
        )) {
            var resolved = 0
            val client = buildGuardedToadieHttpClient(
                devOrigin(), hosts, developmentMode = true, resolver = { resolved++; listOf(ip(literal)) },
            )
            try {
                assertFailsWith<BlockedHostException>(literal) { client.get("http://localhost:${fake.port}/x") }
                assertEquals(1, resolved, "$literal: refused on the first lookup")
            } finally {
                client.close()
            }
        }
        // ...and loopback (the in-process fake) and the private ranges are what the development skip is for.
        assertTrue(ip("127.0.0.1").isDevelopmentReachable())
        assertTrue(ip("10.1.2.3").isDevelopmentReachable())
        assertTrue(ip("172.18.0.5").isDevelopmentReachable())
        assertTrue(ip("192.168.65.2").isDevelopmentReachable(), "host.docker.internal on Docker Desktop")
        assertTrue(ip("::1").isDevelopmentReachable())
        assertTrue(ip("fd12:3456::1").isDevelopmentReachable())
        assertFalse(ip("fd00:ec2::254").isDevelopmentReachable())
    }
}
