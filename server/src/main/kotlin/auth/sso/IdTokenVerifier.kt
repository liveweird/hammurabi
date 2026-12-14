package ch.nokillswit.auth.sso

import ch.nokillswit.auth.strictLongClaim
import ch.nokillswit.infra.time.MILLIS_PER_SECOND
import ch.nokillswit.infra.validation.canonicalEmail
import ch.nokillswit.users.MAX_SSO_SUBJECT_LENGTH
import ch.nokillswit.users.validateEmail
import com.auth0.jwt.JWT
import com.auth0.jwt.JWTVerifier
import com.auth0.jwt.algorithms.Algorithm
import com.auth0.jwt.exceptions.JWTDecodeException
import com.auth0.jwt.exceptions.JWTVerificationException
import com.auth0.jwt.interfaces.DecodedJWT
import io.ktor.server.plugins.BadRequestException
import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.interfaces.RSAPublicKey
import java.security.spec.InvalidKeySpecException
import java.security.spec.RSAPublicKeySpec
import java.time.Clock
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** What a verified ID token vouches for: the provider's opaque, case-sensitive `sub` and the canonical, VERIFIED email. */
class VerifiedIdToken(val subject: String, val email: String)

/**
 * [reason] is a constant (`id_token_invalid`, `email_unverified`, `auth_time_missing`, `auth_time_too_old`), never token or provider
 * text: it reaches an audit line.
 */
class IdTokenRejectedException(val reason: String) : RuntimeException("ID token rejected: $reason")

private const val MIN_RSA_BITS = 2048
private const val JWKS_TTL_MILLIS = 60 * 60 * 1000L
private const val CLOCK_LEEWAY_SECONDS = 60L
private const val MAX_ID_TOKEN_LENGTH = 8192

/**
 * Verifies an ID token the way OIDC Core 3.1.3.7 asks, with the JWKS parsed by hand (never `jwks-rsa`: its fetch would bypass the
 * guarded client): RS256 only, a `kid` present in the provider's key set (an RSA signing key of at least 2048 bits), the exact
 * issuer and audience (no foreign audience, a matching `azp` when present), `sub`, `exp` and `iat` present and in time (60 s of
 * leeway), the attempt's nonce, and a canonical email with `email_verified` true: an unverified email is rejected with its own
 * reason so a sign-in can say so. The person's AUTHENTICATION at the provider must be recent too (1.9.5): `auth_time` is required, an
 * integral number of seconds that is neither in the future (beyond the leeway) nor older than [maxAgeSeconds] plus the leeway, the
 * very `max_age` the authorization request asked for. A provider that omits it, or ignores `max_age` and answers from an older
 * browser session, is refused (`auth_time_missing`, `auth_time_too_old`) rather than trusted.
 */
