package ch.nokillswit

import ch.nokillswit.infra.config.optionalConfigBoolean
import ch.nokillswit.infra.config.requireConfigBoolean
import io.ktor.server.config.MapApplicationConfig
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `requireConfigBoolean` and `optionalConfigBoolean` (`infra/config/Config.kt`): exactly `true` or `false`, a refusal that names the key
 * and never the value; and a source pin that no other config site parses a boolean by hand (checkup C-DRY-2).
 */
class RequireConfigBooleanTest {
    private val repoRoot = File(System.getProperty("repo.root") ?: "..")

    private fun read(value: String) = requireConfigBoolean(MapApplicationConfig("some.switch" to value), "some.switch")

    @Test
    fun `true and false are the only values`() {
        assertTrue(read("true"))
        assertFalse(read("false"))
    }

    @Test
    fun `anything else is refused naming the key and never the value`() {
        for (value in listOf("", " true", "true ", "TRUE", "yes", "1", "s3cr3t-looking-value")) {
            val failure = assertFailsWith<IllegalStateException>("value \"$value\"") { read(value) }
            val message = failure.message.orEmpty()
            assertTrue("Config \"some.switch\"" in message, message)
            assertFalse("s3cr3t" in message, message)
        }
    }

    @Test
    fun `an absent key is the same refusal, not a different exception`() {
        val failure = assertFailsWith<IllegalStateException> { requireConfigBoolean(MapApplicationConfig(), "some.switch") }
        assertTrue("Config \"some.switch\"" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun `the optional reader takes blank or absent as none and is strict about everything else`() {
        assertNull(optionalConfigBoolean(MapApplicationConfig(), "some.switch"))
        assertNull(optionalConfigBoolean(MapApplicationConfig("some.switch" to ""), "some.switch"))
        assertNull(optionalConfigBoolean(MapApplicationConfig("some.switch" to "  "), "some.switch"))
        assertEquals(true, optionalConfigBoolean(MapApplicationConfig("some.switch" to "true"), "some.switch"))
        assertEquals(false, optionalConfigBoolean(MapApplicationConfig("some.switch" to "false"), "some.switch"))
        for (value in listOf("True", "yes", "0", " true", "s3cr3t-looking-value")) {
            val failure = assertFailsWith<IllegalStateException>("value \"$value\"") {
                optionalConfigBoolean(MapApplicationConfig("some.switch" to value), "some.switch")
            }
            assertTrue("Config \"some.switch\"" in failure.message.orEmpty(), failure.message)
            assertFalse("s3cr3t" in failure.message.orEmpty(), failure.message)
        }
    }

    @Test
    fun `the source pin recognises every spelling it is meant to catch`() {
        val spellings = listOf(
            "x.getString().toBoolean()", "x.toBooleanStrict()", "x.toBooleanStrictOrNull()", "map(String::toBoolean)", "v == \"true\"",
            "v.equals(\"false\", true)",
        )
        for (line in spellings) {
            assertTrue(HAND_PARSE.containsMatchIn(line), line)
        }
        assertFalse(HAND_PARSE.containsMatchIn("val enabled = requireConfigBoolean(config, \"a.b\")"))
    }

    /** A hand-written boolean parse on a config value is how `SMTP_STARTTLS=False` once meant "off" without a word. */
    @Test
    fun `no main source parses a config boolean by hand`() {
        // QueryParams reads the query string, not config.
        val allowed = setOf("infra/config/Config.kt", "infra/paging/QueryParams.kt")
        val parse = HAND_PARSE
        val offenders = listOf("server/src/main/kotlin", "core/src").flatMap { root ->
            val sources = File(repoRoot, root)
            sources.walkTopDown()
                .filter { it.isFile && it.extension == "kt" && it.relativeTo(sources).invariantSeparatorsPath !in allowed }
                .flatMap { file ->
                    file.readLines().withIndex().filter { (_, line) -> parse.containsMatchIn(line) }.map { "${file.name}:${it.index + 1}" }
                }
                .toList()
        }
        assertEquals(emptyList(), offenders, "config booleans go through requireConfigBoolean / optionalConfigBoolean")
    }

    private companion object {
        val HAND_PARSE = Regex("""\.toBoolean(Strict(OrNull)?)?\b|::toBoolean|== "(true|false)"|equals\("(true|false)"""")
    }
}
