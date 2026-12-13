package ch.nokillswit

import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.users.Feature
import ch.nokillswit.users.MAX_SSO_ISSUER_LENGTH
import ch.nokillswit.users.MAX_SSO_SUBJECT_LENGTH
import ch.nokillswit.users.SsoAssignment
import ch.nokillswit.users.SsoInactiveReason
import ch.nokillswit.users.SsoIdentityResponse
import ch.nokillswit.users.SsoIdentityUpdateRequest
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserService.GuardedMutation
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The stored Okta identity (V29): at the service level the assignment, the partial unique index, the credential-revision bumps that end
 * a linked account's sessions and the callback/handoff reads; over HTTP (`GET`/`PUT`/`DELETE /users/{id}/sso`) the ADMIN guard before
 * the body, the typed conflicts, the audit lines and the body ceiling.
 */
class SsoIdentityTest {
    private val issuer = "https://example.okta.com/oauth2/default"

    private fun subject(label: String) = "$label-${UUID.randomUUID()}"

    private suspend fun regularUser(label: String): Pair<UInt, String> {
        val email = uniqueEmail(label)
        return TestUsers.seed(email = email, password = "pw-123456789", role = UserRole.USER) to email
    }

    @Test
    fun `an assigned identity resolves only with its verified local email and current revision`() = testApplication {
        usePostgresTestcontainer()
        val (id, email) = regularUser("sso-assigned")
        val sub = subject("00u-stable")
        val before = assertNotNull(TestUsers.service.read(id))
        assertNull(TestUsers.service.ssoIdentity(id)?.identity)

        assertEquals(SsoAssignment.ASSIGNED, TestUsers.service.assignSsoIdentity(id, issuer, sub))
        val assigned = assertNotNull(TestUsers.service.read(id))
        assertEquals(before.credentialRevision + 1, assigned.credentialRevision)
        assertEquals(issuer, assertNotNull(TestUsers.service.ssoIdentity(id)?.identity).issuer)
        assertEquals(sub, TestUsers.service.ssoIdentity(id)?.identity?.subject)
        assertEquals(id, TestUsers.service.findSsoUser(issuer, sub, email)?.first)
        assertEquals(id, TestUsers.service.findSsoUser(issuer, sub, email.uppercase())?.first, "the email is compared canonically")
        assertNull(TestUsers.service.findSsoUser(issuer, sub, uniqueEmail("wrong")), "another email")
        assertNull(TestUsers.service.findSsoUser(issuer, sub.uppercase(), email), "the subject is case-sensitive")
        assertNull(TestUsers.service.findSsoUser("$issuer/other", sub, email), "another issuer")
        assertNotNull(TestUsers.service.readSsoUser(id, assigned.credentialRevision, issuer))
        assertNull(TestUsers.service.readSsoUser(id, before.credentialRevision, issuer), "an older revision")
    }

    @Test
    fun `an account without an identity or a deleted one never resolves`() = testApplication {
        usePostgresTestcontainer()
        val (plain, _) = regularUser("sso-none")
        val plainUser = assertNotNull(TestUsers.service.read(plain))
        assertNull(TestUsers.service.readSsoUser(plain, plainUser.credentialRevision, issuer), "a revision match is not a link")
        assertNull(TestUsers.service.ssoIdentity(Int.MAX_VALUE.toUInt()), "no such account")
        assertEquals(SsoAssignment.NOT_FOUND, TestUsers.service.assignSsoIdentity(Int.MAX_VALUE.toUInt(), issuer, subject("missing")))
        assertFalse(TestUsers.service.clearSsoIdentity(Int.MAX_VALUE.toUInt()))

        val (gone, goneEmail) = regularUser("sso-gone")
        val sub = subject("gone")
        assertEquals(SsoAssignment.ASSIGNED, TestUsers.service.assignSsoIdentity(gone, issuer, sub))
        val revision = assertNotNull(TestUsers.service.read(gone)).credentialRevision
        TestUsers.softDelete(gone)
        assertNull(TestUsers.service.findSsoUser(issuer, sub, goneEmail))
        assertNull(TestUsers.service.readSsoUser(gone, revision, issuer))
        assertNull(TestUsers.service.ssoIdentity(gone))
        assertEquals(SsoAssignment.NOT_FOUND, TestUsers.service.assignSsoIdentity(gone, issuer, subject("late")))
        assertFalse(TestUsers.service.clearSsoIdentity(gone))
    }

