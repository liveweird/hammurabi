package ch.nokillswit

import ch.nokillswit.users.Feature
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserService.GuardedMutation
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.sql.Connection
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Row locks vs. FK locks (persistence.md) for the `users` rows: every user update and delete locks the active ADMIN rows and
 * its target together, in ascending id order, all `FOR NO KEY UPDATE`. That mode does not conflict with the `FOR KEY SHARE`
 * an FK check holds on a user row (an ADR write naming an admin as actor or participant), but it still serializes with another
 * writer of the same rows. A raw
 * JDBC transaction stands in for the FK check or the other writer and is rolled back when closed.
 */
class UserRowLockTest {

    private class OpenTransaction : AutoCloseable {
        private val connection: Connection = PostgresTestSupport.connect().also { it.autoCommit = false }

        fun execute(sql: String) = connection.createStatement().use { it.execute(sql) }

        override fun close() {
            // Best-effort: the rollback of a connection that is already gone is not worth masking the test's own failure.
            val _ = runCatching { connection.rollback() }
            connection.close()
        }
    }

    private val activeAdmins = "SELECT id FROM users WHERE role = 'ADMIN' AND NOT marked_as_deleted ORDER BY id"

    private suspend fun <T> promptly(block: suspend () -> T): T = withContext(Dispatchers.Default) { withTimeout(15_000) { block() } }

    @Test
    fun `user writes do not wait behind a key-share on an admin row`() = testApplication {
        usePostgresTestcontainer()
        val target = TestUsers.seed(email = uniqueEmail("row-lock-target"), password = "pw-123456789", role = UserRole.USER)
        val doomed = TestUsers.seed(email = uniqueEmail("row-lock-doomed"), password = "pw-123456789", role = UserRole.USER)
        OpenTransaction().use { fk ->
            fk.execute("$activeAdmins FOR KEY SHARE")
            fk.execute("SELECT id FROM users WHERE id = $target FOR KEY SHARE")
            val updated = promptly { TestUsers.service.updateGuarded(target, "Edited", uniqueEmail("row-lock-moved"), UserRole.USER) }
            assertEquals(GuardedMutation.DONE, updated, "the update")
            assertEquals(1, promptly { TestUsers.service.setDisabledFeatures(target, emptySet()) }, "the feature flags")
            assertEquals(GuardedMutation.DONE, promptly { TestUsers.service.deleteGuarded(doomed) }, "the delete")
        }
    }

    @Test
    fun `a user write queues behind another writer of an admin row and then goes on`() = testApplication {
        usePostgresTestcontainer()
        val target = TestUsers.seed(email = uniqueEmail("row-lock-queued"), password = "pw-123456789", role = UserRole.USER)
        OpenTransaction().use { writer ->
            writer.execute("$activeAdmins FOR NO KEY UPDATE")
            coroutineScope {
                val pending = async(Dispatchers.Default) {
                    TestUsers.service.updateGuarded(target, "Queued", uniqueEmail("row-lock-queued-moved"), UserRole.USER)
                }
                awaitLockWait("users")
                assertFalse(pending.isCompleted, "the update waits while another transaction holds the admin rows")
                writer.close()
                assertEquals(GuardedMutation.DONE, promptly { pending.await() })
            }
        }
    }

    @Test
    fun `an MFA change locks its own row and queues behind a writer of it`() = testApplication {
        usePostgresTestcontainer()
        val target = TestUsers.seed(email = uniqueEmail("row-lock-mfa"), password = "pw-123456789", role = UserRole.USER)
        OpenTransaction().use { writer ->
            writer.execute("SELECT id FROM users WHERE id = $target FOR NO KEY UPDATE")
            coroutineScope {
                val pending = async(Dispatchers.Default) { TestUsers.service.setDisabledFeatures(target, emptySet()) }
                awaitLockWait("users")
                assertFalse(pending.isCompleted, "the flags wait while another transaction holds the account row")
                writer.close()
                assertEquals(1, promptly { pending.await() })
            }
        }
        assertEquals(emptySet(), TestUsers.service.read(target)?.disabledFeatures)
        assertEquals(1, TestUsers.service.setDisabledFeatures(target, setOf(Feature.MFA)))
    }

    @Test
    fun `the target is locked in id order with the admins, so a low id is held before a higher admin is waited for`() =
        testApplication {
            usePostgresTestcontainer()
            // A regular account with a LOW id and an admin with a higher one: the target (id order) is locked FIRST, then the wait on
            // the admin begins. Two statements (admins, then the target) would wait on the admin without holding the target.
            val target = TestUsers.seed(email = uniqueEmail("row-lock-low"), password = "pw-123456789", role = UserRole.USER)
            val admin = TestUsers.seed(email = uniqueEmail("row-lock-high"), password = "pw-123456789", role = UserRole.ADMIN)
            try {
                OpenTransaction().use { writer ->
                    writer.execute("SELECT id FROM users WHERE id = $admin FOR NO KEY UPDATE")
                    coroutineScope {
                        val pending = async(Dispatchers.Default) {
                            TestUsers.service.updateGuarded(target, "Ordered", uniqueEmail("row-lock-low-moved"), UserRole.USER)
                        }
                        awaitLockWait("users")
                        val state = PostgresTestSupport.connect().use { probe ->
                            val held = "SELECT id FROM users WHERE id = $target FOR NO KEY UPDATE NOWAIT"
                            val refusal = runCatching { probe.createStatement().use { it.execute(held) } }.exceptionOrNull()
                            (refusal as? SQLException)?.sqlState
                        }
                        writer.close() // release before asserting, so a regression fails instead of hanging the wait
                        assertEquals("55P03", state, "the target is already held while the admin is waited for")
                        assertEquals(GuardedMutation.DONE, promptly { pending.await() })
                    }
                }
            } finally {
                TestUsers.softDelete(admin)
            }
        }
}
