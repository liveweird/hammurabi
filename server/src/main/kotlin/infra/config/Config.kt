package ch.nokillswit.infra.config

import io.ktor.server.config.ApplicationConfig

/**
 * Boot-time range validation for a numeric config value (ported from Lettuce): a malformed or
 * out-of-range setting is a config error, not a runtime concern — `POSTGRES_POOL_MAX_SIZE=0`
 * would leave the app with no connections. Refuses to start in EVERY mode (the
 * `security.encryption.key` malformed-key precedent in `infra/crypto/Crypto.kt` — this is not
 * gated by `developmentMode`). Both bounds are inclusive; a non-numeric override is rejected the
 * same way as an out-of-range one, with the key in the message and never the value (a misrouted secret would otherwise reach
 * the crash log).
 */
fun requireConfigInt(config: ApplicationConfig, key: String, min: Int, max: Int = Int.MAX_VALUE): Int {
    val raw = config.property(key).getString()
    val value = raw.toIntOrNull()
    if (value == null || value < min || value > max) {
        error("Config \"$key\" must be an integer ${bounds(min.toLong(), max.toLong(), Int.MAX_VALUE.toLong())} (the value is not echoed)")
    }
    return value
}

/** The [requireConfigInt] sibling for the `Long`-typed duration/interval settings. */
fun requireConfigLong(config: ApplicationConfig, key: String, min: Long, max: Long = Long.MAX_VALUE): Long {
    val raw = config.property(key).getString()
    val value = raw.toLongOrNull()
    if (value == null || value < min || value > max) {
        error("Config \"$key\" must be an integer ${bounds(min, max, Long.MAX_VALUE)} (the value is not echoed)")
    }
    return value
}

/**
 * The [requireConfigInt] sibling for an on/off switch: exactly `true` or `false` (no trimming, no `yes`/`1`, no case folding), anything
 * else refuses startup in EVERY mode, naming the key and never echoing the value.
 */
fun requireConfigBoolean(config: ApplicationConfig, key: String): Boolean =
    config.propertyOrNull(key)?.getString()?.toBooleanStrictOrNull()
        ?: error("Config \"$key\" must be true or false (the value is not echoed)")

/**
 * The [requireConfigBoolean] sibling for a switch whose documented default is "none": an absent or blank value is `null` (the caller
 * applies its default, e.g. `http.exposeOpenApi` follows the mode), anything else must be exactly `true` or `false`.
 */
fun optionalConfigBoolean(config: ApplicationConfig, key: String): Boolean? =
    if (config.propertyOrNull(key)?.getString().isNullOrBlank()) null else requireConfigBoolean(config, key)

private fun bounds(min: Long, max: Long, unbounded: Long): String =
    if (max == unbounded) ">= $min" else "between $min and $max"
