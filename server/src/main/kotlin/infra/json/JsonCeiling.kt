package ch.nokillswit.infra.json

// The structural ceilings on ONE upstream JSON response (`.claude/docs/security.md` "Outbound HTTP calls"), ported from Flow's
// `fetch/NodeCeiling.kt`. A byte cap bounds the WIRE size, but a document is held parsed as a tree, and a document of minimal
// objects parses to ~30x its size, while a deeply nested one overflows the parser's (and `toString()`'s) stack with a
// `StackOverflowError` no `catch (Exception)` sees. Both are bounded by one pass over the raw bytes BEFORE they are decoded, so a
// hostile document is refused while it is still only its wire size.

/** Structural tokens a document may carry per wire byte: one node per [RESPONSE_BYTES_PER_NODE] bytes, 0.125 a byte. */
internal const val RESPONSE_BYTES_PER_NODE = 8L

/** The node ceiling that goes with a byte cap of [maxResponseBytes]: 131,072 tokens at 1 MiB. */
internal fun defaultMaxResponseNodes(maxResponseBytes: Long): Long = maxResponseBytes / RESPONSE_BYTES_PER_NODE

/** The deepest nesting a response may have (the contract's answers nest at most 6 levels). */
internal const val MAX_RESPONSE_DEPTH = 512

/** The constant failure texts of the two ceilings, never a host value. */
internal const val NODE_CEILING_TEXT = "response over the node ceiling"
internal const val DEPTH_CEILING_TEXT = "response over the depth ceiling"

private const val QUOTE = '"'.code.toByte()
private const val BACKSLASH = '\\'.code.toByte()
private const val OPEN_BRACE = '{'.code.toByte()
private const val CLOSE_BRACE = '}'.code.toByte()
private const val OPEN_BRACKET = '['.code.toByte()
private const val CLOSE_BRACKET = ']'.code.toByte()
private const val COLON = ':'.code.toByte()
private const val COMMA = ','.code.toByte()

private fun Byte.isOpener(): Boolean = this == OPEN_BRACE || this == OPEN_BRACKET

private fun Byte.isCloser(): Boolean = this == CLOSE_BRACE || this == CLOSE_BRACKET

/** A token that costs the tree an object: a container, an entry's colon or an element's comma. */
private fun Byte.isSeparator(): Boolean = this == COLON || this == COMMA

/**
 * The constant text of the ceiling [bytes] (a UTF-8 JSON document) breaches, else null: more than [nodeLimit] structural tokens
 * ([NODE_CEILING_TEXT]) or nesting deeper than [depthLimit] ([DEPTH_CEILING_TEXT]).
 *
 * The tokens are every opening `{` or `[`, `:` and `,` outside a string: roughly one per value, entry or list slot the tree will
 * hold (a proxy for its size, not an exact object count). The depth is the open containers outside strings. One pass, no decoding (a
 * UTF-8 multi-byte character's bytes are all above 0x7F, so they never read as a structural byte or a quote), no allocation, stopping
 * at the first breach. Not a validator: malformed JSON is still the parser's to refuse (a stray closer cannot take the depth below
 * zero, so it never hides a later opener).
 */
internal fun jsonCeilingBreach(bytes: ByteArray, nodeLimit: Long, depthLimit: Int = MAX_RESPONSE_DEPTH): String? {
    var nodes = 0L
    var depth = 0
    var inString = false
    var escaped = false
    for (b in bytes) {
        if (inString) {
            when {
                escaped -> escaped = false
                b == BACKSLASH -> escaped = true
                b == QUOTE -> inString = false
            }
            continue
        }
        when {
            b == QUOTE -> inString = true
            b.isOpener() -> {
                nodes++
                if (++depth > depthLimit) return DEPTH_CEILING_TEXT
            }
            b.isCloser() -> if (depth > 0) depth--
            b.isSeparator() -> nodes++
        }
        if (nodes > nodeLimit) return NODE_CEILING_TEXT
    }
    return null
}
