package ch.nokillswit

import ch.nokillswit.infra.mail.LogMailer
import ch.nokillswit.infra.mail.SmtpMailer
import ch.nokillswit.infra.mail.mailer
import io.ktor.server.application.Application
import io.ktor.server.testing.testApplication
import jakarta.mail.MessagingException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The outbound-email transport selection (infra/mail/Mail.kt, ported from Lettuce): the
 * `log`/`smtp`/`disabled` matrix, the production refusal of the log transport (the
 * fail-closed family), and the blank-SMTP-host refusal in any mode. No consumer endpoint
 * exists yet — password reset / MFA arrive with their own ports — so delivery is exercised
 * at the Mailer level.
 */
class MailTransportTest {

    private fun io.ktor.server.testing.ApplicationTestBuilder.captureApplication(): () -> Application {
        var app: Application? = null
        application { app = this }
        return { assertNotNull(app, "application must have started") }
    }

    @Test
    fun `production mode refuses to start with the log transport`() = testApplication {
        // Strong JWT secret so the earlier configureSecurity check passes; configureMail runs
        // at the top of the infrastructure group, before Flyway/Bootstrap.
        configureApp("jwt.secret" to strongJwtSecret(), "security.encryption.key" to strongEncryptionKey())
        serverConfig { developmentMode = false }
        assertStartupFails("mail.transport") { startApplication() }
    }

    private fun io.ktor.server.testing.ApplicationTestBuilder.productionSmtp(startTls: String, ssl: String, port: String = "587") {
        // No encryption key: the crypto check that follows the mail check is what fails when the mail check passes.
        configureApp(
            "jwt.secret" to strongJwtSecret(),
            "mail.transport" to "smtp",
            "mail.smtp.host" to "smtp.hammurabi.test",
            "mail.smtp.port" to port,
            "mail.smtp.startTls" to startTls,
            "mail.smtp.ssl" to ssl,
        )
        serverConfig { developmentMode = false }
    }

    @Test
    fun `production mode refuses a plaintext smtp session, naming the keys`() = testApplication {
        productionSmtp(startTls = "false", ssl = "false")
        assertStartupFails("SMTP_STARTTLS=true") { startApplication() }
    }

    @Test
    fun `production mode accepts smtp over STARTTLS`() = testApplication {
        // Passes the mail check and stops at the next fail-closed check (the missing encryption key).
        productionSmtp(startTls = "true", ssl = "false")
        assertStartupFails("DATA_ENCRYPTION_KEY") { startApplication() }
    }

    @Test
    fun `production mode accepts implicit TLS without STARTTLS`() = testApplication {
        productionSmtp(startTls = "false", ssl = "true", port = "465")
        assertStartupFails("DATA_ENCRYPTION_KEY") { startApplication() }
    }

    private fun io.ktor.server.testing.ApplicationTestBuilder.nonBooleanSwitch(key: String) {
        configureApp(
            "mail.transport" to "smtp",
            "mail.smtp.host" to "localhost",
            "mail.smtp.startTls" to "false",
            "mail.smtp.ssl" to "false",
            key to "yes-s3cret",
        )
    }

    private suspend fun assertRefusesKeyOnly(key: String, start: suspend () -> Unit) {
        val failure = runCatching { start() }.exceptionOrNull()
        assertNotNull(failure, "startup must fail closed")
        val messages = generateSequence(failure) { it.cause }.mapNotNull { it.message }.joinToString(" | ")
        assertTrue("Config \"$key\"" in messages, messages)
        assertTrue("s3cret" !in messages, "the value must not be echoed: $messages")
    }

    @Test
    fun `a non-boolean SMTP_STARTTLS refuses startup naming the key and never the value`() = testApplication {
        nonBooleanSwitch("mail.smtp.startTls")
        assertRefusesKeyOnly("mail.smtp.startTls") { startApplication() }
    }

    @Test
    fun `a non-boolean SMTP_SSL refuses startup naming the key and never the value`() = testApplication {
        nonBooleanSwitch("mail.smtp.ssl")
        assertRefusesKeyOnly("mail.smtp.ssl") { startApplication() }
    }

    @Test
    fun `development mode still permits a plaintext smtp session (the compose Mailpit)`() = testApplication {
        configureApp(
            "mail.transport" to "smtp",
            "mail.smtp.host" to "localhost",
            "mail.smtp.startTls" to "false",
            "mail.smtp.ssl" to "false",
        )
        val app = captureApplication()
        startApplication()
        assertIs<SmtpMailer>(app().mailer())
    }

    private fun session(startTls: Boolean, implicitTls: Boolean = false) =
        SmtpMailer("smtp.hammurabi.test", 587, "", "", "hammurabi@localhost", startTls, implicitTls).session.properties

