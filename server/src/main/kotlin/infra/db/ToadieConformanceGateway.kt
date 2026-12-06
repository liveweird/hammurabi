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
import ch.nokillswit.infra.outbound.isDnsName
import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.toadie.ConformanceRecord
import ch.nokillswit.toadie.EntitySample
import ch.nokillswit.toadie.EvidenceHosts
import ch.nokillswit.toadie.PreviewResponse
import ch.nokillswit.toadie.RecordsPage
import ch.nokillswit.toadie.SummaryResponse
import ch.nokillswit.toadie.ToadieClient
import ch.nokillswit.toadie.ToadieFailure
import ch.nokillswit.toadie.ToadiePriority
import ch.nokillswit.toadie.ToadieResult
import io.ktor.http.encodeURLPathPart
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URI
import java.net.URISyntaxException
import java.time.LocalDate
import java.time.format.DateTimeParseException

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
class ToadieConformanceGateway(
    private val client: ToadieClient,
    override val enabled: Boolean,
    /** `TOADIE_BROWSER_URL`, validated and without a trailing slash (null: no links into Toadie): the origin of every link built here. */
    private val browserUrl: String? = null,
    /** `TOADIE_EVIDENCE_HOSTS`: the only hosts whose evidence address is kept as a link (none: no evidence link, the host as text). */
    evidenceHosts: EvidenceHosts = EvidenceHosts.NONE,
    /** Development mode: an evidence address may be `http` there (and only there). */
    developmentMode: Boolean = false,
) : ConformanceGateway {
    private val links = Links(browserUrl, evidenceHosts, developmentMode)

    /** `{origin}/ontology/conformance/{key}` (6.12), from OUR key: null without an origin or for anything that is not an ADR key. */
    override fun ruleUrl(key: String): String? =
        browserUrl?.takeIf { OWN_KEY.matches(key) }?.let { "$it/ontology/conformance/${segment(key)}" }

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
    override suspend fun summary(key: String, background: Boolean): ConformanceAnswer<ConformanceSummary?> =
        when (val result = client.getSummary(key, if (background) ToadiePriority.BACKGROUND else ToadiePriority.INTERACTIVE)) {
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
        is ToadieResult.Ok -> bounded { result.value.toResponse(page, pageSize, links) }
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
private const val MAX_EVIDENCE_URL = 2000
private const val ASCII_LIMIT = 0x80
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

/** `byStatus` always carries the seven statuses (a missing one is 0), and nothing else: an unknown key is not passed on. */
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

/** What decides the links of a record: the deployment's own configuration, never Toadie's answer. */
private class Links(val browserUrl: String?, val evidenceHosts: EvidenceHosts, val developmentMode: Boolean)

private fun RecordsPage.toResponse(page: Int, pageSize: Int, links: Links): ConformanceRecordsPage =
    PageResponse(items.take(pageSize).map { it.toResponse(links) }, page, pageSize, total(total))

/** `{origin}/entities/{id}/edit` (6.12): null without an origin or for an id that is not positive. */
internal fun entityUrl(browserUrl: String?, entityId: Long): String? =
    browserUrl?.takeIf { entityId > 0 }?.let { "$it/entities/${segment(entityId.toString())}/edit" }

/** Our own rule keys (`adrKey`): `ADR-` and at least four digits, nothing else (so a key can never carry a path or a query). */
private val OWN_KEY = Regex("ADR-\\d{4,}")

private fun segment(value: String): String = value.encodeURLPathPart()

private fun ConformanceRecord.toResponse(links: Links): ConformanceRecordRow {
    if (status !in CONFORMANCE_STATUSES || mode !in MODES) malformed()
    return ConformanceRecordRow(
        entity = entity.toResponse(),
        status = status,
        mode = mode,
        enteredAt = enteredAt,
        latest = latest?.let {
            val evidence = webAddress(it.evidenceUrl, links.developmentMode)
            ConformanceLatest(
                verdict = it.verdict.capped(),
                checkedAt = it.checkedAt,
                evidenceUrl = evidence?.takeIf { found -> links.evidenceHosts.matches(found.host) }?.url,
                reporter = it.reporter.cappedOrNull(),
                evidenceHost = evidence?.host,
            )
        },
        freshUntil = freshUntil,
        dueOn = dueOn?.takeIf { ISO_DAY.matches(it) },
        waiver = waiver.keptWaiver(),
        entityUrl = entityUrl(links.browserUrl, entity.id),
    )
}

/** An evidence address that passed [webAddress]: [url] as sent, [host] its lower-cased DNS host. */
internal class EvidenceAddress(val url: String, val host: String)

/**
 * The evidence address of a result, kept only when it is one a browser could be sent to without surprise (6.9): it parses as a URI
 * (`java.net.URI` refuses leading whitespace, control characters and spaces), is ASCII and at most 2000 characters, its scheme is `https`
 * (`http` only when [developmentMode]), it has no userinfo, and its host is a DNS name of at least two labels (no IP literal, no
 * single-label name, no trailing dot). Anything else (`javascript:`, `data:`, a scheme-relative `//host`, an empty string) is null.
 * Whether the address is also drawn as a LINK is the deployment's choice (`TOADIE_EVIDENCE_HOSTS`), made by the caller.
 */
internal fun webAddress(raw: String?, developmentMode: Boolean = false): EvidenceAddress? {
    if (raw == null || raw.length > MAX_EVIDENCE_URL || !raw.all { it.code < ASCII_LIMIT }) return null
    val uri = try {
        URI(raw)
    } catch (_: URISyntaxException) {
        return null
    }
    val scheme = uri.scheme?.lowercase()
    val host = uri.host?.lowercase()
    val schemeAllowed = scheme == "https" || (developmentMode && scheme == "http")
    val named = host != null && '.' in host && isDnsName(host)
    return if (schemeAllowed && named && uri.userInfo == null) EvidenceAddress(raw, host.orEmpty()) else null
}

/**
 * What the SPA may see of Toadie's `waiver` (6.7, T-CR-6: an `EXEMPT` row carries `waiverId`, `until`, `reason`, `approvedBy` and `url`):
 * ONLY `waiverId` (an integer of 1 to 2^31-1, the range of our own ids) and `until` (a REAL `YYYY-MM-DD` day), each when it has that
 * shape. The reason, the approver's name and the link are text Toadie hands back, which this server never passes on (the SPA draws a
 * waiver from its own `adr_waivers` read, not from Toadie's copy). Anything that is not an object, or that has neither member in
 * range, is null (never `{}`).
 */
internal fun JsonElement?.keptWaiver(): JsonObject? {
    val waiver = this as? JsonObject ?: return null
    val id = (waiver["waiverId"] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toLongOrNull()?.takeIf { it in 1..Int.MAX_VALUE }
    val until = (waiver["until"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(::isRealDay)
    val kept = buildMap {
        id?.let { put("waiverId", JsonPrimitive(it)) }
        until?.let { put("until", JsonPrimitive(it)) }
    }
    return kept.takeIf { it.isNotEmpty() }?.let(::JsonObject)
}

/** A canonical `YYYY-MM-DD` that is a calendar day (`2026-02-30` is not). */
private fun isRealDay(text: String): Boolean = ISO_DAY.matches(text) && try {
    LocalDate.parse(text)
    true
} catch (_: DateTimeParseException) {
    false
}
