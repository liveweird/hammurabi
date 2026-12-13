package ch.nokillswit

import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertTrue

/**
 * The `sessionExpiresAt` of a `LoginResponse` as it is on the wire: a typed decode cannot tell a key that is absent from one that is
 * `null`, and the contract says it is ALWAYS present (a number for an Okta-started session, `null` otherwise).
 */
internal suspend fun HttpResponse.rawSessionExpiresAt(): JsonElement {
    val body = Json.parseToJsonElement(bodyAsText()).jsonObject
    assertTrue("sessionExpiresAt" in body, "the response has no sessionExpiresAt key")
    return body.getValue("sessionExpiresAt")
}
