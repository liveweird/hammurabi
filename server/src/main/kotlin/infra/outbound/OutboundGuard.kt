package ch.nokillswit.infra.outbound

import ch.nokillswit.audit.audit
import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import okhttp3.Authenticator
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("ch.nokillswit.outbound")

/**
 * The outbound HTTP boundary (`.claude/docs/security.md` "Outbound HTTP calls"): a host allow-list as the PRIMARY boundary - the
 * caller passes the one host it may reach (Toadie's, `toadie/ToadieHttp.kt`) - plus [isBlockedAddress], ported from Toadie's
 * `infra/fetch/UrlFetch.kt` (`isBlockedAddress` and its private helpers, with the additions noted on it), as defense in depth once
 * DNS actually resolves a host. Every rejection is audited as `outbound.blocked` with scheme + host ONLY - never a full URL, which
 * may embed a query string. Ported from Flow's `infra/outbound/` minus its Atlassian host shape.
 */
/**
 * Safe audit fields only — never the full URL, which may carry a query string.
 *
 * [MED-1] Extends [java.net.UnknownHostException] — the checked exception [Dns.lookup]'s contract
 * actually declares — rather than a bare [RuntimeException]. OkHttp 5.5's async call path
 * (`RealCall$AsyncCall.run`, decompiled: `okhttp-jvm-5.5.0.jar`) only delivers an exception thrown
 * out of the interceptor chain to `Callback.onFailure` UNCHANGED when it IS-A [java.io.IOException];
 * anything else is caught by the generic `Throwable` branch, cancels the call and is RE-WRAPPED as
 * `IOException("canceled due to $e").initCause(e)` — the original exception survives only as a
 * suppressed cause. Ktor's `OkHttpCallback.onFailure` → `mapOkHttpException` never unwraps a cause
 * chain either. A plain-`RuntimeException` [BlockedHostException] would therefore arrive at the caller as that wrapper
 * `IOException`, missing a specific `catch (cause: BlockedHostException)` entirely and falling into the generic
 * `IOException` branch instead (a blocked host would read as an unreachable one). As an `IOException` subtype,
 * [BlockedHostException] reaches `Callback.onFailure` as itself, so `ToadieClient` classifies it `BLOCKED`. Pinned by
 * `ToadieOutboundGuardTest`'s production-wiring tests.
 *
 * Only GUARD rejections are a [BlockedHostException] (host not allow-listed, resolved address in a blocked range). A DNS
 * failure is a plain [java.net.UnknownHostException] (see [GuardedDns.lookup]) and reads as unreachable.
 */
class BlockedHostException(val scheme: String?, val host: String?) : UnknownHostException("Blocked outbound host: $host")

/**
 * Ported from Toadie's `infra/fetch/UrlFetch.kt` (`isBlockedAddress`, lines 129-154), with two additions: an IPv4-mapped IPv6
 * address (`::ffff:a.b.c.d`) is unwrapped to its IPv4 form first ([withoutIpv4Mapping]) - an `Inet6Address` built from the raw 16
 * bytes is not folded by the JDK, and its `isLoopbackAddress`/`isSiteLocalAddress` would answer for the IPv6 form only - and the
 * IPv6 tunnelling prefixes 6to4 `2002::/16` and Teredo `2001:0::/32` are blocked ([isSixToFourOrTeredo]): both embed an arbitrary
 * IPv4 address a translator may deliver to, so the embedded address cannot be vouched for here.
 */
internal fun InetAddress.isBlockedAddress(): Boolean = withoutIpv4Mapping().isBlockedForm()

private fun InetAddress.isBlockedForm(): Boolean =
    isNeverAllowedForm() || isSiteLocalAddress || isUniqueLocalIpv6() || isSpecialIpv4() || isNat64()

/**
 * What no operator range and no development setting may ever admit, for every host ([SelfManagedHosts] asks the same question after
 * unwrapping): loopback, link-local (the cloud metadata address `169.254.169.254`), any-local, multicast; the whole of `0.0.0.0/8`
 * ("this network", of which the JDK flags only `0.0.0.0`) and `240.0.0.0/4` (reserved, `255.255.255.255` included); the deprecated
 * IPv6 `::/96` family (`::`, `::1`, IPv4-compatible `::a.b.c.d`); the tunnelling and translation prefixes 6to4 `2002::/16`,
 * Teredo `2001:0::/32`, the local-use NAT64 `64:ff9b:1::/48` and the IPv4-translated `::ffff:0:0:0/96`; and the metadata addresses
 * that are not link-local: Alibaba's `100.100.100.200` (inside CGNAT), Azure's wire server `168.63.129.16` (a public-looking
 * address) and AWS's IPv6 `fd00:ec2::254` (inside unique-local). Loopback is "never allowed" here too: only the development skip
 * ([isDevelopmentReachable]) admits it, and only for the configured host.
 */
