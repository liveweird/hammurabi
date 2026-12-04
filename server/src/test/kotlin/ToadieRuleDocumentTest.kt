package ch.nokillswit

import ch.nokillswit.infra.validation.isValidEntityBlueprint
import ch.nokillswit.infra.validation.isValidEntityIdentifier
import ch.nokillswit.toadie.AutomatedEnforcement
import ch.nokillswit.toadie.EnforcementMode
import ch.nokillswit.toadie.EntityIdentity
import ch.nokillswit.toadie.ManualEnforcement
import ch.nokillswit.toadie.OutboxBackoff
import ch.nokillswit.toadie.RuleBuild
import ch.nokillswit.toadie.RuleDocument
import ch.nokillswit.toadie.RuleEnforcement
import ch.nokillswit.toadie.RuleInput
import ch.nokillswit.toadie.RuleOverride
import ch.nokillswit.toadie.ToadieJson
import ch.nokillswit.toadie.buildRuleDocument
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The 6.4 document built from an ADR row (`toadie/ToadieRuleDocument.kt`): JSON-equal to the contract's examples, the bounds Toadie
 * answers `400` to refused here, and the rules of `status`, `deleted` and `supersededBy`. The backoff maths is pinned at the end.
 */
class ToadieRuleDocumentTest {
    private val appUrl = "https://hammurabi.example.com"

    private val enforcement = RuleEnforcement(
        EnforcementMode.AUTOMATED, AutomatedEnforcement("archunit-constructor-injection", 7), manual = null, complyBy = "2027-03-31",
    )

    /** The row behind the 6.4 example (`rule.json`). */
    private val example = RuleInput(
        adrId = 42,
        key = "ADR-0042",
        revision = 7,
        name = "Constructor injection in Quarkus services",
        status = "ACTIVE",
        deleted = false,
        supersededByKey = null,
        scopeQuery = "MATCH (s:service) WHERE 'java' IN s.languages AND 'quarkus' IN s.frameworks RETURN s",
        enforcement = enforcement,
        overrides = listOf(
            RuleOverride(
                EntityIdentity("service", "legacy-billing"), EnforcementMode.MANUAL,
                manual = ManualEnforcement(90, "Check the DI configuration by hand; ArchUnit cannot load this module."),
            ),
        ),
        activatedAt = 1_795_000_000_000,
    )

    private fun document(input: RuleInput, url: String = appUrl): RuleDocument =
        assertIs<RuleBuild.Ready>(buildRuleDocument(input, url)).document

    private fun json(document: RuleDocument): JsonObject =
        Json.parseToJsonElement(ToadieJson.encodeToString(RuleDocument.serializer(), document)).jsonObject

    private fun manualOnly(instructions: String) = RuleEnforcement(EnforcementMode.MANUAL, null, ManualEnforcement(30, instructions), null)

    private fun overrideOf(blueprint: String, identifier: String) = RuleOverride(
        EntityIdentity(blueprint, identifier), EnforcementMode.AUTOMATED, automated = AutomatedEnforcement("c", 3),
    )

    @Test
    fun `a closing push carries no overrides, so a rule with overrides Toadie would refuse can still be withdrawn`() {
        val bad = example.copy(overrides = listOf(overrideOf("service", "two words")))
        assertEquals("OVERRIDES", reason(bad), "in force: refused here")
        for (status in listOf("WITHDRAWN", "EXPIRED", "SUPERSEDED")) {
            assertEquals(JsonArray(emptyList()), json(document(bad.copy(status = status))).getValue("overrides"), status)
        }
        assertEquals(JsonArray(emptyList()), json(document(bad.copy(deleted = true))).getValue("overrides"), "deleted")
        assertEquals(1, json(document(example)).getValue("overrides").jsonArray.size, "an ACTIVE rule keeps them")
    }