    @Test
    fun `the session checks the server certificate's name whenever TLS is on and never writes false`() {
        val starttls = session(startTls = true)
        assertEquals("true", starttls.getProperty("mail.smtp.ssl.checkserveridentity"), "STARTTLS")
        assertEquals("true", starttls.getProperty("mail.smtp.starttls.required"))
        val implicit = session(startTls = false, implicitTls = true)
        assertEquals("true", implicit.getProperty("mail.smtp.ssl.checkserveridentity"), "implicit TLS")
        assertEquals("true", implicit.getProperty("mail.smtp.ssl.enable"))
        val both = session(startTls = true, implicitTls = true)
        assertEquals("true", both.getProperty("mail.smtp.ssl.checkserveridentity"))
        assertEquals("false", both.getProperty("mail.smtp.starttls.enable"), "implicit TLS wins over the upgrade")
        // No TLS: nothing to check, and the property is left to the library's default rather than written false.
        assertNull(session(startTls = false).getProperty("mail.smtp.ssl.checkserveridentity"))
    }

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.implicitTlsWarnings(port: String): List<String> {
        configureApp(
            "mail.transport" to "smtp",
            "mail.smtp.host" to "localhost",
            "mail.smtp.port" to port,
            "mail.smtp.startTls" to "false",
            "mail.smtp.ssl" to "true",
        )
        val everything = LogCapture("ROOT")
        try {
            startApplication()
            return everything.events.filter { it.level == ch.qos.logback.classic.Level.WARN && "mail.smtp.ssl" in it.formattedMessage }
                .map { it.formattedMessage }
        } finally {
            everything.detach()
        }
    }

    @Test
    fun `implicit TLS beside a STARTTLS port warns at startup, naming the port`() {
        for (port in listOf("587", "25")) {
            testApplication {
                val warnings = implicitTlsWarnings(port)
                assertEquals(1, warnings.size, "port $port: $warnings")
                assertTrue("port $port" in warnings.single() && "465" in warnings.single(), warnings.single())
            }
        }
    }

    @Test
    fun `implicit TLS on port 465 does not warn`() = testApplication {
        assertEquals(emptyList(), implicitTlsWarnings("465"))
    }

    @Test
    fun `smtp transport without a host refuses to start in any mode`() = testApplication {
        configureApp("mail.transport" to "smtp", "mail.smtp.host" to "")
        assertStartupFails("SMTP_HOST") { startApplication() }
    }

    @Test
    fun `an unknown transport refuses to start`() = testApplication {
        configureApp("mail.transport" to "carrier-pigeon")
        val failure = runCatching { startApplication() }.exceptionOrNull()
        assertNotNull(failure, "startup must fail closed")
        val messages = generateSequence(failure) { it.cause }.mapNotNull { it.message }.joinToString(" | ")
        assertTrue("Unknown mail.transport" in messages, messages)
        assertTrue("carrier-pigeon" !in messages, "the value must not be echoed: $messages")
    }

    @Test
    fun `disabled transport publishes a null mailer`() = testApplication {
        configureApp("mail.transport" to "disabled")
        val app = captureApplication()
        startApplication()
        assertNull(app().mailer(), "disabled must publish no mailer")
    }

    @Test
    fun `the dev-default log transport delivers to the mail logger`() = testApplication {
        configureApp() // mail.transport defaults to `log`; tests run in development mode
        val app = captureApplication()
        startApplication()
        val mailer = assertIs<LogMailer>(app().mailer())
        val capture = LogCapture("ch.nokillswit.mail")
        try {
            mailer.send("someone@hammurabi.test", "Test subject", "Body line one")
            val message = capture.events.firstOrNull {
                "To: someone@hammurabi.test" in it.formattedMessage
            }?.formattedMessage
            assertNotNull(message, "the log transport should have logged the message")
            assertTrue("Subject: Test subject" in message)
            assertTrue("Body line one" in message)
        } finally {
            capture.detach()
        }
    }

    @Test
    fun `smtp transport publishes an SmtpMailer`() = testApplication {
        configureApp(
            "mail.transport" to "smtp",
            "mail.smtp.host" to "localhost",
            "mail.smtp.port" to "1",
            "mail.smtp.startTls" to "false",
        )
        val app = captureApplication()
        startApplication()
        assertIs<SmtpMailer>(app().mailer())
    }

    @Test
    fun `smtp delivery failure surfaces as a MessagingException`() = testApplication {
        // Port 1 is closed: the send path (message building + transport) runs and fails fast —
        // consumers own their handling (the password-reset port audits and keeps the old hash).
        val mailer = SmtpMailer(
            host = "127.0.0.1",
            port = 1,
            user = "",
            password = "",
            from = "hammurabi@localhost",
            startTls = false,
        )
        assertFailsWith<MessagingException> {
            mailer.send("nobody@hammurabi.test", "Will not arrive", "Body")
        }
    }
}
