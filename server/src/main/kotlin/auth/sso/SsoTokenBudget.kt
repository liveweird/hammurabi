package ch.nokillswit.auth.sso

import ch.nokillswit.infra.RollingWindowLimiter

/**
 * The two rolling-minute budgets of token-endpoint calls (`SSO_TOKEN_CALLS_PER_SOURCE_PER_MINUTE`, `SSO_TOKEN_CALLS_PER_MINUTE`;
 * `security.md` "SSO login (OIDC)"). The per-IP `sso` bucket counts REQUESTS, and a start plus a callback with the caller's own state
 * and a junk code is two requests per token call, so a single address could spend the whole process budget: each source is held to
 * [perSource] first, and [global] then only caps a flood from many sources.
 *
 * Charged where a call is about to be sent, never for a refused callback; a refusal by one budget charges the other nothing.
 */
internal class SsoTokenBudget(
    private val perSource: RollingWindowLimiter<String>,
    private val global: RollingWindowLimiter<Unit>,
) {
    /** Charges one call to [source]: null when admitted, else the audited reason of the budget that refused (nothing is then charged). */
    fun charge(source: String): String? {
        if (perSource.tryAcquire(source) != null) return REASON_SOURCE
        if (global.tryAcquire(Unit) != null) {
            perSource.undo(source)
            return REASON_GLOBAL
        }
        return null
    }

    /** Gives back a call [charge] admitted that never left this process. */
    fun refund(source: String) {
        perSource.undo(source)
        global.undo(Unit)
    }

    companion object {
        const val REASON_SOURCE = "provider_budget_source"
        const val REASON_GLOBAL = "provider_budget"

        fun of(config: SsoConfig) = SsoTokenBudget(
            RollingWindowLimiter(config.tokenCallsPerSourcePerMinute),
            RollingWindowLimiter(config.tokenCallsPerMinute),
        )
    }
}