    @Test
    fun `the bidirectional controls are dropped from the name and every instructions, closing pushes included (6_4, T-CR-11)`() {
        val controls = "\u061C\u200E\u200F\u2028\u2029\u202A\u202B\u202C\u202D\u202E\u2066\u2067\u2068\u2069"
        val marked = example.copy(
            name = "\u200F${example.name}\u200E",
            enforcement = manualOnly("Check\u202Ethe\u2066 DI\nconfiguration$controls\tby hand"),
            overrides = listOf(
                RuleOverride(
                    EntityIdentity("service", "legacy-billing"), EnforcementMode.MANUAL,
                    manual = ManualEnforcement(90, "\u061CBy hand\u2069."),
                ),
            ),
        )
        for (input in listOf(marked, marked.copy(status = "EXPIRED"), marked.copy(deleted = true))) {
            val sent = ToadieJson.encodeToString(RuleDocument.serializer(), document(input))
            assertTrue(sent.none { it in controls }, "nothing Toadie refuses is sent: ${input.status} deleted=${input.deleted}")
        }
        val built = document(marked)
        assertEquals(example.name, built.name)
        assertEquals("Checkthe DI\nconfiguration\tby hand", built.enforcement.manual?.instructions, "line breaks and tabs stay")
        assertEquals("By hand.", built.overrides.single().manual?.instructions)
        assertEquals("ADR-0042", document(example.copy(name = "\u200E \u200F", status = "EXPIRED")).name, "nothing left: the key")
        val markedQuery = "MATCH (s) WHERE s.t /*\u200F*/ < 3 RETURN s"
        val sentQuery = document(example.copy(scopeQuery = markedQuery)).scope.query
        assertEquals(markedQuery, sentQuery, "the query the review gate judged is never altered")
        assertEquals("ENFORCEMENT", reason(example.copy(enforcement = manualOnly("\u2066\u2069"))))
    }

    @Test
    fun `the entity grammar - a Unicode letter is fine, a space or a fullwidth digit is not, and lengths count UTF-16 units`() {
        val letter = "\uD835\uDC9C" // U+1D49C MATHEMATICAL SCRIPT CAPITAL A: a letter outside the BMP, two UTF-16 units
        assertEquals(2, letter.length)
        assertTrue(isValidEntityIdentifier("żółć-ü_1.2+x:y/z\\w='"), "Unicode letters and the punctuation")
        assertTrue(isValidEntityIdentifier(letter.repeat(100)), "100 such letters are 200 units")
        assertFalse(isValidEntityIdentifier(letter.repeat(101)), "101 are 202")
        assertTrue(isValidEntityIdentifier("a".repeat(200)) && !isValidEntityIdentifier("a".repeat(201)))
        for (bad in listOf("", ".", "..", "a b", "１", "a\tb", "a;b", "a\u0301")) assertFalse(isValidEntityIdentifier(bad), "'$bad'")
        assertTrue(isValidEntityIdentifier("..a") && isValidEntityIdentifier("a.."), "only the exact values . and .. are refused")
        assertTrue(isValidEntityBlueprint("my-blue@print_1.0:x/y=z") && isValidEntityBlueprint("a".repeat(100)))
        for (bad in listOf("", "a".repeat(101), "a b", "é", "a+b", "a\\b", "a'b")) assertFalse(isValidEntityBlueprint(bad), "'$bad'")
    }

    private fun fixture(name: String): JsonObject = Json.parseToJsonElement(ConformanceContract.text(name)).jsonObject

    private fun reason(input: RuleInput, url: String = appUrl): String =
        assertIs<RuleBuild.Unbuildable>(buildRuleDocument(input, url)).reason

    @Test
    fun `the row of the 6_4 example builds rule_json, and its soft delete builds rule-deleted_json`() {
        assertEquals(fixture("rule.json"), json(document(example)))
        // A closing push carries no overrides (the fixture's single override is the one thing that differs).
        val closing = JsonObject(fixture("rule-deleted.json") + mapOf("overrides" to JsonArray(emptyList())))
        assertEquals(closing, json(document(example.copy(revision = 8, deleted = true))))
    }

    @Test
    fun `an ADR never ACTIVE with a scope is not owed`() {
        assertEquals(RuleBuild.NotOwed, buildRuleDocument(example.copy(activatedAt = null), appUrl))
    }

    private fun JsonObject.text(key: String): String = getValue(key).toString().trim('"')

    @Test
    fun `deleted rides only with WITHDRAWN and supersededBy only while the ADR is SUPERSEDED`() {
        assertFalse("deleted" in json(document(example.copy(status = "WITHDRAWN"))), "omitted unless true")
        val gone = json(document(example.copy(status = "SUPERSEDED", deleted = true, supersededByKey = "ADR-0043")))
        assertEquals("WITHDRAWN", gone.text("status"), "a deleted rule is WITHDRAWN whatever it was")
        assertEquals("null", gone.text("supersededBy"), "and has no successor")
        assertEquals("null", json(document(example.copy(supersededByKey = "ADR-0043"))).text("supersededBy"), "an ACTIVE rule has none")
        val superseded = json(document(example.copy(status = "SUPERSEDED", supersededByKey = "ADR-0043")))
        assertEquals("ADR-0043", superseded.text("supersededBy"))
        // SUPERSEDED with no live successor (it was deleted since) is null, which Toadie accepts.
        assertEquals("null", json(document(example.copy(status = "SUPERSEDED", supersededByKey = null))).text("supersededBy"))
    }

