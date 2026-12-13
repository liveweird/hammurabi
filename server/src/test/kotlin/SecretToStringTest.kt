package ch.nokillswit

import ch.nokillswit.auth.IssuedToken
import ch.nokillswit.auth.LoginRequest
import ch.nokillswit.auth.LoginResponse
import ch.nokillswit.auth.LogoutRequest
import ch.nokillswit.auth.MfaChallengeResponse
import ch.nokillswit.auth.MfaChallenges
import ch.nokillswit.auth.MfaVerifyRequest
import ch.nokillswit.auth.PasswordResetConfirmRequest
import ch.nokillswit.auth.RefreshRequest
import ch.nokillswit.auth.sso.SsoConfig
import ch.nokillswit.auth.sso.SsoExchangeRequest
import ch.nokillswit.auth.sso.SsoHttpResponse
import ch.nokillswit.users.User
import ch.nokillswit.users.UserCreateRequest
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.PasswordUpdateRequest
import ch.nokillswit.infra.maskedSecret
import ch.nokillswit.infra.outbound.Origin
import ch.nokillswit.infra.outbound.SelfManagedHosts
import ch.nokillswit.plugins.JwtConfig
import ch.nokillswit.toadie.EvidenceHosts
import ch.nokillswit.toadie.ToadieConfig
import ch.nokillswit.toadie.ToadieConnection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Checkup 3, D7-5: every data class that carries a password, token, hash, MFA code or signing key renders it
 * as `***` in `toString()`, so a templated request/response/config object can never put a secret into a log
 * line. The secrets below are distinctive markers; each object's rendering must contain none of them but must
 * still contain its non-secret fields (the override is not just an empty string).
 */
class SecretToStringTest {
    private val secret = "S3CR3T-MARKER-9f2c"

    private fun assertMasked(rendered: String, keeps: String) {
        assertFalse(secret in rendered, "the secret leaked into: $rendered")
        assertTrue("***" in rendered, "a present secret must render as ***: $rendered")
        assertTrue(keeps in rendered, "the non-secret fields must stay visible: $rendered")
    }

    @Test
    fun `maskedSecret hides a value and keeps only its presence`() {
        assertEquals("***", maskedSecret(secret))
        assertEquals("***", maskedSecret(""))
        assertEquals("null", maskedSecret(null))
    }

    @Test
    fun `auth request and response shapes mask their credentials`() {
        assertMasked(LoginRequest("a@b.c", secret).toString(), "a@b.c")
        assertMasked(MfaVerifyRequest(secret, secret).toString(), "MfaVerifyRequest")
        assertMasked(RefreshRequest(secret).toString(), "RefreshRequest")
        assertMasked(PasswordResetConfirmRequest(secret, secret).toString(), "PasswordResetConfirmRequest")
        assertMasked(LogoutRequest(secret).toString(), "LogoutRequest")
        assertEquals("LogoutRequest(refreshToken=null)", LogoutRequest().toString())
        assertMasked(MfaChallengeResponse(challengeId = secret, expiresAt = 42).toString(), "expiresAt=42")
        val login = LoginResponse(
            token = secret,
            expiresAt = 1,
            refreshToken = secret,
            refreshExpiresAt = 2,
            userId = 7u,
            roles = listOf(UserRole.ADMIN),
            disabledFeatures = emptyList(),
            language = "pl",
            sessionExpiresAt = 99,
        )
        assertMasked(login.toString(), "userId=7")
        assertMasked(login.toString(), "sessionExpiresAt=99")
        assertFalse(secret in login.toString())
        assertMasked(IssuedToken(secret, expiresAt = 9).toString(), "expiresAt=9")
    }

    @Test
    fun `an issued MFA challenge masks its code and id`() {
        val issued = MfaChallenges(ttlMillis = 60_000, maxAttempts = 3).issue(userId = 1u, email = "a@example.test", credentialRevision = 0)
        val rendered = issued.toString()
        assertFalse(issued.code in rendered, "the MFA code leaked into: $rendered")
        assertFalse(issued.challengeId in rendered, "the challenge id leaked into: $rendered")
        assertTrue("expiresAt=${issued.expiresAt}" in rendered)
    }

    @Test
    fun `user shapes mask passwords and the password hash`() {
        val user = User(name = "Ann", email = "ann@example.test", passwordHash = secret)
        assertMasked(user.toString(), "ann@example.test")
        assertMasked(UserCreateRequest("Ann", "ann@example.test", secret).toString(), "ann@example.test")
        val update = PasswordUpdateRequest(password = secret, currentPassword = secret).toString()
        assertMasked(update, "PasswordUpdateRequest")
        assertEquals("PasswordUpdateRequest(password=***, currentPassword=null)", PasswordUpdateRequest(secret).toString())
    }

    @Test
    fun `configuration shapes mask their secrets`() {
        val jwt = JwtConfig(secret, "issuer-x", "aud-x", "realm-x", 900, 86_400)
        assertMasked(jwt.toString(), "issuer-x")
        assertTrue("ssoSessionMaxMillis=43200000" in jwt.toString(), jwt.toString())
        val origin = Origin("https", "toadie.example.com", 443)
        val connection = ToadieConnection("https://toadie.example.com", origin, secret, SelfManagedHosts.NONE)
        assertMasked(connection.toString(), "toadie.example.com")
        val config = ToadieConfig(connection, 21_600, outboxEnabled = true, outboxIntervalSeconds = 15)
        assertMasked(config.toString(), "resyncIntervalSeconds=21600")
        assertEquals("null", ToadieConfig(null, 21_600, true, 15).toString().substringAfter("connection=").substringBefore(","))
        // The link settings are not secrets: they stay visible while the key stays masked.
        val linking = ToadieConfig(
            connection, 21_600, outboxEnabled = true, outboxIntervalSeconds = 15, browserUrl = "https://browser.example.com",
            evidenceHosts = EvidenceHosts.parse("ci.example.com,*.example.org", "toadie.evidenceHosts"),
        )
        assertMasked(linking.toString(), "browserUrl=https://browser.example.com")
        assertTrue("evidenceHosts=EvidenceHosts([ci.example.com, *.example.org])" in linking.toString(), linking.toString())
        // The Okta sign-in's client secret (`auth/sso/SsoConfig.kt`): masked, with the provider's host (not its URL) kept.
        val sso = SsoConfig("Okta", "https://idp.example.com/oauth2/default", "client-id-x", secret, "https://h.example.com/cb", false)
        assertMasked(sso.toString(), "issuerHost=idp.example.com")
        assertFalse("oauth2" in sso.toString() || "client-id-x" in sso.toString(), "neither the issuer's path nor the client id: $sso")
        assertEquals("SsoHttpResponse(status=200)", SsoHttpResponse(200, secret).toString())
        // The hand-off code in the exchange body is an identity assertion for 60 seconds.
        assertMasked(SsoExchangeRequest(secret).toString(), "SsoExchangeRequest")
    }
}
