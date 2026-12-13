package ch.nokillswit

import ch.nokillswit.auth.sso.IdTokenRejectedException
import ch.nokillswit.auth.sso.IdTokenVerifier
import ch.nokillswit.auth.sso.SsoConfig
import ch.nokillswit.auth.sso.SsoDiscovery
import ch.nokillswit.auth.sso.SsoHttp
import ch.nokillswit.auth.sso.SsoHttpResponse
import ch.nokillswit.auth.sso.SsoUpstreamException
import ch.nokillswit.auth.sso.parseObject
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * ID-token verification, the JWKS parse and discovery (`auth/sso/IdTokenVerifier.kt`, `SsoDiscovery.kt`), against a fake provider
 * and a moved clock. Ported from Adder's `SsoVerificationTest`; the discovery cases follow Hammurabi's rule that every endpoint is on
 * the issuer's own origin.
 */
class SsoVerificationTest {
    @Test
    fun `verified tokens return canonical identity and reject malformed security claims`() = runBlocking<Unit> {
        val rig = Rig()
        val verified = rig.verifier.verify(rig.token(email = "Ada@Example.TEST"), NONCE)
        assertEquals("subject-1", verified.subject)
        assertEquals("ada@example.test", verified.email)
        rig.http.close() // the default close of a provider client is a no-op (a fake owns nothing)
        // A matching `azp` is fine.
        assertEquals("subject-1", rig.verifier.verify(rig.token(azp = CLIENT_ID), NONCE).subject)

        assertInvalid(rig) { "x".repeat(8_193) }
        assertInvalid(rig) { "not-a-jwt" }
        assertInvalid(rig) { rig.token(kid = "") }
        assertInvalid(rig) { rig.token(algorithm = Algorithm.HMAC256("test-secret")) }
        assertInvalid(rig) { rig.token(audiences = arrayOf(CLIENT_ID, "another-client")) }
        assertInvalid(rig) { rig.token(audiences = arrayOf("another-client")) }
        assertInvalid(rig) { rig.token(azp = "another-client") }
        assertInvalid(rig) { rig.token(nonce = null) }
        assertInvalid(rig) { rig.token(nonce = "another-nonce") }
        assertInvalid(rig) { rig.token(subject = "") }
        assertInvalid(rig) { rig.token(subject = "s".repeat(256)) }
        assertInvalid(rig) { rig.token(subject = null) }
        assertInvalid(rig) { rig.token(email = null) }
        assertInvalid(rig) { rig.token(email = "not-an-email") }
        assertInvalid(rig) { rig.token(issuer = "$ISSUER/other") }
        assertInvalid(rig) { rig.token(expiresAt = NOW.minusSeconds(61)) }
        assertInvalid(rig) { rig.token(issuedAt = null) }
        // `exp` and `iat` are integral JSON numbers or the token is invalid: not a JSON null, not a string (even a numeric-looking one).
        for (claim in listOf("exp", "iat")) {
            val instant = NOW.plusSeconds(if (claim == "exp") 3_600 else -1).epochSecond.toString()
            assertInvalid(rig) { rig.token(rawTimeClaims = mapOf(claim to null)) }
            assertInvalid(rig) { rig.token(rawTimeClaims = mapOf(claim to instant)) }
            assertInvalid(rig) { rig.token(rawTimeClaims = mapOf(claim to "not-a-time")) }
        }
        assertInvalid(rig) { rig.token(keyPair = rsaKey()) }
        assertInvalid(rig) { rig.token(algorithm = Algorithm.none()) }
        assertInvalid(rig) { rig.token(kid = null) }
        assertInvalid(rig) { rig.token(notBefore = NOW.plusSeconds(3_600)) }
        assertInvalid(rig) { rig.token(issuedAt = NOW.plusSeconds(3_600)) }
        assertEquals("subject-1", rig.verifier.verify(rig.token(notBefore = NOW.plusSeconds(30)), NONCE).subject, "nbf inside the leeway")
        assertEquals("subject-1", rig.verifier.verify(rig.token(expiresAt = NOW.minusSeconds(30)), NONCE).subject, "60 s of leeway")

        val unverified = assertFailsWith<IdTokenRejectedException> {
            rig.verifier.verify(rig.token(emailVerified = false), NONCE)
        }
        assertEquals("email_unverified", unverified.reason)
        for (claim in listOf(null, "true", "yes")) {
            assertEquals("email_unverified", assertFailsWith<IdTokenRejectedException>("email_verified=$claim") {
                rig.verifier.verify(rig.token(emailVerified = claim), NONCE)
            }.reason, "only the JSON boolean true verifies an email")
        }
    }