    @Test
    fun `the unused half of an override is left out and complyBy is always present`() {
        val body = json(document(example.copy(enforcement = enforcement.copy(complyBy = null), overrides = example.overrides + RuleOverride(
            EntityIdentity("service", "other"), EnforcementMode.AUTOMATED, automated = AutomatedEnforcement("c", 3),
        ))))
        val enforcement = body.getValue("enforcement").jsonObject
        assertTrue("complyBy" in enforcement, "present as an explicit null")
        assertEquals("null", enforcement.getValue("complyBy").toString())
        val overrides = body.getValue("overrides").toString()
        assertFalse(""""automated":null""" in overrides || """"manual":null""" in overrides, overrides)
    }

    @Test
    fun `the bounds Toadie answers 400 to are refused before anything is sent`() {
        assertEquals("NAME", reason(example.copy(name = "two\nlines")))
        assertEquals("NAME", reason(example.copy(name = "x".repeat(301))))
        assertEquals("ADR-0042", document(example.copy(name = "  ")).name, "a blank name is sent as the key")
        assertEquals("SCOPE", reason(example.copy(scopeQuery = "   ")))
        assertEquals("SCOPE", reason(example.copy(scopeQuery = null)))
        assertEquals("SCOPE", reason(example.copy(scopeQuery = "x".repeat(2001))))
        assertEquals("URL", reason(example, url = "https://" + "h".repeat(1995)))
        assertEquals("KEY", reason(example.copy(key = "ADR-42")))
        assertEquals("IDENTITY", reason(example.copy(adrId = 0)))
        assertEquals("IDENTITY", reason(example.copy(revision = -1)))
        assertEquals("ENFORCEMENT", reason(example.copy(enforcement = null)))
        assertEquals("ENFORCEMENT", reason(example.copy(enforcement = enforcement.copy(mode = EnforcementMode.MANUAL))))
        assertEquals("ENFORCEMENT", reason(example.copy(enforcement = manualOnly("  "))))
        assertEquals("ENFORCEMENT", reason(example.copy(enforcement = manualOnly("x".repeat(4001)))))
        assertEquals("COMPLY_BY", reason(example.copy(enforcement = enforcement.copy(complyBy = "2027-3-1"))))
        assertEquals("OVERRIDES", reason(example.copy(overrides = List(201) { example.overrides.single() })))
        for (identifier in listOf("two words", ".", "..", "x".repeat(201), "１２")) {
            assertEquals("OVERRIDES", reason(example.copy(overrides = listOf(overrideOf("service", identifier)))), identifier)
        }
        assertEquals("OVERRIDES", reason(example.copy(overrides = listOf(overrideOf("s v", "ok")))))
        assertEquals("OVERRIDES", reason(example.copy(overrides = listOf(overrideOf("servíce", "ok")))), "a blueprint is ASCII only")
        assertEquals("SUPERSEDED_BY", reason(example.copy(status = "SUPERSEDED", supersededByKey = "ADR-0042")), "never the rule's own key")
        assertEquals("SUPERSEDED_BY", reason(example.copy(status = "SUPERSEDED", supersededByKey = "next")))
    }

    @Test
    fun `the backoff is 30 s doubling to an hour with a 0_7 to 1_3 jitter, Retry-After up to 120 s, and exact at the bounds`() {
        fun delay(attempts: Int, jitter: Double) = OutboxBackoff.delayMillis(attempts, null) { jitter }
        assertEquals(30_000L, delay(0, 0.5))
        assertEquals(21_000L, delay(0, 0.0))
        assertTrue(delay(0, 1.0) in 38_999L..39_000L, "the top of the jitter, to the millisecond")
        assertEquals(60_000L, delay(1, 0.5))
        assertEquals(1_920_000L, delay(6, 0.5))
        assertEquals(OutboxBackoff.CAP_MILLIS, delay(7, 0.5), "3840 s is clipped to the hour")
        assertEquals(OutboxBackoff.CAP_MILLIS, delay(40, 1.0), "the jitter never lifts it past the cap")
        assertEquals(5_000L, OutboxBackoff.delayMillis(9, 5) { 1.0 })
        assertEquals(120_000L, OutboxBackoff.delayMillis(0, 9_999) { 1.0 })
        assertEquals(0L, OutboxBackoff.delayMillis(0, -3) { 1.0 })
        repeat(50) { assertTrue(OutboxBackoff.delayMillis(2, null) in 84_000L..156_000L) }
    }
}
