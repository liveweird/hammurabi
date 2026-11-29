package ch.nokillswit

import ch.nokillswit.adrs.AdrEntityRef
import ch.nokillswit.adrs.AdrEnforcementMode
import ch.nokillswit.adrs.AdrManual
import ch.nokillswit.adrs.AdrOverride
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The names of an override's asset in Toadie's grammar (`infra/validation/EntityGrammar.kt`), refused at the PUT: a push Toadie refuses
 * for the shape of a name is refused for good, so the write must not let one in. The pure grammar is `ToadieRuleDocumentTest`'s.
 */
class AdrOverrideGrammarTest {
    private fun override(blueprint: String, identifier: String) = AdrOverride(
        AdrEntityRef(blueprint, identifier), AdrEnforcementMode.MANUAL, manual = AdrManual(30, "Review by hand."),
    )

    @Test
    fun `a name Toadie would refuse is a 400 at the PUT, and a Unicode letter or the punctuation is accepted`() = testApplication {
        usePostgresTestcontainer()
        val cast = adrCast()
        val adr = cast.raise(complete = true)
        val client = cast.driver.client
        for ((blueprint, identifier) in listOf(
            "service" to "two words", "service" to ".", "service" to "..", "service" to "１２", "service" to "a;b",
            "ser vice" to "ok", "servíce" to "ok", "service" to "x".repeat(201), "s".repeat(101) to "ok",
            // 101 letters outside the BMP are 202 UTF-16 units.
            "service" to "𝒜".repeat(101),
        )) {
            val request = enforcementRequest(scopeQuery = null, overrides = listOf(override(blueprint, identifier)))
            val response = client.saveEnforcement(adr.id, request)
            assertEquals(HttpStatusCode.BadRequest, response.status, "'$blueprint' / '${identifier.take(12)}'")
        }
        val fine = listOf(
            override("service", "żółć-ü_1.2+x:y/z\\w='"),
            override("my-blue@print.v1:x/y=z", "..a"),
            override("service", "𝒜".repeat(100)),
        )
        val accepted = client.saveEnforcement(adr.id, enforcementRequest(scopeQuery = null, overrides = fine))
        assertEquals(HttpStatusCode.NoContent, accepted.status)
        assertEquals(3, client.getAdr(adr.id).overrides.size)
    }
}
