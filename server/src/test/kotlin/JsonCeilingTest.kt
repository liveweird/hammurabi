package ch.nokillswit

import ch.nokillswit.infra.json.DEPTH_CEILING_TEXT
import ch.nokillswit.infra.json.MAX_RESPONSE_DEPTH
import ch.nokillswit.infra.json.NODE_CEILING_TEXT
import ch.nokillswit.infra.json.RESPONSE_BYTES_PER_NODE
import ch.nokillswit.infra.json.defaultMaxResponseNodes
import ch.nokillswit.infra.json.jsonCeilingBreach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

private const val NO_LIMIT = Long.MAX_VALUE

/**
 * The structural ceilings on an upstream JSON response (`infra/json/JsonCeiling.kt`, ported from Flow's `NodeCeiling.kt` and its
 * `JiraResponseNodeCeilingTest`): the scan counts tokens and nesting outside strings exactly. What the Toadie client does with a
 * breach is `ToadieClientFailureTest`'s.
 */
class JsonCeilingTest {
    private fun bytes(json: String) = json.toByteArray(Charsets.UTF_8)

    private fun nested(depth: Int) = "[".repeat(depth) + "]".repeat(depth)

    @Test
    fun `the scan counts containers, entries and separators outside strings, exactly`() {
        // { : , : [ , ] } = 1 brace + 2 colons + 1 comma + 1 bracket + 1 comma: 6 in all.
        val document = bytes("""{"a":1,"b":[2,3]}""")
        assertNull(jsonCeilingBreach(document, 6))
        assertEquals(NODE_CEILING_TEXT, jsonCeilingBreach(document, 5))
        assertNull(jsonCeilingBreach(bytes("[]"), 1))
        assertEquals(NODE_CEILING_TEXT, jsonCeilingBreach(bytes("[]"), 0))
    }

    @Test
    fun `structural characters inside strings, escaped quotes and multi-byte text are neither counted nor nested`() {
        val hostile = """{"a":"{[:,{[:,","b":"say \"hi\", {x}\\","c":"zażółć gęślą jaźń, {:}","d":"[[[[[[[["}"""
        // The real tokens: the opening brace, four colons and three commas: 8.
        assertNull(jsonCeilingBreach(bytes(hostile), 8, depthLimit = 1))
        assertEquals(NODE_CEILING_TEXT, jsonCeilingBreach(bytes(hostile), 7, depthLimit = 1))
    }

    @Test
    fun `nesting past the depth ceiling is refused, at exactly one level over`() {
        assertNull(jsonCeilingBreach(bytes(nested(MAX_RESPONSE_DEPTH)), NO_LIMIT))
        assertEquals(DEPTH_CEILING_TEXT, jsonCeilingBreach(bytes(nested(MAX_RESPONSE_DEPTH + 1)), NO_LIMIT))
        // Siblings do not nest: closing a level frees it.
        assertNull(jsonCeilingBreach(bytes("[" + "[],".repeat(10_000) + "[]]"), NO_LIMIT))
        // A stray closer cannot take the depth below zero and hide the openers after it.
        assertEquals(DEPTH_CEILING_TEXT, jsonCeilingBreach(bytes("]]]]" + "[".repeat(MAX_RESPONSE_DEPTH + 1)), NO_LIMIT))
        assertEquals(DEPTH_CEILING_TEXT, jsonCeilingBreach(bytes("[".repeat(100_000)), NO_LIMIT))
    }

    @Test
    fun `the default ceiling is one token per eight bytes, 128 Ki tokens at the 1 MiB cap`() {
        assertEquals(8L, RESPONSE_BYTES_PER_NODE)
        assertEquals(128L * 1024, defaultMaxResponseNodes(1024L * 1024))
        assertEquals(512, MAX_RESPONSE_DEPTH)
    }
}
