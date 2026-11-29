package ch.nokillswit.infra.db

import ch.nokillswit.adrs.CONFORMANCE_STATUSES
import ch.nokillswit.adrs.ConformanceAnswer
import ch.nokillswit.adrs.ConformanceBlueprintCount
import ch.nokillswit.adrs.ConformanceDiagnostic
import ch.nokillswit.adrs.ConformanceEntity
import ch.nokillswit.adrs.ConformanceFailure
import ch.nokillswit.adrs.ConformanceGateway
import ch.nokillswit.adrs.ConformanceLatest
import ch.nokillswit.adrs.ConformanceRecordRow
import ch.nokillswit.adrs.ConformanceRecordsPage
import ch.nokillswit.adrs.ConformanceSummary
import ch.nokillswit.adrs.ConformanceTeamCount
import ch.nokillswit.adrs.ConformanceTeamSummary
import ch.nokillswit.adrs.ScopeCheck
import ch.nokillswit.adrs.ScopeDiagnostic
import ch.nokillswit.adrs.ScopePreviewResponse
import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.toadie.ConformanceRecord
import ch.nokillswit.toadie.EntitySample
import ch.nokillswit.toadie.PreviewResponse
import ch.nokillswit.toadie.RecordsPage
import ch.nokillswit.toadie.SummaryResponse
import ch.nokillswit.toadie.ToadieClient
import ch.nokillswit.toadie.ToadieFailure
import ch.nokillswit.toadie.ToadieResult
import kotlinx.serialization.json.JsonObject
import java.net.URI
import java.net.URISyntaxException

/**
 * The composition root's adapter between two sides that may not name each other (`PackageBoundaryTest`: `adrs/` never names `toadie/`
 * and `toadie/` never names a domain feature): `adrs/` owns the [ConformanceGateway] interface and the shapes it answers, `toadie/` the
 * [ToadieClient] and its wire types, and this file (a second composition-root exception, beside `Database.kt`) names both.
 * [enabled] is `TOADIE_ENABLED`; a disabled deployment holds the client that answers every call with DISABLED, so nothing here
 * special-cases it. It never throws and keeps no state: a failure is one code ([ConformanceFailure], one-for-one by name, pinned by
 * `AdrScopeCheckTest`) and Toadie's own `Retry-After`.
 *
 * **Toadie is another trust domain: every answer is BOUNDED here before anything else sees it.** What does not fit the contract is
 * [ConformanceFailure.MALFORMED_RESPONSE] (a negative count, a status or mode that is not one of ours, another rule's key, a
 * negative total); what is merely too much is cut (a sample past the one asked for, a page past its size, more than 50 diagnostics,
 * more than 100 teams or blueprints, a string past its cap); our own requested page and size are the page's, never Toadie's echo.
 */
class ToadieConformanceGateway(private val client: ToadieClient, override val enabled: Boolean) : ConformanceGateway {
    /** A scope check asks for NO sample (`sampleSize` 0): only the diagnostics matter, so Toadie evaluates less; its text is dropped. */
    override suspend fun checkScope(query: String): ScopeCheck = when (val result = client.preview(query, sampleSize = 0)) {
        is ToadieResult.Ok -> result.value.diagnostics.let { found ->
            if (found.isEmpty()) ScopeCheck.Clean else ScopeCheck.Diagnostics(found.map { ScopeDiagnostic(it.code, it.line, it.column) })
        }
        is ToadieResult.Failed -> ScopeCheck.Unavailable(result.failure.code(), result.retryAfterSeconds)
    }

    /** The proxy keeps Toadie's diagnostics (bounded): the editor shows them as data, never in an error body or a log line. */
    override suspend fun preview(query: String, sampleSize: Int): ConformanceAnswer<ScopePreviewResponse> =
        when (val result = client.preview(query, sampleSize)) {
            is ToadieResult.Ok -> bounded { result.value.toResponse(sampleSize) }
            is ToadieResult.Failed -> result.unavailable()
        }

    /** Toadie's `404` (the rule was never pushed) is an answer, not a failure: `Ok(null)`. */
    override suspend fun summary(key: String): ConformanceAnswer<ConformanceSummary?> = when (val result = client.getSummary(key)) {
        is ToadieResult.Ok -> bounded { result.value.toResponse(key) }
        is ToadieResult.Failed -> if (result.failure == ToadieFailure.NOT_FOUND) ConformanceAnswer.Ok(null) else result.unavailable()
    }

    override suspend fun records(
        key: String,
        status: String?,
        team: String?,
        page: Int,
        pageSize: Int,
    ): ConformanceAnswer<ConformanceRecordsPage?> = when (val result = client.getRecords(key, status, team, page, pageSize)) {
        is ToadieResult.Ok -> bounded { result.value.toResponse(page, pageSize) }
        is ToadieResult.Failed -> if (result.failure == ToadieFailure.NOT_FOUND) ConformanceAnswer.Ok(null) else result.unavailable()
    }
}

private fun ToadieFailure.code(): ConformanceFailure = ConformanceFailure.valueOf(name)

private fun ToadieResult.Failed.unavailable() = ConformanceAnswer.Unavailable(failure.code(), retryAfterSeconds)

// --- the bounds (the numbers are the spec's: `documentation.yaml`, `adr-model.md` "Applies to and enforcement") ---

