package ch.nokillswit

import ch.nokillswit.auth.LoginResponse
import ch.nokillswit.auth.sso.LoginOptionsResponse
import ch.nokillswit.auth.sso.SsoExchangeRequest
import ch.nokillswit.plugins.RateLimits
import ch.nokillswit.users.Feature
import ch.nokillswit.users.UserRole
import com.auth0.jwt.JWT
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The Okta sign-in end to end against an in-process provider with a real RSA key (`FakeSsoProvider`): the real routes, flow, discovery,
 * verifier, stores and account match run; only the guarded transport is swapped (`SsoHttpKey`, read at the first request). The client
 * never follows redirects, so every `Location` and `Set-Cookie` is asserted as the browser would see it.
 */
class SsoProtocolTest {
    // --- off by default ---

    @Test
    fun `disabled sign-in advertises no provider and answers 404 on its three flow routes`() = testApplication {
        configureApp()
        startApplication()
        val http = createClient {
            followRedirects = false
            testClientDefaults()
        }
        val options = http.get("/api/v1/login/options")
        assertEquals(HttpStatusCode.OK, options.status)
        assertEquals("""{"sso":null}""", options.bodyAsText())
        options.assertNoStore()
        for (response in listOf(
            http.get("/api/v1/login/sso/start"),
            http.get("/api/v1/login/sso/callback?code=a&state=b"),
            http.post("/api/v1/login/sso/exchange") {
                contentType(ContentType.Application.Json)
                setBody(SsoExchangeRequest("a".repeat(43)))
            },
        )) {
            assertEquals(HttpStatusCode.NotFound, response.status)
            response.assertNoStore()
            response.setsNoCookie()
        }
    }

    // --- the start ---

    @Test
    fun `the start redirects to the provider with PKCE, state and nonce and sets a hardened, never-cached cookie`() = testApplication {
        val rig = ssoRig("sso.label" to "Company SSO")
        val options = rig.get("/api/v1/login/options")
        assertEquals("Company SSO", options.body<LoginOptionsResponse>().sso?.label)
        options.assertNoStore()

        val response = rig.get("/api/v1/login/sso/start")
        assertEquals(HttpStatusCode.Found, response.status)
        response.assertNoStore()
        val location = Url(assertNotNull(response.headers[HttpHeaders.Location]))
        assertEquals("/oauth2/default/authorize", location.encodedPath)
        val query = location.parameters
        assertEquals("code", query["response_type"])
        assertEquals(SSO_TEST_CLIENT_ID, query["client_id"])
        assertEquals("http://localhost$CALLBACK", query["redirect_uri"])
        assertEquals("openid email", query["scope"])
        assertEquals("S256", query["code_challenge_method"])
        assertEquals("43200", query["max_age"], "the default 12-hour session limit, in seconds, is asked of the provider")
        assertTrue(listOf("state", "nonce", "code_challenge").all { query[it]?.length == 43 }, "256 random bits, base64url: $query")
        val cookie = assertNotNull(response.headers.getAll(HttpHeaders.SetCookie)?.singleOrNull())
        assertTrue(cookie.startsWith("hammurabi_sso="), "the development name: $cookie")
        // Not the production name, not Secure over plain HTTP; the three that matter everywhere:
        assertFalse("Secure" in cookie || "__Host-" in cookie)
        for (attribute in listOf("HttpOnly", "SameSite=Lax", "Path=/", "Max-Age=600")) {
            assertTrue(attribute in cookie, "$attribute in $cookie")
        }
    }

    @Test
    fun `the start asks for the configured session limit as max_age`() = testApplication {
        val rig = ssoRig("sso.sessionMaxHours" to "1")
        assertEquals("3600", rig.start().maxAge)
    }

