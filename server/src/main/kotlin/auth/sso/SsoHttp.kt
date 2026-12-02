package ch.nokillswit.auth.sso

import ch.nokillswit.audit.audit
import ch.nokillswit.infra.outbound.Origin
import ch.nokillswit.infra.outbound.originOf
import ch.nokillswit.infra.outbound.guardedOkHttpClient
import ch.nokillswit.infra.outbound.isDevelopmentReachable
import ch.nokillswit.infra.outbound.isDnsName
import ch.nokillswit.infra.outbound.publicAddressesOnly
import io.ktor.util.AttributeKey
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Credentials
import okhttp3.EventListener
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** The provider client, published ONLY when the Okta sign-in is enabled (`configureSsoConfig`). */
val SsoHttpKey = AttributeKey<SsoHttp>("SsoHttp")

/** The most bytes of one provider answer that are read (the discovery document, the JWKS and the token answer are far smaller). */
internal const val MAX_SSO_HTTP_BODY_BYTES = 1024 * 1024

/** At most this many provider calls are in flight at once (the `HttpToadieClient` idiom): the rest wait [SSO_PERMIT_WAIT_MILLIS]. */
internal const val SSO_MAX_IN_FLIGHT = 4
internal const val SSO_PERMIT_WAIT_MILLIS = 2_000L

private const val SSO_CONNECT_TIMEOUT_SECONDS = 5L
private const val SSO_REQUEST_TIMEOUT_SECONDS = 10L
private const val READ_BUFFER_BYTES = 8192

/**
 * A failed provider call: only the host the request named, never a URL, a body or a message from the provider. [sent] is false when
 * nothing left this process (the URL was refused, or no provider slot freed in time): the token budget refunds such a call.
 */
class SsoHttpException(val host: String?, val sent: Boolean = true) : RuntimeException("SSO provider request failed")

class SsoHttpResponse(val status: Int, val body: String) {
    override fun toString() = "SsoHttpResponse(status=$status)"
}

interface SsoHttp : AutoCloseable {
    suspend fun getJson(url: String): SsoHttpResponse
    suspend fun postForm(url: String, fields: Map<String, String>, basicAuth: Pair<String, String>): SsoHttpResponse
    override fun close() {}
}

/**
 * The ONE guarded client for the identity provider (`.claude/docs/security.md` "Outbound HTTP calls"), built on
 * [guardedOkHttpClient] like `buildGuardedToadieHttpClient` and kept apart from it: the guard's "one allowed host" is per client, so
 * SSO has a client whose only origin is the issuer's.
 *
 *  - allowed host and request rule: exactly [origin] (the issuer's scheme, host AND port), checked per request, so every endpoint
 *    the provider's discovery document names must live on the issuer's origin or the call is refused and audited `outbound.blocked`
 *    (the client secret travels to the token endpoint, so it never goes to a host the operator did not configure);
 *  - address rule: public addresses only (production); in [development] the issuer host may also be loopback or private, never
 *    link-local or a metadata address (`isDevelopmentReachable`). An address-literal issuer is never resolved, so production
 *    refuses one here too (`readSsoConfig` already did at boot), and development judged it there;
 *  - no redirects, no proxy, no retries, no cookies (everything `guardedOkHttpClient` does), connect 5 s and the whole call 10 s;
 *  - at most [maxInFlight] calls at once: a call waits [permitWaitMillis] for a slot and is then an [SsoHttpException] with nothing
 *    sent (the `search-busy` pattern), so a slow provider cannot park every IO thread;
 *  - an answer of at most [MAX_SSO_HTTP_BODY_BYTES], read with the identity encoding so the cap counts the bytes on the wire.
 *
 * [resolver] and [eventListener] are test seams; production never sets them.
 */
