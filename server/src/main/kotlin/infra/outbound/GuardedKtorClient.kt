package ch.nokillswit.infra.outbound

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import okhttp3.OkHttpClient

private const val MILLIS_PER_SECOND = 1_000L

/**
 * The Ktor `HttpClient(OkHttp)` over a [guardedOkHttpClient]. Ktor's client-side `HttpRedirect` plugin is separate from the OkHttp
 * engine's own `followRedirects` (already false in [guardedOkHttpClient]) — both must refuse a 3xx, or checking-then-following would
 * defeat the resolve-check-connect guard; the connection-failure retry is pinned off on the engine's own client too (`config { }` below).
 * [connectTimeoutSeconds] bounds the TCP connect, [requestTimeoutSeconds] the whole call (ported from Flow, whose client had one
 * timeout for both: Hammurabi's contract is connect 5 s, total 10 s).
 */
fun guardedKtorClient(okHttpClient: OkHttpClient, connectTimeoutSeconds: Long, requestTimeoutSeconds: Long): HttpClient =
    HttpClient(OkHttp) {
        engine {
            preconfigured = okHttpClient
            // Ktor's engine runs a client DERIVED from `preconfigured` (`newBuilder()`), not the one we built. In 3.6.1 the derivation
            // keeps our `retryOnConnectionFailure(false)`, but the flag is pinned here too so an engine default can never switch it
            // back on: OkHttp would silently re-send a request whose pooled connection had died (`OutboundTransportTest` observes it
            // with a server whose connections die after one answer).
            config { retryOnConnectionFailure(false) }
        }
        expectSuccess = false
        followRedirects = false
        install(HttpTimeout) {
            requestTimeoutMillis = requestTimeoutSeconds * MILLIS_PER_SECOND
            connectTimeoutMillis = connectTimeoutSeconds * MILLIS_PER_SECOND
        }
    }
