package ch.nokillswit.toadie

import ch.nokillswit.infra.config.requireConfigInt
import ch.nokillswit.infra.config.requireConfigLong
import ch.nokillswit.infra.mail.validatedAppUrlOrigin
import ch.nokillswit.infra.maskedSecret
import ch.nokillswit.infra.outbound.Origin
import ch.nokillswit.infra.outbound.SelfManagedHosts
import ch.nokillswit.infra.outbound.isDevelopmentReachable
import ch.nokillswit.infra.outbound.isDnsName
import ch.nokillswit.infra.outbound.originOf
import ch.nokillswit.infra.outbound.parseLiteralAddress
import ch.nokillswit.infra.outbound.parseSelfManagedHosts
import io.ktor.server.config.ApplicationConfig
import java.net.URI

private const val MIN_RESYNC_SECONDS = 300L
private const val MAX_RESYNC_SECONDS = 604_800L
/** At least 15 s in production: the 20 rows of a tick must fit the 80 calls a minute the background priority may use. */
private const val MIN_OUTBOX_INTERVAL_SECONDS = 15
/**
 * The floor in development mode only (the `security.mfa.codeTtlSeconds` idiom, `AuthRoutes.kt`): the e2e stack ticks every 2 s so its
 * journeys do not wait on Toadie's cadence (`e2e/fake-toadie/e2e.env`). A fast tick that leases more than the client allows is cut short
 * by the client's own 80-a-minute background share, never sent over it; production never reaches this value.
 */
private const val MIN_OUTBOX_INTERVAL_SECONDS_DEVELOPMENT = 1
private const val MAX_OUTBOX_INTERVAL_SECONDS = 3_600
private const val MAX_API_KEY_LENGTH = 512

/**
 * Toadie's bound on a rule's `url` (6.4) and on a waiver's (6.5), and the longest tail a link adds to the origin: `/adrs/` and an id of
 * up to ten digits, and for a waiver's link also `/waivers/` and a waiver id of up to ten digits.
 */
internal const val MAX_RULE_URL_LENGTH = 2000
private val LINK_TAIL_LENGTH = "/adrs/".length + 10 + "/waivers/".length + 10

/** Printable ASCII, no whitespace: a bearer value that can never split or smuggle a header. */
private val API_KEY_SHAPE = Regex("[\\u0021-\\u007E]+")

/**
 * Everything a call to Toadie needs, present ONLY when the integration is enabled (so nothing can read a half-set connection).
 * [apiKey] is a secret: [toString] masks it, and no log or audit line ever names it.
 */
class ToadieConnection(
    /** The validated `TOADIE_BASE_URL` origin without a trailing slash (what a request path is appended to). */
    val baseUrl: String,
    val origin: Origin,
    val apiKey: String,
    /** `TOADIE_ALLOWED_CIDRS` over the one listed host: the private ranges Toadie may resolve to (production). */
    val hosts: SelfManagedHosts,
) {
    override fun toString(): String = "ToadieConnection(host=${origin.host}, port=${origin.port}, apiKey=${maskedSecret(apiKey)})"
}

/**
 * The validated `toadie.*` settings (`.claude/docs/security.md` "Outbound HTTP calls"). Published ALWAYS; [connection] is null when
 * disabled.
 */
class ToadieConfig(
    val connection: ToadieConnection?,
    val resyncIntervalSeconds: Long,
    val outboxEnabled: Boolean,
    val outboxIntervalSeconds: Int,
    /**
     * `TOADIE_BROWSER_URL`: the origin of Toadie's web app AS A USER'S BROWSER REACHES IT (often not [ToadieConnection.baseUrl], which
     * may be an internal name), validated like `mail.appUrl` and without a trailing slash; null = no links into Toadie. It is only ever
     * written into links for the browser (6.12): the server never connects to it, and it is never taken from an answer of Toadie.
     */
    val browserUrl: String? = null,
    /**
     * `TOADIE_EVIDENCE_HOSTS`: the hosts whose evidence addresses are drawn as links; none (the default) = no evidence link, the host only
     * as text. Any Toadie user or runner can plant an evidence address, so a link is an operator's opt-in.
     */
    val evidenceHosts: EvidenceHosts = EvidenceHosts.NONE,
) {
    val enabled: Boolean get() = connection != null

    override fun toString(): String =
        "ToadieConfig(connection=$connection, resyncIntervalSeconds=$resyncIntervalSeconds, " +
            "outboxEnabled=$outboxEnabled, outboxIntervalSeconds=$outboxIntervalSeconds, browserUrl=$browserUrl, " +
            "evidenceHosts=$evidenceHosts)"
}

/**
 * Reads and validates `toadie.*`. The numeric keys are validated on EVERY boot, enabled or not (the `adrs.expiry.*` idiom; the outbox tick
 * is 15..3600 s, and 1..3600 s in [developmentMode] only, which protects Toadie from a production deployment's fast loop); a
 * non-blank `toadie.baseUrl` must be a valid origin in every mode (`https`; `http` only in development, the `mail.appUrl` rule and
 * code), and so must a non-blank `toadie.browserUrl` (the origin the browser reaches Toadie's web app at, for links only) and a
 * well-formed `toadie.evidenceHosts` (at most 50 hosts or `*.` hosts: the only evidence addresses drawn as links).
 * When [enabled] the configuration must also be complete, or startup is refused with a message that never echoes the key:
 * a missing URL or key, a blank [mailAppUrl] (the rule's and the waivers' `url` are built from it) and, in production, a host that is
 * not a DNS name.
 * The host is exactly the base URL's host; `toadie.allowedCidrs` is parsed with it (the private ranges that host may resolve to).
 */
