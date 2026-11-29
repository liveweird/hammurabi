package ch.nokillswit.toadie

import ch.nokillswit.infra.outbound.Origin
import ch.nokillswit.infra.outbound.SelfManagedHosts
import ch.nokillswit.infra.outbound.guardedKtorClient
import ch.nokillswit.infra.outbound.guardedOkHttpClient
import ch.nokillswit.infra.outbound.isDevelopmentReachable
import io.ktor.client.HttpClient
import java.net.InetAddress
import okhttp3.EventListener

/** The contract's timeouts: connect 5 s, the whole call 10 s. */
const val TOADIE_CONNECT_TIMEOUT_SECONDS = 5L
const val TOADIE_REQUEST_TIMEOUT_SECONDS = 10L

/**
 * The ONE guarded client for Toadie (`.claude/docs/security.md` "Outbound HTTP calls"); the wiring template is Flow's
 * `buildGuardedGitLabHttpClient`, with one host instead of a list:
 *
 *  - allowed host: exactly [origin]'s host (`TOADIE_BASE_URL`), nothing else, so a configured URL cannot be widened by a redirect
 *    (none is followed), a header (a caller-set `Host` is refused) or a second hostname;
 *  - request rule: the request's scheme, host AND port equal [origin] (DNS sees a hostname, never a port, and an IP-literal URL is
 *    never resolved), checked per request, audited `outbound.blocked` like a DNS refusal;
 *  - address rule (production): `SelfManagedHosts.addressAllowed` - public addresses, or a private one only inside
 *    `TOADIE_ALLOWED_CIDRS`; loopback, link-local, the metadata addresses, any-local, multicast and the other reserved ranges
 *    never. In [developmentMode] the configured host may ALSO be loopback or private (Flow's dev-stub precedent: compose reaches
 *    `host.docker.internal`, the in-process fake is on loopback), and ONLY that host (the one the allow-list admits): link-local and
 *    the metadata addresses stay refused (`isDevelopmentReachable`). Production passes `false`, and `readToadieConfig` refuses a
 *    development-only origin (`http`, an address literal) there;
 *  - no redirects, no proxy, no connection-failure retries, no cookies (everything `guardedOkHttpClient` does).
 */
fun buildGuardedToadieHttpClient(
    origin: Origin,
    hosts: SelfManagedHosts,
    developmentMode: Boolean,
    connectTimeoutSeconds: Long = TOADIE_CONNECT_TIMEOUT_SECONDS,
    requestTimeoutSeconds: Long = TOADIE_REQUEST_TIMEOUT_SECONDS,
    resolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    eventListener: EventListener = EventListener.NONE,
): HttpClient {
    val okHttpClient = guardedOkHttpClient(
        allowedHost = { host -> host.equals(origin.host, ignoreCase = true) },
        resolver = resolver,
        timeoutSeconds = requestTimeoutSeconds,
        connectTimeoutSeconds = connectTimeoutSeconds,
        addressAllowed = { host, address ->
            if (developmentMode) address.isDevelopmentReachable() else hosts.addressAllowed(host, address)
        },
        schemeFor = { origin.scheme },
        eventListener = eventListener,
        originAllowed = { scheme, host, port ->
            scheme == origin.scheme && host.equals(origin.host, ignoreCase = true) && port == origin.port
        },
    )
    return guardedKtorClient(okHttpClient, connectTimeoutSeconds, requestTimeoutSeconds)
}
