package ch.nokillswit.infra.validation

/**
 * The grammar of the two names that point at an asset in an override (`{blueprint, identifier}`), as Toadie's rule mirror validates them
 * (confirmed 2026-11-29). ONE pair of constants, shared by the ADR write (`adrs/AdrEnforcement.kt`), the rule document builder
 * (`toadie/ToadieRuleDocument.kt`) and the OpenAPI spec's `pattern`s, so a change of Toadie's grammar is a change HERE: a push Toadie
 * refuses for its shape would be refused for good (a `400` is permanent).
 *
 * The blueprint is ASCII only. The identifier takes any Unicode letter (`\p{L}`), the ASCII digits `0-9` only (a fullwidth digit is no
 * digit here), `@ _ . + : \ / = ' -` (the backslash is ONE literal `\`), and never exactly `.` or `..`. Lengths count UTF-16 code units
 * (`String.length`), so a letter outside the BMP counts as 2: the regex quantifiers count code points, so the length is checked
 * separately ([MAX_ENTITY_BLUEPRINT_LENGTH], [MAX_ENTITY_IDENTIFIER_LENGTH]).
 */
const val ENTITY_BLUEPRINT_PATTERN = """^[A-Za-z0-9@_.:/=-]{1,100}$"""
const val ENTITY_IDENTIFIER_PATTERN = """^[\p{L}0-9@_.+:\\/='-]{1,200}$"""
const val MAX_ENTITY_BLUEPRINT_LENGTH = 100
const val MAX_ENTITY_IDENTIFIER_LENGTH = 200

private val BLUEPRINT = Regex(ENTITY_BLUEPRINT_PATTERN)
private val IDENTIFIER = Regex(ENTITY_IDENTIFIER_PATTERN)

fun isValidEntityBlueprint(value: String): Boolean = value.length <= MAX_ENTITY_BLUEPRINT_LENGTH && BLUEPRINT.matches(value)

fun isValidEntityIdentifier(value: String): Boolean =
    value.length <= MAX_ENTITY_IDENTIFIER_LENGTH && value != "." && value != ".." && IDENTIFIER.matches(value)