fun readToadieConfig(config: ApplicationConfig, developmentMode: Boolean, mailAppUrl: String?): ToadieConfig {
    val enabled = config.property("toadie.enabled").getString().trim().toBooleanStrictOrNull()
        ?: error("Config \"toadie.enabled\" must be true or false")
    val resync = requireConfigLong(config, "toadie.resyncIntervalSeconds", MIN_RESYNC_SECONDS, MAX_RESYNC_SECONDS)
    val outboxInterval = requireConfigInt(
        config, "toadie.outbox.intervalSeconds",
        if (developmentMode) MIN_OUTBOX_INTERVAL_SECONDS_DEVELOPMENT else MIN_OUTBOX_INTERVAL_SECONDS, MAX_OUTBOX_INTERVAL_SECONDS,
    )
    val outboxEnabled = config.property("toadie.outbox.enabled").getString().trim().toBooleanStrictOrNull()
        ?: error("Config \"toadie.outbox.enabled\" must be true or false")
    val baseUrl = validatedAppUrlOrigin(
        config.property("toadie.baseUrl").getString().trim(), developmentMode, key = "toadie.baseUrl", owner = "Toadie's",
    )
    // Link-only (6.12): validated on every boot, enabled or not, by the very rule of the base URL (https; http in development only).
    val browserUrl = validatedAppUrlOrigin(
        config.property("toadie.browserUrl").getString().trim(), developmentMode, key = "toadie.browserUrl", owner = "Toadie's web app's",
    )
    val evidenceHosts = EvidenceHosts.parse(config.property("toadie.evidenceHosts").getString(), "toadie.evidenceHosts")
    val cidrs = config.property("toadie.allowedCidrs").getString()
    val apiKey = config.property("toadie.apiKey").getString().trim().ifEmpty { null }
    // A validated base URL always has a scheme and a host (`validatedAppUrlOrigin`), so its origin is never null.
    val origin = baseUrl?.let { checkNotNull(originOf(URI(it))) }
    val hosts = hostsFor(origin, cidrs, developmentMode)
    if (!enabled) return ToadieConfig(null, resync, outboxEnabled, outboxInterval, browserUrl, evidenceHosts)
    checkNotNull(baseUrl) { "toadie.enabled requires TOADIE_BASE_URL (toadie.baseUrl)" }
    checkNotNull(apiKey) { "toadie.enabled requires TOADIE_API_KEY (toadie.apiKey)" }
    check(apiKey.length <= MAX_API_KEY_LENGTH && API_KEY_SHAPE.matches(apiKey)) {
        "toadie.apiKey must be printable ASCII without spaces, at most $MAX_API_KEY_LENGTH characters"
    }
    check(!mailAppUrl.isNullOrBlank()) {
        "toadie.enabled requires MAIL_APP_URL (mail.appUrl): the rule's link back to the ADR is built from it"
    }
    check(mailAppUrl.length + LINK_TAIL_LENGTH <= MAX_RULE_URL_LENGTH) {
        "mail.appUrl is too long for the rule's and the waivers' link back to the ADR " +
            "(Toadie accepts a url of at most $MAX_RULE_URL_LENGTH characters)"
    }
    val connection = ToadieConnection(baseUrl, checkNotNull(origin), apiKey, hosts)
    return ToadieConfig(connection, resync, outboxEnabled, outboxInterval, browserUrl, evidenceHosts)
}

/**
 * Production names Toadie by a DNS name (an address literal would never reach [ch.nokillswit.infra.outbound.GuardedDns]); development
 * also takes an address literal, which is never resolved and so is judged HERE: loopback or private, never link-local or a metadata
 * address ([isDevelopmentReachable]); it takes no CIDR list.
 */
private fun hostsFor(origin: Origin?, cidrs: String, developmentMode: Boolean): SelfManagedHosts {
    if (origin == null) return parseSelfManagedHosts("", cidrs, "toadie.baseUrl", "toadie.allowedCidrs")
    if (isDnsName(origin.host)) return parseSelfManagedHosts(origin.host, cidrs, "toadie.baseUrl", "toadie.allowedCidrs")
    check(developmentMode) { "toadie.baseUrl must name Toadie by a DNS host name (an address literal is refused in production)" }
    val literal = parseLiteralAddress(origin.host)
    checkNotNull(literal) { "toadie.baseUrl must name Toadie by a DNS host name or an address literal" }
    check(literal.isDevelopmentReachable()) {
        "toadie.baseUrl must not be a link-local, metadata or reserved address, not even in development"
    }
    check(cidrs.isBlank()) { "toadie.allowedCidrs needs toadie.baseUrl to name Toadie by a DNS host name" }
    return SelfManagedHosts.NONE
}
