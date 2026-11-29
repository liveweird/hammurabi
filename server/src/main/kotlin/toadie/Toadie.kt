package ch.nokillswit.toadie

import ch.nokillswit.infra.mail.mailAppUrl
import io.ktor.server.application.*
import io.ktor.util.AttributeKey

/** The validated `toadie.*` settings: published ALWAYS (a disabled integration is `enabled == false`). */
val ToadieConfigKey = AttributeKey<ToadieConfig>("ToadieConfig")

/** The Toadie client: an [HttpToadieClient] when the integration is enabled, else [DisabledToadieClient]. Published ALWAYS. */
val ToadieClientKey = AttributeKey<ToadieClient>("ToadieClient")

/**
 * Wires the Toadie conformance integration (`.claude/docs/security.md` "Outbound HTTP calls"; the wiring template is Flow's
 * `configureGitLab`): validates `toadie.*` (a malformed value, or an incomplete or unsafe configuration when enabled, refuses startup,
 * `readToadieConfig`) and, only when enabled, builds ONE guarded `HttpClient(OkHttp)` for Toadie's host, closed on [ApplicationStopped].
 *
 * Registered in `application.yaml` right after `configureCrypto`: it needs the mail origin (`configureMail`, the push `url` is built
 * from it), a bad configuration should fail before the first database connection, and the composition root (`configureDatabase`,
 * later) hands the published client to the services that call it. It makes no call at boot and has no routes.
 */
fun Application.configureToadie() {
    val config = readToadieConfig(environment.config, developmentMode, mailAppUrl())
    attributes.put(ToadieConfigKey, config)
    val connection = config.connection
    if (connection == null) {
        attributes.put(ToadieClientKey, DisabledToadieClient)
        return
    }
    val http = buildGuardedToadieHttpClient(connection.origin, connection.hosts, developmentMode)
    // ONE long-lived client, closed on stop so its dispatcher and pool threads do not leak.
    monitor.subscribe(ApplicationStopped) { http.close() }
    attributes.put(ToadieClientKey, HttpToadieClient(http, connection.baseUrl, connection.apiKey))
    // The host only: never the URL, never the key.
    log.info("Toadie conformance integration is on: host {}", connection.origin.host)
}