internal fun InetAddress.isNeverAllowed(): Boolean = withoutIpv4Mapping().isNeverAllowedForm()

private fun InetAddress.isNeverAllowedForm(): Boolean {
    if (isLoopbackAddress || isLinkLocalAddress || isAnyLocalAddress || isMulticastAddress) return true
    if (isSixToFourOrTeredo() || isMetadataAddress()) return true
    val bytes = address
    if (bytes.size == IPV4_BYTES) return bytes[0] == 0.toByte() || (bytes[0].toInt() and 0xFF) >= FIRST_RESERVED_IPV4_BYTE
    return bytes.take(IPV6_ZERO_PREFIX_BYTES).all { it == 0.toByte() } ||
        bytes.hasPrefix(LOCAL_NAT64_PREFIX) || bytes.hasPrefix(IPV4_TRANSLATED_PREFIX)
}

/**
 * The development rule for Toadie's configured host: loopback and the private ranges (compose's `host.docker.internal`, a docker
 * network address) are reachable, but never link-local, the metadata addresses or any other [isNeverAllowed] range, so a development
 * deployment cannot be pointed at the cloud metadata service. Public addresses pass as in production.
 */
internal fun InetAddress.isDevelopmentReachable(): Boolean {
    val unwrapped = withoutIpv4Mapping()
    return unwrapped.isLoopbackAddress || !unwrapped.isNeverAllowedForm()
}

private const val FIRST_RESERVED_IPV4_BYTE = 240
private const val IPV6_ZERO_PREFIX_BYTES = 12
private val LOCAL_NAT64_PREFIX = intArrayOf(0x00, 0x64, 0xFF, 0x9B, 0x00, 0x01)
private val IPV4_TRANSLATED_PREFIX = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0xFF, 0xFF, 0, 0)
private val METADATA_ADDRESSES: List<ByteArray> = listOf(
    byteArrayOf(100, 100, 100, 200.toByte()),
    byteArrayOf(168.toByte(), 63, 129.toByte(), 16),
    // fd00:ec2::254
    ByteArray(IPV6_BYTES).also {
        it[0] = 0xFD.toByte()
        it[2] = 0x0E
        it[3] = 0xC2.toByte()
        it[IPV6_BYTES - 2] = 0x02
        it[IPV6_BYTES - 1] = 0x54
    },
)

private fun InetAddress.isMetadataAddress(): Boolean = METADATA_ADDRESSES.any { it.contentEquals(address) }

private fun ByteArray.hasPrefix(prefix: IntArray): Boolean =
    size >= prefix.size && prefix.indices.all { (this[it].toInt() and 0xFF) == prefix[it] }

/** 6to4 `2002::/16` or Teredo `2001:0000::/32`. */
internal fun InetAddress.isSixToFourOrTeredo(): Boolean {
    val bytes = address
    if (bytes.size != IPV6_BYTES) return false
    val b0 = bytes[0].toInt() and 0xFF
    val b1 = bytes[1].toInt() and 0xFF
    return (b0 == 0x20 && b1 == 0x02) || (b0 == 0x20 && b1 == 0x01 && bytes[2] == 0.toByte() && bytes[3] == 0.toByte())
}

/** The IPv4 address inside an IPv4-mapped IPv6 address (`::ffff:0:0/96`), or this address unchanged. */
internal fun InetAddress.withoutIpv4Mapping(): InetAddress {
    val bytes = address
    if (bytes.size != IPV6_BYTES) return this
    val mapped = (0 until IPV4_MAPPED_ZERO_BYTES).all { bytes[it] == 0.toByte() } &&
        bytes[IPV4_MAPPED_ZERO_BYTES] == 0xFF.toByte() && bytes[IPV4_MAPPED_ZERO_BYTES + 1] == 0xFF.toByte()
    return if (mapped) InetAddress.getByAddress(bytes.copyOfRange(IPV6_BYTES - IPV4_BYTES, IPV6_BYTES)) else this
}

private const val IPV4_BYTES = 4
private const val IPV6_BYTES = 16
private const val IPV4_MAPPED_ZERO_BYTES = 10

/** The address rule of every client that is not a self-managed host: public addresses only ([isBlockedAddress]). */
val publicAddressesOnly: (String, InetAddress) -> Boolean = { _, address -> !address.isBlockedAddress() }

