package ch.nokillswit.auth.sso

import ch.nokillswit.infra.config.requireConfigInt
import ch.nokillswit.infra.mail.mailAppUrl
import ch.nokillswit.infra.maskedSecret
import ch.nokillswit.infra.outbound.Origin
import ch.nokillswit.infra.outbound.isDevelopmentReachable
import ch.nokillswit.infra.outbound.isDnsName
import ch.nokillswit.infra.outbound.originOf
import ch.nokillswit.infra.outbound.parseLiteralAddress
import ch.nokillswit.infra.validation.isBidiMark
import ch.nokillswit.infra.validation.isHiddenFormatting
import ch.nokillswit.users.MAX_SSO_ISSUER_LENGTH
import io.ktor.server.application.*
import io.ktor.server.config.ApplicationConfig
import io.ktor.util.AttributeKey
import java.net.URI
import java.net.URISyntaxException

/** The one path the identity provider may redirect back to: `SSO_REDIRECT_URI` (or `MAIL_APP_URL` + this) must end exactly here. */
internal const val SSO_CALLBACK_PATH = "/api/v1/login/sso/callback"

/** The scopes Hammurabi asks for, fixed: the subject (`openid`) and the verified email (`email`) an account is matched on. */
internal const val SSO_SCOPES = "openid email"

private const val DEFAULT_LABEL = "Okta"
private const val MAX_LABEL_LENGTH = 50
private const val MAX_REDIRECT_URI_LENGTH = 2048
private const val MAX_CLIENT_ID_LENGTH = 512
private const val MAX_CLIENT_SECRET_LENGTH = 4096
private const val MAX_PORT = 65_535

/**
 * Calls to the provider's token endpoint this process may send in a rolling minute, by default (`SSO_TOKEN_CALLS_PER_MINUTE`): it only
 * caps a DISTRIBUTED flood, because [DEFAULT_SSO_TOKEN_CALLS_PER_SOURCE_PER_MINUTE] keeps any one source far below it.
 */
internal const val DEFAULT_SSO_TOKEN_CALLS_PER_MINUTE = 300

/** Token calls one source may cause in a rolling minute (`SSO_TOKEN_CALLS_PER_SOURCE_PER_MINUTE`); one sign-in is one call. */
internal const val DEFAULT_SSO_TOKEN_CALLS_PER_SOURCE_PER_MINUTE = 6
private const val MAX_TOKEN_CALLS_PER_MINUTE = 100_000

/**
 * The validated `sso.*` settings of the optional Okta sign-in (`.claude/docs/security.md` "Outbound HTTP calls"): present ONLY when
 * the sign-in is enabled, so nothing can read a half-set provider. [clientSecret] is a secret: [toString] masks it and no log or
 * audit line ever names it.
 *
 * [issuer] is exactly what the operator configured (no trimming, no trailing-slash folding): it is compared byte for byte with the
 * discovery document's `issuer`, the ID token's `iss` and the issuer stored on an account (`users.sso_issuer`). [development] is
 * the mode the settings were read in; it decides the transport's address rule ([GuardedSsoHttp]). [tokenCallsPerMinute] is the
 * process-wide budget of token-endpoint calls and [tokenCallsPerSourcePerMinute] the per-source one (`SsoTokenBudget`): the per-IP bucket
 * counts requests, not token calls, so one source could otherwise spend the whole process budget.
 */
class SsoConfig internal constructor(
    val label: String,
    val issuer: String,
    val clientId: String,
    val clientSecret: String,
    val redirectUri: String,
    val development: Boolean,
    val tokenCallsPerMinute: Int = DEFAULT_SSO_TOKEN_CALLS_PER_MINUTE,
    val tokenCallsPerSourcePerMinute: Int = DEFAULT_SSO_TOKEN_CALLS_PER_SOURCE_PER_MINUTE,
) {
    val scopes: String get() = SSO_SCOPES

    /** The only origin the provider client may reach (the issuer's own); host without the brackets of an IPv6 literal. */
    internal val issuerOrigin: Origin = checkNotNull(originOf(URI(issuer)))

    /** OIDC Discovery 4: the issuer with any trailing slash removed, then the well-known path. */
    internal val discoveryUrl: String get() = issuer.trimEnd('/') + "/.well-known/openid-configuration"

    override fun toString(): String = "SsoConfig(label=$label, issuerHost=${issuerOrigin.host}, clientSecret=${maskedSecret(clientSecret)})"
}

