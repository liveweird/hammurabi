package ch.nokillswit.users

import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.Serializable

/** Column widths of `users.sso_issuer` / `users.sso_subject` (V29); the issuer bound is the configured issuer's (`SSO_ISSUER`). */
const val MAX_SSO_ISSUER_LENGTH = 512
const val MAX_SSO_SUBJECT_LENGTH = 255

@Serializable
data class SsoIdentity(val issuer: String, val subject: String)

@Serializable
data class SsoIdentityResponse(val identity: SsoIdentity?)

@Serializable
data class SsoIdentityUpdateRequest(val subject: String)

data class SsoIdentityStanding(val identity: SsoIdentity?)

enum class SsoAssignment { ASSIGNED, UNCHANGED, NOT_FOUND, INELIGIBLE, IDENTITY_CONFLICT }

/** OIDC `sub` is opaque and case-sensitive. This surface accepts visible ASCII without trimming or folding. */
internal fun validateSsoSubject(subject: String) {
    if (subject.isEmpty() || subject.length > MAX_SSO_SUBJECT_LENGTH || subject.any { it.code !in 0x21..0x7e }) {
        throw BadRequestException("subject must be 1 to $MAX_SSO_SUBJECT_LENGTH visible ASCII characters")
    }
}