    @Test
    fun `assignment is idempotent and a deleted account frees its identity`() = testApplication {
        usePostgresTestcontainer()
        val (first, _) = regularUser("sso-first")
        val (second, secondEmail) = regularUser("sso-second")
        val (third, _) = regularUser("sso-third")
        val sub = subject("reserved")

        assertEquals(SsoAssignment.ASSIGNED, TestUsers.service.assignSsoIdentity(first, issuer, sub))
        val revision = assertNotNull(TestUsers.service.read(first)).credentialRevision
        assertEquals(SsoAssignment.UNCHANGED, TestUsers.service.assignSsoIdentity(first, issuer, sub))
        assertEquals(revision, assertNotNull(TestUsers.service.read(first)).credentialRevision, "a repeat changes nothing")
        assertEquals(SsoAssignment.IDENTITY_CONFLICT, TestUsers.service.assignSsoIdentity(second, issuer, sub), "an active holder")

        TestUsers.softDelete(first)
        assertEquals(SsoAssignment.ASSIGNED, TestUsers.service.assignSsoIdentity(second, issuer, sub), "freed with the account")
        assertEquals(second, TestUsers.service.findSsoUser(issuer, sub, secondEmail)?.first, "the lookup finds the active holder only")
        assertEquals(SsoAssignment.IDENTITY_CONFLICT, TestUsers.service.assignSsoIdentity(third, issuer, sub))
    }

    @Test
    fun `deleting a linked account through the guarded delete frees the identity too`() = testApplication {
        usePostgresTestcontainer()
        val (first, _) = regularUser("sso-del-first")
        val (second, _) = regularUser("sso-del-second")
        val sub = subject("deleted")
        assertEquals(SsoAssignment.ASSIGNED, TestUsers.service.assignSsoIdentity(first, issuer, sub))

        assertEquals(GuardedMutation.DONE, TestUsers.service.deleteGuarded(first))
        assertEquals(SsoAssignment.ASSIGNED, TestUsers.service.assignSsoIdentity(second, issuer, sub))
    }

    @Test
    fun `an assignment that loses the race at the unique index is a conflict, any other failure is rethrown`() = testApplication {
        usePostgresTestcontainer()
        val (first, _) = regularUser("sso-race-a")
        val (second, _) = regularUser("sso-race-b")
        val sub = subject("raced")
        // The first holder's write is uncommitted, so the occupied check cannot see it: the second assignment reaches the index
        // and waits on it, and the commit then turns that wait into the unique violation.
        PostgresTestSupport.connect().use { raw ->
            raw.autoCommit = false
            try {
                raw.prepareStatement("UPDATE users SET sso_issuer = ?, sso_subject = ? WHERE id = ?").use { st ->
                    st.setString(1, issuer)
                    st.setString(2, sub)
                    st.setLong(3, first.toLong())
                    st.executeUpdate()
                }
                coroutineScope {
                    val loser = async { TestUsers.service.assignSsoIdentity(second, issuer, sub) }
                    awaitLockWait("users")
                    raw.commit()
                    assertEquals(SsoAssignment.IDENTITY_CONFLICT, loser.await())
                }
            } finally {
                raw.rollback() // a no-op after the commit; releases the row if an assertion failed first
            }
        }
        assertNull(TestUsers.service.ssoIdentity(second)?.identity)
        assertEquals(first, TestUsers.service.findSsoUser(issuer, sub, assertNotNull(TestUsers.service.read(first)).email)?.first)

        // A database failure that is not the index is the caller's: an issuer holding NUL passes the length rule,
        // and PostgreSQL refuses it.
        assertFails { TestUsers.service.assignSsoIdentity(second, "https://bad\u0000issuer", subject("nul")) }
        assertNull(TestUsers.service.ssoIdentity(second)?.identity)
    }

