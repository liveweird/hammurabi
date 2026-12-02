package ch.nokillswit.auth.sso

import ch.nokillswit.infra.maskedSecret
import kotlinx.serialization.Serializable

/** The paths of the public Okta sign-in surface (`SSO_CALLBACK_PATH`, the redirect URI's one path, is in `SsoConfig.kt`). */
internal const val LOGIN_OPTIONS_PATH = "/api/v1/login/options"
internal const val SSO_START_PATH = "/api/v1/login/sso/start"
internal const val SSO_EXCHANGE_PATH = "/api/v1/login/sso/exchange"

/** The button the login page draws: only the operator's label (`SSO_LABEL`, default `Okta`), never a URL. */
@Serializable
data class SsoOption(val label: String)

/** `GET /api/v1/login/options`: `sso` is null while the deployment has the Okta sign-in off. */
@Serializable
data class LoginOptionsResponse(val sso: SsoOption?)

/** The single-use hand-off code the callback left in the URL fragment; an identity assertion for 60 seconds, so it is never printed. */
@Serializable
data class SsoExchangeRequest(val code: String) {
    override fun toString() = "SsoExchangeRequest(code=${maskedSecret(code)})"
}
