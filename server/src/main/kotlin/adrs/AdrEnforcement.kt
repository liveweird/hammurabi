package ch.nokillswit.adrs

import ch.nokillswit.infra.validation.isBidiMark
import ch.nokillswit.infra.validation.isValidEntityBlueprint
import ch.nokillswit.infra.validation.isValidEntityIdentifier
import ch.nokillswit.infra.validation.requireNoDuplicates
import ch.nokillswit.infra.validation.sanitizeMultiLine
import ch.nokillswit.infra.validation.sanitizeSingleLine
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * "Applies to and enforcement" (1.4.0, V23, `.claude/docs/adr-model.md`): the optional scope of an ADR (Toadie query text), how it is
 * enforced and the per-entity overrides. The bounds are Toadie's own (contract 5.1): Hammurabi may send less, never
 * more. The write is `PUT /adrs/{id}/enforcement` ([AdrEnforcementRequest]); the document reads carry the three parts.
 */
const val MAX_SCOPE_QUERY_LENGTH = 2000
const val MAX_ENFORCEMENT_OVERRIDES = 200
const val MAX_OVERRIDE_INSTRUCTIONS_TOTAL = 20_000
const val MAX_INSTRUCTIONS_LENGTH = 4000
const val MAX_AMENDMENT_REASON_LENGTH = 500

private const val MIN_FRESHNESS_DAYS = 1
private const val MAX_FRESHNESS_DAYS = 365
private const val MIN_CADENCE_DAYS = 7
private const val MAX_CADENCE_DAYS = 730

/** The runner's check name: lower-case, starts with a letter or digit, at most 64 characters (Toadie's `checkId`). */
private val CHECK_ID = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")
private val ISO_DAY = Regex("""\d{4}-\d{2}-\d{2}""")

/** How a rule (or one entity of it) is enforced; stored by name inside the `enforcement` / `overrides` documents. */
@Serializable
enum class AdrEnforcementMode { AUTOMATED, MANUAL }

/** `AUTOMATED`: a runner reports under [checkId]; a result older than [freshnessDays] is stale. */
@Serializable
data class AdrAutomated(val checkId: String, val freshnessDays: Int)

/** `MANUAL`: a person checks every [cadenceDays] days following the Markdown [instructions]. */
@Serializable
data class AdrManual(val cadenceDays: Int, val instructions: String)

/** The enforcement of the whole scope: [mode] decides which of [automated] and [manual] is set (the other is null). */
@Serializable
data class AdrEnforcement(
    val mode: AdrEnforcementMode,
    val automated: AdrAutomated? = null,
    val manual: AdrManual? = null,
    /** `YYYY-MM-DD`: until it passes a record that does not comply reads as adopting; null = none. */
    val complyBy: String? = null,
)

/** One asset, named as Toadie names it: a blueprint and an identifier (never a repository, never a database id). */
@Serializable
data class AdrEntityRef(val blueprint: String, val identifier: String)

/** A per-asset change of [mode] (a legacy service reviewed by hand under an automated rule). */
@Serializable
data class AdrOverride(
    val entity: AdrEntityRef,
    val mode: AdrEnforcementMode,
    val automated: AdrAutomated? = null,
    val manual: AdrManual? = null,
)

/**
 * `PUT /adrs/{id}/enforcement`: the whole "Applies to" document, a full replace (omitted = cleared). [enforcement] must be complete or
 * null; [reason] is REQUIRED once the ADR is `ACTIVE` and ignored (never stored) before.
 */
@Serializable
data class AdrEnforcementRequest(
    val scopeQuery: String? = null,
    val enforcement: AdrEnforcement? = null,
    val overrides: List<AdrOverride> = emptyList(),
    val reason: String? = null,
)

/** What an enforcement PUT did (null from [AdrService.replaceEnforcement] = nothing): the audit line reads it. */
data class AdrEnforcementChange(val id: UInt, val number: Int, val revision: Long, val changed: List<String>, val amended: Boolean)