    @Test
    fun `an identity is validated before it reaches the database`() = testApplication {
        usePostgresTestcontainer()
        val (id, _) = regularUser("sso-validation")
        for (bad in listOf("", "has space", "tab\there", "naïve", "x".repeat(MAX_SSO_SUBJECT_LENGTH + 1))) {
            assertFailsWith<BadRequestException>(bad) { TestUsers.service.assignSsoIdentity(id, issuer, bad) }
        }
        assertFailsWith<IllegalArgumentException> { TestUsers.service.assignSsoIdentity(id, "", subject("x")) }
        assertFailsWith<IllegalArgumentException> {
            TestUsers.service.assignSsoIdentity(id, "x".repeat(MAX_SSO_ISSUER_LENGTH + 1), subject("x"))
        }
        assertNull(TestUsers.service.ssoIdentity(id)?.identity)
        val longest = "S".repeat(MAX_SSO_SUBJECT_LENGTH)
        val longestIssuer = "https://" + "h".repeat(MAX_SSO_ISSUER_LENGTH - "https://".length)
        assertEquals(SsoAssignment.ASSIGNED, TestUsers.service.assignSsoIdentity(id, longestIssuer, longest))
    }

    @Test
    fun `admins and email MFA accounts cannot be assigned and enabling either suspends an existing assignment`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = TestUsers.seed(email = uniqueEmail("sso-admin"), password = "pw-123456789")
            assertEquals(SsoAssignment.INELIGIBLE, TestUsers.service.assignSsoIdentity(admin, issuer, subject("admin")))
            TestUsers.softDelete(admin)

            val (id, email) = regularUser("sso-policy")
            val sub = subject("policy")
            assertEquals(SsoAssignment.ASSIGNED, TestUsers.service.assignSsoIdentity(id, issuer, sub))
            val linkedRevision = assertNotNull(TestUsers.service.read(id)).credentialRevision

            assertEquals(1, TestUsers.service.setDisabledFeatures(id, setOf(Feature.MFA)))
            assertEquals(linkedRevision, assertNotNull(TestUsers.service.read(id)).credentialRevision, "the same set is a no-op")

            assertEquals(1, TestUsers.service.setDisabledFeatures(id, emptySet()))
            assertEquals(SsoAssignment.INELIGIBLE, TestUsers.service.assignSsoIdentity(id, issuer, subject("again")))
            val mfaRevision = assertNotNull(TestUsers.service.read(id)).credentialRevision
            assertEquals(linkedRevision + 1, mfaRevision, "enabling MFA ends the account's sessions")
            assertNull(TestUsers.service.findSsoUser(issuer, sub, email), "an MFA account never signs in with SSO")
            assertNull(TestUsers.service.readSsoUser(id, mfaRevision, issuer))