    @Test
    fun `auth_time is required, integral, not from the future and at most max_age plus 60 seconds old`() = runBlocking<Unit> {
        val rig = Rig()
        assertEquals(MAX_AGE_SECONDS, rig.verifier.maxAgeSeconds, "the number asked of the provider is the number verified")
        suspend fun reasonOf(token: String) = assertFailsWith<IdTokenRejectedException> { rig.verifier.verify(token, NONCE) }.reason
        // The boundary: exactly the limit and 60 s of leeway passes, one second more is too old.
        assertEquals("subject-1", rig.verifier.verify(rig.token(authTime = NOW.minusSeconds(MAX_AGE_SECONDS + 60)), NONCE).subject)
        assertEquals("auth_time_too_old", reasonOf(rig.token(authTime = NOW.minusSeconds(MAX_AGE_SECONDS + 61))))
        assertEquals("subject-1", rig.verifier.verify(rig.token(authTime = NOW.minusSeconds(1)), NONCE).subject)
        // Absent, a JSON null and a string (even a numeric-looking one) are all "missing": only an integral number counts.
        assertEquals("auth_time_missing", reasonOf(rig.token(authTime = null)))
        assertEquals("auth_time_missing", reasonOf(rig.token(authTime = null, rawTimeClaims = mapOf("auth_time" to null))))
        val numericString = mapOf("auth_time" to NOW.epochSecond.toString())
        assertEquals("auth_time_missing", reasonOf(rig.token(authTime = null, rawTimeClaims = numericString)))
        assertEquals("auth_time_missing", reasonOf(rig.token(authTime = null, rawTimeClaims = mapOf("auth_time" to "not-a-time"))))
        // Only a whole JSON number is a time: a fractional one and a boolean are "missing"; a negative one is hopelessly old; a value
        // in MILLISECONDS (the classic unit mix-up) is in the far future, so the token is invalid, never silently young.
        fun raw(value: Any) = rig.token(authTime = null, rawValueClaims = mapOf("auth_time" to value))
        assertEquals("auth_time_missing", reasonOf(raw(NOW.epochSecond + 0.5)))
        assertEquals("auth_time_missing", reasonOf(raw(NOW.epochSecond.toDouble())), "a floating-point number is not integral")
        assertEquals("auth_time_missing", reasonOf(raw(true)))
        assertEquals("auth_time_missing", reasonOf(raw(false)))
        assertEquals("auth_time_too_old", reasonOf(raw(-1L)))
        assertEquals("auth_time_too_old", reasonOf(raw(0L)))
        assertEquals("id_token_invalid", reasonOf(raw(NOW.toEpochMilli())), "milliseconds are not seconds")
        assertEquals("subject-1", rig.verifier.verify(raw(NOW.epochSecond), NONCE).subject, "the control: the same claim as a whole number")
        // A future value: inside the 60 s leeway it passes, beyond it the token is simply invalid.
        assertEquals("subject-1", rig.verifier.verify(rig.token(authTime = NOW.plusSeconds(60)), NONCE).subject)
        assertEquals("id_token_invalid", reasonOf(rig.token(authTime = NOW.plusSeconds(61))))
        // The limit in force is the verifier's: a one-hour limit refuses what a twelve-hour one accepts.
        val short = Rig(maxAgeSeconds = 3_600)
        assertEquals("subject-1", short.verifier.verify(short.token(authTime = NOW.minusSeconds(3_660)), NONCE).subject)
        assertEquals(
            "auth_time_too_old",
            assertFailsWith<IdTokenRejectedException> {
                short.verifier.verify(short.token(authTime = NOW.minusSeconds(3_661)), NONCE)
            }.reason,
        )
    }