class IdTokenVerifier(
    private val config: SsoConfig,
    private val discovery: SsoDiscovery,
    private val http: () -> SsoHttp,
    /** The `max_age` the authorization request carries and the age of `auth_time` this verifier accepts (plus the leeway). */
    val maxAgeSeconds: Long,
    private val clock: Clock = Clock.systemUTC(),
) {
    private class Jwks(val keys: Map<String, RSAPublicKey?>)

    private val jwks = StaleServingCache(ttlMillis = JWKS_TTL_MILLIS, clock = clock::millis) { fetchJwks() }

    suspend fun verify(raw: String, expectedNonce: String): VerifiedIdToken {
        if (raw.length > MAX_ID_TOKEN_LENGTH) throw invalid()
        val decoded = try {
            JWT.decode(raw)
        } catch (_: JWTDecodeException) {
            throw invalid()
        }
        val kid = decoded.keyId
        if (decoded.algorithm != "RS256" || kid.isNullOrEmpty()) throw invalid()
        // `exp` and `iat` must be integral JSON numbers: the library's own claim coercion would take a JSON null as absent-but-present
        // and some string forms as a date, so the payload is read the way `/refresh` reads its numeric claims (`strictLongClaim`).
        if (decoded.strictLongClaim("exp") == null || decoded.strictLongClaim("iat") == null) throw invalid()
        val key = jwks.get { kid !in it.keys }.keys[kid] ?: throw invalid()
        val token = try {
            val verification = JWT.require(Algorithm.RSA256(key, null)).withIssuer(config.issuer)
                .withAudience(config.clientId).withClaimPresence("sub").withClaimPresence("exp")
                .withClaimPresence("iat").acceptLeeway(CLOCK_LEEWAY_SECONDS)
            (verification as JWTVerifier.BaseVerification).build(clock).verify(decoded)
        } catch (_: JWTVerificationException) {
            throw invalid()
        }
        return claims(token, expectedNonce)
    }

    private fun claims(token: DecodedJWT, expectedNonce: String): VerifiedIdToken {
        if (token.audience.any { it != config.clientId }) throw invalid()
        val azp = token.getClaim("azp")
        if (!azp.isMissing && !azp.isNull && azp.asString() != config.clientId) throw invalid()
        val nonce = token.getClaim("nonce").asString()
        if (nonce == null || !MessageDigest.isEqual(nonce.toByteArray(), expectedNonce.toByteArray())) throw invalid()
        checkAuthTime(token)
        val subject = token.subject?.takeIf { it.isNotEmpty() && it.length <= MAX_SSO_SUBJECT_LENGTH } ?: throw invalid()
        val email = token.getClaim("email").asString()?.let(::canonicalEmail) ?: throw invalid()
        try {
            validateEmail(email)
        } catch (_: BadRequestException) {
            throw invalid()
        }
        if (token.getClaim("email_verified").asBoolean() != true) throw IdTokenRejectedException("email_unverified")
        return VerifiedIdToken(subject, email)
    }

    /** `auth_time` (seconds): required, integral, not from the future and no older than `max_age` (60 s of leeway either way). */
    private fun checkAuthTime(token: DecodedJWT) {
        val authTime = token.strictLongClaim("auth_time") ?: throw IdTokenRejectedException("auth_time_missing")
        val ageSeconds = clock.millis() / MILLIS_PER_SECOND - authTime
        if (ageSeconds < -CLOCK_LEEWAY_SECONDS) throw invalid()
        if (ageSeconds > maxAgeSeconds + CLOCK_LEEWAY_SECONDS) throw IdTokenRejectedException("auth_time_too_old")
    }

    private suspend fun fetchJwks(): Jwks {
        val response = http().getJson(discovery.endpoints().jwksUri)
        if (response.status != 200) throw SsoUpstreamException("JWKS returned a non-success status")
        val document = parseObject(response.body) ?: throw SsoUpstreamException("JWKS document is invalid")
        val keys = LinkedHashMap<String, RSAPublicKey?>()
        (document["keys"] as? JsonArray).orEmpty().forEach { element ->
            val jwk = element as? JsonObject ?: return@forEach
            val kid = jwk.string("kid") ?: return@forEach
            // A duplicate `kid` keeps the first USABLE key, not the first listed: an unusable twin (an `enc` key, a short one) must not
            // shadow the signing key behind it.
            if (keys[kid] == null) keys[kid] = rsaKey(jwk)
        }
        return Jwks(keys)
    }

    private fun rsaKey(jwk: JsonObject): RSAPublicKey? {
        if (jwk.string("kty") != "RSA" || jwk.string("use")?.let { it != "sig" } == true) return null
        val modulus = jwk.string("n")?.let(::unsigned) ?: return null
        val exponent = jwk.string("e")?.let(::unsigned) ?: return null
        if (modulus.bitLength() < MIN_RSA_BITS) return null
        return try {
            KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(modulus, exponent)) as? RSAPublicKey
        } catch (_: InvalidKeySpecException) {
            null
        }
    }

    private fun unsigned(encoded: String): BigInteger? = try {
        BigInteger(1, Base64.getUrlDecoder().decode(encoded))
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun invalid() = IdTokenRejectedException("id_token_invalid")
}
