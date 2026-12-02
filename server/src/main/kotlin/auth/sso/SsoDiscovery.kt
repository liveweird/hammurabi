package ch.nokillswit.auth.sso

import ch.nokillswit.infra.json.defaultMaxResponseNodes
import ch.nokillswit.infra.json.jsonCeilingBreach
import ch.nokillswit.infra.outbound.originOf
import java.net.URI
import java.net.URISyntaxException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

private const val DISCOVERY_TTL_MILLIS = 60 * 60 * 1000L

/** The identity provider could not be asked or answered something unusable; carries a constant sentence, never provider text. */
class SsoUpstreamException(message: String) : RuntimeException(message)

class SsoEndpoints(val authorizationEndpoint: String, val tokenEndpoint: String, val jwksUri: String)

/**
 * The provider's OIDC discovery document, cached an hour and served stale for up to a day while the provider is down
 * ([StaleServingCache]). The document is accepted only when its `issuer` is EXACTLY the configured one and every endpoint it names
 * is on the issuer's own origin (scheme, host and effective port) without credentials or a fragment: the token endpoint receives
 * the client secret, so an endpoint on any other host would hand the secret to it. [GuardedSsoHttp] refuses such a host again.
 */
class SsoDiscovery(
    private val config: SsoConfig,
    private val http: () -> SsoHttp,
    clock: () -> Long = System::currentTimeMillis,
) {
    private val cache = StaleServingCache(ttlMillis = DISCOVERY_TTL_MILLIS, clock = clock) { fetch() }

    suspend fun endpoints(): SsoEndpoints = cache.get()

    private suspend fun fetch(): SsoEndpoints {
        val response = http().getJson(config.discoveryUrl)
        if (response.status != 200) throw SsoUpstreamException("Discovery returned a non-success status")
        val document = parseObject(response.body) ?: throw SsoUpstreamException("Discovery document is invalid")
        if (document.string("issuer") != config.issuer) throw SsoUpstreamException("Discovery issuer mismatch")
        return SsoEndpoints(
            endpoint(document, "authorization_endpoint"),
            endpoint(document, "token_endpoint"),
            endpoint(document, "jwks_uri"),
        )
    }

    private fun endpoint(document: JsonObject, name: String): String {
        val value = document.string(name) ?: throw SsoUpstreamException("Discovery is missing $name")
        val uri = try {
            URI(value)
        } catch (_: URISyntaxException) {
            null
        }
        val onIssuerOrigin = uri != null && originOf(uri) == config.issuerOrigin && uri.rawUserInfo == null && uri.rawFragment == null
        if (!onIssuerOrigin) {
            auditOffOrigin(uri)
            throw SsoUpstreamException("Discovery $name is not on the configured issuer origin")
        }
        return value
    }
}

private val strictJson = Json {
    isLenient = false
    ignoreUnknownKeys = true
}

/** A provider answer as a JSON object, or null when it is oversized, over a structural ceiling (`jsonCeilingBreach`) or not an object. */
internal fun parseObject(body: String): JsonObject? {
    val bytes = body.toByteArray()
    val nodeLimit = defaultMaxResponseNodes(MAX_SSO_HTTP_BODY_BYTES.toLong())
    if (bytes.size > MAX_SSO_HTTP_BODY_BYTES || jsonCeilingBreach(bytes, nodeLimit) != null) return null
    return try {
        strictJson.parseToJsonElement(body).jsonObject
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}

internal fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