    @Test
    fun `JWKS parsing ignores unusable keys and keeps the first duplicate kid`() = runBlocking<Unit> {
        val modulus = encoded((rsaKey().public as RSAPublicKey).modulus)
        val poisoned = mapOf(
            "key-ec" to "{\"kid\":\"key-ec\",\"kty\":\"EC\",\"n\":\"x\",\"e\":\"x\"}",
            "key-enc" to "{\"kid\":\"key-enc\",\"kty\":\"RSA\",\"use\":\"enc\",\"n\":\"x\",\"e\":\"x\"}",
            "key-missing" to "{\"kid\":\"key-missing\",\"kty\":\"RSA\"}",
            "key-no-e" to "{\"kid\":\"key-no-e\",\"kty\":\"RSA\",\"n\":\"$modulus\"}",
            "key-b64" to "{\"kid\":\"key-b64\",\"kty\":\"RSA\",\"n\":\"%%%\",\"e\":\"AQAB\"}",
            "key-small" to "{\"kid\":\"key-small\",\"kty\":\"RSA\",\"n\":\"AQ\",\"e\":\"AQAB\"}",
            "key-spec" to "{\"kid\":\"key-spec\",\"kty\":\"RSA\",\"n\":\"$modulus\",\"e\":\"\"}",
        )
        val ignored = listOf("null", "{}", "{\"kty\":\"RSA\"}")
        val unusable = Rig(jwks = "{\"keys\":[${(ignored + poisoned.values).joinToString()}]}")
        poisoned.keys.forEach { kid -> assertInvalid(unusable) { unusable.token(kid = kid) } }
        // A document without a `keys` array is an empty key set, not an error.
        val empty = Rig(jwks = "{}")
        assertInvalid(empty) { empty.token() }

        val rig = Rig()
        rig.http.jwks = "{\"keys\":[${rig.jwk()},${poisoned.getValue("key-ec").replace("key-ec", KEY_ID)}]}"
        assertEquals("subject-1", rig.verifier.verify(rig.token(), NONCE).subject)
        // A duplicate kid keeps the first USABLE key: an unusable twin listed first must not shadow the signing key behind it,
        // and a second usable one never replaces the first.
        val shadowed = Rig()
        val unusableFirst = poisoned.getValue("key-enc").replace("key-enc", KEY_ID)
        shadowed.http.jwks = "{\"keys\":[$unusableFirst,${shadowed.jwk()}]}"
        assertEquals("subject-1", shadowed.verifier.verify(shadowed.token(), NONCE).subject)
        val twins = Rig()
        twins.http.jwks = "{\"keys\":[${twins.jwk()},${jwk(rsaKey())}]}"
        assertEquals("subject-1", twins.verifier.verify(twins.token(), NONCE).subject, "the first usable twin wins")

        val unknownKey = rsaKey()
        assertInvalid(rig) { rig.token(keyPair = unknownKey, kid = "unknown") }
        assertEquals(1, rig.http.jwksFetches, "an unknown kid inside the retry window reuses the cached key set")
    }

    @Test
    fun `a rotated key is fetched once the retry window has passed, and an outage keeps serving the last key set`() = runBlocking<Unit> {
        val clock = MovingClock(NOW)
        val rig = Rig(clock = clock)
        assertEquals("subject-1", rig.verifier.verify(rig.token(), NONCE).subject)
        val rotated = rsaKey()
        rig.http.jwks = "{\"keys\":[${jwk(rotated, "key-2")}]}"
        // Inside the 60 s spacing the unknown kid is refused without a fetch...
        assertInvalid(rig) { rig.token(keyPair = rotated, kid = "key-2") }
        assertEquals(1, rig.http.jwksFetches)
        // ...past it one refresh fetches the new set.
        clock.advanceSeconds(61)
        assertEquals("subject-1", rig.verifier.verify(rig.token(keyPair = rotated, kid = "key-2"), NONCE).subject)
        assertEquals(2, rig.http.jwksFetches)
        // The provider goes down: the last good set (key-2 only now) still verifies, and the failure never reaches the caller.
        rig.http.jwksStatus = 503
        clock.advanceSeconds(3_601 + 61)
        val later = rig.token(keyPair = rotated, kid = "key-2", expiresAt = NOW.plusSeconds(10_000))
        assertEquals("subject-1", rig.verifier.verify(later, NONCE).subject)
    }

