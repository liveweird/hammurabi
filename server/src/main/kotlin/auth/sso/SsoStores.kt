package ch.nokillswit.auth.sso

import java.security.MessageDigest

/** Every hand-off code is exactly this long: 32 random bytes, unpadded base64url (see [randomSsoToken]). */
internal const val MAX_SSO_HANDOFF_CODE_LENGTH = 43

private const val HANDOFF_TTL_MILLIS = 60_000L
private const val DEFAULT_MAX_TRACKED = 10_000

/** What a hand-off code stands for: the account, the credential revision it was minted under and the browser it is bound to. */
internal class SsoHandoff(
    val userId: UInt,
    val credentialRevision: Long,
    val bindHash: ByteArray,
    val expiresAt: Long,
) {
    // Never printed beyond the id: a hand-off is an identity assertion.
    override fun toString() = "SsoHandoff(userId=$userId)"
}

/**
 * The process's own memory of the SSO flow (`.claude/docs/security.md` "Per-process state": a restart only means signing in again).
 *
 *  - **Seen states** ([firstUse]): the attempt `state`s a callback has already redeemed, so ONE reusable attempt cookie cannot drive
 *    more than one token-endpoint request. The cookie itself stays stateless; only a state that passed the cookie's signature, expiry
 *    and state comparison is ever recorded, so forged cookies cannot grow the set (a genuine cookie minted through `/start` can, one
 *    entry per callback, throttled by the per-IP bucket). An entry lives until its cookie's own expiry and the set holds at most
 *    [maxSeen]; when it is full the OLDEST entry is dropped (Toadie's `SsoSeenStates`): a full set must never refuse a sign-in, and
 *    eviction can only let the evicted attempt's cookie be redeemed once more inside its ten minutes, which is the exposure a
 *    restart has anyway.
 *  - **Hand-offs** ([issue], [consumeIfBound]): the single-use 60 s code the callback leaves in the URL fragment, bound to the
 *    browser by a hash of a secret only its attempt cookie holds. Reached only AFTER the provider authenticated a user, so
 *    pre-authentication traffic can never fill it; when it is full a new one is refused ([CapacityExceededException]), never an
 *    older one dropped (that would end someone else's sign-in).
 */
internal class SsoStores(
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxHandoffs: Int = DEFAULT_MAX_TRACKED,
    private val maxSeen: Int = DEFAULT_MAX_TRACKED,
) {
    class CapacityExceededException : RuntimeException("SSO hand-off capacity is exhausted")

    init {
        require(maxHandoffs >= 1 && maxSeen >= 1) { "the SSO stores need room for at least one entry" }
    }

    // Insertion-ordered: the first key is the oldest entry (the seen states all live for one cookie TTL, so also the soonest to expire).
    private val handoffs = LinkedHashMap<String, SsoHandoff>()
    private val seen = LinkedHashMap<String, Long>()
    private val lock = Any()

    /** True the first time [state] is presented (it is now recorded until [expiresAt]); false for a repeat. Never refuses. */
    fun firstUse(state: String, expiresAt: Long): Boolean = synchronized(lock) {
        prune()
        if (state in seen) return false
        if (seen.size >= maxSeen) seen.remove(seen.keys.first())
        seen[state] = expiresAt
        true
    }

    fun issue(userId: UInt, credentialRevision: Long, bindHash: ByteArray): String = synchronized(lock) {
        prune()
        if (handoffs.size >= maxHandoffs) throw CapacityExceededException()
        var code: String
        do code = randomSsoToken() while (code in handoffs)
        handoffs[code] = SsoHandoff(userId, credentialRevision, bindHash, clock() + HANDOFF_TTL_MILLIS)
        code
    }

    /** Removes and returns the hand-off for [code] only when it is live AND [expectedBindHash] matches; a wrong browser burns nothing. */
    fun consumeIfBound(code: String, expectedBindHash: ByteArray): SsoHandoff? = synchronized(lock) {
        val handoff = handoffs[code]?.takeIf { it.expiresAt > clock() } ?: return null
        if (!MessageDigest.isEqual(handoff.bindHash, expectedBindHash)) return null
        handoffs.remove(code)
        handoff
    }

    private fun prune() {
        val now = clock()
        handoffs.values.removeIf { it.expiresAt <= now }
        seen.values.removeIf { it <= now }
    }
}
