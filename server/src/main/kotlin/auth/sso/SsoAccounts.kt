package ch.nokillswit.auth.sso

import ch.nokillswit.users.UserService

/**
 * [reason] is a constant (`not_linked`), never account data: it reaches an audit line. [userId] is the ACTIVE account that holds the
 * identity when there is one (it was refused for its email, role or MFA): the audit line says which account the refusal concerned. It
 * is never part of an answer.
 */
internal class SsoAccountRefusedException(val reason: String, val userId: Long? = null) : RuntimeException(reason)

/** The account a verified ID token resolved to and the credential revision the hand-off will be bound to. */
internal class SsoResolved(val userId: UInt, val credentialRevision: Long)

/**
 * Matches a VERIFIED ID token to a Hammurabi account (the user's decision of 2026-12-02: the stored subject AND the verified email
 * both have to match, `.claude/docs/security.md` "SSO login (OIDC)"). `findSsoUser` is the only matcher: it filters on the issuer, the
 * subject and the active flag, compares the email canonically and refuses an ADMIN or an email-MFA account, so none of those is ever
 * resolved here, and an unlinked subject, a deleted account and a mismatched email are all the same refusal to the browser (nothing says
 * which). The AUDIT line can say which account it concerned: when the match fails, one more read ([UserService.ssoHolder], on the refusal
 * path only) finds the active account holding the issuer and subject, whatever its email, role or MFA, so a refusal that points at a real
 * account is attributable (`userId`) while an unknown subject carries none.
 */
internal class SsoAccounts(private val users: UserService) {
    suspend fun resolve(issuer: String, token: VerifiedIdToken): SsoResolved {
        val (userId, user) = users.findSsoUser(issuer, token.subject, token.email)
            ?: throw SsoAccountRefusedException("not_linked", users.ssoHolder(issuer, token.subject)?.toLong())
        return SsoResolved(userId, user.credentialRevision)
    }
}
