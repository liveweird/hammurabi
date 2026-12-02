package ch.nokillswit

import ch.nokillswit.auth.sso.MAX_SSO_HANDOFF_CODE_LENGTH
import ch.nokillswit.auth.sso.SsoStateCookie
import ch.nokillswit.auth.sso.SsoStores
import ch.nokillswit.auth.sso.SSO_COOKIE_NAME
import ch.nokillswit.auth.sso.SSO_HOST_COOKIE_NAME
import ch.nokillswit.auth.sso.bindHash
import ch.nokillswit.auth.sso.clientSecretBasic
import ch.nokillswit.auth.sso.pkceChallenge
import ch.nokillswit.auth.sso.randomSsoToken
import ch.nokillswit.auth.sso.ssoCookieName
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The SSO flow's own memory and its attempt cookie (`auth/sso/SsoStores.kt`, `SsoStateCookie.kt`): the seen states evict the oldest
 * instead of refusing (Toadie's `SsoSeenStates`), the hand-offs are single use and refuse when full, and the cookie is signed,
 * expiring and named for this application.
 */
class SsoStoresTest {
    // --- seen states ---

    @Test
    fun `a state is redeemed once, and an expired one is forgotten`() {
        var now = 1_000L
        val stores = SsoStores(clock = { now })
        assertTrue(stores.firstUse("state-a", now + 100))
        assertFalse(stores.firstUse("state-a", now + 100), "a repeat is refused while the entry lives")
        now += 101
        assertTrue(stores.firstUse("state-a", now + 100), "the entry expired with its cookie")
    }

    @Test
    fun `a full set of seen states evicts the oldest instead of refusing a sign-in`() {
        val now = 1_000L
        val stores = SsoStores(clock = { now }, maxSeen = 2)
        assertTrue(stores.firstUse("state-a", now + 100))
        assertTrue(stores.firstUse("state-b", now + 100))
        assertTrue(stores.firstUse("state-c", now + 100), "full: the oldest (a) makes room, c is NOT refused")
        assertFalse(stores.firstUse("state-c", now + 100))
        assertFalse(stores.firstUse("state-b", now + 100), "b survived the eviction")
        assertTrue(stores.firstUse("state-a", now + 100), "a was evicted: its cookie could be redeemed once more, never refused")
        // Expired entries go first, so a live one is dropped only when the set is genuinely full of live ones.
        val clock = longArrayOf(1_000L)
        val sweeping = SsoStores(clock = { clock[0] }, maxSeen = 2)
        assertTrue(sweeping.firstUse("old", 1_050))
        assertTrue(sweeping.firstUse("live", 5_000))
        clock[0] = 1_100
        assertTrue(sweeping.firstUse("new", 5_000))
        assertFalse(sweeping.firstUse("live", 5_000), "the expired entry made the room, not the live one")
    }

    @Test
    fun `a store with no room is a programming error`() {
        assertFailsWith<IllegalArgumentException> { SsoStores(maxSeen = 0) }
        assertFailsWith<IllegalArgumentException> { SsoStores(maxHandoffs = 0) }
    }

    // --- hand-offs ---

    @Test
    fun `hand-offs are single use, bound to a browser, bounded and short-lived`() {
        var now = 1_000L
        val stores = SsoStores(clock = { now }, maxHandoffs = 1)
        val binding = bindHash("browser-secret")
        val code = stores.issue(7u, 3, binding)
        assertEquals(MAX_SSO_HANDOFF_CODE_LENGTH, code.length)
        assertFailsWith<SsoStores.CapacityExceededException> { stores.issue(8u, 4, binding) }
        assertNull(stores.consumeIfBound("no-such-code", binding))
        assertNull(stores.consumeIfBound(code, bindHash("another-browser")), "a wrong browser burns nothing")
        val handoff = assertNotNull(stores.consumeIfBound(code, binding))
        assertEquals(7u, handoff.userId)
        assertEquals(3, handoff.credentialRevision)
        assertTrue(handoff.bindHash.contentEquals(binding))
        assertEquals("SsoHandoff(userId=7)", handoff.toString())
        assertNull(stores.consumeIfBound(code, binding), "hand-offs are single use")

        val expiring = stores.issue(9u, 5, binding)
        now += 60_001
        assertNull(stores.consumeIfBound(expiring, binding))
        assertNotNull(stores.issue(10u, 6, binding), "the expired one made room")
    }

    @Test
    fun `hand-off codes are 256 random bits that never repeat`() {
        val stores = SsoStores()
        val binding = bindHash("b")
        val codes = (1..200).map { stores.issue(1u, 0, binding) }.toSet()
        assertEquals(200, codes.size)
        assertTrue(codes.all { it.length == MAX_SSO_HANDOFF_CODE_LENGTH && it.all { c -> c.isLetterOrDigit() || c == '-' || c == '_' } })
        assertEquals(MAX_SSO_HANDOFF_CODE_LENGTH, randomSsoToken().length)
    }

    // --- the attempt cookie ---

    private val now = Instant.parse("2026-01-01T00:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    @Test
    fun `the attempt cookie is signed, bound to this application's key and expires after ten minutes`() {
        val cookie = SsoStateCookie("jwt-secret", clock)
        val attempt = cookie.newAttempt()
        assertEquals(now.toEpochMilli() + 600_000, attempt.exp)
        assertEquals(4, setOf(attempt.state, attempt.nonce, attempt.verifier, attempt.bind).size, "four independent secrets")
        val sealed = cookie.seal(attempt)
        val opened = assertNotNull(cookie.open(sealed))
        assertEquals(
            listOf(attempt.state, attempt.nonce, attempt.verifier, attempt.bind),
            listOf(opened.state, opened.nonce, opened.verifier, opened.bind),
        )
        val genuine = Base64.getUrlDecoder().decode(sealed.substringAfter('.'))
        val flipped = genuine.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 1).toByte() }
        assertNull(cookie.open(sealed.substringBefore('.') + "." + encoder.encodeToString(flipped)), "a tampered signature")
        assertNull(SsoStateCookie("another-secret", clock).open(sealed), "another deployment's key")
        assertNull(SsoStateCookie("jwt-secret", Clock.fixed(now.plusSeconds(601), ZoneOffset.UTC)).open(sealed), "past its ten minutes")
        assertNotNull(SsoStateCookie("jwt-secret", Clock.fixed(now.plusSeconds(599), ZoneOffset.UTC)).open(sealed))
        assertEquals(43, pkceChallenge(attempt.verifier).length)
        assertNotEquals(attempt.verifier, pkceChallenge(attempt.verifier))
    }

    @Test
    fun `a non-canonical twin of a genuine signature is refused although it decodes to the same bytes`() {
        val cookie = SsoStateCookie("jwt-secret", clock)
        // The last of a 43-character unpadded base64url signature carries 2 bits the decoder discards: of its four spellings only one is
        // canonical. Whatever the signature ends in, every other spelling must be refused (the flake of tampering "the last character").
        repeat(40) {
            val sealed = cookie.seal(cookie.newAttempt())
            val payload = sealed.substringBefore('.')
            val signature = sealed.substringAfter('.')
            assertNotNull(cookie.open(sealed))
            val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
            val group = alphabet.indexOf(signature.last()) and 3.inv()
            for (twin in alphabet.substring(group, group + 4).filter { it != signature.last() }) {
                val forged = signature.dropLast(1) + twin
                assertTrue(
                    Base64.getUrlDecoder().decode(forged).contentEquals(Base64.getUrlDecoder().decode(signature)),
                    "the premise: the JDK decoder reads both spellings as the same bytes",
                )
                assertNull(cookie.open("$payload.$forged"), "non-canonical spelling $twin refused")
            }
        }
    }

    @Test
    fun `a cookie value that is not exactly a sealed attempt opens to nothing`() {
        val cookie = SsoStateCookie("jwt-secret", clock)
        val sealed = cookie.seal(cookie.newAttempt())
        val payload = sealed.substringBefore('.')
        val signature = sealed.substringAfter('.')
        for (bad in listOf(null, "", "x".repeat(2049), "no-dot", "$sealed.extra", "$payload.%%%", "$payload.", ".$signature")) {
            assertNull(cookie.open(bad), "refused: ${bad?.take(20)}")
        }
        // Signed with the right key (derived under the label `hammurabi-sso-state`, forged here independently of the class) but
        // not an attempt: refused. The first forgery is a well-formed attempt, so the label is pinned too.
        fun attempt(exp: Long) = "{\"state\":\"s\",\"nonce\":\"n\",\"verifier\":\"v\",\"bind\":\"b\",\"exp\":$exp}"
        val valid = attempt(now.toEpochMilli() + 1_000)
        assertEquals("s", cookie.open(forge("jwt-secret", valid.toByteArray()))?.state)
        assertNull(cookie.open(forge("jwt-secret", valid.replace("\"exp\"", "\"extra\":1,\"exp\"").toByteArray())), "an unknown member")
        assertNull(cookie.open(forge("jwt-secret", "{\"state\":1}".toByteArray())), "not an attempt")
        assertNull(cookie.open(forge("jwt-secret", attempt(now.toEpochMilli() - 1).toByteArray())), "expired")
        val notBase64 = encoder.encodeToString(hmac(stateKey("jwt-secret"), "%%%".toByteArray()))
        assertNull(cookie.open("%%%.$notBase64"), "a payload that is not base64")
        assertNull(cookie.open(forge("another-secret", valid.toByteArray())))
    }

    private val encoder = Base64.getUrlEncoder().withoutPadding()

    private fun hmac(key: ByteArray, value: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        doFinal(value)
    }

    private fun stateKey(secret: String) = hmac(secret.toByteArray(), "hammurabi-sso-state".toByteArray())

    private fun forge(secret: String, payloadJson: ByteArray): String {
        val payload = encoder.encodeToString(payloadJson)
        return "$payload.${encoder.encodeToString(hmac(stateKey(secret), payload.toByteArray()))}"
    }

    @Test
    fun `the cookie name is this application's, __Host- prefixed in production`() {
        assertEquals("hammurabi_sso", SSO_COOKIE_NAME)
        assertEquals("__Host-hammurabi_sso", SSO_HOST_COOKIE_NAME)
        assertEquals(SSO_HOST_COOKIE_NAME, ssoCookieName(production = true))
        assertEquals(SSO_COOKIE_NAME, ssoCookieName(production = false))
    }

    @Test
    fun `the token endpoint credentials are form-encoded before they are joined for HTTP Basic`() {
        val expected = "Basic " + Base64.getEncoder().encodeToString("client%3A+id:s%2B%2F+%25%C3%A9".toByteArray())
        assertEquals(expected, clientSecretBasic("client: id", "s+/ %é"))
    }
}
