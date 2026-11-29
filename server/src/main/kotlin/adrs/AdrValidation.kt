package ch.nokillswit.adrs

import ch.nokillswit.infra.validation.sanitizeMultiLine
import ch.nokillswit.infra.validation.sanitizeSingleLine
import io.ktor.server.plugins.BadRequestException
import java.time.LocalDate
import java.time.format.DateTimeParseException

private val WHITESPACE_RUN = Regex("\\s+")

/** The default name of an ADR created without one: the problem's first non-blank line, cut to [MAX_ADR_NAME_LENGTH] (never mid-pair). */
fun defaultAdrName(problem: String): String {
    // Tabs and whitespace runs collapse to single spaces, then the single-line sanitiser: a defaulted name is a valid name (a PUT
    // echoing it must pass), never one holding a control character.
    val line = problem.lineSequence().map { it.trim().replace(WHITESPACE_RUN, " ") }.firstOrNull { it.isNotEmpty() } ?: return ""
    if (line.length <= MAX_ADR_NAME_LENGTH) return sanitizeSingleLine(line, "Name")
    val cut = if (line[MAX_ADR_NAME_LENGTH - 1].isHighSurrogate()) MAX_ADR_NAME_LENGTH - 1 else MAX_ADR_NAME_LENGTH
    return sanitizeSingleLine(line.substring(0, cut).trimEnd(), "Name")
}

private fun blankToNull(value: String?): String? = value?.trim()?.takeIf { it.isNotEmpty() }

/** Trims and normalises the create body (the sanitiser convention: control characters are a 400). A blank name means "default it". */
fun sanitizedAdrCreate(request: AdrCreateRequest): AdrCreateRequest = AdrCreateRequest(
    name = blankToNull(request.name)?.let { sanitizeSingleLine(it, "Name") },
    problem = sanitizeMultiLine(request.problem, "Problem"),
    context = sanitizeMultiLine(request.context, "Context"),
    decision = sanitizeMultiLine(request.decision, "Decision"),
    alternatives = sanitizeMultiLine(request.alternatives, "Alternatives"),
    consequences = sanitizeMultiLine(request.consequences, "Consequences"),
    expiresOn = blankToNull(request.expiresOn),
    participants = request.participants,
)

fun sanitizedAdrUpdate(request: AdrUpdateRequest): AdrUpdateRequest = AdrUpdateRequest(
    name = sanitizeSingleLine(request.name, "Name"),
    problem = sanitizeMultiLine(request.problem, "Problem"),
    context = sanitizeMultiLine(request.context, "Context"),
    decision = sanitizeMultiLine(request.decision, "Decision"),
    alternatives = sanitizeMultiLine(request.alternatives, "Alternatives"),
    consequences = sanitizeMultiLine(request.consequences, "Consequences"),
    expiresOn = blankToNull(request.expiresOn),
)

/** The create rules - enforced by the route AND re-checked by the service. */
fun validateAdrCreate(request: AdrCreateRequest) {
    request.name?.let(::requireName)
    requireTexts(request.problem, request.context, request.decision, request.alternatives, request.consequences)
    request.expiresOn?.let(::parseExpiresOn)
    val initial = request.participants
    if (initial.size > MAX_ADR_PARTICIPANTS - 1) throw BadRequestException("An ADR holds at most $MAX_ADR_PARTICIPANTS participants")
    if (initial.any { it.role == AdrRole.DRIVER }) {
        throw BadRequestException("The creator is the Driver; hand the role over with the participants PUT")
    }
    requireDistinctUsers(initial)
    requireAtMostOneApprover(initial)
}

fun validateAdrUpdate(request: AdrUpdateRequest) {
    requireName(request.name)
    requireTexts(request.problem, request.context, request.decision, request.alternatives, request.consequences)
    request.expiresOn?.let(::parseExpiresOn)
}

/** The participants PUT rules: a whole set with exactly one Driver (never left empty), at most one Approver, each user once. */
fun validateParticipantSet(participants: List<AdrParticipantRequest>) {
    if (participants.size > MAX_ADR_PARTICIPANTS) throw BadRequestException("An ADR holds at most $MAX_ADR_PARTICIPANTS participants")
    if (participants.count { it.role == AdrRole.DRIVER } != 1) throw BadRequestException("An ADR needs exactly one Driver")
    requireDistinctUsers(participants)
    requireAtMostOneApprover(participants)
}

private fun requireName(name: String) {
    if (name.isBlank() || name.length > MAX_ADR_NAME_LENGTH) throw BadRequestException("Name must be 1-$MAX_ADR_NAME_LENGTH characters")
}

private fun requireTexts(problem: String, context: String, decision: String, alternatives: String, consequences: String) {
    if (problem.isBlank()) throw BadRequestException("Problem is required")
    listOf(
        "Problem" to problem,
        "Context" to context,
        "Decision" to decision,
        "Alternatives" to alternatives,
        "Consequences" to consequences,
    )
        .forEach { (field, text) ->
            if (text.length > MAX_ADR_TEXT_LENGTH) throw BadRequestException("$field must be at most $MAX_ADR_TEXT_LENGTH characters")
        }
}

private fun requireDistinctUsers(participants: List<AdrParticipantRequest>) {
    if (participants.map { it.userId }.toSet().size != participants.size) throw BadRequestException("A user holds one role per ADR")
}

private fun requireAtMostOneApprover(participants: List<AdrParticipantRequest>) {
    if (participants.count { it.role == AdrRole.APPROVER } > 1) throw BadRequestException("An ADR has at most one Approver")
}

private val ISO_DATE = Regex("""\d{4}-\d{2}-\d{2}""")

/** `YYYY-MM-DD` as a real calendar date, else a 400 (the stored text is exactly this shape, so it sorts chronologically). */
fun parseExpiresOn(value: String): LocalDate {
    val parsed = if (ISO_DATE.matches(value)) {
        try {
            LocalDate.parse(value)
        } catch (_: DateTimeParseException) {
            null
        }
    } else {
        null
    }
    return parsed ?: throw BadRequestException("expiresOn must be a date as YYYY-MM-DD")
}