    @Test
    fun `an unreachable provider sends the start back to the login page without a cookie`() = testApplication {
        val rig = ssoRig()
        rig.provider.discoveryStatus = 503
        val failures = failureAudits {
            val response = rig.get("/api/v1/login/sso/start")
            assertEquals(HttpStatusCode.Found, response.status)
            assertEquals("/login#sso_error=failed", response.headers[HttpHeaders.Location])
            response.setsNoCookie()
            response.assertNoStore()
        }
        assertTrue(failures.single().hasKeyValue("reason", "idp_unavailable"))
    }

    // --- the whole sign-in ---

    @Test
    fun `a linked account signs in through the provider and gets the ordinary token pair in its own language`() = testApplication {
        val rig = ssoRig()
        val user = linkedSsoUser("sso-happy", language = "pl")
        val attempt = rig.start()
        val code = rig.grant(attempt, user)
        withAuditCapture { audit ->
            val callback = rig.callback(attempt, code)
            assertEquals(HttpStatusCode.Found, callback.status)
            callback.assertNoStore()
            val handoff = assertNotNull(callback.headers[HttpHeaders.Location]).substringAfter("/login/sso#code=")
            assertTrue(Regex("[A-Za-z0-9_-]{43}").matches(handoff), "the hand-off is 43 base64url characters: $handoff")
            // The provider was asked as the client: basic credentials, the redirect URI, the PKCE verifier (checked by the fake).
            val token = rig.provider.tokenRequests.single()
            assertEquals(code, token.code)
            assertEquals(SSO_TEST_CLIENT_ID, token.clientId)
            assertEquals(SSO_TEST_CLIENT_SECRET, token.clientSecret)
            assertEquals("http://localhost$CALLBACK", token.redirectUri)
            assertTrue(audit.events.none { it.message == "login.sso_success" }, "nothing is signed in until the exchange")

            val beforeExchange = System.currentTimeMillis()
            val exchange = rig.exchange(handoff, attempt.cookie)
            val afterExchange = System.currentTimeMillis()
            assertEquals(HttpStatusCode.OK, exchange.status)
            exchange.assertNoStore()
            exchange.clearsCookie()
            val session = exchange.body<LoginResponse>()
            assertEquals(user.id, session.userId)
            assertEquals(emptyList(), session.roles)
            assertEquals("pl", session.language, "the language comes from the account")
            assertTrue(audit.events.single { it.message == "login.sso_success" }.hasKeyValue("userId", user.id.toLong()))

            // The Okta sign-in marks both tokens with its time (the session's absolute lifetime starts here); refresh keeps it.
            val signedInAt = JWT.decode(session.token).getClaim("ssoAt").asLong()
            assertNotNull(signedInAt)
            assertTrue(signedInAt in beforeExchange..afterExchange, "the sign-in time is the exchange's own: $signedInAt")
            val limit = signedInAt + 12 * 3_600_000L
            assertTrue(session.expiresAt <= limit, "the access token ends within the 12-hour limit")
            assertTrue(session.refreshExpiresAt <= limit, "and so does the refresh token")
            assertEquals(signedInAt, JWT.decode(session.refreshToken).getClaim("ssoAt").asLong())
            // The response says when the session ends (for the SPA's warning): the sign-in plus the limit, and neither token outlasts it.
            assertEquals(limit, session.sessionExpiresAt)
            assertTrue(maxOf(session.expiresAt, session.refreshExpiresAt) <= assertNotNull(session.sessionExpiresAt))

            // It is the ordinary pair: the bearer works, and the refresh token rotates like any other.
            val bearer = createClient { testClientDefaults() }.get("/api/v1/users/directory?q=${user.email.take(10)}") {
                header(HttpHeaders.Authorization, "Bearer ${session.token}")
            }
            assertEquals(HttpStatusCode.OK, bearer.status)
            val refreshed = jsonClient().post("/api/v1/refresh") {
                contentType(ContentType.Application.Json)
                setBody(ch.nokillswit.auth.RefreshRequest(session.refreshToken))
            }
            assertEquals(HttpStatusCode.OK, refreshed.status)
            val renewed = refreshed.body<LoginResponse>()
            assertEquals(signedInAt, JWT.decode(renewed.token).getClaim("ssoAt").asLong())
            assertEquals(signedInAt, JWT.decode(renewed.refreshToken).getClaim("ssoAt").asLong())
            assertEquals(limit, renewed.sessionExpiresAt, "a refresh repeats the same end")

            // Single use: the same code, with the right cookie, is the uniform 401.
            assertEquals(HttpStatusCode.Unauthorized, rig.exchange(handoff, attempt.cookie).status)
            // And the same callback again is a replayed state: it is refused, and it does not take the browser's cookie away.
            val replay = rig.callback(attempt, rig.grant(attempt, user))
            assertEquals("/login#sso_error=failed", replay.headers[HttpHeaders.Location])
            replay.setsNoCookie()
            assertTrue(audit.events.any { it.message == "login.sso_failure" && it.hasKeyValue("reason", "state_replayed") })
        }
    }

