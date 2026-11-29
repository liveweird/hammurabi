package ch.nokillswit.adrs

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.orNotFound
import ch.nokillswit.infra.revision.expectedRevision
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.resources.put
import io.ktor.server.response.respond
import io.ktor.server.routing.Route

/**
 * `PUT /api/v1/adrs/{id}/enforcement` (1.4.0, `adr-model.md` "Applies to and enforcement"), mounted inside the per-user `adr-write` bucket
 * by [configureAdrRoutes]. Order: the ADR's standing (404), the coarse guard (403), the `X-Expected-Revision` header (400), the body's
 * shape (400), then the service: the terminal ADR (409), the stale revision (409), the per-status verdict (403), the reason (400), the
 * remaining 400s, the typed 503 of a deployment without Toadie and, for a scope new to an ADR in review or in force, Toadie's own check
 * (outside any lock: 400 with diagnostics, 429, typed 503). Audited as `adr.enforcement_changed` after the commit, only on a change.
 */
internal fun Route.adrEnforcement(adrService: AdrService) {
    put<AdrsRoute.Id.Enforcement> { route ->
        val id = route.parent.id
        val caller = call.caller()
        requireMayEdit(adrService.standing(id, caller).orNotFound("ADR"))
        val expected = call.expectedRevision()
        val request = normalizedEnforcementRequest(call.receive())
        adrService.replaceEnforcement(id, caller, expected, request)?.let {
            audit(
                "adr.enforcement_changed",
                "byUserId" to caller.userId.toLong(),
                "adrId" to it.id.toLong(),
                "number" to it.number,
                "revision" to it.revision,
                "changed" to it.changed.joinToString(","),
                "amended" to it.amended,
            )
        }
        call.respond(HttpStatusCode.NoContent)
    }
}