/**
 * Who may write the scope, the enforcement and the overrides now, and the served `canEditEnforcement`: the content's editors (the
 * Driver, a Contributor, ADMIN) while the ADR is pre-active; once `ACTIVE` only the Approver or ADMIN (with a reason); nobody once
 * terminal.
 */
fun canEditEnforcement(standing: AdrStanding, status: AdrStatus): Boolean = when {
    status.terminal -> false
    status == AdrStatus.ACTIVE -> standing.holds(AdrRole.APPROVER)
    else -> standing.holds(AdrRole.DRIVER, AdrRole.CONTRIBUTOR)
}

// --- storage: TEXT holding JSON (persistence.md "JSON in stored columns") ---

private val StoredJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
private val OverridesSerializer = ListSerializer(AdrOverride.serializer())

internal fun AdrEnforcement.toStored(): String = StoredJson.encodeToString(AdrEnforcement.serializer(), this)

internal fun List<AdrOverride>.toStored(): String = StoredJson.encodeToString(OverridesSerializer, this)

internal fun decodeEnforcement(stored: String?): AdrEnforcement? =
    stored?.let { StoredJson.decodeFromString(AdrEnforcement.serializer(), it) }

internal fun decodeOverrides(stored: String): List<AdrOverride> = StoredJson.decodeFromString(OverridesSerializer, stored)

// --- validation: the route AND the service run it (both idempotent) ---

/**
 * The request as it is stored: every text sanitised, every bound judged (`400`). The scope is null or 1 to 2000 characters of
 * Toadie text; the enforcement null or complete (the fields of its mode, none of the other); at most 200 overrides, each entity once
 * (case-insensitively), their instructions at most 20,000 characters together; the reason a sanitised single line of 1 to 500
 * characters (blank = none: whether it is REQUIRED depends on the ADR's status, judged under the lock).
 */
fun normalizedEnforcementRequest(raw: AdrEnforcementRequest): AdrEnforcementRequest {
    if (raw.overrides.size > MAX_ENFORCEMENT_OVERRIDES) {
        throw BadRequestException("An ADR carries at most $MAX_ENFORCEMENT_OVERRIDES overrides")
    }
    val overrides = raw.overrides.map(::normalizedOverride)
    requireNoDuplicates(
        overrides.map { "${it.entity.blueprint}\u0000${it.entity.identifier}" },
        "An entity may appear in the overrides only once",
    ) { it.lowercase() }
    if (overrides.sumOf { it.manual?.instructions?.length ?: 0 } > MAX_OVERRIDE_INSTRUCTIONS_TOTAL) {
        throw BadRequestException("The instructions of all overrides together must be at most $MAX_OVERRIDE_INSTRUCTIONS_TOTAL characters")
    }
    return AdrEnforcementRequest(
        scopeQuery = raw.scopeQuery?.let(::normalizedScopeQuery),
        enforcement = raw.enforcement?.let(::normalizedEnforcement),
        overrides = overrides,
        reason = normalizedAmendmentReason(raw.reason),
    )
}

private fun normalizedScopeQuery(raw: String): String {
    val query = sanitizeMultiLine(raw, "scopeQuery").trim() // a query is not a code block: its first line's indentation goes too
    requireNoBidiMark(query, "scopeQuery")
    if (query.isBlank() || query.length > MAX_SCOPE_QUERY_LENGTH) {
        throw BadRequestException("scopeQuery must be 1-$MAX_SCOPE_QUERY_LENGTH characters, or null")
    }
    return query
}

private fun normalizedAmendmentReason(raw: String?): String? {
    val reason = sanitizeSingleLine(raw ?: return null, "reason").takeIf { it.isNotEmpty() } ?: return null
    if (reason.codePointCount(0, reason.length) > MAX_AMENDMENT_REASON_LENGTH) {
        throw BadRequestException("reason must be at most $MAX_AMENDMENT_REASON_LENGTH characters")
    }
    return reason
}

