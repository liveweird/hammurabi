package ch.nokillswit

import ch.nokillswit.auth.notifyPasswordReset
import ch.nokillswit.auth.processPasswordReset
import ch.nokillswit.infra.mail.SmtpMailer
import ch.qos.logback.classic.Level
import io.ktor.server.application.Application
import io.ktor.server.testing.testApplication
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The two password-reset delivery ERROR lines (`auth/PasswordResetEmail.kt`) name the exception class only: an SMTP refusal echoes the
 * recipient and the server's words, and `scrubbedSummary()` would keep that message (checkup C-DRY-2 moved the catch to `catchingFailures`
 * without moving the log). The same recipient-echoing server as `MfaLoginTest`'s.
 */
class PasswordResetDeliveryLogTest {
    private fun mailerFor(port: Int) = SmtpMailer("127.0.0.1", port, "", "", "hammurabi@localhost", startTls = false)

    private fun assertNothingLeaked(everything: LogCapture, email: String, errorLine: String) {
        val failure = assertNotNull(
            everything.events.firstOrNull { it.level == Level.ERROR && errorLine in it.formattedMessage },
            "the refused delivery is logged: $errorLine",
        )
        assertNull(failure.throwableProxy, "no throwable (its message can echo the recipient)")
        val rendered = everything.events.filter { it.loggerName != "ch.nokillswit.audit" }.map { it.renderedForLeakCheck() }
        assertTrue(rendered.none { email in it }, "the address leaked into a log line")
        assertTrue(rendered.none { "recipient refused" in it }, "the transport's exception message leaked into a log line")
    }

    @Test
    fun `a refused reset link logs the error type only, never the address or the transport's words`() = testApplication {
        configureApp()
        var app: Application? = null
        application { app = this }
        startApplication()
        val email = uniqueEmail("reset-delivery-log")
        val id = TestUsers.seed(email = email, password = "old-password-123")
        val port = ServerSocket(0).use { it.localPort }
        val everything = LogCapture("ROOT")
        try {
            RefusingSmtp(port).use { smtp ->
                val users = TestUsers.service
                processPasswordReset(assertNotNull(app), users, newPasswordResetService(), mailerFor(port), "https://localhost:8090", email)
                assertTrue(smtp.refusedRecipient, "the delivery failed on the refused recipient, not on something else")
            }
            assertNothingLeaked(everything, email, "Password reset delivery failed")
            assertTrue(resetTokenHashes(id).isEmpty(), "a failed delivery revokes the grant it minted")
        } finally {
            everything.detach()
        }
    }

    @Test
    fun `a refused post-reset notice logs the error type only, never the address or the transport's words`() = testApplication {
        configureApp()
        var app: Application? = null
        application { app = this }
        startApplication()
        val email = uniqueEmail("reset-notice-log")
        val id = TestUsers.seed(email = email, password = "old-password-123")
        val port = ServerSocket(0).use { it.localPort }
        val everything = LogCapture("ROOT")
        try {
            RefusingSmtp(port).use { smtp ->
                notifyPasswordReset(assertNotNull(app), TestUsers.service, mailerFor(port), id)
                assertTrue(smtp.refusedRecipient, "the delivery failed on the refused recipient, not on something else")
            }
            assertNothingLeaked(everything, email, "Password reset notification failed")
        } finally {
            everything.detach()
        }
    }
}
