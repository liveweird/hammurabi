package ch.nokillswit.toadie

import ch.nokillswit.infra.validation.isBidiControl
import ch.nokillswit.infra.validation.isBidiMark
import ch.nokillswit.infra.validation.isValidEntityBlueprint
import ch.nokillswit.infra.validation.isValidEntityIdentifier
import io.ktor.util.AttributeKey

/**
 * The plain facts of one ADR a rule push is built from. `adrs/` owns the ADR and `toadie/` may not name it (`PackageBoundaryTest`), so the
 * composition root's adapter (`infra/db/ToadieRuleSource.kt`) reads the row and hands it over in this shape; the wire types are
 * Toadie's own.
 * [activatedAt] is `adrs.rule_activated_at`: null = the ADR was never ACTIVE with a scope, so Toadie never holds it and nothing is sent.
 */
data class RuleInput(
    val adrId: Long,
    /** `ADR-0042`. */
    val key: String,
    /** The ADR's own revision: every change Toadie sees (the delete included) bumps it, so a push is always strictly newer. */
    val revision: Long,
    val name: String,
    /** The ADR's status as stored. */
    val status: String,
    /** The ADR is soft-deleted: it is pushed as `WITHDRAWN` with `deleted: true`. */
    val deleted: Boolean,
    /** The key of the ADR that replaced this one; used only while the ADR is `SUPERSEDED` and not deleted. */
    val supersededByKey: String?,
    val scopeQuery: String?,
    val enforcement: RuleEnforcement?,
    val overrides: List<RuleOverride>,
    val activatedAt: Long?,
)

/** What the push of one ADR comes to: a document to send, nothing owed, or a row that cannot be sent as it stands. */
sealed interface RuleBuild {
    data class Ready(val document: RuleDocument) : RuleBuild

    /** The ADR was never ACTIVE with a scope (or no longer exists): Toadie must not hold it. */
    data object NotOwed : RuleBuild

    /** The row breaks a bound Toadie would answer `400` to; [reason] is a fixed token (never a value from the row). */
    data class Unbuildable(val reason: String) : RuleBuild
}

/** Where the sweep reads an ADR's current state and records what Toadie acknowledged; wired in the composition root. */
interface RuleSource {
    /** The ADR [adrId] as it is now, a soft-deleted one included; null when no such row exists. */
    suspend fun load(adrId: Long): RuleInput?

    /** Toadie acknowledged revision [revision] of ADR [adrId] (applied or not). */
    suspend fun markDelivered(adrId: Long, revision: Long)
}

/** Published by the composition root (`configureDatabase`) for the sweep. */
val RuleSourceKey = AttributeKey<RuleSource>("ToadieRuleSource")

/** Called after a push was acknowledged (applied or not) with the ADR id: wired to the summary cache's invalidate. */
val RuleDeliveredKey = AttributeKey<(Long) -> Unit>("ToadieRuleDelivered")

private const val MAX_NAME_LENGTH = 300
private const val MAX_QUERY_LENGTH = 2000
private const val MAX_INSTRUCTIONS_LENGTH = 4000
private const val MAX_OVERRIDES = 200
private const val STATUS_WITHDRAWN = "WITHDRAWN"
private const val STATUS_SUPERSEDED = "SUPERSEDED"
private const val STATUS_ACTIVE = "ACTIVE"
private val RULE_KEY = Regex("^ADR-\\d{4,}$")
private val ISO_DAY = Regex("""^\d{4}-\d{2}-\d{2}$""")
private val LINE_BREAK = Regex("[\\r\\n\\u2028\\u2029]")

/**
 * Builds the 6.4 document from the CURRENT [input] (contract 6.4); [appUrl] is the validated `mail.appUrl` origin.
 * The bounds are Toadie's validation of the push (a `400` is permanent), checked here so nothing is sent that is certain to fail:
 * the key and `supersededBy` shapes (never the rule's own key), the name (1 to 300, one line), a `url` of at most 2000 characters, a
 * non-blank scope of at most 2000, `complyBy` a date, and the manual object and its instructions (at most 4000) present for MANUAL.
 * The unused half of an override is left out, `complyBy` is always present, and `deleted` rides only with `WITHDRAWN`. **A push that
 * CLOSES the rule (any status but `ACTIVE`, or a soft delete) carries `overrides: []`**: closing never depends on a body Toadie could
 * refuse, so an ADR whose overrides Toadie will not take can still be withdrawn, expired, superseded or deleted there.
 * **The bidirectional controls are dropped** from `name` and every `instructions` before anything is checked (T-CR-11,
 * [withoutBidiControls]).
 */