    @Test
    fun `the password lockout is neither consulted nor counted nor cleared by the Okta sign-in`() = testApplication {
        val rig = ssoRig()
        val user = linkedSsoUser("sso-lockout")
        val passwords = jsonClient()
        suspend fun wrongPassword() =
            passwords.postJson("/api/v1/login", ch.nokillswit.auth.LoginRequest(user.email, "wrong-password")).status

        // Four wrong passwords (the threshold is five): an Okta sign-in in between clears nothing, so the fifth failure still locks.
        repeat(4) { assertEquals(HttpStatusCode.Unauthorized, wrongPassword()) }
        val (attempt, handoff) = rig.handoff(user)
        assertEquals(HttpStatusCode.OK, rig.exchange(handoff, attempt.cookie).status)
        assertEquals(HttpStatusCode.Unauthorized, wrongPassword(), "the fifth failure locks the account")
        assertEquals(HttpStatusCode.TooManyRequests, wrongPassword(), "locked")

        // A locked account still signs in through Okta (the provider authenticated the user), and that counts nothing either.
        val (second, secondHandoff) = rig.handoff(user)
        assertEquals(HttpStatusCode.OK, rig.exchange(secondHandoff, second.cookie).status)
    }

    // --- the callback's refusals ---

    @Test
    fun `a provider answer that does not verify sends the browser back with the right error and no hand-off`() = testApplication {
        val rig = ssoRig()
        val user = linkedSsoUser("sso-modes")
        val expected = mapOf(
            FakeTokenMode.WRONG_ISSUER to ("failed" to "id_token_invalid"),
            FakeTokenMode.WRONG_AUDIENCE to ("failed" to "id_token_invalid"),
            FakeTokenMode.WRONG_NONCE to ("failed" to "id_token_invalid"),
            FakeTokenMode.EMAIL_UNVERIFIED to ("not_allowed" to "email_unverified"),
            // A provider that omits `auth_time` or ignores `max_age` is a failed sign-in, not the person's to fix at the provider.
            FakeTokenMode.AUTH_TIME_MISSING to ("failed" to "auth_time_missing"),
            FakeTokenMode.AUTH_TIME_STALE to ("failed" to "auth_time_too_old"),
            FakeTokenMode.TOKEN_REFUSED to ("failed" to "token_exchange_failed"),
            FakeTokenMode.ID_TOKEN_MISSING to ("failed" to "token_exchange_failed"),
            FakeTokenMode.TRANSPORT_FAILURE to ("failed" to "idp_unavailable"),
            FakeTokenMode.INTERNAL_FAILURE to ("failed" to "internal_error"),
        )
        // These refusals name no account, so a reason is written once a minute: the first mode to hit it writes the line.
        val written = mutableSetOf<String>()
        for ((mode, outcome) in expected) {
            val attempt = rig.start()
            val failures = failureAudits {
                val response = rig.callback(attempt, rig.grant(attempt, user, mode))
                assertEquals(HttpStatusCode.Found, response.status, "$mode")
                assertEquals("/login#sso_error=${outcome.first}", response.headers[HttpHeaders.Location], "$mode")
                response.clearsCookie()
                response.assertNoStore()
            }
            if (written.add(outcome.second)) {
                assertTrue(failures.single().hasKeyValue("reason", outcome.second), "$mode: ${failures.map { it.keyValuePairs }}")
                if (mode == FakeTokenMode.TRANSPORT_FAILURE) assertTrue(failures.single().hasKeyValue("host", "idp.test"))
            } else {
                assertEquals(emptyList(), failures, "$mode: the reason ${outcome.second} was already written this minute")
            }
        }
        // A token endpoint that is shown a wrong PKCE verifier refuses: the fake checks it against the start's challenge.
        val attempt = rig.start()
        val code = "code-bad-pkce"
        rig.provider.grants[code] = FakeGrant(attempt.nonce, "not-the-challenge", user.subject, user.email)
        assertEquals("/login#sso_error=failed", rig.callback(attempt, code).headers[HttpHeaders.Location])
    }

