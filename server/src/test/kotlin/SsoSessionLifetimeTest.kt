package ch.nokillswit

import ch.nokillswit.auth.LoginResponse
import ch.nokillswit.auth.RefreshRequest
import ch.nokillswit.auth.TokenBlocklistServiceKey
import ch.nokillswit.auth.issueAccessToken
import ch.nokillswit.auth.issueRefreshToken
import ch.nokillswit.infra.time.MILLIS_PER_HOUR
import ch.nokillswit.plugins.JwtConfig
import ch.nokillswit.users.UserRole
import com.auth0.jwt.JWT
import com.auth0.jwt.JWTCreator
import com.auth0.jwt.algorithms.Algorithm
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.util.Date
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val JWT_CONFIG = JwtConfig("secret", "http://0.0.0.0:8090/", "hammurabi-api", "hammurabi-api", 900, 3600)

/** The absolute lifetime of an Okta-started session (1.9.4): marked tokens, carried through refresh, refused past the limit. */
class SsoSessionLifetimeTest {
    private suspend fun seedLinked(): Triple<UInt, String, Long> {
        val linked = linkedSsoUser("sso-session")
        return Triple(linked.id, linked.email, TestUsers.service.read(linked.id)!!.credentialRevision)
    }

    private suspend fun HttpClient.refreshWith(token: String) = postJson("/api/v1/refresh", RefreshRequest(token))

    private fun ssoRefreshToken(id: UInt, email: String, revision: Long, signedInAt: Long) =
        JWT_CONFIG.issueRefreshToken(id, email, emptySet(), emptySet(), revision, signedInAt).token

    /** A signed refresh token in the shape of `auth/Tokens.kt`, built by hand so a test can write any marking (or none). */
    private fun handMade(id: UInt, email: String, revision: Long, mark: (JWTCreator.Builder) -> Unit): String = JWT.create()
        .withAudience("hammurabi-api")
        .withIssuer("http://0.0.0.0:8090/")
        .withExpiresAt(Date(System.currentTimeMillis() + 60_000))
        .withJWTId(UUID.randomUUID().toString())
        .withClaim("email", email)
        .withClaim("userId", id.toLong())
        .withClaim("typ", "refresh")
        .withClaim("credentialRevision", revision)
        .also(mark)
        .sign(Algorithm.HMAC256("secret"))

    @Test
    fun `refresh keeps the sign-in marking and time unchanged in both tokens, however often it runs`() = testApplication {
        usePostgresTestcontainer()
        val (id, email, revision) = seedLinked()
        val signedInAt = System.currentTimeMillis() - 2 * MILLIS_PER_HOUR
        val client = jsonClient()
        var refresh = ssoRefreshToken(id, email, revision, signedInAt)
        repeat(3) {
            val reply = client.refreshWith(refresh)
            assertEquals(HttpStatusCode.OK, reply.status)
            val pair = reply.body<LoginResponse>()
            assertEquals(signedInAt, JWT.decode(pair.token).getClaim("ssoAt").asLong(), "the access token carries the sign-in time")
            assertEquals(signedInAt, JWT.decode(pair.refreshToken).getClaim("ssoAt").asLong(), "so does the refresh token")
            assertEquals(signedInAt + 12 * MILLIS_PER_HOUR, pair.sessionExpiresAt, "and the reported end never moves")
            refresh = pair.refreshToken
        }
    }

    @Test
    fun `a replay inside the grace window is re-minted capped, with the same marking`() = testApplication {
        usePostgresTestcontainer()
        val (id, email, revision) = seedLinked()
        val limit = 12 * MILLIS_PER_HOUR
        val signedInAt = System.currentTimeMillis() - limit + 5 * 60_000
        val client = jsonClient()
        val presented = ssoRefreshToken(id, email, revision, signedInAt)
        assertEquals(HttpStatusCode.OK, client.refreshWith(presented).status)
        val again = client.refreshWith(presented)
        assertEquals(HttpStatusCode.OK, again.status, "the second use is the grace replay")
        val pair = again.body<LoginResponse>()
        assertEquals(signedInAt, JWT.decode(pair.refreshToken).getClaim("ssoAt").asLong())
        assertEquals(signedInAt + limit, pair.expiresAt)
        assertEquals(signedInAt + limit, pair.refreshExpiresAt)
        assertEquals(signedInAt + limit, pair.sessionExpiresAt, "the grace re-mint reports the same end")
    }