fun buildRuleDocument(raw: RuleInput, appUrl: String): RuleBuild {
    if (raw.activatedAt == null) return RuleBuild.NotOwed
    val input = raw.withoutBidiControls()
    val url = "${appUrl.trimEnd('/')}/adrs/${input.adrId}"
    val supersededBy = input.supersededByKey.takeIf { !input.deleted && input.status == STATUS_SUPERSEDED }
    val closing = input.deleted || input.status != STATUS_ACTIVE
    val overrides = if (closing) emptyList() else input.overrides
    val problem = identityProblem(input, url) ?: scopeProblem(input.scopeQuery) ?: enforcementProblem(input.enforcement, overrides)
        ?: supersededByProblem(input, supersededBy)
    val query = input.scopeQuery
    val enforcement = input.enforcement
    if (problem != null || query == null || enforcement == null) return RuleBuild.Unbuildable(problem ?: "SCOPE")
    return RuleBuild.Ready(
        RuleDocument(
            key = input.key,
            adrId = input.adrId,
            revision = input.revision,
            name = input.name,
            status = if (input.deleted) STATUS_WITHDRAWN else input.status,
            deleted = input.deleted,
            url = url,
            supersededBy = supersededBy,
            scope = RuleScope(query),
            enforcement = enforcement,
            overrides = overrides,
        ),
    )
}

private fun identityProblem(input: RuleInput, url: String): String? = when {
    input.adrId < 1 || input.revision < 0 -> "IDENTITY"
    !RULE_KEY.matches(input.key) -> "KEY"
    input.name.length > MAX_NAME_LENGTH || LINE_BREAK.containsMatchIn(input.name) -> "NAME"
    url.length > MAX_RULE_URL_LENGTH -> "URL"
    else -> null
}

private fun scopeProblem(query: String?): String? =
    if (query == null || query.isBlank() || query.length > MAX_QUERY_LENGTH) "SCOPE" else null

private fun enforcementProblem(enforcement: RuleEnforcement?, overrides: List<RuleOverride>): String? = when {
    enforcement == null || !wellFormed(enforcement.mode, enforcement.automated, enforcement.manual) -> "ENFORCEMENT"
    enforcement.complyBy != null && !ISO_DAY.matches(enforcement.complyBy) -> "COMPLY_BY"
    overrides.size > MAX_OVERRIDES || overrides.any { !validOverride(it) } -> "OVERRIDES"
    else -> null
}

/** Toadie's grammar for the two names of an asset (`infra/validation/EntityGrammar.kt`, shared with the ADR write). */
private fun validOverride(override: RuleOverride): Boolean =
    wellFormed(override.mode, override.automated, override.manual) && isValidEntityBlueprint(override.entity.blueprint) &&
        isValidEntityIdentifier(override.entity.identifier)

/** `supersededBy` is null or another rule's key, never the rule's own (Toadie's `400`). */
private fun supersededByProblem(input: RuleInput, supersededBy: String?): String? =
    if (supersededBy != null && (!RULE_KEY.matches(supersededBy) || supersededBy == input.key)) "SUPERSEDED_BY" else null

/** The mode names exactly its own body, and a manual body has non-blank, bounded instructions. */
private fun wellFormed(mode: EnforcementMode, automated: AutomatedEnforcement?, manual: ManualEnforcement?): Boolean = when (mode) {
    EnforcementMode.AUTOMATED -> automated != null && manual == null && automated.checkId.isNotBlank()
    EnforcementMode.MANUAL -> manual != null && automated == null && manual.instructions.isNotBlank() &&
        manual.instructions.length <= MAX_INSTRUCTIONS_LENGTH
}

/**
 * The [RuleInput] with the bidirectional controls dropped from the name (then trimmed; the rule's key when nothing is left, so even a
 * name of marks alone can be closed) and from the rule's and every override's instructions. The name keeps its marks on the ADR write (a
 * right-to-left name legitimately carries them, see [isBidiMark]); the instructions refuse them there (`requireNoBidiMark`), so for
 * them this is the backstop for rows stored before 1.9.1 (instructions of marks alone, stored before then, stay unbuildable: accepted,
 * implausible). The write already refuses the rest of the set, so no stored row turns a re-push or a closing push into a `400`. The
 * `url` needs nothing: it is the validated `mail.appUrl` origin (an ASCII host, no path) plus `/adrs/{id}`.
 */
private fun RuleInput.withoutBidiControls(): RuleInput = copy(
    name = name.filterNot(::isBidiControl).trim().ifEmpty { key },
    enforcement = enforcement?.let { it.copy(manual = it.manual?.withoutBidiControls()) },
    overrides = overrides.map { it.copy(manual = it.manual?.withoutBidiControls()) },
)

private fun ManualEnforcement.withoutBidiControls(): ManualEnforcement = copy(instructions = instructions.filterNot(::isBidiControl))
