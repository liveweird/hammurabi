package ch.nokillswit.adrs

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.orNotFound
import ch.nokillswit.infra.paging.SortField
import ch.nokillswit.infra.paging.optionalEnum
import ch.nokillswit.infra.paging.parsePaging
import ch.nokillswit.infra.paging.toPage
import ch.nokillswit.plugins.RateLimits
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.*
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.request.receive
import io.ktor.server.resources.delete
import io.ktor.server.resources.get
import io.ktor.server.resources.href
import io.ktor.server.resources.post
import io.ktor.server.resources.put
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.routing

/** Newest first: `id` is creation order (the `id` ascending tiebreaker `parsePaging` appends then never decides anything). */
private val WAIVER_DEFAULT_SORT = listOf(SortField("id", descending = true))

/**
 * The waiver surface (`/api/v1/adrs/{id}/waivers`, `.claude/docs/adr-model.md` "Waivers", `authorization.md`). Reads and requests are
 * any-authenticated (an open decision log: a missing ADR or waiver is a plain 404 before anything else, and a request has no guard, so no
 * 403). A withdrawal resolves the waiver (404), runs the guard (403) and only then the service judges the state under the ADR row lock
 * (409 `waiver-settled`); a request judges the body (400) before the window and the duplicate under the lock (409); a decision resolves
 * the waiver (404), runs the coarse guard (403, the Approver or ADMIN) BEFORE the body (400) and judges the rest under the lock. An
 * extension (1.8.0) resolves the waiver (404), runs the coarse guard and the no-self-extension check (403, both BEFORE the body, so a
 * non-ADMIN extending their own waiver is 403 whatever the body holds), then the body (400), and under the lock the guard and the
 * self-check again, the same day (a no-op 200), the state (409 `waiver-settled`), the window (409 `waiver-closed`) and the day's bounds
 * (400). All four writes ride the per-user `adr-write` bucket, before every guard. Every mutation audits after its commit, ids only:
 * never the asset, the title, the reason or a note (an extension audits only whether it had one). A denial is the generic `authz.denied`.
 */
fun Application.configureAdrWaiverRoutes() {
    val adrService = attributes[AdrServiceKey]
    val waivers = attributes[AdrWaiverServiceKey]

    routing {
        authenticate {
            waiverReads(waivers)
            rateLimit(RateLimitName(RateLimits.ADR_WRITE)) {
                waiverRequest(adrService, waivers)
                waiverDelete(waivers)
                waiverDecision(waivers)
                waiverExtension(waivers)
            }
        }
    }
}

private fun Route.waiverReads(waivers: AdrWaiverService) {
    get<AdrsRoute.Id.Waivers> { route ->
        val paging = call.parsePaging(sortable = WAIVER_SORT_FIELDS, defaultSort = WAIVER_DEFAULT_SORT)
        val state = call.request.queryParameters.optionalEnum<WaiverState>("state")
        val result = waivers.list(route.parent.id, call.caller(), state, paging) ?: throw NotFoundException("ADR not found")
        call.respond(HttpStatusCode.OK, paging.toPage(result.items, result.total))
    }
    get<AdrsRoute.Id.Waivers.Waiver> { route ->
        val waiver = waivers.read(route.parent.parent.id, route.waiverId, call.caller()).orNotFound("Waiver")
        call.respond(HttpStatusCode.OK, waiver)
    }
}

