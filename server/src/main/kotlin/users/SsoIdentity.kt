package ch.nokillswit.users

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.orNotFound
import ch.nokillswit.authz.requireAdmin
import ch.nokillswit.infra.ProblemTypes
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.request.receive
import io.ktor.server.resources.delete
import io.ktor.server.resources.get
import io.ktor.server.resources.put
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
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

/**
 * `GET`/`PUT`/`DELETE /api/v1/users/{id}/sso` (`security.md` "SSO login (OIDC)"), ADMIN only, the guard BEFORE the id is read and the body
 * decoded (a non-admin gets a uniform `403` whatever the id or the body). Mounted by the SSO module (`auth/sso/SsoRoutes.kt`, inside
 * `authenticate {}`, in both modes) so its validated [issuer] is the only issuer an administrator can assign; null = the sign-in is off.
 * The PUT is `{subject}` (the issuer is the deployment's, never the caller's) and answers `204`; the GET answers `{identity}` with the
 * issuer, which is why the two shapes differ on purpose. A write that changes the stored identity bumps `credential_revision`
 * (`persistence.md` "The Okta identity (V29)"). The audit lines name the subject by [subjectDigest], a KEYED digest the SSO module
 * supplies (`auth/AuditDigest.kt`; `users/` never imports `auth/`), never by its text.
 */
internal fun Route.ssoIdentityRoutes(users: UserService, issuer: String?, subjectDigest: (String) -> String) {
    get<Users.Id.Sso> { route ->
        requireAdmin(call.caller())
        val standing = users.ssoIdentity(route.parent.id).orNotFound("User")
        call.respond(HttpStatusCode.OK, SsoIdentityResponse(standing.identity))
    }
    put<Users.Id.Sso> { route ->
        val caller = call.caller()
        requireAdmin(caller)
        val request = call.receive<SsoIdentityUpdateRequest>()
        validateSsoSubject(request.subject)
        val configuredIssuer = issuer ?: throw ConflictException("Okta sign-in is disabled", ProblemTypes.SSO_DISABLED)
        when (users.assignSsoIdentity(route.parent.id, configuredIssuer, request.subject)) {
            SsoAssignment.NOT_FOUND -> throw NotFoundException("User not found")
            SsoAssignment.INELIGIBLE -> throw ConflictException(
                "Administrator and email-MFA accounts cannot use Okta sign-in",
                ProblemTypes.SSO_INELIGIBLE,
            )
            SsoAssignment.IDENTITY_CONFLICT -> throw ConflictException(
                "This Okta identity is already assigned to another account",
                ProblemTypes.SSO_IDENTITY_CONFLICT,
            )
            SsoAssignment.ASSIGNED -> audit(
                "user.sso_assigned",
                "byUserId" to caller.userId.toLong(),
                "targetUserId" to route.parent.id.toLong(),
                "subjectDigest" to subjectDigest(request.subject),
            )
            // The same identity again: nothing written, nothing audited, no revision bump.
            SsoAssignment.UNCHANGED -> Unit
        }
        call.respond(HttpStatusCode.NoContent)
    }
    delete<Users.Id.Sso> { route ->
        val caller = call.caller()
        requireAdmin(caller)
        val removed = users.removeSsoIdentity(route.parent.id) ?: throw NotFoundException("Okta identity not found")
        audit(
            "user.sso_unlinked",
            "byUserId" to caller.userId.toLong(),
            "targetUserId" to route.parent.id.toLong(),
            "subjectDigest" to subjectDigest(removed.subject),
        )
        call.respond(HttpStatusCode.NoContent)
    }
}
