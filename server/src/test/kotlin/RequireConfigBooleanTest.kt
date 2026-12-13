package ch.nokillswit

import ch.nokillswit.infra.config.requireConfigBoolean
import io.ktor.server.config.MapApplicationConfig
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `requireConfigBoolean` (`infra/config/Config.kt`): exactly `true` or `false`, a refusal that names the key and never the value. */
class RequireConfigBooleanTest {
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
}
