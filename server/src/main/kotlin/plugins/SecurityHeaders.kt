package ch.nokillswit.plugins

import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*

// Strict Content-Security-Policy for the SPA + JSON API (production single-origin serving).
// - script-src 'self': the built SPA bundle is external/hashed; index.html has no inline app scripts.
// - style-src 'unsafe-inline': REQUIRED by Mantine (its style props/CSS variables render inline `style`
//   attributes and runtime <style> tags; Mantine 9 has no emotion) + the app's inline style={{}} usage.
//   Styles only — script-src stays strict, so this does not reopen script injection.
// - img-src 'self' data:: local assets + data URIs; remote images in user markdown won't load (acceptable).
// - connect-src 'self': the API is same-origin and the SPA opens no WebSocket.
// Pinned verbatim by ServerTest — any edit must be a deliberate test edit too.
private const val APP_CSP =
    "default-src 'self'; " +
    "script-src 'self'; " +
    "style-src 'self' 'unsafe-inline'; " +
    "img-src 'self' data:; " +
    "font-src 'self'; " +
    "connect-src 'self'; " +
    "object-src 'none'; " +
    "base-uri 'self'; " +
    "form-action 'self'; " +
    "frame-ancestors 'none'"

// Cross-origin isolation, on EVERY answer (the early ones, the SPA shell, Swagger UI and the API alike). Nothing of Hammurabi is meant
// to be embedded or opened by another site, and the SPA loads every resource (script, style, fonts, the logo) from its own origin, so
// both are `same-origin`:
// - Cross-Origin-Opener-Policy: a page of another origin that opens Hammurabi in a window (or is opened by it) gets no `window` handle
//   to it. The SPA opens no popup (its `_blank` links are `noopener`; the Okta sign-in is a full-page redirect) and Swagger UI uses none.
// - Cross-Origin-Resource-Policy: a no-cors embed from another origin (<img>, <script>, <link>) is refused. A CORS-mode `fetch` (the
//   `http.corsHosts` callers) is NOT subject to it, so the allow-list keeps working; neither are the exports (a same-origin `fetch`).
// Pinned by CrossOriginPolicyTest.
private const val CROSS_ORIGIN_POLICY = "same-origin"

// Defense-in-depth security response headers. The code is already XSS-safe (React escaping +
// react-markdown with no raw HTML); these headers contain the blast radius of any future
// regression and harden against clickjacking / MIME sniffing / referrer leakage.
fun Application.configureSecurityHeaders() {
    // The same condition as the route install in Routing.kt (exposesOpenApi()); the exemption must never apply where the
    // UI is not actually mounted.
    val swaggerMounted by lazy { exposesOpenApi() }
    // The SETUP phase, not Plugins: the production `HttpsRedirect` (plugins/Http.kt) answers in the Plugins phase, installed before this
    // module, so a Plugins-phase interceptor ran after the 301 had been sent (the 301 left without the headers, and on Netty the late
    // append threw `UnsupportedOperationException`: two ERROR traces per plain-http request). Setup runs before every plugin's onCall.
    intercept(ApplicationCallPipeline.Setup) {
        // Swagger UI bootstraps with inline script/style, so it is exempt from the strict CSP - but ONLY
        // where it is actually mounted (exposeOpenApi on) and only for /openapi itself or its subtree.
        // Anywhere else `/openapi...` is an ordinary path (in production the SPA catch-all answers it with
        // index.html), and it must carry the full CSP.
        val path = call.request.path()
        val swaggerPath = path == "/openapi" || path.startsWith("/openapi/")
        call.appendSecurityHeaders(strictCsp = !(swaggerMounted && swaggerPath))
    }
}

/**
 * The security headers, once per call (a second call is a no-op, so nothing is ever appended after the answer was sent). The Setup-phase
 * interceptor above runs it for every call; the one answer `configureHttp` gives in an EARLIER Setup interceptor (the 415 for an encoded
 * body, installed before this module's) calls it itself: no answer the app writes leaves without them, the HTTPS redirect's 301 included.
 */
internal fun ApplicationCall.appendSecurityHeaders(strictCsp: Boolean = true) {
    val headers = response.headers
    if (headers["X-Content-Type-Options"] != null) return // set once per call
    headers.append("X-Content-Type-Options", "nosniff")
    headers.append("X-Frame-Options", "DENY")
    headers.append("Referrer-Policy", "no-referrer")
    headers.append("Permissions-Policy", "geolocation=(), camera=(), microphone=(), payment=()")
    headers.append("Cross-Origin-Opener-Policy", CROSS_ORIGIN_POLICY)
    headers.append("Cross-Origin-Resource-Policy", CROSS_ORIGIN_POLICY)
    if (strictCsp) headers.append("Content-Security-Policy", APP_CSP)
}
