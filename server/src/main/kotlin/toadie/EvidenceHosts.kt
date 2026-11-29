package ch.nokillswit.toadie

import ch.nokillswit.infra.outbound.isDnsName

/** The most entries `TOADIE_EVIDENCE_HOSTS` takes: a handful of CI and review systems, not a catalogue. */
internal const val MAX_EVIDENCE_HOSTS = 50

/**
 * `TOADIE_EVIDENCE_HOSTS` (`toadie.evidenceHosts`): the hosts whose evidence addresses this deployment draws as a LINK. Any Toadie
 * user (D2) or runner key can plant an evidence address, and Toadie logins are not linked to Hammurabi users, so a link to an
 * arbitrary host is a phishing path for every reader: unset (the default) means no evidence link at all, only the host as text.
 *
 * An entry is an exact ASCII DNS name with at least two labels (`ci.example.com`), or `*.` and such a name (`*.example.com`): any
 * subdomain at any depth, never the apex itself. Matching is case-insensitive. Nothing here ever connects to a host.
 */
class EvidenceHosts private constructor(val entries: List<String>) {
    private val exact: Set<String> = entries.filterNot { it.startsWith(WILDCARD) }.toSet()

    /** Each wildcard entry as the `.suffix` a subdomain ends with (so `evilexample.com` can never match `*.example.com`). */
    private val suffixes: List<String> = entries.filter { it.startsWith(WILDCARD) }.map { it.removePrefix("*") }

    /** True when [host] (already a DNS name; any case) is listed exactly or is a subdomain of a listed wildcard. */
    fun matches(host: String): Boolean {
        val name = host.lowercase()
        return name in exact || suffixes.any { name.endsWith(it) }
    }

    override fun toString(): String = "EvidenceHosts($entries)"

    companion object {
        private const val WILDCARD = "*."
        private const val ASCII_LIMIT = 0x80
        val NONE = EvidenceHosts(emptyList())

        /**
         * Parses the comma-separated [raw] list of [key]. Blank means none. A malformed entry refuses startup, named by its POSITION and
         * the key, never by its value (an operator's typo may be anything); more than [MAX_EVIDENCE_HOSTS] entries refuse too.
         */
        fun parse(raw: String, key: String): EvidenceHosts {
            if (raw.isBlank()) return NONE
            val parts = raw.split(',').map { it.trim() }
            check(parts.size <= MAX_EVIDENCE_HOSTS) { "Config \"$key\" takes at most $MAX_EVIDENCE_HOSTS entries" }
            val entries = parts.mapIndexed { index, part ->
                check(part.isNotEmpty()) { "Config \"$key\": entry ${index + 1} is empty (a stray comma?)" }
                val name = part.lowercase().removePrefix(WILDCARD)
                // The ASCII test is on the RAW entry: some non-ASCII letters (the Kelvin sign) lower-case to ASCII ones.
                check(part.all { it.code < ASCII_LIMIT } && isDnsName(name) && '.' in name) {
                    "Config \"$key\": entry ${index + 1} must be an ASCII DNS host name of at least two labels, " +
                        "or *. and one (no IP literal, port, path or scheme)"
                }
                part.lowercase()
            }
            return EvidenceHosts(entries.distinct())
        }
    }
}
