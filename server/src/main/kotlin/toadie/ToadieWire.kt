package ch.nokillswit.toadie

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * The `conformance/v1` wire shapes (contract 6.3, 6.4, 6.6 and 6.7: "contract N.N" in this codebase is a section of
 * `server/src/test/resources/conformance-contract/v1/CONTRACT.md`, mirrored in Toadie; the fixtures beside it are its examples, and
 * `ToadieClientContractTest` pins both directions).
 *
 * Request shapes (what Hammurabi SENDS) carry no default for a field that is always emitted, a null included
 * (`supersededBy`, `complyBy`, `enforcement.automated`/`manual`): [ToadieJson] does not encode defaults, so a default would drop the key.
 * The two deliberate defaults are `deleted` (emitted ONLY when true, H-CR-1) and an override's `automated`/`manual` (the fixture
 * leaves the unused one out). Response shapes tolerate unknown keys (the contract may grow) and only name what Hammurabi reads.
 */
val ToadieJson: Json = Json { ignoreUnknownKeys = true }

/** One of the two ways an entity is named in an override; `repository` is not allowed there (6.2). */
@Serializable
data class EntityIdentity(val blueprint: String, val identifier: String)

@Serializable
data class PreviewRequest(val query: String, val sampleSize: Int)

@Serializable
data class QueryDiagnostic(
    val code: String,
    val message: String? = null,
    val line: Int? = null,
    val column: Int? = null,
    val endLine: Int? = null,
    val endColumn: Int? = null,
    val suggestion: String? = null,
)

@Serializable
data class BlueprintCount(val blueprint: String, val count: Int)

@Serializable
data class TeamCount(val team: String?, val count: Int)

/** An entity as a response names it (6.2: always the resolved id, blueprint, identifier, title and the owning team). */
@Serializable
data class EntitySample(val id: Long, val blueprint: String, val identifier: String, val title: String? = null, val team: String? = null)

@Serializable
data class PreviewResponse(
    val diagnostics: List<QueryDiagnostic>,
    val total: Int,
    val byBlueprint: List<BlueprintCount>,
    val byTeam: List<TeamCount>,
    val undetermined: Int,
    val sample: List<EntitySample>,
    val evaluatedAt: Long,
)

@Serializable
enum class EnforcementMode { AUTOMATED, MANUAL }

@Serializable
data class AutomatedEnforcement(val checkId: String, val freshnessDays: Int)

@Serializable
data class ManualEnforcement(val cadenceDays: Int, val instructions: String)

@Serializable
data class RuleScope(val query: String)

/** `mode` decides which of [automated] and [manual] is non-null; the other is sent as an explicit `null`. */
@Serializable
data class RuleEnforcement(
    val mode: EnforcementMode,
    val automated: AutomatedEnforcement?,
    val manual: ManualEnforcement?,
    val complyBy: String?,
)

/** A per-entity override; the unused one of [automated] and [manual] is left out of the document, as the fixture does. */
@Serializable
data class RuleOverride(
    val entity: EntityIdentity,
    val mode: EnforcementMode,
    val automated: AutomatedEnforcement? = null,
    val manual: ManualEnforcement? = null,
)

/** The 6.4 push body. [deleted] is on the wire ONLY when true, and then only with status `WITHDRAWN`. */
@Serializable
data class RuleDocument(
    val key: String,
    val adrId: Long,
    val revision: Long,
    val name: String,
    val status: String,
    val deleted: Boolean = false,
    val url: String,
    val supersededBy: String?,
    val scope: RuleScope,
    val enforcement: RuleEnforcement,
    val overrides: List<RuleOverride>,
) {
    init {
        require(!deleted || status == "WITHDRAWN") { "deleted is only sent with status WITHDRAWN" }
    }
}

@Serializable
data class RuleResponse(val key: String, val revision: Long, val applied: Boolean, val scopeHealth: String? = null)

/**
 * One waiver of the 6.5 set, in the fixture's field order (`waivers.json`). [until] is the LAST exempt day (UTC); [reason] and
 * [approvedBy] are one clean line each (the builder, `ToadieWaiverDocument.kt`, judges every bound) and [url] is the waiver's page in
 * Hammurabi.
 */
@Serializable
data class WaiverEntry(
    val waiverId: Long,
    val entity: EntityIdentity,
    val until: String,
    val reason: String,
    val approvedBy: String,
    val url: String,
) {
    /** The id only: the reason, the name, the asset and the link are text a log line must never carry. */
    override fun toString() = "WaiverEntry(waiverId=$waiverId)"
}

/** The 6.5 body: a whole-set replace carrying the set's own revision (`adrs.waiver_revision`); `[]` is valid and closes the set. */
@Serializable
data class WaiverSetDocument(val revision: Long, val waivers: List<WaiverEntry>) {
    /** The revision and a count only, like [WaiverEntry]. */
    override fun toString() = "WaiverSetDocument(revision=$revision, waivers=${waivers.size})"
}

/** The 6.5 answer (H-CR-3): [revision] is the waiver-set revision Toadie holds AFTER the call, so with `applied` false the stored one. */
@Serializable
data class WaiversResponse(val key: String, val revision: Long, val applied: Boolean)

@Serializable
data class TeamSummary(val team: String?, val total: Int, val byStatus: Map<String, Int>)

@Serializable
data class SummaryResponse(
    val key: String,
    val revision: Long,
    val scopeHealth: String? = null,
    val lastReconciledAt: Long? = null,
    val total: Int,
    val byStatus: Map<String, Int>,
    val byTeam: List<TeamSummary>,
    val undetermined: Int,
)

@Serializable
data class LatestResult(val verdict: String, val checkedAt: Long, val evidenceUrl: String? = null, val reporter: String? = null)

/**
 * One 6.7 row. [waiver] is any JSON value: on an `EXEMPT` row Toadie sends the 6.5 waiver without its entity (T-CR-6, including its
 * `reason`, `approvedBy` and `url`), and the gateway (`ToadieConformanceGateway`) keeps only its `waiverId` and `until` for the SPA.
 */
@Serializable
data class ConformanceRecord(
    val entity: EntitySample,
    val status: String,
    val mode: String,
    val enteredAt: Long,
    val latest: LatestResult? = null,
    val freshUntil: Long? = null,
    val dueOn: String? = null,
    val waiver: JsonElement? = null,
)

/** Toadie's page wrapper (T-CR-2): `page` is 1-based and `total` counts the matches across all pages. */
@Serializable
data class RecordsPage(val items: List<ConformanceRecord>, val page: Int, val pageSize: Int, val total: Long)