            assertEquals(1, TestUsers.service.setDisabledFeatures(id, setOf(Feature.MFA)))
            assertEquals(mfaRevision, assertNotNull(TestUsers.service.read(id)).credentialRevision, "disabling MFA keeps the revision")
            assertEquals(0, TestUsers.service.setDisabledFeatures(Int.MAX_VALUE.toUInt(), emptySet()))
        }

    /** The ADMIN GET's verdict on the stored identity: why it cannot sign in now (empty = it can). */
    private suspend fun HttpClient.inactiveReasons(id: UInt): List<SsoInactiveReason> =
        assertNotNull(get("/api/v1/users/$id/sso").body<SsoIdentityResponse>().identity).inactiveReasons

    /**
     * The product decision (user, 2026-12-13): an identity on an account that became an admin or got email MFA is KEPT and shown as
     * INACTIVE with its reason; it works again, without a new assignment, once the account is eligible again. The GET's reasons and the
     * sign-in come from ONE rule (`UserRecords.ssoIneligibility`), so each stage asserts both.
     */
    @Test
    fun `a dormant identity is inactive with its reasons while the account is an admin or has MFA on and resumes when that ends`() =
        testApplication {
            configureApp(*enabled())
            startApplication()
            val reader = seededClient("sso-dormant-admin", role = UserRole.ADMIN)
            val (id, email) = regularUser("sso-dormant")
            val sub = subject("dormant")
            try {
                assertEquals(SsoAssignment.ASSIGNED, TestUsers.service.assignSsoIdentity(id, issuer, sub))
                suspend fun signsIn(): Boolean {
                    val revision = assertNotNull(TestUsers.service.read(id)).credentialRevision
                    val resolves = TestUsers.service.findSsoUser(issuer, sub, email)?.first == id
                    // The hand-off read agrees with the callback's match.
                    assertEquals(resolves, TestUsers.service.readSsoUser(id, revision, issuer) != null)
                    return resolves
                }
                assertTrue(signsIn(), "a regular account without MFA signs in")
                assertEquals(emptyList(), reader.inactiveReasons(id))

                // Promotion: refused. The identity stays stored (a suspension, not an erasure), and demotion makes it live again.
                assertEquals(GuardedMutation.DONE, TestUsers.service.updateGuarded(id, "Dormant", email, UserRole.ADMIN))
                assertFalse(signsIn(), "an admin never signs in with SSO")
                assertEquals(listOf(SsoInactiveReason.ADMIN), reader.inactiveReasons(id))
                assertEquals(sub, TestUsers.service.ssoIdentity(id)?.identity?.subject, "the identity is kept for an admin account")

                // Email MFA on top of the role: both reasons, in the wire order (ADMIN before EMAIL_MFA).
                assertEquals(1, TestUsers.service.setDisabledFeatures(id, emptySet()))
                assertFalse(signsIn())
                assertEquals(listOf(SsoInactiveReason.ADMIN, SsoInactiveReason.EMAIL_MFA), reader.inactiveReasons(id))

                assertEquals(GuardedMutation.DONE, TestUsers.service.updateGuarded(id, "Dormant", email, UserRole.USER))
                assertFalse(signsIn(), "demoted but MFA is still on")
                assertEquals(listOf(SsoInactiveReason.EMAIL_MFA), reader.inactiveReasons(id))
                assertEquals(sub, TestUsers.service.ssoIdentity(id)?.identity?.subject, "the identity is kept while MFA is on")

                assertEquals(1, TestUsers.service.setDisabledFeatures(id, setOf(Feature.MFA)))
                assertTrue(signsIn(), "switching MFA off resumes the old identity, with no new assignment")
                assertEquals(emptyList(), reader.inactiveReasons(id))
            } finally {
                TestUsers.softDelete(id)
            }
        }

    @Test
    fun `an identity stored under another issuer is inactive for the mismatch and does not sign in`() = testApplication {
        configureApp(*enabled())
        startApplication()
        val reader = seededClient("sso-mismatch-admin", role = UserRole.ADMIN)
        val (id, email) = regularUser("sso-mismatch")
        val sub = subject("mismatch")
        try {
            assertEquals(SsoAssignment.ASSIGNED, TestUsers.service.assignSsoIdentity(id, "$issuer/other", sub))
            val shown = assertNotNull(reader.get("/api/v1/users/$id/sso").body<SsoIdentityResponse>().identity)
            assertEquals("$issuer/other", shown.issuer)
            assertEquals(listOf(SsoInactiveReason.ISSUER_MISMATCH), shown.inactiveReasons)
            assertNull(TestUsers.service.findSsoUser(issuer, sub, email), "the callback matches on the configured issuer")
            val revision = assertNotNull(TestUsers.service.read(id)).credentialRevision
            assertNull(TestUsers.service.readSsoUser(id, revision, issuer), "the exchange compares the issuer too")
            // The same row IS a sign-in under the issuer it was stored for: the refusal is the mismatch alone.
            assertEquals(id, TestUsers.service.findSsoUser("$issuer/other", sub, email)?.first)
            assertNotNull(TestUsers.service.readSsoUser(id, revision, "$issuer/other"))
            // The deployment's reason comes first, then the account's.
            assertEquals(GuardedMutation.DONE, TestUsers.service.updateGuarded(id, "Mismatch", email, UserRole.ADMIN))
            assertEquals(listOf(SsoInactiveReason.ISSUER_MISMATCH, SsoInactiveReason.ADMIN), reader.inactiveReasons(id))
        } finally {
            TestUsers.softDelete(id)
        }
    }

    @Test
    fun `enabling MFA on an account without an identity leaves its revision`() = testApplication {
        usePostgresTestcontainer()
        val (id, _) = regularUser("sso-plain-mfa")
        val revision = assertNotNull(TestUsers.service.read(id)).credentialRevision
        assertEquals(1, TestUsers.service.setDisabledFeatures(id, emptySet()))
        assertEquals(revision, assertNotNull(TestUsers.service.read(id)).credentialRevision)
    }

    @Test
    fun `promoting or re-addressing a linked account ends its sessions and nothing else does`() = testApplication {
        usePostgresTestcontainer()
        val (id, email) = regularUser("sso-edit")
        val sub = subject("edit")
        val plain = TestUsers.seed(email = uniqueEmail("sso-edit-plain"), password = "pw-123456789", role = UserRole.USER)
        try {
            val plainRevision = assertNotNull(TestUsers.service.read(plain)).credentialRevision
            val promoted = TestUsers.service.updateGuarded(plain, "Renamed", uniqueEmail("sso-edit-moved"), UserRole.ADMIN)
            assertEquals(GuardedMutation.DONE, promoted)
            assertEquals(plainRevision, assertNotNull(TestUsers.service.read(plain)).credentialRevision, "no identity, no bump")

            assertEquals(SsoAssignment.ASSIGNED, TestUsers.service.assignSsoIdentity(id, issuer, sub))
            val linked = assertNotNull(TestUsers.service.read(id)).credentialRevision

            assertEquals(GuardedMutation.DONE, TestUsers.service.updateGuarded(id, "New name", email, UserRole.USER))
            assertEquals(linked, assertNotNull(TestUsers.service.read(id)).credentialRevision, "a name change keeps the sessions")
            assertEquals(GuardedMutation.DONE, TestUsers.service.updateGuarded(id, "New name", email.uppercase(), UserRole.USER))
            assertEquals(linked, assertNotNull(TestUsers.service.read(id)).credentialRevision, "the same canonical email keeps them")

            val moved = uniqueEmail("sso-edit-new")
            assertEquals(GuardedMutation.DONE, TestUsers.service.updateGuarded(id, "New name", moved, UserRole.USER))
            assertEquals(linked + 1, assertNotNull(TestUsers.service.read(id)).credentialRevision, "a new email ends them")
            assertNull(TestUsers.service.findSsoUser(issuer, sub, email), "the identity no longer matches the old email")
            assertEquals(id, TestUsers.service.findSsoUser(issuer, sub, moved)?.first)

            assertEquals(GuardedMutation.DONE, TestUsers.service.updateGuarded(id, "New name", moved, UserRole.ADMIN))
            assertEquals(linked + 2, assertNotNull(TestUsers.service.read(id)).credentialRevision, "a promotion ends them")
            assertNull(TestUsers.service.findSsoUser(issuer, sub, moved), "an admin never signs in with SSO")
            val nobody = TestUsers.service.updateGuarded(Int.MAX_VALUE.toUInt(), "Nobody", uniqueEmail("sso-none"), UserRole.USER)
            assertEquals(GuardedMutation.NOT_FOUND, nobody)
            assertEquals(GuardedMutation.NOT_FOUND, TestUsers.service.deleteGuarded(Int.MAX_VALUE.toUInt()))
        } finally {
            // Both end as ADMINs: leave no extra admin behind in the shared container.
            TestUsers.softDelete(plain)
            TestUsers.softDelete(id)
        }
    }

    @Test
    fun `unlink is idempotent and a changed unlink invalidates the account`() = testApplication {
        usePostgresTestcontainer()
        val (id, _) = regularUser("sso-unlink")
        assertFalse(TestUsers.service.clearSsoIdentity(id), "nothing to remove yet")
        assertEquals(SsoAssignment.ASSIGNED, TestUsers.service.assignSsoIdentity(id, issuer, subject("unlink")))
        val linkedRevision = assertNotNull(TestUsers.service.read(id)).credentialRevision

        assertTrue(TestUsers.service.clearSsoIdentity(id))
        assertEquals(linkedRevision + 1, assertNotNull(TestUsers.service.read(id)).credentialRevision)
        assertNull(TestUsers.service.ssoIdentity(id)?.identity)
        assertFalse(TestUsers.service.clearSsoIdentity(id))
        assertEquals(linkedRevision + 1, assertNotNull(TestUsers.service.read(id)).credentialRevision)
    }
    // --- the ADMIN routes ---

    private fun enabled(vararg overrides: Pair<String, String>) = arrayOf(
        "sso.enabled" to "true",
        "sso.issuer" to issuer,
        "sso.clientId" to "hammurabi-test",
        "sso.clientSecret" to "test-secret",
        "sso.redirectUri" to "http://localhost/api/v1/login/sso/callback",
        *overrides,
    )

    @Test
    fun `the ADMIN API assigns, reads and removes an identity, audits each real change and judges the guard before the id and the body`() =
        testApplication {
            configureApp(*enabled())
            startApplication()
            val admin = seededClient("sso-api-admin", role = UserRole.ADMIN)
            val (userId, userEmail) = regularUser("sso-api-user")
            val plain = authedClient(userEmail, "pw-123456789")
            val sub = subject("api-subject")
            withAuditCapture { audit ->
                // A non-admin is 403 before the id is read and before the body is decoded, whatever either is.
                assertEquals(HttpStatusCode.Forbidden, plain.get("/api/v1/users/$userId/sso").status)
                assertEquals(HttpStatusCode.Forbidden, plain.delete("/api/v1/users/$userId/sso").status)
                assertEquals(HttpStatusCode.Forbidden, plain.get("/api/v1/users/${Int.MAX_VALUE.toUInt()}/sso").status, "an unknown id too")
                val forbidden = plain.put("/api/v1/users/$userId/sso") {
                    contentType(ContentType.Application.Json)
                    setBody("not-json")
                }
                assertEquals(HttpStatusCode.Forbidden, forbidden.status)
                // No token at all is the uniform 401, again before the body.
                val anonymous = jsonClient().put("/api/v1/users/$userId/sso") {
                    contentType(ContentType.Application.Json)
                    setBody("not-json")
                }
                assertEquals(HttpStatusCode.Unauthorized, anonymous.status)

                assertNull(admin.get("/api/v1/users/$userId/sso").body<SsoIdentityResponse>().identity, "no identity yet")
                assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/users/$userId/sso", SsoIdentityUpdateRequest(sub)).status)
                val revision = assertNotNull(TestUsers.service.read(userId)).credentialRevision
                assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/users/$userId/sso", SsoIdentityUpdateRequest(sub)).status)
                val unchanged = assertNotNull(TestUsers.service.read(userId)).credentialRevision
                assertEquals(revision, unchanged, "the same identity changes nothing")
                val identity = assertNotNull(admin.get("/api/v1/users/$userId/sso").body<SsoIdentityResponse>().identity)
                assertEquals(issuer, identity.issuer)
                assertEquals(sub, identity.subject)
                assertEquals(emptyList(), identity.inactiveReasons, "an eligible account under the configured issuer is active")
                assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/users/$userId/sso").status)
                assertNull(admin.get("/api/v1/users/$userId/sso").body<SsoIdentityResponse>().identity)
                assertEquals(HttpStatusCode.NotFound, admin.delete("/api/v1/users/$userId/sso").status, "nothing left to remove")

                val assigned = audit.events.filter { it.message == "user.sso_assigned" }
                val unlinked = audit.events.filter { it.message == "user.sso_unlinked" }
                assertEquals(1, assigned.size, "the repeat audits nothing")
                assertEquals(1, unlinked.size, "the failed delete audits nothing")
                assertTrue(assigned.single().hasKeyValue("targetUserId", userId.toLong()))
                assertTrue(unlinked.single().hasKeyValue("targetUserId", userId.toLong()))
                val logged = audit.events.flatMap { event ->
                    listOf(event.formattedMessage) + event.keyValuePairs.orEmpty().map { it.value.toString() }
                }
                assertTrue(logged.none { sub in it }, "the subject is never logged")
                assertEquals(4, audit.events.count { it.message == "authz.denied" })
            }
        }

    @Test
    fun `assignment is unavailable while the sign-in is off, the typed 409, and unlinking stays open`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("sso-off-admin", role = UserRole.ADMIN)
        val (userId, userEmail) = regularUser("sso-off-user")
        assertEquals(SsoAssignment.ASSIGNED, TestUsers.service.assignSsoIdentity(userId, issuer, subject("off")))

        try {
            val disabled = admin.putJson("/api/v1/users/$userId/sso", SsoIdentityUpdateRequest("replacement"))
            assertEquals(HttpStatusCode.Conflict, disabled.status)
            assertEquals("urn:hammurabi:problem:sso-disabled", disabled.body<ProblemDetail>().type)
            assertEquals(listOf(SsoInactiveReason.SSO_DISABLED), admin.inactiveReasons(userId), "reading stays open, says why")
            // The deployment's reason first, then the account's.
            assertEquals(GuardedMutation.DONE, TestUsers.service.updateGuarded(userId, "Off", userEmail, UserRole.ADMIN))
            assertEquals(listOf(SsoInactiveReason.SSO_DISABLED, SsoInactiveReason.ADMIN), admin.inactiveReasons(userId))
            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/users/$userId/sso").status)
        } finally {
            TestUsers.softDelete(userId) // it ended as an ADMIN: leave no extra admin in the shared container
        }
    }

    @Test
    fun `the ADMIN API reports a bad subject, a missing user, an ineligible account and a held identity precisely`() = testApplication {
        configureApp(*enabled())
        startApplication()
        val admin = seededClient("sso-policy-admin", role = UserRole.ADMIN)
        val unknown = Int.MAX_VALUE.toUInt()

        assertEquals(HttpStatusCode.NotFound, admin.get("/api/v1/users/$unknown/sso").status)
        for (bad in listOf("", "contains a space", "tab\there", "x".repeat(MAX_SSO_SUBJECT_LENGTH + 1), "caf\u00e9")) {
            assertEquals(HttpStatusCode.BadRequest, admin.putJson("/api/v1/users/$unknown/sso", SsoIdentityUpdateRequest(bad)).status, bad)
        }
        assertEquals(HttpStatusCode.BadRequest, admin.put("/api/v1/users/$unknown/sso") {
            contentType(ContentType.Application.Json)
            setBody("{}")
        }.status, "a body without a subject")
        val missing = admin.putJson("/api/v1/users/$unknown/sso", SsoIdentityUpdateRequest("missing-subject"))
        assertEquals(HttpStatusCode.NotFound, missing.status)
        assertEquals(
            HttpStatusCode.UnsupportedMediaType,
            admin.put("/api/v1/users/$unknown/sso") {
                contentType(ContentType.Text.Plain)
                setBody("{\"subject\":\"s\"}")
            }.status,
        )
        // The ceiling: far over 16 KiB, refused unread.
        assertEquals(
            HttpStatusCode.PayloadTooLarge,
            admin.put("/api/v1/users/$unknown/sso") {
                contentType(ContentType.Application.Json)
                setBody("""{"subject":"${"x".repeat(20 * 1024)}"}""")
            }.status,
        )

        val adminAccount = TestUsers.seed(uniqueEmail("sso-ineligible-admin"), "pw-123456789")
        val ineligible = admin.putJson("/api/v1/users/$adminAccount/sso", SsoIdentityUpdateRequest(subject("admin")))
        assertEquals(HttpStatusCode.Conflict, ineligible.status)
        assertEquals("urn:hammurabi:problem:sso-ineligible", ineligible.body<ProblemDetail>().type)
        val (mfaUser, _) = regularUser("sso-ineligible-mfa")
        TestUsers.service.setDisabledFeatures(mfaUser, emptySet())
        assertEquals(
            "urn:hammurabi:problem:sso-ineligible",
            admin.putJson("/api/v1/users/$mfaUser/sso", SsoIdentityUpdateRequest(subject("mfa"))).body<ProblemDetail>().type,
        )

        val (first, _) = regularUser("sso-held-first")
        val (second, _) = regularUser("sso-held-second")
        val held = subject("held")
        assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/users/$first/sso", SsoIdentityUpdateRequest(held)).status)
        val conflict = admin.putJson("/api/v1/users/$second/sso", SsoIdentityUpdateRequest(held))
        assertEquals(HttpStatusCode.Conflict, conflict.status)
        assertEquals("urn:hammurabi:problem:sso-identity-conflict", conflict.body<ProblemDetail>().type)
        // The holder's deletion frees the identity (V29's partial index), so the second account may take it.
        TestUsers.softDelete(first)
        assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/users/$second/sso", SsoIdentityUpdateRequest(held)).status)
    }
}