    @Test
    fun `a provider that keeps sending stale or missing auth_time writes one coalesced line per reason`() = testApplication {
        val rig = ssoRig()
        val user = linkedSsoUser("sso-auth-time-repeat")
        val modes = listOf(FakeTokenMode.AUTH_TIME_STALE to "auth_time_too_old", FakeTokenMode.AUTH_TIME_MISSING to "auth_time_missing")
        for ((mode, reason) in modes) {
            // Nameless refusals anyone can cause: ONE line for the three, the other two folded into `suppressed` of the next one.
            val lines = failureAudits {
                repeat(3) {
                    val attempt = rig.start()
                    val response = rig.callback(attempt, rig.grant(attempt, user, mode))
                    assertEquals("/login#sso_error=failed", response.headers[HttpHeaders.Location], "$mode")
                }
            }
            assertTrue(lines.single().hasKeyValue("reason", reason), "$mode: ${lines.map { it.keyValuePairs }}")
            assertTrue(lines.single().hasKeyValue("suppressed", 0L), "$mode")
        }
    }

    @Test
    fun `the subject and the verified email must both match an active, eligible account`() = testApplication {
        val rig = ssoRig()
        val user = linkedSsoUser("sso-match")
        // [holder] is the account the audit line must name: the ACTIVE account holding the issuer and subject, if any (the browser is told
        // nothing of it), together with a keyed digest of the subject that never contains the subject.
        suspend fun refused(label: String, holder: UInt? = null, grant: (Attempt) -> String) {
            val attempt = rig.start()
            val issued = withAuditCapture { audit ->
                val response = rig.callback(attempt, grant(attempt))
                assertEquals("/login#sso_error=not_allowed", response.headers[HttpHeaders.Location], label)
                assertFalse("code=" in response.headers[HttpHeaders.Location].orEmpty(), "$label: no hand-off")
                assertTrue(audit.events.none { it.message == "login.sso_handoff_issued" }, "$label: nothing issued")
                audit.events.filter { it.message == "login.sso_failure" }
            }
            // A refusal that names an account is written in full; a nameless one is coalesced (one line a minute per reason, the first of
            // this test's nameless refusals), so a later nameless one writes none.
            if (holder != null) assertEquals(1, issued.size, label) else assertTrue(issued.size <= 1, label)
            val line = issued.firstOrNull() ?: return
            assertTrue(line.hasKeyValue("reason", "not_linked"), label)
            assertEquals(holder?.toLong(), line.keyValuePairs.orEmpty().firstOrNull { it.key == "userId" }?.value, label)
            val digest = "${line.keyValuePairs.orEmpty().first { it.key == "subjectDigest" }.value}"
            assertTrue(Regex("[0-9a-f]{64}").matches(digest), label)
            assertTrue(line.keyValuePairs.orEmpty().none { user.subject in "${it.value}" }, "$label: never the subject text")
        }
        refused("another email", holder = user.id) { rig.grant(it, user, email = uniqueEmail("sso-other")) }
        refused("an unlinked subject") { rig.grant(it, user, subject = "00u-never-assigned") }
        refused("the subject's case") { rig.grant(it, user, subject = user.subject.uppercase()) }

        val mfa = linkedSsoUser("sso-mfa")
        TestUsers.service.setDisabledFeatures(mfa.id, emptySet())
        refused("an account with email MFA", holder = mfa.id) { rig.grant(it, mfa) }
        assertTrue(Feature.MFA !in assertNotNull(TestUsers.service.read(mfa.id)).disabledFeatures)

        val admin = linkedSsoUser("sso-admin")
        TestUsers.service.updateGuarded(admin.id, "Promoted", admin.email, UserRole.ADMIN)
        refused("an administrator", holder = admin.id) { rig.grant(it, admin) }

        val deleted = linkedSsoUser("sso-deleted")
        TestUsers.softDelete(deleted.id)
        refused("a deleted account") { rig.grant(it, deleted) }

        // The control: the untouched account still gets in (the matcher is not simply refusing everyone).
        val (attempt, handoff) = rig.handoff(user)
        assertEquals(HttpStatusCode.OK, rig.exchange(handoff, attempt.cookie).status)
    }

