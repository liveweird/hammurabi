package ch.nokillswit

import ch.nokillswit.infra.outbound.BlockedHostException
import ch.nokillswit.infra.outbound.GuardedDns
import ch.nokillswit.infra.outbound.isDevelopmentReachable
import ch.nokillswit.infra.outbound.isNeverAllowed
import ch.nokillswit.infra.outbound.originOf
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The outbound HTTP boundary (`infra/outbound/OutboundGuard.kt`, `.claude/docs/security.md` "Outbound HTTP calls"), ported from Flow's
 * `OutboundGuardTest`: [GuardedDns]'s host check as the primary boundary and its address check (ported verbatim from Toadie's
 * `isBlockedAddress`) as defense in depth, with an injected resolver so every case is exact and offline. The production-wiring cases
 * (the real OkHttp engine, the real Toadie client) are `ToadieOutboundGuardTest`'s.
 */
class OutboundGuardTest {

    @Test
    fun `originOf reads scheme, lower-cased host without IPv6 brackets and the effective port, or nothing`() {
        fun origin(url: String) = originOf(java.net.URI(url))?.let { Triple(it.scheme, it.host, it.port) }
        assertEquals(Triple("https", "idp.example.com", 443), origin("HTTPS://IDP.Example.com/path"))
        assertEquals(Triple("http", "idp.example.com", 80), origin("http://idp.example.com"))
        assertEquals(Triple("https", "idp.example.com", 8443), origin("https://idp.example.com:8443/x"))
        assertEquals(Triple("http", "::1", 8081), origin("http://[::1]:8081"))
        assertEquals(null, origin("//idp.example.com/x"))
        assertEquals(null, origin("https:/path-only"))
        assertEquals(null, origin("mailto:a@example.com"))
    }