/**
 * Reads and validates `sso.*`: null when `sso.enabled` is false (everything else is then ignored). `sso.enabled` is a strict boolean.
 * Enabled, startup is refused (in ANY mode, with a message that names the KEY and never a value) unless the provider is complete:
 *
 *  - `sso.issuer`, `sso.clientId` and `sso.clientSecret` are required; `sso.redirectUri` too, unless [mailAppUrl] supplies the origin
 *    (the redirect then defaults to it plus [SSO_CALLBACK_PATH]), and it must end in exactly that path;
 *  - the issuer is an absolute URL of at most [MAX_SSO_ISSUER_LENGTH] characters without credentials, query or fragment: `https`,
 *    and in production its host must be a DNS name ([isDnsName]) - OkHttp never resolves an address literal, so a literal would
 *    bypass the guarded DNS entirely (`ToadieConfig` refuses the same). Development also takes `http` and a literal, which is
 *    judged HERE: loopback or private, never link-local or a metadata address ([isDevelopmentReachable]);
 *  - the label, client id and client secret have no control characters and stay within their bounds;
 *  - `sso.tokenCallsPerMinute` (optional, default [DEFAULT_SSO_TOKEN_CALLS_PER_MINUTE]) is an integer from 1 to
 *    [MAX_TOKEN_CALLS_PER_MINUTE]; so is `sso.tokenCallsPerSourcePerMinute` (default
 *    [DEFAULT_SSO_TOKEN_CALLS_PER_SOURCE_PER_MINUTE]).
 */
fun readSsoConfig(config: ApplicationConfig, development: Boolean, mailAppUrl: String?): SsoConfig? {
    fun read(key: String) = config.propertyOrNull("sso.$key")?.getString().orEmpty()
    val enabled = read("enabled").trim().toBooleanStrictOrNull() ?: error("Config \"sso.enabled\" must be true or false")
    if (!enabled) return null
    val label = read("label").trim().ifEmpty { DEFAULT_LABEL }
    val issuer = read("issuer")
    val clientId = read("clientId").trim()
    val clientSecret = read("clientSecret").trim()
    check(issuer.isNotBlank()) { "sso.enabled requires SSO_ISSUER (sso.issuer)" }
    check(clientId.isNotEmpty()) { "sso.enabled requires SSO_CLIENT_ID (sso.clientId)" }
    check(clientSecret.isNotEmpty()) { "sso.enabled requires SSO_CLIENT_SECRET (sso.clientSecret)" }
    requireBounded("sso.label", label, MAX_LABEL_LENGTH)
    requireBounded("sso.clientId", clientId, MAX_CLIENT_ID_LENGTH)
    requireBounded("sso.clientSecret", clientSecret, MAX_CLIENT_SECRET_LENGTH)
    requireIssuer(issuer, development)
    val redirect = read("redirectUri").trim().ifEmpty { mailAppUrl?.plus(SSO_CALLBACK_PATH).orEmpty() }
    check(redirect.isNotEmpty()) { "sso.enabled requires SSO_REDIRECT_URI (sso.redirectUri) or MAIL_APP_URL (mail.appUrl)" }
    requireRedirectUri(redirect, development)
    fun budget(key: String, default: Int): Int {
        val name = "sso.$key"
        if (config.propertyOrNull(name) == null) return default
        return requireConfigInt(config, name, min = 1, max = MAX_TOKEN_CALLS_PER_MINUTE)
    }
    val tokenCalls = budget("tokenCallsPerMinute", DEFAULT_SSO_TOKEN_CALLS_PER_MINUTE)
    val perSource = budget("tokenCallsPerSourcePerMinute", DEFAULT_SSO_TOKEN_CALLS_PER_SOURCE_PER_MINUTE)
    return SsoConfig(label, issuer, clientId, clientSecret, redirect, development, tokenCalls, perSource)
}

/** Control characters and the hidden direction characters that make a value read differently from what it is (`infra/validation`). */
private fun Char.isHidden() = isISOControl() || isHiddenFormatting(this) || isBidiMark(this)