    @Test
    fun `the callback refuses a missing, forged or foreign attempt, a replayed state and a cancelled sign-in`() = testApplication {
        val rig = ssoRig()
        val user = linkedSsoUser("sso-attempt")
        val a = rig.start()
        val b = rig.start()
        val code = rig.grant(a, user)
        fun HttpResponse.assertSentTo(error: String) = assertEquals("/login#sso_error=$error", headers[HttpHeaders.Location])

        // No cookie, a forged one and a tampered one are all "expired" (start over), and the state is never burned.
        rig.callback(a, code, cookie = null).also { it.assertSentTo("expired"); it.clearsCookie() }
        rig.callback(a, code, cookie = "hammurabi_sso=garbage").assertSentTo("expired")
        val tampered = a.cookie.dropLast(1) + (if (a.cookie.last() == 'A') 'B' else 'A')
        rig.callback(a, code, cookie = tampered).assertSentTo("expired")
        // Another browser's attempt: its cookie against this state (or the reverse) is a state mismatch, and it clears nothing.
        rig.callback(a, code, cookie = b.cookie).also { it.assertSentTo("failed"); it.setsNoCookie() }
        rig.callback(b, code, cookie = a.cookie).also { it.assertSentTo("failed"); it.setsNoCookie() }
        // A missing or wrong state, with the right cookie.
        rig.get("/api/v1/login/sso/callback?code=$code", a.cookie).also { it.assertSentTo("failed"); it.setsNoCookie() }
        rig.get("/api/v1/login/sso/callback?code=$code&state=wrong", a.cookie).also { it.assertSentTo("failed"); it.setsNoCookie() }
        assertEquals(0, rig.provider.tokenRequests.size, "none of those reached the provider")

        // Cancelled and any other provider error, with the right cookie and state.
        rig.get("/api/v1/login/sso/callback?state=${a.state}&error=access_denied", a.cookie).also {
            it.assertSentTo("cancelled")
            it.clearsCookie()
        }
        rig.get("/api/v1/login/sso/callback?state=${a.state}&error=server_error", a.cookie).assertSentTo("failed")
        rig.get("/api/v1/login/sso/callback?state=${a.state}", a.cookie).assertSentTo("failed")

        // The untouched state still works once, and only once.
        assertTrue(assertNotNull(rig.callback(a, code).headers[HttpHeaders.Location]).startsWith("/login/sso#code="))
        rig.callback(a, rig.grant(a, user)).also { it.assertSentTo("failed"); it.setsNoCookie() }
        assertEquals(1, rig.provider.tokenRequests.size)
    }

