package ch.nokillswit.adrs

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.orNotFound
import ch.nokillswit.infra.PerUserSlots
import ch.nokillswit.infra.ProblemTypes
import ch.nokillswit.infra.config.requireConfigInt
import ch.nokillswit.infra.time.MILLIS_PER_SECOND
import ch.nokillswit.plugins.RateLimits
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.*
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.resources.get
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.routing
import kotlinx.coroutines.sync.Semaphore
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicBoolean

/** Seconds the `Retry-After` header of an [exportBusy] answer names: a slot frees when a download ends, so a few seconds. */
const val EXPORT_BUSY_RETRY_AFTER_SECONDS = 5

private val MARKDOWN = ContentType.parse("text/markdown").withCharset(Charsets.UTF_8)

private fun today(): LocalDate = LocalDate.now(ZoneOffset.UTC)

/** `attachment; filename="..."`: every name this builds is `[A-Za-z0-9.-]` only (a slug), so it needs no quoting rules or `filename*`. */
private fun attachment(fileName: String) = "attachment; filename=\"$fileName\""

/**
 * The process already runs its maximum of concurrent bulk exports (`adrs.export.maxConcurrent`), or the caller already has one running
 * (one slot per user): a `429` with `Retry-After`, typed apart from the rate-limit bucket's by its URI (the remedy is "retry shortly",
 * not "slow down"). Sent at once, never after a wait: a slow reader of a download holds a blocking IO thread, and these caps bound
 * how many.
 */
fun exportBusy(): TooManyRequestsException = TooManyRequestsException(
    "Too many exports are running - retry in a moment",
    problemType = ProblemTypes.EXPORT_BUSY,
    retryAfterSeconds = EXPORT_BUSY_RETRY_AFTER_SECONDS,
)

/**
 * One slot of the bulk-export caps: a process-wide permit AND the caller's own slot (one per user). Ktor awaits the body writer inside
 * the handler, so the slot is held from the first acquire to the writer's end; but the WRITER's `finally` is what gives it back (it
 * ends, fails or is cut at its deadline), and the handler's catch only for a call that never reached its writer (a refusal, or a
 * response that could not start). Released at most once either way.
 */
private class ExportPermit(private val permits: Semaphore, private val userSlots: PerUserSlots, private val userId: UInt) {
    private val released = AtomicBoolean(false)
    private val streaming = AtomicBoolean(false)

    fun streamStarted() = streaming.set(true)

    fun release() {
        if (released.compareAndSet(false, true)) {
            permits.release()
            userSlots.release(userId)
        }
    }

    /** The handler failed: free the slot unless the stream already took it over (then the stream frees it). */
    fun releaseUnlessStreaming() {
        if (!streaming.get()) release()
    }
}

/**
 * The ADR export surface (0.8.0, `adr-model.md` "Export"): `GET /api/v1/adrs/{id}/export` (one Markdown file) and
 * `GET /api/v1/adrs/export` (a ZIP of the ADRs matching the list's filters, plus `index.md`). Both are reads open to every authenticated
 * user, like the ADR itself (a missing or soft-deleted ADR is a plain 404, nothing to disclose), behind the per-USER `export` bucket,
 * and each audits what left the system (`adr.exported`, `adr.exported_bulk`: ids and counts, never a name, a filter or a text). `HEAD` is
 * refused (`405`): it would run the plan and the audit for a body nobody receives. Settings: `adrs.export.maxAdrs` (the cap of one bulk
 * export), `adrs.export.maxConcurrent` (how many bulk exports one process streams at once; one user holds at most ONE of them) and
 * `adrs.export.deadlineSeconds` (how long one archive may stream before the watchdog cuts it), all boot-validated. Both exports are
 * `Cache-Control: no-store` (the JSON-only rule of `Http.kt` does not reach a Markdown or ZIP body). The export service is resolved per
 * call, so a test can swap it for one that fails a batch.
 */
fun Application.configureAdrExportRoutes() {
    val listService = attributes[AdrListServiceKey]
    val maxAdrs = requireConfigInt(environment.config, "adrs.export.maxAdrs", min = 1, max = MAX_EXPORT_ADRS_CEILING)
    val permits = Semaphore(requireConfigInt(environment.config, "adrs.export.maxConcurrent", min = 1, max = MAX_EXPORT_CONCURRENT_CEILING))
    val deadlineSeconds = requireConfigInt(environment.config, "adrs.export.deadlineSeconds", min = 1, max = MAX_EXPORT_DEADLINE_SECONDS)
    val deadlineMillis = deadlineSeconds * MILLIS_PER_SECOND
    val limits = ExportLimits(permits, PerUserSlots(limit = 1), deadlineMillis)
    routing {
        authenticate {
            rateLimit(RateLimitName(RateLimits.EXPORT)) {
                exportOne()
                exportMany(listService, maxAdrs, limits)
            }
        }
    }
}

