package ch.nokillswit

import ch.nokillswit.users.Feature
import ch.nokillswit.users.MAX_SSO_ISSUER_LENGTH
import ch.nokillswit.users.MAX_SSO_SUBJECT_LENGTH
import ch.nokillswit.users.SsoAssignment
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserService.GuardedMutation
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
 * The stored Okta identity (V29) at the service level: assignment, the partial unique index, the credential-revision bumps that end
 * a linked account's sessions, and the callback/handoff reads. The ADMIN routes come with the sign-in flow.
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
        assertNotNull(TestUsers.service.readSsoUser(id, assigned.credentialRevision))
        assertNull(TestUsers.service.readSsoUser(id, before.credentialRevision), "an older revision")
    }

    @Test
    fun `an account without an identity or a deleted one never resolves`() = testApplication {
        usePostgresTestcontainer()
        val (plain, _) = regularUser("sso-none")
        val plainUser = assertNotNull(TestUsers.service.read(plain))
        assertNull(TestUsers.service.readSsoUser(plain, plainUser.credentialRevision), "a revision match is not a link")
        assertNull(TestUsers.service.ssoIdentity(UInt.MAX_VALUE), "no such account")
        assertEquals(SsoAssignment.NOT_FOUND, TestUsers.service.assignSsoIdentity(UInt.MAX_VALUE, issuer, subject("missing")))
        assertFalse(TestUsers.service.clearSsoIdentity(UInt.MAX_VALUE))

        val (gone, goneEmail) = regularUser("sso-gone")
        val sub = subject("gone")
        assertEquals(SsoAssignment.ASSIGNED, TestUsers.service.assignSsoIdentity(gone, issuer, sub))
        val revision = assertNotNull(TestUsers.service.read(gone)).credentialRevision
        TestUsers.softDelete(gone)
        assertNull(TestUsers.service.findSsoUser(issuer, sub, goneEmail))
        assertNull(TestUsers.service.readSsoUser(gone, revision))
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
    fun `admins and email MFA accounts cannot be assigned and enabling either invalidates an existing assignment`() =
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
            assertNull(TestUsers.service.readSsoUser(id, mfaRevision))

            assertEquals(1, TestUsers.service.setDisabledFeatures(id, setOf(Feature.MFA)))
            assertEquals(mfaRevision, assertNotNull(TestUsers.service.read(id)).credentialRevision, "disabling MFA keeps the revision")
            assertEquals(0, TestUsers.service.setDisabledFeatures(UInt.MAX_VALUE, emptySet()))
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
            val nobody = TestUsers.service.updateGuarded(UInt.MAX_VALUE, "Nobody", uniqueEmail("sso-none"), UserRole.USER)
            assertEquals(GuardedMutation.NOT_FOUND, nobody)
            assertEquals(GuardedMutation.NOT_FOUND, TestUsers.service.deleteGuarded(UInt.MAX_VALUE))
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
}