    @Test
    fun `a repeated code, state or error is refused and an oversized code never reaches the provider`() = testApplication {
        val rig = ssoRig()
        val user = linkedSsoUser("sso-params")
        val attempt = rig.start()
        val code = rig.grant(attempt, user)
        // Anyone can send these, so the audit line is coalesced: ONE line for the three, the other two folded into `suppressed`.
        val repeated = failureAudits {
            for (query in listOf(
                "code=$code&code=$code&state=${attempt.state}",
                "code=$code&state=${attempt.state}&state=${attempt.state}",
                "state=${attempt.state}&error=access_denied&error=access_denied",
            )) {
                val response = rig.get("/api/v1/login/sso/callback?$query", attempt.cookie)
                assertEquals("/login#sso_error=failed", response.headers[HttpHeaders.Location], query)
                response.setsNoCookie()
            }
        }
        assertTrue(repeated.single().hasKeyValue("reason", "callback_parameter_repeated"))
        assertTrue(repeated.single().hasKeyValue("suppressed", 0L))
        assertEquals(0, rig.provider.tokenRequests.size, "a refused parameter never reaches the provider")

        // 4096 characters is the provider's problem; one more is ours, and it burns nothing.
        val oversized = failureAudits {
            val response = rig.get("/api/v1/login/sso/callback?code=${"c".repeat(4097)}&state=${attempt.state}", attempt.cookie)
            assertEquals("/login#sso_error=failed", response.headers[HttpHeaders.Location])
            response.clearsCookie()
        }
        assertTrue(oversized.single().hasKeyValue("reason", "authorization_code_invalid"))
        assertEquals(0, rig.provider.tokenRequests.size)
        val atBound = rig.get("/api/v1/login/sso/callback?code=${"c".repeat(4096)}&state=${attempt.state}", attempt.cookie)
        assertEquals("/login#sso_error=failed", atBound.headers[HttpHeaders.Location], "unknown to the provider, so refused there")
        assertEquals(1, rig.provider.tokenRequests.size, "4096 characters is sent on")
    }

    // --- the exchange ---

    @Test
    fun `the exchange is refused for a malformed code with 400 and for every unbound or unknown one with the same 401`() = testApplication {
        val rig = ssoRig()
        val user = linkedSsoUser("sso-exchange")
        val (attempt, handoff) = rig.handoff(user)
        val other = rig.start()

        for (code in listOf("", "short", "a".repeat(42), "a".repeat(44), "a".repeat(42) + "+", "a".repeat(42) + "=", "a".repeat(100))) {
            assertEquals(HttpStatusCode.BadRequest, rig.exchange(code, attempt.cookie).status, "'$code'")
        }
        assertEquals(
            HttpStatusCode.BadRequest,
            rig.http.post("/api/v1/login/sso/exchange") {
                contentType(ContentType.Application.Json)
                setBody("{}")
            }.status,
        )
        val tampered = attempt.cookie.dropLast(1) + (if (attempt.cookie.last() == 'A') 'B' else 'A')
        val failures = failureAudits {
            val cookies = listOf(
                "no cookie" to null,
                "a forged cookie" to "hammurabi_sso=x",
                "a tampered cookie" to tampered,
                "another browser" to other.cookie,
            )
            for ((label, cookie) in cookies) {
                val response = rig.exchange(handoff, cookie)
                assertEquals(HttpStatusCode.Unauthorized, response.status, label)
                assertTrue("Invalid or expired sign-in code" in response.bodyAsText(), label)
            }
            assertEquals(HttpStatusCode.Unauthorized, rig.exchange("z".repeat(43), attempt.cookie).status, "an unknown code")
        }
        // Five refusals anyone can cause, ONE coalesced line (the rest are counted in `suppressed` on the next one).
        assertEquals(1, failures.size)
        assertTrue(failures.single().hasKeyValue("reason", "handoff_invalid") && failures.single().hasKeyValue("suppressed", 0L))
        // None of that burned the code: the browser it is bound to still redeems it, once.
        assertEquals(HttpStatusCode.OK, rig.exchange(handoff, attempt.cookie).status)
        assertEquals(HttpStatusCode.Unauthorized, rig.exchange(handoff, attempt.cookie).status)
    }