    @Test
    fun `refresh past the absolute lifetime is the ordinary audited 401 however fresh the token is`() = testApplication {
        usePostgresTestcontainer()
        val (id, email, revision) = seedLinked()
        val client = jsonClient()
        // The default is 12 hours: 11 still refreshes, 13 does not (the token itself was minted a moment ago).
        assertEquals(
            HttpStatusCode.OK,
            client.refreshWith(ssoRefreshToken(id, email, revision, System.currentTimeMillis() - 11 * MILLIS_PER_HOUR)).status,
        )
        withAuditCapture { audit ->
            // Hand-made: the server itself no longer mints a token that outlives the cap, so an expired SSO session's token
            // that is otherwise valid (a longer configured lifetime, a clock step) is built here.
            val expired = handMade(id, email, revision) { it.withClaim("ssoAt", System.currentTimeMillis() - 13 * MILLIS_PER_HOUR) }
            assertEquals(HttpStatusCode.Unauthorized, client.refreshWith(expired).status)
            val event = audit.events.single { it.message == "refresh.rejected" }
            assertTrue(event.hasKeyValue("reason", "sso_session_expired"))
            assertTrue(event.hasKeyValue("userId", id.toLong()))
        }
    }

    @Test
    fun `the lifetime is configurable, and the minted pair is capped at the limit it was minted under`() = testApplication {
        configureApp("sso.sessionMaxHours" to "1")
        startApplication()
        val (id, email, revision) = seedLinked()
        val client = jsonClient()
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.refreshWith(ssoRefreshToken(id, email, revision, System.currentTimeMillis() - 2 * MILLIS_PER_HOUR)).status,
        )
        // Five minutes of the one-hour session are left: both new tokens end there, not at the 12-hour default the test's own
        // minter knows, so a minter that read another limit would fail here.
        val signedInAt = System.currentTimeMillis() - MILLIS_PER_HOUR + 5 * 60_000
        val reply = client.refreshWith(ssoRefreshToken(id, email, revision, signedInAt))
        assertEquals(HttpStatusCode.OK, reply.status)
        val pair = reply.body<LoginResponse>()
        assertEquals(signedInAt + MILLIS_PER_HOUR, pair.expiresAt)
        assertEquals(signedInAt + MILLIS_PER_HOUR, pair.refreshExpiresAt)
        // The reported end follows the limit in force at the refresh (one hour here), not the 12-hour default.
        assertEquals(signedInAt + MILLIS_PER_HOUR, pair.sessionExpiresAt)
    }

    @Test
    fun `a refresh at the limit is refused`() = testApplication {
        // The limit is lowered to one hour and the sign-in is back-dated by exactly that hour: the token itself (minted under the
        // default 12 hours) is still valid, so only the limit can refuse it. The clock cannot be pinned to the millisecond, so
        // this pins "at or past", never "just before".
        configureApp("sso.sessionMaxHours" to "1")
        startApplication()
        val (id, email, revision) = seedLinked()
        val token = ssoRefreshToken(id, email, revision, System.currentTimeMillis() - MILLIS_PER_HOUR)
        assertEquals(HttpStatusCode.Unauthorized, jsonClient().refreshWith(token).status)
    }

    @Test
    fun `an expired Okta session does not burn the token it presented`() = testApplication {
        usePostgresTestcontainer()
        val (id, email, revision) = seedLinked()
        val client = jsonClient()
        val expired = handMade(id, email, revision) { it.withClaim("ssoAt", System.currentTimeMillis() - 13 * MILLIS_PER_HOUR) }
        val jti = JWT.decode(expired).id!!
        val blocklist = application.attributes[TokenBlocklistServiceKey]
        withAuditCapture { audit ->
            repeat(2) {
                assertEquals(HttpStatusCode.Unauthorized, client.refreshWith(expired).status)
            }
            // Both attempts are refused for the SAME reason: the first did not claim the token (which would make the second
            // `replayed` or `revoked`), and left no rotation record for a grace to answer from.
            val reasons = audit.events.filter { it.message == "refresh.rejected" }
            assertEquals(2, reasons.count { it.hasKeyValue("reason", "sso_session_expired") })
            assertEquals(2, reasons.size)
        }
        assertFalse(blocklist.isRevoked(jti), "the rejected token was not blocklisted")
        assertFalse(blocklist.wasRotated(jti), "and no rotation was remembered for it")
        assertFalse(blocklist.inReplayGrace(jti))
    }

    @Test
    fun `no token of an Okta session outlives its absolute lifetime, the access token included`() = testApplication {
        usePostgresTestcontainer()
        val (id, email, revision) = seedLinked()
        val limit = 12 * MILLIS_PER_HOUR
        // Five minutes of the session are left; the access token would naturally live 15 minutes, the refresh token longer.
        val signedInAt = System.currentTimeMillis() - limit + 5 * 60_000
        val pair = jsonClient().refreshWith(ssoRefreshToken(id, email, revision, signedInAt)).body<LoginResponse>()
        assertEquals(signedInAt + limit, pair.expiresAt, "the access token expires at the cap, not a lifetime later")
        assertEquals(signedInAt + limit, pair.refreshExpiresAt)
        // A fresh session keeps its natural lifetimes (the cap is far away).
        val fresh = JWT_CONFIG.issueAccessToken(id, email, emptySet(), emptySet(), revision, System.currentTimeMillis())
        assertTrue(fresh.expiresAt - System.currentTimeMillis() in 800_000..900_000, "natural 900 s lifetime: ${fresh.expiresAt}")
        // A password session is never capped.
        val plain = JWT_CONFIG.issueAccessToken(id, email, emptySet(), emptySet(), revision)
        assertTrue(plain.expiresAt - System.currentTimeMillis() in 800_000..900_000)
    }

    @Test
    fun `a password session carries no marking and never expires by this rule`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("sso-session-password")
        TestUsers.seed(email, "pw", role = UserRole.USER)
        val client = jsonClient()
        val session = client.login(email, "pw").body<LoginResponse>()
        assertTrue(JWT.decode(session.token).getClaim("ssoAt").isMissing)
        assertTrue(JWT.decode(session.refreshToken).getClaim("ssoAt").isMissing)
        assertNull(session.sessionExpiresAt, "a password session has no end of its own")
        val renewed = client.refreshWith(session.refreshToken).body<LoginResponse>()
        assertNull(renewed.sessionExpiresAt)
        assertTrue(JWT.decode(renewed.token).getClaim("ssoAt").isMissing)
        assertTrue(JWT.decode(renewed.refreshToken).getClaim("ssoAt").isMissing)
    }

    @Test
    fun `a marking that is not an integral time is malformed`() = testApplication {
        usePostgresTestcontainer()
        val (id, email, revision) = seedLinked()
        val client = jsonClient()
        withAuditCapture { audit ->
            val malformed = listOf(
                handMade(id, email, revision) { it.withClaim("ssoAt", "now") },
                handMade(id, email, revision) { it.withClaim("ssoAt", 1.5) },
                handMade(id, email, revision) { it.withClaim("ssoAt", -1L) },
                handMade(id, email, revision) { it.withNullClaim("ssoAt") },
                handMade(id, email, revision) { it.withClaim("ssoAt", true) },
                handMade(id, email, revision) { it.withArrayClaim("ssoAt", arrayOf(1L)) },
                // A number beyond Long (a double on the wire, 1.0E30) is not an integral time either.
                handMade(id, email, revision) { it.withClaim("ssoAt", 1.0e30) },
            )
            for (bad in malformed) {
                assertEquals(HttpStatusCode.Unauthorized, client.refreshWith(bad).status)
            }
            assertEquals(
                malformed.size,
                audit.events.count { it.message == "refresh.rejected" && it.hasKeyValue("reason", "malformed") },
            )
        }
    }

    @Test
    fun `tokens minted without a sign-in time differ from marked ones only by the claim`() {
        val plain = JWT_CONFIG.issueAccessToken(1u, "a@b.c", emptySet(), emptySet(), 0).token
        val marked = JWT_CONFIG.issueAccessToken(1u, "a@b.c", emptySet(), emptySet(), 0, 42L).token
        assertNull(JWT.decode(plain).getClaim("ssoAt").asLong())
        assertEquals(42L, JWT.decode(marked).getClaim("ssoAt").asLong())
        assertNotEquals(plain, marked)
    }
}