    @Test
    fun `JWKS transport and document failures remain upstream failures`() = runBlocking<Unit> {
        listOf(
            SsoHttpResponse(503, "{}"),
            SsoHttpResponse(200, "not-json"),
            SsoHttpResponse(200, "[]"),
        ).forEach { response ->
            val rig = Rig(jwks = response.body, jwksStatus = response.status)
            assertFailsWith<SsoUpstreamException> { rig.verifier.verify(rig.token(), NONCE) }
        }
    }

    @Test
    fun `discovery accepts only the exact issuer and endpoints on the issuer's own origin`() = runBlocking<Unit> {
        val good = discoveryDocument()
        val rig = Rig(discovery = good)
        assertEquals("$ISSUER/token", rig.discovery.endpoints().tokenEndpoint)
        assertEquals("$ISSUER/token", rig.discovery.endpoints().tokenEndpoint)
        assertEquals(1, rig.http.discoveryFetches, "cached for the hour")
        assertEquals("$ISSUER/authorize", rig.discovery.endpoints().authorizationEndpoint)
        assertEquals("$ISSUER/keys", rig.discovery.endpoints().jwksUri)

        listOf(
            503 to good,
            200 to "not-json",
            200 to "[]",
            200 to discoveryDocument(issuer = "$ISSUER/other"),
            200 to discoveryDocument(issuer = "$ISSUER/"),
            200 to discoveryDocument(token = null),
            200 to discoveryDocument(token = "http://idp.test/token"),
            200 to discoveryDocument(token = "https://user:password@idp.test/token"),
            200 to discoveryDocument(token = "https://idp.test/token#fragment"),
            200 to discoveryDocument(token = "not-a-url"),
            // The token endpoint receives the client secret: another host, port or scheme is never accepted.
            200 to discoveryDocument(token = "https://other.test/token"),
            200 to discoveryDocument(token = "https://idp.test:8443/token"),
            200 to discoveryDocument(token = "https://idp.test.evil.test/token"),
            200 to discoveryDocument(authorization = "https://login.other.test/authorize"),
            200 to discoveryDocument(jwks = "https://keys.other.test/keys"),
            200 to discoveryDocument(jwks = "//idp.test/keys"),
        ).forEach { (status, document) ->
            val invalid = Rig(discovery = document, discoveryStatus = status)
            assertFailsWith<SsoUpstreamException>(document) { invalid.discovery.endpoints() }
        }
        // The host is case-insensitive and the default port is the issuer's own.
        val sameOrigin = Rig(discovery = discoveryDocument(token = "https://IDP.test:443/token"))
        assertEquals("https://IDP.test:443/token", sameOrigin.discovery.endpoints().tokenEndpoint)
    }

    @Test
    fun `an endpoint off the issuer's origin is audited outbound_blocked with scheme and host only`() = runBlocking<Unit> {
        withAuditCapture { audit ->
            val offending = discoveryDocument(token = "https://other.test:8443/token?secret=marker-secret#fragment")
            assertFailsWith<SsoUpstreamException> { Rig(discovery = offending).discovery.endpoints() }
            val event = assertNotNull(audit.events.singleOrNull { it.message == "outbound.blocked" })
            assertTrue(event.hasKeyValue("scheme", "https") && event.hasKeyValue("host", "other.test"))
            assertEquals(setOf("scheme", "host"), event.keyValuePairs.map { it.key }.toSet(), "scheme and host ONLY")
            assertFalse("marker-secret" in event.keyValuePairs.joinToString { "${it.key}=${it.value}" })
            // A document that is merely incomplete is not a blocked call.
            assertFailsWith<SsoUpstreamException> { Rig(discovery = discoveryDocument(token = null)).discovery.endpoints() }
            assertEquals(1, audit.events.count { it.message == "outbound.blocked" })
        }
    }

    @Test
    fun `discovery is fetched from the issuer without a doubled slash and the issuer is compared exactly`() = runBlocking<Unit> {
        val slashed = config(issuer = "$ISSUER/")
        assertEquals("$ISSUER/.well-known/openid-configuration", slashed.discoveryUrl)
        assertEquals("$ISSUER/.well-known/openid-configuration", config().discoveryUrl)
        val rig = Rig(config = slashed, discovery = discoveryDocument(issuer = "$ISSUER/"))
        rig.discovery.endpoints()
        val plain = Rig(config = slashed, discovery = discoveryDocument(issuer = ISSUER))
        assertFailsWith<SsoUpstreamException> { plain.discovery.endpoints() }
    }