private const val MAX_DIAGNOSTICS = 50
private const val MAX_DIAGNOSTIC_TEXT = 500
private const val MAX_GROUPS = 100
private const val MAX_TEXT = 300
private const val MAX_EVIDENCE_URL = 2048
private const val UNKNOWN_DIAGNOSTIC = "UNKNOWN"
private val DIAGNOSTIC_CODE = Regex("^[A-Z][A-Z0-9_]{0,63}$")
private val ISO_DAY = Regex("""\d{4}-\d{2}-\d{2}""")
private val MODES = setOf("AUTOMATED", "MANUAL")

/** Toadie's answer broke the contract (not merely too big): the whole answer is [ConformanceFailure.MALFORMED_RESPONSE]. */
private class MalformedAnswer : RuntimeException()

private fun malformed(): Nothing = throw MalformedAnswer()

private fun count(value: Int): Int = if (value < 0) malformed() else value

private fun total(value: Long): Long = if (value < 0) malformed() else value

private inline fun <T> bounded(map: () -> T): ConformanceAnswer<T> = try {
    ConformanceAnswer.Ok(map())
} catch (_: MalformedAnswer) {
    ConformanceAnswer.Unavailable(ConformanceFailure.MALFORMED_RESPONSE)
}

private fun String.capped(max: Int = MAX_TEXT): String = if (length <= max) this else take(max)

private fun String?.cappedOrNull(max: Int = MAX_TEXT): String? = this?.capped(max)

private fun PreviewResponse.toResponse(sampleSize: Int) = ScopePreviewResponse(
    diagnostics = diagnostics.take(MAX_DIAGNOSTICS).map {
        ConformanceDiagnostic(
            code = if (DIAGNOSTIC_CODE.matches(it.code)) it.code else UNKNOWN_DIAGNOSTIC,
            message = it.message.cappedOrNull(MAX_DIAGNOSTIC_TEXT),
            line = it.line?.takeIf { n -> n >= 1 },
            column = it.column?.takeIf { n -> n >= 1 },
            endLine = it.endLine?.takeIf { n -> n >= 1 },
            endColumn = it.endColumn?.takeIf { n -> n >= 1 },
            suggestion = it.suggestion.cappedOrNull(MAX_DIAGNOSTIC_TEXT),
        )
    },
    total = count(total),
    byBlueprint = byBlueprint.map { ConformanceBlueprintCount(it.blueprint.capped(), count(it.count)) }
        .sortedByDescending { it.count }.take(MAX_GROUPS),
    byTeam = byTeam.map { ConformanceTeamCount(it.team.cappedOrNull(), count(it.count)) }.sortedByDescending { it.count }.take(MAX_GROUPS),
    undetermined = count(undetermined),
    sample = sample.take(sampleSize).map { it.toResponse() },
    evaluatedAt = evaluatedAt,
)

private fun EntitySample.toResponse() =
    ConformanceEntity(id, blueprint.capped(), identifier.capped(), title.cappedOrNull(), team.cappedOrNull())

/** `byStatus` always carries the six statuses (a missing one is 0), and nothing else: an unknown key is not passed on. */
private fun SummaryResponse.toResponse(expectedKey: String): ConformanceSummary {
    if (key != expectedKey) malformed()
    return ConformanceSummary(
        revision = revision,
        scopeHealth = scopeHealth.cappedOrNull(),
        lastReconciledAt = lastReconciledAt,
        total = count(total),
        byStatus = CONFORMANCE_STATUSES.associateWith { count(byStatus[it] ?: 0) },
        byTeam = byTeam.map { team ->
            val known = CONFORMANCE_STATUSES.filter { it in team.byStatus }
            ConformanceTeamSummary(team.team.cappedOrNull(), count(team.total), known.associateWith { count(team.byStatus.getValue(it)) })
        }.sortedByDescending { it.total }.take(MAX_GROUPS),
        undetermined = count(undetermined),
    )
}

private fun RecordsPage.toResponse(page: Int, pageSize: Int): ConformanceRecordsPage =
    PageResponse(items.take(pageSize).map { it.toResponse() }, page, pageSize, total(total))

private fun ConformanceRecord.toResponse(): ConformanceRecordRow {
    if (status !in CONFORMANCE_STATUSES || mode !in MODES) malformed()
    return ConformanceRecordRow(
        entity = entity.toResponse(),
        status = status,
        mode = mode,
        enteredAt = enteredAt,
        latest = latest?.let {
            ConformanceLatest(it.verdict.capped(), it.checkedAt, webAddress(it.evidenceUrl), it.reporter.cappedOrNull())
        },
        freshUntil = freshUntil,
        dueOn = dueOn?.takeIf { ISO_DAY.matches(it) },
        waiver = waiver as? JsonObject,
    )
}

/**
 * Evidence is a link a browser may be given: it is kept only when it parses as a URI (`java.net.URI` refuses leading whitespace, control
 * characters and spaces), its scheme is http or https, it has a host and no userinfo, and it is at most 2048 characters. Anything else
 * (`javascript:`, `data:`, `vbscript:`, a scheme-relative `//host`, an empty string) is null.
 */
internal fun webAddress(raw: String?): String? {
    if (raw == null || raw.length > MAX_EVIDENCE_URL) return null
    val uri = try {
        URI(raw)
    } catch (_: URISyntaxException) {
        return null
    }
    val web = uri.scheme?.lowercase() in setOf("http", "https")
    return raw.takeIf { web && !uri.host.isNullOrEmpty() && uri.userInfo == null }
}