    @Test
    fun `a hand-off ends when the account changes between the callback and the exchange`() = testApplication {
        val rig = ssoRig()
        class Change(val label: String, val apply: suspend (Linked) -> Unit)
        val changes = listOf(
            Change("the identity is removed") { TestUsers.service.clearSsoIdentity(it.id) },
            Change("the identity is moved") {
                TestUsers.service.clearSsoIdentity(it.id)
                TestUsers.service.assignSsoIdentity(it.id, ISSUER, "00u-moved-${it.id}")
            },
            Change("the password changes") {
                TestUsers.service.updatePassword(it.id, ch.nokillswit.infra.crypto.hashPassword("another-password", cost = 4))
            },
            Change("the account is promoted") { TestUsers.service.updateGuarded(it.id, "Promoted", it.email, UserRole.ADMIN) },
            Change("email MFA is turned on") { TestUsers.service.setDisabledFeatures(it.id, emptySet()) },
            Change("the email changes") { TestUsers.service.updateGuarded(it.id, "Test", uniqueEmail("sso-moved"), UserRole.USER) },
            Change("the account is deleted") { TestUsers.softDelete(it.id) },
        )
        for ((label, change) in changes.map { it.label to it.apply }) {
            val user = linkedSsoUser("sso-revision")
            val (attempt, handoff) = rig.handoff(user)
            change(user)
            val failures = failureAudits {
                assertEquals(HttpStatusCode.Unauthorized, rig.exchange(handoff, attempt.cookie).status, label)
                assertEquals(HttpStatusCode.Unauthorized, rig.exchange(handoff, attempt.cookie).status, "$label: and the code is gone")
            }
            assertTrue(failures.all { it.hasKeyValue("reason", "handoff_invalid") }, label)
            // The refusal of a CONSUMED hand-off names the account; the repeat (an unknown code now) is the coalesced, nameless one.
            assertEquals(1, failures.count { it.hasKeyValue("userId", user.id.toLong()) }, label)
        }
    }

    @Test
    fun `a request body over 16 KiB is a 413 on the exchange`() = testApplication {
        val rig = ssoRig()
        val response = rig.http.post("/api/v1/login/sso/exchange") {
            contentType(ContentType.Application.Json)
            setBody("""{"code":"${"x".repeat(20 * 1024)}"}""")
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
    }

    // --- production ---

    @Test
    fun `in production the attempt cookie is host-prefixed and Secure as well as HttpOnly and SameSite Lax`() = testApplication {
        withSeedRestored {
            val rig = ssoRig(
                "bootstrap.adminInitialPassword" to "rotated-${UUID.randomUUID()}",
                "jwt.secret" to strongJwtSecret(),
                "security.encryption.key" to strongEncryptionKey(),
                "mail.transport" to "disabled",
                "http.behindProxy" to "true",
                production = true,
                issuer = PRODUCTION_ISSUER,
            )
            with(RateLimits) { assertEquals(120, application.ssoLimit(), "production's per-IP bucket") }
            val response = rig.get("/api/v1/login/sso/start")
            assertEquals(HttpStatusCode.Found, response.status)
            val cookie = assertNotNull(response.headers.getAll(HttpHeaders.SetCookie)?.singleOrNull())
            assertTrue(cookie.startsWith("__Host-hammurabi_sso="), cookie)
            for (attribute in listOf("Secure", "HttpOnly", "SameSite=Lax", "Path=/", "Max-Age=600")) {
                assertTrue(attribute in cookie, "$attribute in $cookie")
            }
            assertFalse("Domain" in cookie, "a __Host- cookie has no Domain")
            assertTrue(response.headers[HttpHeaders.Location].orEmpty().startsWith(PRODUCTION_ISSUER), "to the production issuer")
        }
    }

    private companion object {
        const val ISSUER = SSO_TEST_ISSUER
        const val PRODUCTION_ISSUER = "https://idp.example.test/oauth2/default"
        const val CALLBACK = SSO_TEST_CALLBACK
    }
}