private fun InetAddress.isUniqueLocalIpv6(): Boolean {
    val bytes = address
    return bytes.size == 16 && (bytes[0].toInt() and 0xFE) == 0xFC
}

private fun InetAddress.isSpecialIpv4(): Boolean {
    val bytes = address
    if (bytes.size != 4) return false
    val b0 = bytes[0].toInt() and 0xFF
    val b1 = bytes[1].toInt() and 0xFF
    return (b0 == 100 && b1 in 64..127) ||
        (b0 == 192 && b1 == 0 && (bytes[2].toInt() and 0xFF) == 0) ||
        (b0 == 198 && (b1 == 18 || b1 == 19))
}

private fun InetAddress.isNat64(): Boolean {
    val bytes = address
    if (bytes.size != 16) return false
    val prefix = byteArrayOf(0x00, 0x64, 0xFF.toByte(), 0x9B.toByte(), 0, 0, 0, 0, 0, 0, 0, 0)
    return bytes.copyOfRange(0, 12).contentEquals(prefix) &&
        InetAddress.getByAddress(bytes.copyOfRange(12, 16)).isBlockedAddress()
}

/** A scheme, host and port: what a request's URL is allowed to name. */
data class Origin(val scheme: String, val host: String, val port: Int)

/** Audits `outbound.blocked` (scheme + host ONLY) and throws — never called with a full URL. */
fun auditBlockedOutbound(scheme: String, host: String?): Nothing {
    audit("outbound.blocked", "scheme" to scheme, "host" to host)
    throw BlockedHostException(scheme, host)
}

/**
 * The one approved DNS snapshot is also the only address set OkHttp may connect to. Ported from
 * Toadie's per-request pinned [Dns], adapted for a long-lived client shared across many calls:
 * every [lookup] re-checks the host allow-list and re-resolves + re-checks addresses fresh, so
 * each connection attempt (including a retry) independently closes the resolve-check-connect gap.
 */
class GuardedDns(
    private val allowedHost: (String) -> Boolean,
    private val resolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    /**
     * The address rule, asked of EVERY address a lookup resolved to (all-or-nothing: one refused address fails the whole
     * lookup, audited). The default is [publicAddressesOnly]. In development mode Toadie's configured host answers `true` (a
     * local compose/in-JVM fixture: loopback or a docker-network private address); in production it answers through
     * `SelfManagedHosts.addressAllowed` (`.claude/docs/security.md` "Outbound HTTP calls"). The allow-list check above
     * still applies unconditionally — this never widens which HOSTS are reachable.
     */
    private val addressAllowed: (String, InetAddress) -> Boolean = publicAddressesOnly,
    /**
     * [LOW-5] The scheme actually used to reach [hostname] — `https` in production, but the development
     * `TOADIE_BASE_URL` may be plain `http://` (the compose demo). `Dns.lookup` only receives a hostname, never a
     * scheme, so the caller (`toadie/ToadieHttp.kt`) wires this from the ONE place that knows both. Audited on every
     * rejection so `outbound.blocked` never claims a scheme that wasn't actually used.
     */
    private val schemeFor: (String) -> String = { "https" },
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        if (!allowedHost(hostname)) auditBlockedOutbound(schemeFor(hostname), hostname)
        // A resolver failure (an UnknownHostException or an empty answer) is a DNS fault, not a guard rejection: the host
        // is allow-listed and no blocked address was involved, so it is neither audited `outbound.blocked` nor a
        // [BlockedHostException]. A plain UnknownHostException is an IOException, which the client reads as unreachable
        // (and every later attempt comes back through this method, re-checked).
        val addresses = try {
            resolver(hostname)
        } catch (_: UnknownHostException) {
            throw dnsFailure(hostname)
        }
        if (addresses.isEmpty()) throw dnsFailure(hostname)
        if (addresses.any { !addressAllowed(hostname, it) }) auditBlockedOutbound(schemeFor(hostname), hostname)
        return addresses
    }

    /** Host ONLY in the message and the log, never a URL; the stack trace is deliberately not logged. */
    private fun dnsFailure(hostname: String): UnknownHostException {
        log.warn("DNS resolution failed for allow-listed outbound host {}", hostname)
        return UnknownHostException(hostname)
    }
}

/**
 * [LOW-4] Ported from Toadie's `infra/fetch/UrlFetch.kt`: `Socket()` itself still consults the
 * JVM's SOCKS `ProxySelector` regardless of OkHttp's own `Proxy.NO_PROXY`, so a direct physical
 * socket factory closes that gap too. `createSocket(host, port)` overloads (which resolve their
 * OWN address, bypassing [GuardedDns] entirely) are refused outright — OkHttp only ever calls the
 * no-arg [createSocket] and connects the returned socket itself with an address [GuardedDns]
 * already approved.
 */
