package ch.nokillswit

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The cross-origin posture (`plugins/SecurityHeaders.kt`, `plugins/Http.kt`): `Cross-Origin-Opener-Policy` and
 * `Cross-Origin-Resource-Policy` are `same-origin` on every answer (the early Setup-phase 415 and Swagger UI included), and the CORS
 * allow-list admits `http` origins in development only: production accepts an `https` origin of a listed host and nothing else.
 */
class CrossOriginPolicyTest {
    private fun HttpResponse.assertIsolated(what: String) {
        assertEquals("same-origin", headers["Cross-Origin-Opener-Policy"], "$what: COOP")
        assertEquals("same-origin", headers["Cross-Origin-Resource-Policy"], "$what: CORP")
        assertEquals(1, headers.getAll("Cross-Origin-Opener-Policy")?.size, "$what: COOP once")
        assertEquals(1, headers.getAll("Cross-Origin-Resource-Policy")?.size, "$what: CORP once")
    }

    @Test
    fun `every answer carries COOP and CORP same-origin - the API, the early 415 and Swagger UI`() = testApplication {
        usePostgresTestcontainer()
        val client = jsonClient()
        client.post("/api/v1/logout").assertIsolated("a 401")
        client.get("/api/v1/health").assertIsolated("a 200")
        val encoded = client.post("/api/v1/login") {
            header(HttpHeaders.ContentEncoding, "gzip")
            setBody("{}")
        }
        assertEquals(HttpStatusCode.UnsupportedMediaType, encoded.status)
        encoded.assertIsolated("the 415")
        // The early answer carries the whole set, not only the two new headers (it used to carry none of them).
        assertEquals("nosniff", encoded.headers["X-Content-Type-Options"])
        assertTrue("script-src 'self'" in encoded.headers["Content-Security-Policy"].orEmpty(), "the strict CSP")
        assertEquals("DENY", encoded.headers["X-Frame-Options"])
        assertEquals("no-referrer", encoded.headers["Referrer-Policy"])
        assertNotNull(encoded.headers["Permissions-Policy"])
        // Swagger UI (development serves it) is exempt from the strict CSP only; it is isolated like everything else.
        val swagger = client.get("/openapi")
        assertNull(swagger.headers["Content-Security-Policy"])
        swagger.assertIsolated("Swagger UI")
    }

    @Test
    fun `the SPA shell and its assets carry COOP and CORP same-origin and still load`() = testApplication {
        val staticDir = java.nio.file.Files.createTempDirectory("hammurabi-static")
        try {
            java.nio.file.Files.writeString(staticDir.resolve("index.html"), "<!doctype html><title>shell</title>")
            java.nio.file.Files.writeString(staticDir.resolve("favicon.svg"), "<svg xmlns=\"http://www.w3.org/2000/svg\"/>")
            configureApp("web.staticDir" to staticDir.toString())
            startApplication()
            for (path in listOf("/", "/favicon.svg", "/my-work")) {
                val response = client.get(path)
                assertEquals(HttpStatusCode.OK, response.status, path)
                response.assertIsolated("the static answer for $path")
            }
        } finally {
            staticDir.toFile().deleteRecursively()
        }
    }

    private suspend fun io.ktor.client.HttpClient.preflight(origin: String, requestHeaders: String? = null): HttpResponse =
        options("/api/v1/login") {
            header(HttpHeaders.Origin, origin)
            header(HttpHeaders.AccessControlRequestMethod, "POST")
            requestHeaders?.let { header(HttpHeaders.AccessControlRequestHeaders, it) }
            header(HttpHeaders.XForwardedProto, "https")
        }

