package ch.nokillswit

import ch.nokillswit.users.Feature
import ch.nokillswit.users.UserFeaturesUpdateRequest
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserUpdateRequest
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A change is audited against the value it REPLACED under the row lock, never against a read taken in another transaction: a
 * concurrent write between that read and the lock must not hide a real change (`user.roles_changed` / `user.features_changed`,
 * `observability.md`). A raw transaction holds the target's row, the PUT's own pre-read (a plain select) still passes, the PUT then
 * queues on the lock, and the raw transaction changes the value and commits: the pre-read is stale AND equals the request.
 */
class UserAuditRaceTest {

    private suspend fun <T> promptly(block: suspend () -> T): T = withContext(Dispatchers.Default) { withTimeout(30_000) { block() } }

    /** Runs [concurrentWrite] in a transaction holding the target's row while [request] queues on it, then commits. */
    private suspend fun <T> racing(target: UInt, concurrentWrite: String, request: suspend () -> T): T = coroutineScope {
        PostgresTestSupport.connect().use { writer ->
            writer.autoCommit = false
            writer.createStatement().use { it.execute("SELECT id FROM users WHERE id = $target FOR NO KEY UPDATE") }
            val pending = async(Dispatchers.Default) { request() }
            awaitLockWait("users")
            writer.createStatement().use { it.execute(concurrentWrite) }
            writer.commit()
            promptly { pending.await() }
        }
    }

    /** An admin caller and a regular target, both soft-deleted afterwards. */
    private suspend fun withCallerAndTarget(prefix: String, block: suspend (String, UInt, String) -> Unit) {
        val adminEmail = uniqueEmail("$prefix-admin")
        val admin = TestUsers.seed(email = adminEmail, password = "pw-123456789")
        val targetEmail = uniqueEmail("$prefix-target")
        val target = TestUsers.seed(email = targetEmail, password = "pw-123456789", role = UserRole.USER)
        try {
            block(adminEmail, target, targetEmail)
        } finally {
            TestUsers.softDelete(target)
            TestUsers.softDelete(admin)
        }
    }

    @Test
    fun `a role change whose stale pre-read equals the request is still audited from the locked value`() = testApplication {
        usePostgresTestcontainer()
        withCallerAndTarget("race-roles") { adminEmail, target, targetEmail ->
            withAuditCapture { capture ->
                val client = authedClient(adminEmail, "pw-123456789")
                val status = racing(target, "UPDATE users SET role = 'ADMIN' WHERE id = $target") {
                    client.putJson("/api/v1/users/$target", UserUpdateRequest("Raced", targetEmail, emptyList())).status
                }
                assertEquals(HttpStatusCode.NoContent, status)
                val event = capture.awaitEvent { it.message == "user.roles_changed" && it.hasKeyValue("targetUserId", target.toLong()) }
                assertNotNull(event, "the ADMIN -> USER change is audited although the pre-read already said USER")
                assertTrue(event.hasKeyValue("rolesFrom", "ADMIN"))
                assertTrue(event.hasKeyValue("rolesTo", ""))
            }
        }
    }

    @Test
    fun `a feature change whose stale pre-read equals the request is still audited from the locked set`() = testApplication {
        usePostgresTestcontainer()
        withCallerAndTarget("race-features") { adminEmail, target, _ ->
            assertEquals(1, TestUsers.service.setDisabledFeatures(target, emptySet()))
            withAuditCapture { capture ->
                val client = authedClient(adminEmail, "pw-123456789")
                val status = racing(target, "INSERT INTO user_disabled_features (user_id, feature) VALUES ($target, 'MFA')") {
                    client.putJson("/api/v1/users/$target/features", UserFeaturesUpdateRequest(emptyList())).status
                }
                assertEquals(HttpStatusCode.NoContent, status)
                val event = capture.awaitEvent { it.message == "user.features_changed" && it.hasKeyValue("targetUserId", target.toLong()) }
                assertNotNull(event, "the {MFA} -> {} change is audited although the pre-read already said {}")
                assertTrue(event.hasKeyValue("featuresFrom", "MFA"))
                assertTrue(event.hasKeyValue("featuresTo", ""))
            }
        }
    }

    @Test
    fun `a name and email change whose stale pre-read equals the request is still audited from the locked row`() = testApplication {
        usePostgresTestcontainer()
        withCallerAndTarget("race-identity") { adminEmail, target, targetEmail ->
            val name = TestUsers.service.read(target)!!.name
            val concurrentEmail = uniqueEmail("race-identity-moved")
            withAuditCapture { capture ->
                val client = authedClient(adminEmail, "pw-123456789")
                val status = racing(target, "UPDATE users SET name = 'Concurrent name', email = '$concurrentEmail' WHERE id = $target") {
                    client.putJson("/api/v1/users/$target", UserUpdateRequest(name, targetEmail, emptyList())).status
                }
                assertEquals(HttpStatusCode.NoContent, status)
                val event = capture.awaitEvent { it.message == "user.updated" && it.hasKeyValue("targetUserId", target.toLong()) }
                assertNotNull(event, "the change back to the original name and email is audited although the pre-read already said so")
                assertTrue(event.hasKeyValue("nameFrom", "Concurrent name"))
                assertTrue(event.hasKeyValue("nameTo", name))
                assertTrue(event.hasKeyValue("emailFrom", concurrentEmail))
                assertTrue(event.hasKeyValue("emailTo", targetEmail))
            }
        }
    }

    @Test
    fun `the service hands back what it replaced, and nothing for an unknown account`() = testApplication {
        usePostgresTestcontainer()
        val target = TestUsers.seed(email = uniqueEmail("race-previous"), password = "pw-123456789", role = UserRole.USER)
        try {
            val email = TestUsers.service.read(target)!!.email
            assertEquals(setOf(Feature.MFA), TestUsers.service.replaceDisabledFeatures(target, setOf(Feature.MFA)))
            assertEquals(setOf(Feature.MFA), TestUsers.service.replaceDisabledFeatures(target, emptySet()))
            assertEquals(emptySet(), TestUsers.service.replaceDisabledFeatures(target, emptySet()))
            assertNull(TestUsers.service.replaceDisabledFeatures(Int.MAX_VALUE.toUInt(), emptySet()))
            val promoted = TestUsers.service.updateGuardedWithPrevious(target, "Prev", email, UserRole.ADMIN)
            assertEquals(UserRole.USER, promoted.previousRole)
            val demoted = TestUsers.service.updateGuardedWithPrevious(target, "Next", email, UserRole.USER)
            assertEquals(UserRole.ADMIN, demoted.previousRole)
            assertEquals("Prev" to email, demoted.previous)
            assertNull(TestUsers.service.updateGuardedWithPrevious(Int.MAX_VALUE.toUInt(), "Nobody", email, UserRole.USER).previousRole)
        } finally {
            TestUsers.softDelete(target)
        }
    }
}