private fun requireBounded(key: String, value: String, max: Int) {
    check(value.length <= max && value.none(Char::isHidden)) {
        "$key must be at most $max characters without control or hidden direction characters"
    }
}

/** The shape every configured URL shares: absolute, `https` (`http` in development), a host, no credentials, query or fragment. */
private fun parsedUrl(value: String, development: Boolean): URI? {
    val uri = try {
        URI(value)
    } catch (_: URISyntaxException) {
        return null
    }
    val scheme = uri.scheme?.lowercase()
    val schemeOk = scheme == "https" || (development && scheme == "http")
    val hostOk = !uri.host.isNullOrBlank() && uri.rawUserInfo == null
    val tailOk = uri.rawQuery == null && uri.rawFragment == null
    // java.net.URI reads both "h:" and "h:0" as a harmless port; neither is an origin anyone means.
    val portOk = uri.rawAuthority?.endsWith(":") != true && (uri.port == -1 || uri.port in 1..MAX_PORT)
    return uri.takeIf { schemeOk && hostOk && tailOk && portOk }
}

private fun requireIssuer(issuer: String, development: Boolean) {
    check(issuer.none(Char::isHidden)) { "sso.issuer must not contain control or hidden direction characters" }
    check(issuer.length <= MAX_SSO_ISSUER_LENGTH) { "sso.issuer must be at most $MAX_SSO_ISSUER_LENGTH characters" }
    val uri = parsedUrl(issuer, development)
    check(uri != null) { "sso.issuer must be an absolute https URL without credentials, query or fragment (http only in development)" }
    val host = checkNotNull(originOf(uri)).host
    if (isDnsName(host)) return
    check(development) { "sso.issuer must name the identity provider by a DNS host name (an address literal is refused in production)" }
    val literal = parseLiteralAddress(host)
    checkNotNull(literal) { "sso.issuer must name the identity provider by a DNS host name or an address literal" }
    check(literal.isDevelopmentReachable()) { "sso.issuer must not be a link-local, metadata or reserved address, not even in development" }
}

private fun requireRedirectUri(redirect: String, development: Boolean) {
    val uri = parsedUrl(redirect, development)
    check(uri != null && redirect.length <= MAX_REDIRECT_URI_LENGTH) {
        "sso.redirectUri must be an absolute https URL without credentials, query or fragment (http only in development)"
    }
    check(uri.rawPath == SSO_CALLBACK_PATH) { "sso.redirectUri must have exactly the path $SSO_CALLBACK_PATH" }
}

/** The validated `sso.*` settings, published ALWAYS; [config] is null when the sign-in is off (an attribute cannot hold a null). */
class SsoConfigHolder(val config: SsoConfig?)

val SsoConfigKey = AttributeKey<SsoConfigHolder>("SsoConfig")

/** The configured Okta sign-in, or null when `sso.enabled` is false. */
fun Application.ssoConfig(): SsoConfig? = attributes[SsoConfigKey].config

/**
 * Validates `sso.*` at boot (`readSsoConfig`: an incomplete or unsafe configuration refuses startup) and, only when enabled, builds
 * ONE guarded provider client ([GuardedSsoHttp], published as [SsoHttpKey]) closed on [ApplicationStopped]. Registered in
 * `application.yaml` right after `configureToadie` (the fail-closed order is JWT, mail, crypto, Toadie, SSO, DB password, seed
 * passwords): it needs the mail origin (the redirect URI defaults to it), and a bad configuration should fail before the first
 * database connection. It makes no call at boot and has no routes.
 */
fun Application.configureSsoConfig() {
    val config = readSsoConfig(environment.config, developmentMode, mailAppUrl())
    attributes.put(SsoConfigKey, SsoConfigHolder(config))
    if (config == null) {
        // The turn-off leaves a line too: open Okta sessions run to their limit, and an operator reading the log sees the sign-in is off.
        log.info("Okta sign-in is off")
        return
    }
    val http = GuardedSsoHttp(config)
    // ONE long-lived client, closed on stop so its dispatcher and pool threads do not leak.
    monitor.subscribe(ApplicationStopped) { http.close() }
    attributes.put(SsoHttpKey, http)
    // The host only: never the URL, the client id or the secret.
    log.info("Okta sign-in is on: issuer host {}", config.issuerOrigin.host)
}
