package ch.nokillswit.adrs

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.caller
import ch.nokillswit.infra.paging.singleValue
import ch.nokillswit.infra.paging.parsePaging
import ch.nokillswit.plugins.RateLimits
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.*
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.request.receive
import io.ktor.server.resources.get
import io.ktor.server.resources.post
import io.ktor.server.response.respond
import io.ktor.server.routing.routing

/**
 * The conformance proxies (1.4.0, `adr-model.md` "Applies to and enforcement"): what Toadie says of a scope and of an ADR's rule. All three
 * are for ANY signed-in user (every user reads every ADR; no guard, no `403`): any account can read Toadie's catalogue through them,
 * which the user accepted on 2026-11-29 (`authorization.md`). The reads are not audited; a preview audits who ran one and how much it
 * matched (`adr.scope_previewed`), never the query.
 *
 * - `POST /adrs/scope/preview` (the 16 KiB body ceiling, `413`): the body (`400`) is judged BEFORE the call spends the caller's
 *   `scope-check` budget (a `429` typed `toadie-busy`); no per-route bucket. A deployment without Toadie is the typed `503`.
 * - `GET /adrs/{id}/conformance` and `.../records`: the per-user `conformance` bucket first (a plain `429`), then the query (`400`), the
 *   ADR (`404`), then Toadie. A failure is the typed `503` / `toadie-busy` `429` of the review gate ([unavailableRefusal]).
 */
fun Application.configureAdrConformanceRoutes() {
    val service = attributes[AdrConformanceServiceKey]
    routing {
        authenticate {
            post<AdrsRoute.Scope.Preview> {
                val caller = call.caller()
                val request = normalizedPreviewRequest(call.receive())
                val preview = service.preview(caller, request)
                // Who ran a query and how much it matched: never the query (user text that may name anything).
                audit(
                    "adr.scope_previewed",
                    "byUserId" to caller.userId.toLong(),
                    "total" to preview.total,
                    "diagnostics" to preview.diagnostics.size,
                )
                call.respond(HttpStatusCode.OK, preview)
            }
            rateLimit(RateLimitName(RateLimits.CONFORMANCE)) {
                get<AdrsRoute.Id.Conformance> { route ->
                    val summary = service.summary(call.caller(), route.parent.id) ?: throw NotFoundException("ADR not found")
                    call.respond(HttpStatusCode.OK, summary)
                }
                get<AdrsRoute.Id.Conformance.Records> { route ->
                    val caller = call.caller()
                    val params = call.request.queryParameters
                    // Toadie orders the rows (status severity, then identifier): a `sort` is refused, never silently ignored.
                    if ("sort" in params) throw BadRequestException("This list is not sortable: rows come by status severity")
                    val paging = call.parsePaging(sortable = emptySet())
                    // A blank `status=` or `team=` is a 400 (the spec says minLength 1 and the enum), never "no filter".
                    val filter = recordsFilter(params.singleValue("status"), params.singleValue("team"))
                    val page = service.records(caller, route.parent.parent.id, filter, paging.page, paging.pageSize)
                        ?: throw NotFoundException("ADR not found")
                    call.respond(HttpStatusCode.OK, page)
                }
            }
        }
    }
}