private fun normalizedEnforcement(raw: AdrEnforcement): AdrEnforcement {
    val (automated, manual) = normalizedModeBody(raw.mode, raw.automated, raw.manual, "enforcement")
    val complyBy = raw.complyBy
    if (complyBy != null && !isRealDay(complyBy)) throw BadRequestException("complyBy must be a date as YYYY-MM-DD, or null")
    return AdrEnforcement(raw.mode, automated, manual, complyBy)
}

private fun normalizedOverride(raw: AdrOverride): AdrOverride {
    val entity = AdrEntityRef(
        entityPart(raw.entity.blueprint, "entity.blueprint", ::isValidEntityBlueprint),
        entityPart(raw.entity.identifier, "entity.identifier", ::isValidEntityIdentifier),
    )
    val (automated, manual) = normalizedModeBody(raw.mode, raw.automated, raw.manual, "override")
    return AdrOverride(entity, raw.mode, automated, manual)
}

/** One name of an entity: a sanitised single line that fits Toadie's grammar ([isValidEntityBlueprint], [isValidEntityIdentifier]). */
private fun entityPart(raw: String, field: String, valid: (String) -> Boolean): String {
    val part = sanitizeSingleLine(raw, field)
    if (!valid(part)) throw BadRequestException("$field is not a name Toadie accepts: see the pattern in the API description")
    return part
}

/** The two mode bodies of an enforcement or an override: exactly the one [mode] names, each field bounded. */
private fun normalizedModeBody(
    mode: AdrEnforcementMode,
    automated: AdrAutomated?,
    manual: AdrManual?,
    owner: String,
): Pair<AdrAutomated?, AdrManual?> = when (mode) {
    AdrEnforcementMode.AUTOMATED -> {
        if (automated == null) throw BadRequestException("The $owner needs `automated` for mode AUTOMATED")
        if (manual != null) throw BadRequestException("The $owner takes no `manual` for mode AUTOMATED")
        if (!CHECK_ID.matches(automated.checkId)) throw BadRequestException("checkId must match ${CHECK_ID.pattern}")
        if (automated.freshnessDays !in MIN_FRESHNESS_DAYS..MAX_FRESHNESS_DAYS) {
            throw BadRequestException("freshnessDays must be $MIN_FRESHNESS_DAYS-$MAX_FRESHNESS_DAYS")
        }
        automated to null
    }
    AdrEnforcementMode.MANUAL -> {
        if (manual == null) throw BadRequestException("The $owner needs `manual` for mode MANUAL")
        if (automated != null) throw BadRequestException("The $owner takes no `automated` for mode MANUAL")
        if (manual.cadenceDays !in MIN_CADENCE_DAYS..MAX_CADENCE_DAYS) {
            throw BadRequestException("cadenceDays must be $MIN_CADENCE_DAYS-$MAX_CADENCE_DAYS")
        }
        val instructions = sanitizeMultiLine(manual.instructions, "instructions")
        requireNoBidiMark(instructions, "instructions")
        if (instructions.isBlank() || instructions.length > MAX_INSTRUCTIONS_LENGTH) {
            throw BadRequestException("instructions must be 1-$MAX_INSTRUCTIONS_LENGTH characters")
        }
        null to AdrManual(manual.cadenceDays, instructions)
    }
}

/** `YYYY-MM-DD` that is a real calendar date (the stored text is exactly this shape). */
private fun isRealDay(value: String): Boolean =
    ISO_DAY.matches(value) && runCatching { java.time.LocalDate.parse(value) }.isSuccess

/**
 * The three bidirectional marks [sanitizeMultiLine] leaves to right-to-left prose are a `400` in the text a rule carries to Toadie: a
 * mark can make the scope query (code) or the instructions (what an attester acts on) read differently to the Approver than what
 * Toadie runs and shows, and Toadie refuses them in the instructions (contract 6.4, T-CR-11). `security.md` "Hidden formatting".
 */
internal fun requireNoBidiMark(text: String, field: String) {
    if (text.any(::isBidiMark)) throw BadRequestException("$field must not contain control characters")
}