    @Test
    fun `a development issuer on http takes endpoints on its own http origin`() = runBlocking<Unit> {
        val development = config(issuer = "http://idp.test/oauth2/default", development = true)
        val rig = Rig(
            config = development,
            discovery = discoveryDocument(
                issuer = development.issuer, authorization = "http://idp.test/authorize", token = "http://idp.test/token",
                jwks = "http://idp.test/keys",
            ),
        )
        assertEquals("http://idp.test/token", rig.discovery.endpoints().tokenEndpoint)
        // The same document naming https endpoints is refused: the scheme is part of the origin.
        val mixed = Rig(config = development, discovery = discoveryDocument(issuer = development.issuer))
        assertFailsWith<SsoUpstreamException> { mixed.discovery.endpoints() }
    }

    @Test
    fun `provider JSON is refused before parsing when oversized, too deep or too wide`() {
        assertNull(parseObject("x".repeat(1024 * 1024 + 1)))
        assertNull(parseObject("{\"a\":".repeat(513) + "0" + "}".repeat(513)))
        val tooManyNodes = buildString {
            append('{')
            repeat(70_000) { index ->
                if (index > 0) append(',')
                append("\"a").append(index).append("\":0")
            }
            append('}')
        }
        assertEquals(true, tooManyNodes.toByteArray().size < 1024 * 1024)
        assertNull(parseObject(tooManyNodes))
        assertNull(parseObject("[]"))
        assertNull(parseObject("{"))
        assertEquals(2, parseObject("{\"a\":1,\"unknown\":[1,2]}")?.size)
    }

    private suspend fun assertInvalid(rig: Rig, token: () -> String) {
        val rejected = assertFailsWith<IdTokenRejectedException> { rig.verifier.verify(token(), NONCE) }
        assertEquals("id_token_invalid", rejected.reason)
    }

    private class MovingClock(private var now: Instant) : Clock() {
        fun advanceSeconds(seconds: Long) {
            now = now.plusSeconds(seconds)
        }

        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
        override fun instant(): Instant = now
    }

    private class Rig(
        val config: SsoConfig = config(),
        discovery: String = discoveryDocument(),
        discoveryStatus: Int = 200,
        jwks: String? = null,
        jwksStatus: Int = 200,
        clock: Clock = Clock.fixed(NOW, ZoneOffset.UTC),
        maxAgeSeconds: Long = MAX_AGE_SECONDS,
    ) {
        val keyPair = rsaKey()
        val http = FakeHttp(discoveryStatus, discovery, jwksStatus, jwks ?: jwksDocument(keyPair))
        val discovery = SsoDiscovery(config, { http }) { clock.millis() }
        val verifier = IdTokenVerifier(config, this.discovery, { http }, maxAgeSeconds, clock)

        fun token(
            keyPair: KeyPair = this.keyPair,
            kid: String? = KEY_ID,
            algorithm: Algorithm = Algorithm.RSA256(keyPair.public as RSAPublicKey, keyPair.private as RSAPrivateKey),
            issuer: String = config.issuer,
            audiences: Array<String> = arrayOf(CLIENT_ID),
            subject: String? = "subject-1",
            email: String? = "ada@example.test",
            emailVerified: Any? = true,
            nonce: String? = NONCE,
            azp: String? = null,
            issuedAt: Instant? = NOW.minusSeconds(1),
            expiresAt: Instant = NOW.plusSeconds(3_600),
            /** When the person authenticated at the provider (`auth_time`); null leaves the claim out. */
            authTime: Instant? = NOW,
            notBefore: Instant? = null,
            /** Time claims forced to a non-numeric JSON value AFTER the proper ones: null is a JSON null, a String a JSON string. */
            rawTimeClaims: Map<String, String?> = emptyMap(),
            /** Claims forced to a JSON number or boolean (a Double is a fractional one) AFTER the proper ones. */
            rawValueClaims: Map<String, Any> = emptyMap(),
        ): String {
            val builder = JWT.create().withIssuer(issuer).withAudience(*audiences).withExpiresAt(Date.from(expiresAt))
            kid?.let(builder::withKeyId)
            notBefore?.let { builder.withNotBefore(Date.from(it)) }
            issuedAt?.let { builder.withIssuedAt(Date.from(it)) }
            subject?.let(builder::withSubject)
            email?.let { builder.withClaim("email", it) }
            when (emailVerified) {
                is Boolean -> builder.withClaim("email_verified", emailVerified)
                is String -> builder.withClaim("email_verified", emailVerified)
            }
            nonce?.let { builder.withClaim("nonce", it) }
            authTime?.let { builder.withClaim("auth_time", it.epochSecond) }
            azp?.let { builder.withClaim("azp", it) }
            rawTimeClaims.forEach { (name, raw) -> if (raw == null) builder.withNullClaim(name) else builder.withClaim(name, raw) }
            rawValueClaims.forEach { (name, raw) ->
                when (raw) {
                    is Boolean -> builder.withClaim(name, raw)
                    is Double -> builder.withClaim(name, raw)
                    is Long -> builder.withClaim(name, raw)
                    else -> error("unsupported raw claim ${raw.javaClass}")
                }
            }
            return builder.sign(algorithm)
        }

        fun jwk(): String = jwk(keyPair)
    }