internal object DirectSocketFactory : SocketFactory() {
    override fun createSocket(): Socket = Socket(Proxy.NO_PROXY)
    override fun createSocket(host: String, port: Int): Socket = unsupported()
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = unsupported()
    override fun createSocket(host: InetAddress, port: Int): Socket = unsupported()
    override fun createSocket(host: InetAddress, port: Int, localHost: InetAddress, localPort: Int): Socket = unsupported()

    private fun unsupported(): Socket = throw SocketException("connected socket creation is disabled")
}

/**
 * The guarded OkHttp transport: [GuardedDns] above, `Proxy.NO_PROXY` (backstopped
 * by [DirectSocketFactory] — LOW-4), no redirects, no connection-failure retries (the outbox owns
 * the retry/backoff policy explicitly — a silent OkHttp-level retry would double-count against
 * it), `fastFallback(false)` (Toadie precedent: no parallel Happy-Eyeballs connection attempts
 * outside the single already-checked address list), no cookies/proxy-authenticator. [eventListener]
 * is a test seam (the connection-pool-leak test — LOW-3); production never sets
 * one. HTTP/1.1 only (no h2 upgrade: one request per connection, nothing to multiplex or coalesce across hosts). [timeoutSeconds]
 * bounds the whole call (and each read and write); [connectTimeoutSeconds] bounds the TCP connect alone.
 * There is no option to skip certificate or hostname verification, and no operator CA bundle (`TOADIE_CA_BUNDLE` is deferred:
 * production trusts the JVM's CAs).
 * [originAllowed] (scheme, host, port) is checked on every request before it is sent, so a `host:port` allow-list entry
 * means that port only (DNS sees a hostname, never a port) and an IP-literal URL, which OkHttp never hands to DNS, is judged too; a
 * refusal is audited `outbound.blocked` like a DNS one. It is mandatory: a request that carries a caller-set `Host` header is
 * refused as well (it would name one host to the guard and another to the server). When this client is wrapped by Ktor's OkHttp
 * engine, the engine runs a client derived from it; `guardedKtorClient` pins `retryOnConnectionFailure(false)` on that one too.
 */
fun guardedOkHttpClient(
    allowedHost: (String) -> Boolean,
    resolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    timeoutSeconds: Long,
    connectTimeoutSeconds: Long = timeoutSeconds,
    addressAllowed: (String, InetAddress) -> Boolean = publicAddressesOnly,
    schemeFor: (String) -> String = { "https" },
    eventListener: EventListener = EventListener.NONE,
    originAllowed: (scheme: String, host: String, port: Int) -> Boolean,
): OkHttpClient = OkHttpClient.Builder()
    .dns(GuardedDns(allowedHost, resolver, addressAllowed, schemeFor))
    .addInterceptor(
        Interceptor { chain ->
            val request = chain.request()
            val url = request.url
            if (request.header("Host") != null || !originAllowed(url.scheme, url.host, url.port)) {
                auditBlockedOutbound(url.scheme, url.host)
            }
            chain.proceed(request)
        },
    )
    .protocols(listOf(Protocol.HTTP_1_1))
    .proxy(Proxy.NO_PROXY)
    .socketFactory(DirectSocketFactory)
    .fastFallback(false)
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    // An idle connection is dropped after a few seconds, before a server or proxy closes it under us: OkHttp's default keeps one for
    // 5 minutes, and with no retry the first call after a quiet spell then failed on a socket the far end had closed (Node closes an
    // idle keep-alive after 5 s, many proxies after a minute), costing the outbox a 30 s backoff.
    .connectionPool(ConnectionPool(IDLE_CONNECTIONS, IDLE_KEEP_ALIVE_SECONDS, TimeUnit.SECONDS))
    .cookieJar(CookieJar.NO_COOKIES)
    .authenticator(Authenticator.NONE)
    .proxyAuthenticator(Authenticator.NONE)
    .eventListener(eventListener)
    .connectTimeout(connectTimeoutSeconds, TimeUnit.SECONDS)
    .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
    .writeTimeout(timeoutSeconds, TimeUnit.SECONDS)
    .callTimeout(timeoutSeconds, TimeUnit.SECONDS)
    .build()

private const val IDLE_CONNECTIONS = 2
private const val IDLE_KEEP_ALIVE_SECONDS = 4L
