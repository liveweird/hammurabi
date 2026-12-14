package ch.nokillswit

import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The on/off settings that used to read a typo as `false` (`http.behindProxy`, `http.exposeOpenApi`, `security.csrf.enabled`) refuse
 * startup naming the key (checkup C-DRY-2; `requireConfigBoolean` / `optionalConfigBoolean`, `RequireConfigBooleanTest`).
 */
class ConfigSwitchBootTest {
    @Test
    fun `a non-boolean HTTP_BEHIND_PROXY refuses startup`() = testApplication {
        configureApp("http.behindProxy" to "True")
        assertStartupFails("http.behindProxy") { startApplication() }
    }

    @Test
    fun `a non-boolean HTTP_EXPOSE_OPENAPI refuses startup`() = testApplication {
        configureApp("http.exposeOpenApi" to "yes")
        assertStartupFails("http.exposeOpenApi") { startApplication() }
    }

    @Test
    fun `a non-boolean SECURITY_CSRF_ENABLED refuses startup`() = testApplication {
        configureApp("security.csrf.enabled" to "1")
        assertStartupFails("security.csrf.enabled") { startApplication() }
    }

    @Test
    fun `blank HTTP_BEHIND_PROXY and HTTP_EXPOSE_OPENAPI keep their documented defaults`() = testApplication {
        configureApp("http.behindProxy" to "", "http.exposeOpenApi" to "", "security.csrf.enabled" to "")
        startApplication()
        // A blank HTTP_EXPOSE_OPENAPI follows the mode: development (the test app) serves Swagger UI.
        assertEquals(HttpStatusCode.OK, client.get("/openapi").status)
    }
}