    private class FakeHttp(
        private val discoveryStatus: Int,
        private val discovery: String,
        var jwksStatus: Int,
        var jwks: String,
    ) : SsoHttp {
        var discoveryFetches = 0
        var jwksFetches = 0

        override suspend fun getJson(url: String): SsoHttpResponse = when {
            url.endsWith("/.well-known/openid-configuration") -> {
                discoveryFetches++
                SsoHttpResponse(discoveryStatus, discovery)
            }
            url == "$ISSUER/keys" -> {
                jwksFetches++
                SsoHttpResponse(jwksStatus, jwks)
            }
            else -> error("Unexpected SSO GET $url")
        }

        override suspend fun postForm(
            url: String,
            fields: Map<String, String>,
            basicAuth: Pair<String, String>,
        ): SsoHttpResponse = error("Token exchange is outside this verifier test")
    }

    private companion object {
        const val ISSUER = "https://idp.test/oauth2/default"
        const val CLIENT_ID = "hammurabi-client"
        const val KEY_ID = "key-1"
        const val NONCE = "nonce-1"
        const val MAX_AGE_SECONDS = 43_200L
        val NOW: Instant = Instant.parse("2030-01-01T00:00:00Z")

        fun config(issuer: String = ISSUER, development: Boolean = false) = SsoConfig(
            label = "Okta",
            issuer = issuer,
            clientId = CLIENT_ID,
            clientSecret = "secret",
            redirectUri = "https://hammurabi.test/api/v1/login/sso/callback",
            development = development,
        )

        fun discoveryDocument(
            issuer: String = ISSUER,
            authorization: String? = "$ISSUER/authorize",
            token: String? = "$ISSUER/token",
            jwks: String? = "$ISSUER/keys",
        ): String = buildString {
            append("{\"issuer\":\"").append(issuer).append('"')
            authorization?.let { append(",\"authorization_endpoint\":\"").append(it).append('"') }
            token?.let { append(",\"token_endpoint\":\"").append(it).append('"') }
            jwks?.let { append(",\"jwks_uri\":\"").append(it).append('"') }
            append('}')
        }

        fun rsaKey(): KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

        fun jwksDocument(keyPair: KeyPair): String = "{\"keys\":[${jwk(keyPair)}]}"

        fun jwk(keyPair: KeyPair, kid: String = KEY_ID): String {
            val publicKey = keyPair.public as RSAPublicKey
            return """{
                "kty":"RSA","use":"sig","kid":"$kid",
                "n":"${encoded(publicKey.modulus)}","e":"${encoded(publicKey.publicExponent)}"
            }""".trimIndent()
        }

        fun encoded(number: BigInteger): String {
            val bytes = number.toByteArray().let { if (it.firstOrNull() == 0.toByte()) it.copyOfRange(1, it.size) else it }
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }
    }
}
