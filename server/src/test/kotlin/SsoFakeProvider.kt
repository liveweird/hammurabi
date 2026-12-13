package ch.nokillswit

import ch.nokillswit.auth.sso.SsoHttp
import ch.nokillswit.auth.sso.SsoHttpException
import ch.nokillswit.auth.sso.SsoHttpResponse
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.time.Instant
import java.util.Base64
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** What the fake provider's token endpoint does with one authorization code (the claims it then signs are the [FakeGrant]'s). */
internal enum class FakeTokenMode {
    VALID, WRONG_ISSUER, WRONG_AUDIENCE, WRONG_NONCE, EMAIL_UNVERIFIED,
    TOKEN_REFUSED, ID_TOKEN_MISSING, TRANSPORT_FAILURE, INTERNAL_FAILURE,
    /** A provider that omits `auth_time`, or ignores `max_age` and answers from a browser session authenticated 13 hours ago. */
    AUTH_TIME_MISSING, AUTH_TIME_STALE,
    /** The provider call fails with NOTHING sent (no slot freed): the token budget gives the call back. */
    NOT_SENT,
}

/** One authorization code the fake provider "issued": the attempt's nonce and PKCE challenge it must see again, and who it signs in. */
internal class FakeGrant(
    val nonce: String,
    val challenge: String,
    val subject: String,
    val email: String,
    val mode: FakeTokenMode = FakeTokenMode.VALID,
)

internal class FakeTokenRequest(val code: String, val clientId: String, val clientSecret: String, val redirectUri: String)

/**
 * An in-process identity provider standing in for the guarded client (`SsoHttpKey`, `SsoProtocolTest`): discovery, the JWKS of one
 * REAL 2048-bit RSA key and a token endpoint that signs genuine RS256 ID tokens, so the real verifier, flow and routes run end to end.
 * It enforces what a provider does: the client's basic credentials, the redirect URI and the PKCE verifier against the challenge the
 * authorization request carried. [grants] maps an authorization code to what it stands for.
 */
internal class FakeSsoProvider(
    val issuer: String,
    val clientId: String,
    private val clientSecret: String = SSO_TEST_CLIENT_SECRET,
) : SsoHttp {
    val grants = ConcurrentHashMap<String, FakeGrant>()
    val tokenRequests = CopyOnWriteArrayList<FakeTokenRequest>()

    /** Every ID token this provider signed: a log-hygiene test searches the logs for them. */
    val idTokens = CopyOnWriteArrayList<String>()
    var discoveryStatus = 200

    override suspend fun getJson(url: String): SsoHttpResponse = when (url) {
        "$issuer/.well-known/openid-configuration" -> SsoHttpResponse(
            discoveryStatus,
            """{"issuer":"$issuer","authorization_endpoint":"$issuer/authorize",""" +
                """"token_endpoint":"$issuer/token","jwks_uri":"$issuer/keys"}""",
        )
        "$issuer/keys" -> SsoHttpResponse(
            200,
            """{"keys":[{"kty":"RSA","use":"sig","kid":"test-key","n":"${encoded(publicKey.modulus)}",""" +
                """"e":"${encoded(publicKey.publicExponent)}"}]}""",
        )
        else -> error("Unexpected SSO GET: $url")
    }

    override suspend fun postForm(url: String, fields: Map<String, String>, basicAuth: Pair<String, String>): SsoHttpResponse {
        check(url == "$issuer/token") { "the token request went to $url" }
        val code = fields.getValue("code")
        if (grants[code]?.mode == FakeTokenMode.NOT_SENT) throw SsoHttpException("idp.test", sent = false)
        tokenRequests += FakeTokenRequest(code, basicAuth.first, basicAuth.second, fields.getValue("redirect_uri"))
        val grant = grants[code]
        val authentic = grant != null && basicAuth.first == clientId && basicAuth.second == clientSecret &&
            fields["grant_type"] == "authorization_code" &&
            pkce(fields.getValue("code_verifier")) == grant.challenge
        if (grant == null || !authentic) return SsoHttpResponse(400, """{"error":"invalid_grant"}""")
        return when (grant.mode) {
            FakeTokenMode.TOKEN_REFUSED -> SsoHttpResponse(401, "{}")
            FakeTokenMode.ID_TOKEN_MISSING -> SsoHttpResponse(200, "{}")
            FakeTokenMode.TRANSPORT_FAILURE -> throw SsoHttpException("idp.test")
            FakeTokenMode.INTERNAL_FAILURE -> error("unexpected provider failure")
            else -> idToken(grant).also { idTokens += it }.let { SsoHttpResponse(200, """{"id_token":"$it"}""") }
        }
    }

    private fun idToken(grant: FakeGrant): String {
        val now = Instant.now()
        val builder = JWT.create()
            .withKeyId("test-key")
            .withIssuer(if (grant.mode == FakeTokenMode.WRONG_ISSUER) "$issuer/wrong" else issuer)
            .withAudience(if (grant.mode == FakeTokenMode.WRONG_AUDIENCE) "another-client" else clientId)
            .withSubject(grant.subject)
            .withClaim("email", grant.email)
            .withClaim("email_verified", grant.mode != FakeTokenMode.EMAIL_UNVERIFIED)
            .withClaim("nonce", if (grant.mode == FakeTokenMode.WRONG_NONCE) "another-nonce" else grant.nonce)
            .withIssuedAt(Date.from(now.minusSeconds(1)))
            .withExpiresAt(Date.from(now.plusSeconds(60)))
        // `auth_time`: the person just authenticated, unless the mode is the provider's fault.
        when (grant.mode) {
            FakeTokenMode.AUTH_TIME_MISSING -> Unit
            FakeTokenMode.AUTH_TIME_STALE -> builder.withClaim("auth_time", now.minusSeconds(STALE_AUTH_SECONDS).epochSecond)
            else -> builder.withClaim("auth_time", now.epochSecond)
        }
        return builder.sign(Algorithm.RSA256(publicKey, privateKey))
    }

    private companion object {
        /** Older than the 12-hour default limit (and the one-hour one tests use) plus the 60 s leeway. */
        const val STALE_AUTH_SECONDS = 13L * 3600
        val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val publicKey = keyPair.public as RSAPublicKey
        val privateKey = keyPair.private as RSAPrivateKey

        fun encoded(number: BigInteger): String {
            val bytes = number.toByteArray().let { if (it.firstOrNull() == 0.toByte()) it.copyOfRange(1, it.size) else it }
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        fun pkce(verifier: String): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
    }
}

internal const val SSO_TEST_CLIENT_SECRET = "fake-provider-client-secret"
