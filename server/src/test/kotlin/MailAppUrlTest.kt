package ch.nokillswit

import ch.nokillswit.infra.mail.validatedAppUrlOrigin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** `validatedAppUrlOrigin` (`infra/mail/Mail.kt`): the boot-time shape check of the origin the reset link is built from. */
class MailAppUrlTest {
    @Test
    fun `blank is no origin and an https origin is trimmed of its trailing slash and keeps its port`() {
        assertNull(validatedAppUrlOrigin("", development = false))
        assertNull(validatedAppUrlOrigin("   ", development = true))
        assertEquals("https://hammurabi.example.com", validatedAppUrlOrigin("https://hammurabi.example.com/", development = false))
        assertEquals("https://hammurabi.example.com", validatedAppUrlOrigin("https://hammurabi.example.com", development = false))
        assertEquals(
            "https://hammurabi.example.com:8443",
            validatedAppUrlOrigin("https://hammurabi.example.com:8443/", development = false),
        )
        assertEquals("https://h:65535", validatedAppUrlOrigin("https://h:65535", development = false))
    }

    @Test
    fun `http is a development-only scheme`() {
        assertEquals("http://localhost:8090", validatedAppUrlOrigin("http://localhost:8090", development = true))
        assertFailsWith<IllegalStateException> { validatedAppUrlOrigin("http://localhost:8090", development = false) }
    }

    @Test
    fun `the scheme is case-insensitive and normalised to lower case`() {
        assertEquals("https://Hammurabi.Example.com", validatedAppUrlOrigin("HTTPS://Hammurabi.Example.com/", development = false))
        assertEquals("http://h", validatedAppUrlOrigin("Http://h", development = true))
        assertFailsWith<IllegalStateException> { validatedAppUrlOrigin("HTTP://h", development = false) }
    }

    @Test
    fun `an empty, zero or out-of-range port and every non-origin shape are refused`() {
        for (bad in listOf(
            "https://h:", "https://h:/", "https://h:0", "https://h:65536", "https://h:-1",
            "https://h/path", "https://u@h", "https://h?x", "https://h#f", "ftp://h", "not a url", "https:///", "//h", "h",
        )) {
            val failure = assertFailsWith<IllegalStateException>("for '$bad'") { validatedAppUrlOrigin(bad, development = true) }
            if (bad.length > 3) assertEquals(false, bad in (failure.message ?: ""), "the message never echoes the value")
        }
        assertFailsWith<IllegalStateException> { validatedAppUrlOrigin("https://" + "h".repeat(2048), development = true) }
    }

    @Test
    fun `no bidirectional control survives the origin, so the rule's url can never carry one (contract 6_4, T-CR-11)`() {
        val controls = listOf('\u061C', '\u200E', '\u200F', '\u2028', '\u2029', '\u202A', '\u202E', '\u2066', '\u2069')
        for (c in controls) {
            for (bad in listOf("https://ham${c}murabi.example.com", "https://${c}h", "https://h:8443$c", "https://h/$c")) {
                assertFailsWith<IllegalStateException>("U+%04X in '%s'".format(c.code, bad.replace(c, '?'))) {
                    validatedAppUrlOrigin(bad, development = true)
                }
            }
        }
    }
}