private const val MAX_EXPORT_ADRS_CEILING = 5_000
private const val MAX_EXPORT_CONCURRENT_CEILING = 16
private const val MAX_EXPORT_DEADLINE_SECONDS = 3600

/** What bounds a bulk export: the process-wide [permits], one slot per user, and the stream's deadline. */
private class ExportLimits(val permits: Semaphore, val userSlots: PerUserSlots, val deadlineMillis: Long)

/** The `Cache-Control` of both export bodies: per-user data in a download, never kept by a browser or proxy cache. */
private fun ApplicationCall.noStore() = response.header(HttpHeaders.CacheControl, "no-store")

/** Answers `405` to a `HEAD` (the auto-HEAD would otherwise run the handler for no body); true when it did. */
private suspend fun RoutingContext.refusedHead(): Boolean {
    if (call.request.local.method != HttpMethod.Head) return false
    call.response.header(HttpHeaders.Allow, "GET")
    call.respond(HttpStatusCode.MethodNotAllowed)
    return true
}

private fun Route.exportOne() {
    get<AdrsRoute.Id.Export> { route ->
        if (refusedHead()) return@get
        val caller = call.caller()
        val document = call.application.attributes[AdrExportServiceKey].document(route.parent.id).orNotFound("ADR")
        audit("adr.exported", "byUserId" to caller.userId.toLong(), "adrId" to route.parent.id.toLong(), "number" to document.number)
        call.response.header(HttpHeaders.ContentDisposition, attachment(adrExportFileName(document.number, document.name)))
        call.noStore()
        call.respondText(renderAdrMarkdown(document, today()), MARKDOWN)
    }
}

/**
 * The bulk export. The caller's own slot (one per user) and then a slot of the process-wide cap are taken first (`429` `export-busy` at
 * once when either is taken). Everything else that can
 * be refused (the filters, the search deadline, more than [maxAdrs] matches) is judged by the PLAN, before the first byte, so a refusal is
 * an ordinary problem response. The archive is then streamed [EXPORT_BATCH_SIZE] ADRs at a time under a watchdog ([writeArchiveWithin]); a
 * failure after the first byte, or the deadline, ABORTS the connection (see [writeArchive]): the client sees a failed download, never a
 * complete-looking archive that is missing files.
 */
private fun Route.exportMany(listService: AdrListService, maxAdrs: Int, limits: ExportLimits) {
    get<AdrsRoute.Export> {
        if (refusedHead()) return@get
        val caller = call.caller()
        if (!limits.userSlots.tryAcquire(caller.userId)) {
            audit("export.busy", "byUserId" to caller.userId.toLong(), "limit" to "user")
            throw exportBusy()
        }
        if (!limits.permits.tryAcquire()) {
            limits.userSlots.release(caller.userId)
            audit("export.busy", "byUserId" to caller.userId.toLong(), "limit" to "process")
            throw exportBusy()
        }
        val permit = ExportPermit(limits.permits, limits.userSlots, caller.userId)
        try {
            val filter = adrFilterDocument(call.request.queryParameters).normalized().toListFilter()
            val plan = listService.exportPlan(filter, maxAdrs, caller.userId)
            if (plan.total > maxAdrs) {
                throw BadRequestException("The filters match ${plan.total} ADRs; an export holds at most $maxAdrs - narrow the filters")
            }
            audit(
                "adr.exported_bulk",
                "byUserId" to caller.userId.toLong(),
                "count" to plan.rows.size,
                "adrIds" to plan.rows.joinToString(",") { it.id.toString() },
            )
            val exports = call.application.attributes[AdrExportServiceKey]
            val exportedOn = today()
            call.response.header(HttpHeaders.ContentDisposition, attachment("adr-export-$exportedOn.zip"))
            call.noStore()
            call.respondBytesWriter(ContentType.Application.Zip) {
                permit.streamStarted()
                try {
                    writeArchiveWithin(limits.deadlineMillis, plan.rows, exports, exportedOn) {
                        audit("export.timeout", "byUserId" to caller.userId.toLong())
                    }
                } finally {
                    permit.release()
                }
            }
        } catch (failure: Throwable) {
            permit.releaseUnlessStreaming()
            throw failure
        }
    }
}
