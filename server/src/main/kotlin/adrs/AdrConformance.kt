package ch.nokillswit.adrs

import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.infra.validation.sanitizeMultiLine
import ch.nokillswit.infra.validation.sanitizeSingleLine
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * The conformance proxies' shapes (1.4.0, `adr-model.md` "Applies to and enforcement"): what `POST /adrs/scope/preview`,
 * `GET /adrs/{id}/conformance` and `GET /adrs/{id}/conformance/records` answer. They mirror Toadie's `conformance/v1` answers
 * (contract 6.3, 6.6, 6.7) but are Hammurabi's own types: `adrs/` never names `toadie/`, the composition root maps
 * one to the other. A member Toadie left out is null on the wire (the server's JSON encodes defaults), so the spec marks every
 * optional member `nullable`.
 */

/** The most entities a preview shows: our cap, below Toadie's 50. */
const val MAX_PREVIEW_SAMPLE = 20

/** The longest `team` filter of the records page. */
const val MAX_TEAM_FILTER_LENGTH = 200

/** The seven conformance statuses of a record (6.6): the filter's values and the keys of every `byStatus`. */
val CONFORMANCE_STATUSES: List<String> = listOf("COMPLIANT", "NON_COMPLIANT", "ADOPTING", "EXEMPT", "NOT_APPLICABLE", "UNKNOWN", "STALE")

/** `POST /adrs/scope/preview`: the query is 1-2000 characters after trimming, the sample 0-20 entities (default 20). */
@Serializable
data class ScopePreviewRequest(val query: String, val sampleSize: Int = MAX_PREVIEW_SAMPLE)

/** One finding of Toadie's query check, as it sent it: the text is DATA for the editor (never in an error body or a log line). */
@Serializable
data class ConformanceDiagnostic(
    val code: String,
    val message: String? = null,
    val line: Int? = null,
    val column: Int? = null,
    val endLine: Int? = null,
    val endColumn: Int? = null,
    val suggestion: String? = null,
)

@Serializable
data class ConformanceBlueprintCount(val blueprint: String, val count: Int)

/** [team] null = entities no team owns. */
@Serializable
data class ConformanceTeamCount(val team: String?, val count: Int)

/** An asset as Toadie names it. Display text only: a link to it is [ConformanceRecordRow.entityUrl], which this server builds. */
@Serializable
data class ConformanceEntity(val id: Long, val blueprint: String, val identifier: String, val title: String?, val team: String?)

@Serializable
data class ScopePreviewResponse(
    val diagnostics: List<ConformanceDiagnostic>,
    val total: Int,
    val byBlueprint: List<ConformanceBlueprintCount>,
    val byTeam: List<ConformanceTeamCount>,
    val undetermined: Int,
    val sample: List<ConformanceEntity>,
    val evaluatedAt: Long,
)

/** One team's share of a summary; [byStatus] omits the statuses with a zero count. */
@Serializable
data class ConformanceTeamSummary(val team: String?, val total: Int, val byStatus: Map<String, Int>)

/** The rule's conformance in Toadie (6.6); [byStatus] always carries all seven keys. */
@Serializable
data class ConformanceSummary(
    val revision: Long,
    val scopeHealth: String?,
    val lastReconciledAt: Long?,
    val total: Int,
    val byStatus: Map<String, Int>,
    val byTeam: List<ConformanceTeamSummary>,
    val undetermined: Int,
)

/**
 * `GET /adrs/{id}/conformance`: [pushed] false (and [summary] null) while Toadie has never been given this ADR's rule. [ruleUrl] is the
 * rule's page in Toadie's web app, built here from this deployment's own `TOADIE_BROWSER_URL` and the ADR's key (null: no such address
 * configured, or not [pushed]); Toadie never supplies it.
 */
@Serializable
data class AdrConformanceResponse(val key: String, val pushed: Boolean, val summary: ConformanceSummary?, val ruleUrl: String? = null)

/**
 * The newest result of a record. Any Toadie user or runner can plant its evidence address, so [evidenceUrl] is a link only when its host
 * is one this deployment lists (`TOADIE_EVIDENCE_HOSTS`); [evidenceHost] is the host of any acceptable address (https, ASCII, no
 * credentials, a DNS name), listed or not, so a reader sees where the evidence lives without a click-through. Each is null when there is
 * no acceptable address; [evidenceUrl] is never set without [evidenceHost].
 */
@Serializable
data class ConformanceLatest(
    val verdict: String,
    val checkedAt: Long,
    val evidenceUrl: String? = null,
    val reporter: String? = null,
    val evidenceHost: String? = null,
)

/**
 * One row of the records page (6.7). The [waiver] is opaque (any object, never interpreted) and the gateway has already cut it to its
 * `waiverId` and `until`: Toadie's `reason`, `approvedBy` and `url` of an `EXEMPT` row (T-CR-6) never reach the SPA.
 * [entityUrl] is the asset's page in Toadie's web app, built here from `TOADIE_BROWSER_URL` and `entity.id` (null: none configured).
 */
@Serializable
data class ConformanceRecordRow(
    val entity: ConformanceEntity,
    val status: String,
    val mode: String,
    val enteredAt: Long,
    val latest: ConformanceLatest?,
    val freshUntil: Long?,
    val dueOn: String?,
    val waiver: JsonObject?,
    val entityUrl: String? = null,
)

typealias ConformanceRecordsPage = PageResponse<ConformanceRecordRow>

/** The preview request as the gateway takes it: the query sanitised and trimmed (1-2000 characters), the sample in 0-20 (`400`). */
fun normalizedPreviewRequest(raw: ScopePreviewRequest): ScopePreviewRequest {
    val query = sanitizeMultiLine(raw.query, "query").trim()
    requireNoBidiMark(query, "query")
    if (query.isEmpty() || query.length > MAX_SCOPE_QUERY_LENGTH) {
        throw BadRequestException("query must be 1-$MAX_SCOPE_QUERY_LENGTH characters")
    }
    if (raw.sampleSize !in 0..MAX_PREVIEW_SAMPLE) throw BadRequestException("sampleSize must be 0-$MAX_PREVIEW_SAMPLE")
    return ScopePreviewRequest(query, raw.sampleSize)
}

/** The records filters as they are sent on: a status of the seven (`400` otherwise), a team of 1-200 characters on one line. */
class RecordsFilter(val status: String?, val team: String?)

fun recordsFilter(status: String?, team: String?): RecordsFilter {
    if (status != null && status !in CONFORMANCE_STATUSES) {
        throw BadRequestException("Unknown status: allowed ${CONFORMANCE_STATUSES.joinToString()}")
    }
    val line = team?.let { sanitizeSingleLine(it, "team") }
    if (line != null && (line.isEmpty() || line.length > MAX_TEAM_FILTER_LENGTH)) {
        throw BadRequestException("team must be 1-$MAX_TEAM_FILTER_LENGTH characters")
    }
    return RecordsFilter(status, line)
}