private fun Route.waiverRequest(adrService: AdrService, waivers: AdrWaiverService) {
    post<AdrsRoute.Id.Waivers> { route ->
        val adrId = route.parent.id
        val caller = call.caller()
        // Any authenticated user requests: the only guard is that the ADR exists (404), then the body (400), then the window and the
        // duplicate under the lock (409).
        if (!adrService.exists(adrId)) throw NotFoundException("ADR not found")
        val request = normalizedWaiverRequest(call.receive())
        val requested = waivers.request(adrId, caller, request)
        audit(
            "adr.waiver_requested",
            "byUserId" to caller.userId.toLong(),
            "adrId" to adrId.toLong(),
            "number" to requested.number,
            "waiverId" to requested.id.toLong(),
        )
        // Read back BEFORE the Location is set: an ADMIN may delete the ADR between the commit and here, which answers 404, never 500.
        val waiver = waivers.read(adrId, requested.id, caller).orNotFound("Waiver")
        call.response.header(
            HttpHeaders.Location,
            call.application.href(AdrsRoute.Id.Waivers.Waiver(AdrsRoute.Id.Waivers(route.parent), requested.id)),
        )
        call.respond(HttpStatusCode.Created, waiver)
    }
}

/** The requester's or an ADMIN's withdrawal of a request that is still pending. */
private fun Route.waiverDelete(waivers: AdrWaiverService) {
    delete<AdrsRoute.Id.Waivers.Waiver> { route ->
        val adrId = route.parent.parent.id
        val caller = call.caller()
        val target = waivers.target(adrId, route.waiverId, caller)
        requireMayDeleteWaiver(caller, target.requestedById)
        val deleted = waivers.delete(adrId, route.waiverId, caller)
        audit(
            "adr.waiver_deleted",
            "byUserId" to caller.userId.toLong(),
            "adrId" to adrId.toLong(),
            "number" to deleted.number,
            "waiverId" to route.waiverId.toLong(),
            "byAdmin" to deleted.byAdmin,
        )
        call.respond(HttpStatusCode.NoContent)
    }
}

/** The Approver's (or an ADMIN's) decision: approve with `until`, reject, or revoke; idempotent on the state it already has. */
private fun Route.waiverDecision(waivers: AdrWaiverService) {
    put<AdrsRoute.Id.Waivers.Waiver.State> { route ->
        val adrId = route.parent.parent.parent.id
        val waiverId = route.parent.waiverId
        val caller = call.caller()
        val target = waivers.target(adrId, waiverId, caller)
        requireMayDecideWaiver(target.standing)
        val request = normalizedWaiverDecision(call.receive())
        val decided = waivers.decide(adrId, waiverId, caller, request)
        if (decided != null) {
            audit(
                "adr.waiver_decided",
                "byUserId" to caller.userId.toLong(),
                "adrId" to adrId.toLong(),
                "number" to decided.number,
                "waiverId" to waiverId.toLong(),
                "from" to decided.from.name,
                "to" to decided.to.name,
                "until" to decided.until,
                "waiverRevision" to decided.waiverRevision,
            )
        }
        call.respond(HttpStatusCode.OK, waivers.read(adrId, waiverId, caller).orNotFound("Waiver"))
    }
}

/** The Approver's (or an ADMIN's) extension of a waiver in force to a later last day; the same day again is a no-op `200`. */
private fun Route.waiverExtension(waivers: AdrWaiverService) {
    put<AdrsRoute.Id.Waivers.Waiver.Until> { route ->
        val adrId = route.parent.parent.parent.id
        val waiverId = route.parent.waiverId
        val caller = call.caller()
        val target = waivers.target(adrId, waiverId, caller)
        requireMayDecideWaiver(target.standing)
        requireMayExtendWaiverOf(target.standing, target.requestedById) // before the body: a self-extension is 403 whatever it holds
        val request = normalizedWaiverExtension(call.receive())
        val extended = waivers.extend(adrId, waiverId, caller, request)
        if (extended != null) {
            audit(
                "adr.waiver_extended",
                "byUserId" to caller.userId.toLong(),
                "adrId" to adrId.toLong(),
                "number" to extended.number,
                "waiverId" to waiverId.toLong(),
                "from" to extended.from,
                "until" to extended.until,
                "noted" to extended.noted,
                "waiverRevision" to extended.waiverRevision,
            )
        }
        call.respond(HttpStatusCode.OK, waivers.read(adrId, waiverId, caller).orNotFound("Waiver"))
    }
}
