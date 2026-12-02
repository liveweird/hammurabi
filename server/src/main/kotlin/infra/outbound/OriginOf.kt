package ch.nokillswit.infra.outbound

import java.net.URI

private const val HTTPS_PORT = 443
private const val HTTP_PORT = 80

/**
 * The [Origin] of [uri]: lower-cased scheme, lower-cased host (the brackets of an IPv6 literal dropped, as OkHttp reports it) and the
 * effective port (the scheme's default when none is written), or null when it has no scheme or no host. The ONE reading of a
 * configured or provider-named URL's origin, shared by `toadie/ToadieConfig.kt` and `auth/sso/`, so that "the same origin" means the
 * same thing as the guard's per-request check.
 */
internal fun originOf(uri: URI): Origin? {
    val scheme = uri.scheme?.lowercase() ?: return null
    val host = uri.host?.lowercase()?.removePrefix("[")?.removeSuffix("]")?.takeIf { it.isNotEmpty() } ?: return null
    val port = if (uri.port >= 0) uri.port else if (scheme == "https") HTTPS_PORT else HTTP_PORT
    return Origin(scheme, host, port)
}