class GuardedSsoHttp internal constructor(
    private val origin: Origin,
    development: Boolean,
    resolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    eventListener: EventListener = EventListener.NONE,
    maxInFlight: Int = SSO_MAX_IN_FLIGHT,
    private val permitWaitMillis: Long = SSO_PERMIT_WAIT_MILLIS,
) : SsoHttp {
    constructor(config: SsoConfig) : this(config.issuerOrigin, config.development)

    init {
        require(development || isDnsName(origin.host)) { "the SSO provider must be named by a DNS host name in production" }
    }

    internal val client: OkHttpClient = guardedOkHttpClient(
        allowedHost = { it.equals(origin.host, ignoreCase = true) },
        resolver = resolver,
        timeoutSeconds = SSO_REQUEST_TIMEOUT_SECONDS,
        connectTimeoutSeconds = SSO_CONNECT_TIMEOUT_SECONDS,
        addressAllowed = if (development) {
            { _, address -> address.isDevelopmentReachable() }
        } else {
            publicAddressesOnly
        },
        schemeFor = { origin.scheme },
        eventListener = eventListener,
        originAllowed = { scheme, host, port ->
            scheme == origin.scheme && host.equals(origin.host, ignoreCase = true) && port == origin.port
        },
    )

    private val slots = Semaphore(maxInFlight)

    override suspend fun getJson(url: String): SsoHttpResponse = execute(
        Request.Builder().url(checked(url)).header("Accept", "application/json").header("Accept-Encoding", "identity").build(),
    )

    override suspend fun postForm(url: String, fields: Map<String, String>, basicAuth: Pair<String, String>): SsoHttpResponse {
        val body = FormBody.Builder().apply { fields.forEach { (name, value) -> add(name, value) } }.build()
        val request = Request.Builder().url(checked(url)).header("Accept", "application/json").header("Accept-Encoding", "identity")
            .header("Authorization", clientSecretBasic(basicAuth.first, basicAuth.second)).post(body).build()
        return execute(request)
    }

    /** Refused (and audited) before any socket: not on the issuer's origin, or carrying credentials or a fragment. */
    private fun checked(raw: String): HttpUrl {
        val uri = try {
            URI(raw)
        } catch (_: URISyntaxException) {
            null
        }
        val allowed = uri != null && originOf(uri) == origin && uri.rawUserInfo == null && uri.rawFragment == null
        val url = if (allowed) raw.toHttpUrlOrNull() else null
        if (url == null) {
            auditOffOrigin(uri)
            throw SsoHttpException(uri?.host, sent = false)
        }
        return url
    }

    private suspend fun execute(request: Request): SsoHttpResponse {
        val host = request.url.host
        if (!slots.acquireWithin()) throw SsoHttpException(host, sent = false)
        try {
            return withContext(Dispatchers.IO) { read(request, host) }
        } finally {
            slots.release()
        }
    }

    /** `held` is set in the same non-suspending step the acquire returns in, so a timeout right after the grant cannot leak the permit. */
    private suspend fun Semaphore.acquireWithin(): Boolean {
        var held = false
        withTimeoutOrNull(permitWaitMillis) {
            acquire()
            held = true
        }
        return held
    }

    private fun read(request: Request, host: String): SsoHttpResponse = try {
        client.newCall(request).execute().use { response -> SsoHttpResponse(response.code, boundedBody(response, host)) }
    } catch (_: IOException) {
        // Also the guard's own refusals (a BlockedHostException is an IOException, already audited `outbound.blocked`).
        throw SsoHttpException(host)
    }

    /** The body as text, or an [SsoHttpException] once it is declared or turns out larger than [MAX_SSO_HTTP_BODY_BYTES]. */
    private fun boundedBody(response: Response, host: String): String {
        if (response.body.contentLength() > MAX_SSO_HTTP_BODY_BYTES) throw SsoHttpException(host)
        val input = response.body.byteStream()
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(READ_BUFFER_BYTES)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (output.size() + count > MAX_SSO_HTTP_BODY_BYTES) throw SsoHttpException(host)
            output.write(buffer, 0, count)
        }
        return output.toString(Charsets.UTF_8)
    }

    override fun close() {
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }
}

/**
 * Audits `outbound.blocked` (scheme and host ONLY, never the URL, which may carry a query) for a refusal the guard's own interceptor
 * never sees: a URL (the caller's, or one a discovery document named) that is not on the issuer's origin. The same event, the same
 * two fields, as `auditBlockedOutbound`, which also throws a `BlockedHostException` this caller does not want.
 */
internal fun auditOffOrigin(uri: URI?) = audit("outbound.blocked", "scheme" to uri?.scheme, "host" to uri?.host)

/** RFC 6749 section 2.3.1: form-encode each credential before joining them for HTTP Basic. */
internal fun clientSecretBasic(clientId: String, clientSecret: String): String = Credentials.basic(
    URLEncoder.encode(clientId, Charsets.UTF_8),
    URLEncoder.encode(clientSecret, Charsets.UTF_8),
)