    private fun ipv4(a: Int, b: Int, c: Int, d: Int): InetAddress =
        InetAddress.getByAddress(byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte()))

    /** [hextets] are the 8 IPv6 groups (0..0xFFFF each) — safer than hand-counting a hex string. */
    private fun ipv6(vararg hextets: Int): InetAddress {
        require(hextets.size == 8)
        val bytes = ByteArray(16)
        hextets.forEachIndexed { i, h ->
            bytes[i * 2] = (h shr 8).toByte()
            bytes[i * 2 + 1] = (h and 0xFF).toByte()
        }
        return InetAddress.getByAddress(bytes)
    }

    @Test
    fun `GuardedDns refuses a disallowed host WITHOUT ever resolving it`() {
        var resolved = false
        val dns = GuardedDns(allowedHost = { false }, resolver = { resolved = true; listOf(ipv4(8, 8, 8, 8)) })
        assertFailsWith<BlockedHostException> { dns.lookup("evil.example.com") }
        assertFalse(resolved, "an already-disallowed host must never reach the resolver")
    }

    /**
     * The EXACT class: [BlockedHostException] IS-A [UnknownHostException], so `assertFailsWith<UnknownHostException>`
     * alone cannot tell them apart.
     */
    private fun assertPlainDnsFailure(failure: Throwable, host: String) {
        assertEquals(UnknownHostException::class, failure::class, "a DNS failure must not be a BlockedHostException")
        assertFalse(failure is BlockedHostException)
        assertEquals(host, failure.message, "the message is the host only")
    }

    @Test
    fun `GuardedDns - an unresolvable allowed host is a plain UnknownHostException, not audited`() = runBlocking {
        val host = "dns-fail-${UUID.randomUUID()}.example.com"
        withAuditCapture { audit ->
            val warnings = LogCapture("ch.nokillswit.outbound")
            try {
                val dns = GuardedDns(allowedHost = { true }, resolver = { throw UnknownHostException("resolver detail") })
                assertPlainDnsFailure(assertFailsWith<UnknownHostException> { dns.lookup(host) }, host)
                assertTrue(
                    audit.events.none { it.message == "outbound.blocked" && it.hasKeyValue("host", host) },
                    "a DNS failure is not a guard rejection",
                )
                val warning = warnings.events.single { it.formattedMessage.contains(host) }
                assertEquals(ch.qos.logback.classic.Level.WARN, warning.level)
                assertTrue(warnings.events.none { it.throwableProxy != null }, "host only, no stack trace")
            } finally {
                warnings.detach()
            }
        }
    }

    @Test
    fun `GuardedDns - an empty answer for an allowed host is a plain UnknownHostException, not audited`() = runBlocking {
        val host = "dns-empty-${UUID.randomUUID()}.example.com"
        withAuditCapture { audit ->
            val dns = GuardedDns(allowedHost = { true }, resolver = { emptyList() })
            assertPlainDnsFailure(assertFailsWith<UnknownHostException> { dns.lookup(host) }, host)
            assertTrue(
                audit.events.none { it.message == "outbound.blocked" && it.hasKeyValue("host", host) },
                "an empty answer is not a guard rejection",
            )
        }
    }

    @Test
    fun `GuardedDns refuses every blocked address range, including IPv4-mapped IPv6`() {
        val blocked: List<Pair<String, InetAddress>> = listOf(
            "loopback" to ipv4(127, 0, 0, 1),
            "private 10-net" to ipv4(10, 0, 0, 1),
            "private 192.168-net" to ipv4(192, 168, 1, 1),
            "link-local" to ipv4(169, 254, 1, 1),
            "multicast" to ipv4(224, 0, 0, 1),
            "any-local (0.0.0.0)" to ipv4(0, 0, 0, 0),
            "CGNAT 100.64/10" to ipv4(100, 64, 0, 1),
            "IETF protocol assignments 192.0.0/24" to ipv4(192, 0, 0, 1),
            "benchmarking 198.18/15" to ipv4(198, 18, 0, 1),
            "benchmarking 198.19/15" to ipv4(198, 19, 255, 254),
            "IPv6 loopback ::1" to ipv6(0, 0, 0, 0, 0, 0, 0, 1),
            "IPv6 unique-local fc00::/7" to ipv6(0xfc00, 0, 0, 0, 0, 0, 0, 1),
            "IPv6 unique-local fd00::/7" to ipv6(0xfd12, 0x3456, 0, 0, 0, 0, 0, 1),
            "IPv6 link-local fe80::/10" to ipv6(0xfe80, 0, 0, 0, 0, 0, 0, 1),
            "6to4 2002::/16 embedding a public IPv4" to ipv6(0x2002, 0xcb00, 0x710a, 0, 0, 0, 0, 1),
            "Teredo 2001:0::/32" to ipv6(0x2001, 0, 0x4136, 0xe378, 0x8000, 0x63bf, 0x3fff, 0xfdd2),
            "IPv4-mapped IPv6 loopback ::ffff:127.0.0.1" to ipv6(0, 0, 0, 0, 0, 0xffff, 0x7f00, 0x0001),
            "IPv4-mapped IPv6 private ::ffff:10.0.0.1" to ipv6(0, 0, 0, 0, 0, 0xffff, 0x0a00, 0x0001),
            "NAT64 64:ff9b::/96 embedding a private IPv4" to ipv6(0x0064, 0xff9b, 0, 0, 0, 0, 0xc0a8, 0x0101),
            "reserved 240.0.0.0/4 (first)" to ipv4(240, 0, 0, 0),
            "reserved 240.0.0.0/4 (middle)" to ipv4(250, 1, 2, 3),
            "limited broadcast 255.255.255.255" to ipv4(255, 255, 255, 255),
            "this network 0.0.0.0/8" to ipv4(0, 1, 2, 3),
            "IPv6 unspecified ::" to ipv6(0, 0, 0, 0, 0, 0, 0, 0),
            "IPv4-compatible ::/96 (::a.b.c.d with a public IPv4)" to ipv6(0, 0, 0, 0, 0, 0, 0xcb00, 0x710a),
            "local-use NAT64 64:ff9b:1::/48 embedding a public IPv4" to ipv6(0x0064, 0xff9b, 0x0001, 0, 0, 0, 0xcb00, 0x710a),
            "IPv4-translated ::ffff:0:0:0/96 embedding a public IPv4" to ipv6(0, 0, 0, 0, 0xffff, 0, 0xcb00, 0x710a),
            "Alibaba metadata 100.100.100.200" to ipv4(100, 100, 100, 200),
            "Azure wire server 168.63.129.16 (a public-looking address)" to ipv4(168, 63, 129, 16),
            "AWS IPv6 metadata fd00:ec2::254" to ipv6(0xfd00, 0x0ec2, 0, 0, 0, 0, 0, 0x0254),
            "AWS metadata 169.254.169.254" to ipv4(169, 254, 169, 254),
        )
        blocked.forEach { (label, address) ->
            val dns = GuardedDns(allowedHost = { true }, resolver = { listOf(address) })
            assertFailsWith<BlockedHostException>("expected $label to be blocked") { dns.lookup("toadie.example.com") }
        }
    }

    @Test
    fun `the metadata and reserved addresses are never allowed, their neighbours are judged by the ordinary rules`() {
        // Only the metadata address ITSELF is never allowed: 100.100.100.201 is CGNAT (blocked, but a CIDR may admit it),
        // 168.63.129.17 is an ordinary public address and fd00:ec2::255 is unique-local (blocked, a CIDR may admit it).
        listOf(
            ipv4(168, 63, 129, 17), ipv4(168, 63, 129, 15), ipv4(100, 100, 100, 201), ipv4(100, 100, 100, 199),
            ipv4(223, 255, 255, 255), ipv4(1, 0, 0, 0), ipv6(0xfd00, 0x0ec2, 0, 0, 0, 0, 0, 0x0255),
            ipv6(0x0064, 0xff9b, 0x0002, 0, 0, 0, 0xcb00, 0x710a), ipv6(0, 0, 0, 0, 0x0001, 0, 0xcb00, 0x710a),
        ).forEach { assertFalse(it.isNeverAllowed(), it.hostAddress) }
        val never = listOf(
            ipv4(127, 0, 0, 1), ipv4(169, 254, 169, 254), ipv4(100, 100, 100, 200), ipv4(168, 63, 129, 16), ipv4(240, 0, 0, 1),
            ipv4(255, 255, 255, 255), ipv4(0, 9, 9, 9), ipv6(0xfd00, 0x0ec2, 0, 0, 0, 0, 0, 0x0254),
            ipv6(0x0064, 0xff9b, 0x0001, 0, 0, 0, 1, 1), ipv6(0, 0, 0, 0, 0xffff, 0, 1, 1), ipv6(0, 0, 0, 0, 0, 0, 1, 2),
            rawMapped(100, 100, 100, 200), rawMapped(168, 63, 129, 16),
        )
        never.forEach { assertTrue(it.isNeverAllowed(), it.hostAddress) }
        // The development skip admits loopback and private space only: it is a strict subset of "not never-allowed" plus loopback.
        assertTrue(ipv4(127, 0, 0, 1).isDevelopmentReachable())
        assertTrue(ipv4(10, 0, 0, 5).isDevelopmentReachable())
        assertTrue(rawMapped(10, 0, 0, 5).isDevelopmentReachable())
        assertFalse(rawMapped(169, 254, 169, 254).isDevelopmentReachable())
        assertFalse(ipv4(169, 254, 169, 254).isDevelopmentReachable())
        assertFalse(ipv4(224, 0, 0, 1).isDevelopmentReachable())
    }

    /** An `Inet6Address` holding IPv4-mapped bytes: `getByName` folds the literal into an `Inet4Address`, this constructor does not. */
    private fun rawMapped(a: Int, b: Int, c: Int, d: Int): InetAddress {
        val bytes = ByteArray(16).also {
            it[10] = 0xFF.toByte()
            it[11] = 0xFF.toByte()
            it[12] = a.toByte(); it[13] = b.toByte(); it[14] = c.toByte(); it[15] = d.toByte()
        }
        return java.net.Inet6Address.getByAddress(null, bytes, 0)
    }

    @Test
    fun `GuardedDns refuses an unfolded IPv4-mapped Inet6Address by its IPv4 form, and accepts a public one`() {
        val blocked = listOf(rawMapped(127, 0, 0, 1), rawMapped(10, 0, 0, 1), rawMapped(169, 254, 169, 254), rawMapped(192, 168, 1, 1))
        blocked.forEach { address ->
            assertTrue(address is java.net.Inet6Address, "the fixture must stay an unfolded Inet6Address")
            val dns = GuardedDns(allowedHost = { true }, resolver = { listOf(address) })
            assertFailsWith<BlockedHostException>("expected ${address.hostAddress} to be blocked") { dns.lookup("toadie.example.com") }
        }
        val public = GuardedDns(allowedHost = { true }, resolver = { listOf(rawMapped(203, 0, 113, 10)) })
        assertEquals(1, public.lookup("toadie.example.com").size)
    }

    @Test
    fun `the address rule is injectable - the default is public addresses only, a custom one decides per host and address`() {
        val seen = mutableListOf<Pair<String, InetAddress>>()
        val allowEverythingForOneHost = GuardedDns(
            allowedHost = { true },
            resolver = { listOf(ipv4(10, 0, 0, 1)) },
            addressAllowed = { host, address -> seen += host to address; host == "toadie-host" },
        )
        assertEquals(1, allowEverythingForOneHost.lookup("toadie-host").size)
        assertFailsWith<BlockedHostException> { allowEverythingForOneHost.lookup("toadie.example.com") }
        assertEquals(listOf("toadie-host", "toadie.example.com"), seen.map { it.first })
        assertFailsWith<BlockedHostException> { GuardedDns(allowedHost = { true }, resolver = { listOf(ipv4(10, 0, 0, 1)) }).lookup("any") }
    }

    @Test
    fun `GuardedDns accepts a genuinely public address`() {
        val dns = GuardedDns(allowedHost = { true }, resolver = { listOf(ipv4(203, 0, 113, 10)) })
        assertEquals(1, dns.lookup("toadie.example.com").size)
    }

    @Test
    fun `GuardedDns refuses if ANY resolved address in a multi-address answer is blocked`() {
        val dns = GuardedDns(allowedHost = { true }, resolver = { listOf(ipv4(203, 0, 113, 10), ipv4(127, 0, 0, 1)) })
        assertFailsWith<BlockedHostException> { dns.lookup("toadie.example.com") }
    }

    @Test
    fun `a blocked host is audited with its REAL scheme, not a hardcoded https`() = runBlocking {
        withAuditCapture { capture ->
            val dns = GuardedDns(allowedHost = { false }, schemeFor = { "http" })
            assertFailsWith<BlockedHostException> { dns.lookup("toadie-host") }
            val event = capture.awaitEvent { it.message == "outbound.blocked" && it.hasKeyValue("scheme", "http") }
            assertNotNull(event, "expected outbound.blocked audited with the real (http) scheme, not a hardcoded https")
            Unit
        }
    }
}
