package ch.nokillswit

import ch.nokillswit.adrs.AdrAutomated
import ch.nokillswit.adrs.AdrEnforcement
import ch.nokillswit.adrs.AdrEnforcementMode
import ch.nokillswit.adrs.AdrEnforcementRequest
import ch.nokillswit.adrs.AdrEntityRef
import ch.nokillswit.adrs.AdrManual
import ch.nokillswit.adrs.AdrOverride
import ch.nokillswit.adrs.AdrService
import ch.nokillswit.adrs.toStored
import ch.nokillswit.infra.revision.EXPECTED_REVISION_HEADER
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update

/** A scope that needs no Toadie to be stored (a pre-active ADR keeps any text; Toadie is asked entering review). */
const val SCOPE = "MATCH (s:service) WHERE 'java' IN s.languages RETURN s"
const val TEST_TOADIE_KEY = "enforcement-test-key-77f1"

fun automatedEnforcement(checkId: String = "arch-check", freshnessDays: Int = 30, complyBy: String? = null) =
    AdrEnforcement(AdrEnforcementMode.AUTOMATED, automated = AdrAutomated(checkId, freshnessDays), complyBy = complyBy)

fun manualEnforcement(
    cadenceDays: Int = 90,
    instructions: String = "Open the service and check the injection style.",
    complyBy: String? = null,
) =
    AdrEnforcement(AdrEnforcementMode.MANUAL, manual = AdrManual(cadenceDays, instructions), complyBy = complyBy)

fun manualOverride(identifier: String, blueprint: String = "service", cadenceDays: Int = 30, instructions: String = "Review by hand.") =
    AdrOverride(AdrEntityRef(blueprint, identifier), AdrEnforcementMode.MANUAL, manual = AdrManual(cadenceDays, instructions))

/** A complete "Applies to" request: the common starting point of an edit. */
fun enforcementRequest(
    scopeQuery: String? = SCOPE,
    enforcement: AdrEnforcement? = automatedEnforcement(),
    overrides: List<AdrOverride> = emptyList(),
    reason: String? = null,
) = AdrEnforcementRequest(scopeQuery, enforcement, overrides, reason)

/** The enforcement PUT at an explicit [revision] (null = no header at all). */
suspend fun HttpClient.putEnforcement(id: UInt, revision: Long?, request: AdrEnforcementRequest): HttpResponse =
    put("/api/v1/adrs/$id/enforcement") {
        revision?.let { header(EXPECTED_REVISION_HEADER, it.toString()) }
        contentType(ContentType.Application.Json)
        setBody(request)
    }

/** The enforcement PUT at the ADR's CURRENT revision. */
suspend fun HttpClient.saveEnforcement(id: UInt, request: AdrEnforcementRequest): HttpResponse =
    putEnforcement(id, getAdr(id).revision, request)

/** Boots the app with the Toadie integration ON against [fake] (a development boot: the loopback fake is reachable). */
suspend fun ApplicationTestBuilder.useToadie(fake: FakeToadie, vararg overrides: Pair<String, String>) {
    configureApp(
        "toadie.enabled" to "true", "toadie.baseUrl" to fake.baseUrl, "toadie.apiKey" to TEST_TOADIE_KEY, *overrides,
    )
    startApplication()
}

/** Writes the "Applies to" columns straight into the table (no check, no event, no revision bump): a state a test starts from. */
suspend fun forceAdrScope(id: UInt, scopeQuery: String?, enforcement: AdrEnforcement? = null) {
    suspendTransaction(sharedDatabaseForTests()) {
        AdrService.Adrs.update({ AdrService.Adrs.id eq id }) {
            it[AdrService.Adrs.scopeQuery] = scopeQuery
            it[AdrService.Adrs.enforcement] = enforcement?.toStored()
        }
    }
}

/** A Toadie preview answer with one diagnostic (code and position, plus message text that must never be echoed). */
const val DIAGNOSTIC_PREVIEW =
    """{"diagnostics":[{"code":"UNKNOWN_BLUEPRINT","message":"LEAKED-TOADIE-TEXT","line":1,"column":8,""" +
        """"endLine":1,"endColumn":15,"suggestion":"service"}],"total":0,"byBlueprint":[],"byTeam":[],""" +
        """"undetermined":0,"sample":[],"evaluatedAt":1795996800000}"""