    @Test
    fun `development admits an http or https origin of a listed host`() = testApplication {
        configureApp("http.corsHosts" to "app.example.com")
        startApplication()
        for (origin in listOf("http://app.example.com", "https://app.example.com")) {
            // The default client: a preflight is not an API operation of the spec, so the conformance client would refuse it.
            val response = client.preflight(origin)
            assertEquals(origin, response.headers[HttpHeaders.AccessControlAllowOrigin], origin)
        }
        val revision = client.preflight("https://app.example.com", "X-Expected-Revision")
        assertEquals(HttpStatusCode.OK, revision.status)
        assertTrue(
            revision.headers[HttpHeaders.AccessControlAllowHeaders].orEmpty().split(',')
                .any { it.trim().equals("X-Expected-Revision", ignoreCase = true) },
        )
    }

    @Test
    fun `production admits only an https origin of a listed host`() = testApplication {
        withSeedRestored {
            configureApp(
                "bootstrap.adminInitialPassword" to "rotated-${UUID.randomUUID()}",
                "jwt.secret" to strongJwtSecret(),
                "security.encryption.key" to strongEncryptionKey(),
                "mail.transport" to "disabled",
                "http.behindProxy" to "true",
                "http.corsHosts" to "app.example.com",
            )
            serverConfig { developmentMode = false }
            startApplication()
            val client = createClient { followRedirects = false }
            val https = client.preflight("https://app.example.com")
            assertEquals("https://app.example.com", https.headers[HttpHeaders.AccessControlAllowOrigin])
            https.assertIsolated("the production preflight")
            val http = client.preflight("http://app.example.com")
            assertNull(http.headers[HttpHeaders.AccessControlAllowOrigin], "an http origin is not on the production allow-list")
            assertEquals(HttpStatusCode.Forbidden, http.status)
        }
    }

    private fun io.ktor.server.testing.ApplicationTestBuilder.productionCors(hosts: String) {
        configureApp(
            "bootstrap.adminInitialPassword" to "rotated-${UUID.randomUUID()}",
            "jwt.secret" to strongJwtSecret(),
            "security.encryption.key" to strongEncryptionKey(),
            "mail.transport" to "disabled",
            "http.behindProxy" to "true",
            "http.corsHosts" to hosts,
        )
        serverConfig { developmentMode = false }
    }

    @Test
    fun `a CORS host entry carrying a scheme refuses startup in development`() = testApplication {
        configureApp("http.corsHosts" to "http://app.example.com")
        assertNotNull(runCatching { startApplication() }.exceptionOrNull(), "a scheme inside a host entry must refuse startup")
    }

    @Test
    fun `a CORS host entry carrying a scheme refuses startup in production`() = testApplication {
        withSeedRestored {
            productionCors("http://app.example.com")
            assertNotNull(runCatching { startApplication() }.exceptionOrNull(), "a scheme inside a host entry must refuse startup")
        }
    }

    @Test
    fun `a bare wildcard CORS host refuses startup in development, naming the key`() = testApplication {
        configureApp("http.corsHosts" to "app.example.com,*")
        assertStartupFails("http.corsHosts") { startApplication() }
    }

    @Test
    fun `a bare wildcard CORS host refuses startup in production, where it would admit any origin over any scheme`() = testApplication {
        withSeedRestored {
            productionCors("*")
            assertStartupFails("http.corsHosts") { startApplication() }
        }
    }

    @Test
    fun `a wildcard inside a CORS host entry, other than a leading subdomain star, refuses startup`() = testApplication {
        configureApp("http.corsHosts" to "app.*.example.com")
        assertStartupFails("http.corsHosts") { startApplication() }
    }

    @Test
    fun `a wildcard subdomain entry is accepted, and in production admits https origins only`() = testApplication {
        withSeedRestored {
            productionCors("*.example.com")
            startApplication()
            val client = createClient { followRedirects = false }
            val https = client.preflight("https://app.example.com")
            assertEquals("https://app.example.com", https.headers[HttpHeaders.AccessControlAllowOrigin])
            val http = client.preflight("http://app.example.com")
            assertNull(http.headers[HttpHeaders.AccessControlAllowOrigin], "an http origin of a wildcard host is refused")
            assertEquals(HttpStatusCode.Forbidden, http.status)
            assertNull(client.preflight("https://evil.test").headers[HttpHeaders.AccessControlAllowOrigin], "another domain is refused")
        }
    }
}
