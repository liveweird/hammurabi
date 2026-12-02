package ch.nokillswit

import ch.nokillswit.auth.sso.SsoTokenBudget
import ch.nokillswit.infra.RollingWindowLimiter
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.server.testing.testApplication
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The two token-endpoint call budgets of the Okta sign-in (`security.md` "SSO login (OIDC)"): per source first, then process-wide. The
 * per-IP `sso` bucket counts requests, so without the per-source budget one address could spend the whole process budget (a start and
 * a callback with junk are two requests per token call) and every real sign-in would be refused. Charged only for a call that is
 * really sent; shares the rig and the fake provider of `SsoProtocolTest`.
 */
class SsoBudgetTest {
    private fun HttpResponse.location() = headers[HttpHeaders.Location]

    private suspend fun Rig.signIn(user: Linked, mode: FakeTokenMode = FakeTokenMode.VALID, source: String? = null): String? {
        forwardedFor = source
        val attempt = start()
        return callback(attempt, grant(attempt, user, mode)).location()
    }

    private fun String?.isHandoff() = assertNotNull(this).startsWith("/login/sso#code=")

    @Test
    fun `the process-wide budget caps the token calls, over it nothing is sent`() = testApplication {
        val rig = ssoRig("sso.tokenCallsPerMinute" to "2")
        val user = linkedSsoUser("sso-budget")
        assertTrue(rig.signIn(user).isHandoff())
        val second = rig.start()
        assertTrue(rig.callback(second, rig.grant(second, user)).location().isHandoff())
        val failures = failureAudits {
            assertEquals("/login#sso_error=failed", rig.signIn(user))
        }
        assertTrue(failures.single().hasKeyValue("reason", "provider_budget"))
        assertEquals(2, rig.provider.tokenRequests.size, "the third callback sent nothing")
    }

    @Test
    fun `a refusal spends nothing - a replay and a wrong state leave the budget for the next sign-in`() = testApplication {
        val rig = ssoRig("sso.tokenCallsPerMinute" to "2")
        val user = linkedSsoUser("sso-refusal-free")
        val attempt = rig.start()
        val code = rig.grant(attempt, user)
        assertTrue(rig.callback(attempt, code).location().isHandoff(), "the first sign-in spends one of the two")
        // The same callback again (state replayed) and one with another state: neither reaches the token endpoint.
        assertEquals("/login#sso_error=failed", rig.callback(attempt, code).location())
        val wrongState = rig.get("/api/v1/login/sso/callback?code=$code&state=not-the-state", attempt.cookie)
        assertEquals("/login#sso_error=failed", wrongState.location())
        assertEquals(1, rig.provider.tokenRequests.size)
        assertTrue(rig.signIn(user).isHandoff(), "the second sign-in still has its call")
        assertEquals("/login#sso_error=failed", rig.signIn(user), "and the third does not: the budget was exactly two")
    }

    /** A callback with a code the provider never issued: the token call is sent and fails, so it keeps both charges. */
    private suspend fun Rig.junkCallback(source: String? = null): String? {
        forwardedFor = source
        val attempt = start()
        return callback(attempt, "junk-code-${attempt.state}").location()
    }

    @Test
    fun `one source cannot drain the process-wide budget with junk, a second source still gets through`() = testApplication {
        val rig = ssoRig(
            "sso.tokenCallsPerSourcePerMinute" to "2",
            "sso.tokenCallsPerMinute" to "3",
            "http.behindProxy" to "true",
        )
        val user = linkedSsoUser("sso-source")
        val flood = "203.0.113.1"
        // Two junk exchanges are sent (and fail), spending the flood's whole allowance of two.
        assertEquals("/login#sso_error=failed", rig.junkCallback(flood))
        assertEquals("/login#sso_error=failed", rig.junkCallback(flood))
        assertEquals(2, rig.provider.tokenRequests.size)
        val refused = failureAudits {
            assertEquals("/login#sso_error=failed", rig.junkCallback(flood))
            assertEquals("/login#sso_error=failed", rig.junkCallback(flood))
        }
        // Coalesced (it names no account): one line, the second folded into `suppressed`.
        assertTrue(refused.single().hasKeyValue("reason", "provider_budget_source"))
        assertEquals(2, rig.provider.tokenRequests.size, "the flood's refused callbacks sent nothing")
        // The refusals charged the process-wide budget nothing: a second source takes its third call.
        assertTrue(rig.signIn(user, source = "203.0.113.2").isHandoff())
        assertEquals(3, rig.provider.tokenRequests.size)
        // And now it IS spent, which is the process-wide budget refusing a source of its own.
        val global = failureAudits {
            assertEquals("/login#sso_error=failed", rig.signIn(user, source = "203.0.113.3"))
        }
        assertTrue(global.single().hasKeyValue("reason", "provider_budget"))
    }

    @Test
    fun `successful sign-ins from one source give their slot back, junk over the limit is still refused`() = testApplication {
        val rig = ssoRig("sso.tokenCallsPerSourcePerMinute" to "2", "http.behindProxy" to "true")
        val user = linkedSsoUser("sso-shared-address")
        val office = "203.0.113.7"
        // More real sign-ins than the per-source limit, all from one shared address: every one gets its hand-off.
        repeat(5) { assertTrue(rig.signIn(user, source = office).isHandoff(), "sign-in ${it + 1} from the shared address") }
        assertEquals(5, rig.provider.tokenRequests.size)
        // Failed exchanges are what the per-source budget bounds: two are sent, the third is refused with nothing sent.
        assertEquals("/login#sso_error=failed", rig.junkCallback(office))
        assertEquals("/login#sso_error=failed", rig.junkCallback(office))
        assertEquals(7, rig.provider.tokenRequests.size)
        val refused = failureAudits {
            assertEquals("/login#sso_error=failed", rig.junkCallback(office))
        }
        assertTrue(refused.single().hasKeyValue("reason", "provider_budget_source"))
        assertEquals(7, rig.provider.tokenRequests.size, "the junk callback over the limit sent nothing")
        // The documented residual: the failed attempts of the shared address also hold back its real sign-ins until the window moves.
        assertEquals("/login#sso_error=failed", rig.signIn(user, source = office))
        assertEquals(7, rig.provider.tokenRequests.size)
    }

    @Test
    fun `a call that never left this process is given back`() = testApplication {
        val rig = ssoRig("sso.tokenCallsPerSourcePerMinute" to "1", "sso.tokenCallsPerMinute" to "1")
        val user = linkedSsoUser("sso-refund")
        // No provider slot freed: nothing was sent, so the single call of both budgets is still there.
        assertEquals("/login#sso_error=failed", rig.signIn(user, FakeTokenMode.NOT_SENT))
        assertEquals(0, rig.provider.tokenRequests.size)
        assertTrue(rig.signIn(user).isHandoff(), "the refunded call is spent by the next sign-in")
        assertEquals(1, rig.provider.tokenRequests.size)
    }

    @Test
    fun `a provider call that was sent and failed keeps its charge`() = testApplication {
        val rig = ssoRig("sso.tokenCallsPerSourcePerMinute" to "1")
        val user = linkedSsoUser("sso-no-refund")
        assertEquals("/login#sso_error=failed", rig.signIn(user, FakeTokenMode.TRANSPORT_FAILURE))
        assertEquals(1, rig.provider.tokenRequests.size)
        val refused = failureAudits {
            assertEquals("/login#sso_error=failed", rig.signIn(user))
        }
        assertTrue(refused.single().hasKeyValue("reason", "provider_budget_source"))
        assertEquals(1, rig.provider.tokenRequests.size, "the failed call counted, so nothing more was sent")
    }

    @Test
    fun `one budget's refusal charges the other nothing, and a refund gives both back`() {
        var now = 0L
        fun budget(perSource: Int, global: Int) =
            SsoTokenBudget(RollingWindowLimiter(perSource, clock = { now }), RollingWindowLimiter(global, clock = { now }))
        // The per-source refusal never touches the process-wide budget.
        val perSource = budget(perSource = 1, global = 2)
        assertNull(perSource.charge("a"))
        assertEquals(SsoTokenBudget.REASON_SOURCE, perSource.charge("a"))
        assertEquals(SsoTokenBudget.REASON_SOURCE, perSource.charge("a"))
        assertNull(perSource.charge("b"), "the process-wide budget still had its second call")
        // The process-wide refusal gives the source its slot back, and a refund frees a slot of both.
        assertEquals(SsoTokenBudget.REASON_GLOBAL, perSource.charge("c"))
        perSource.refund("a")
        assertNull(perSource.charge("c"), "c was not charged by its own refusal, and a's refunded call freed a process-wide slot")
        // A refund gives both back; a minute later the window is empty.
        val refunded = budget(perSource = 1, global = 1)
        assertNull(refunded.charge("a"))
        refunded.refund("a")
        assertNull(refunded.charge("a"))
        now += 60_000
        assertNull(refunded.charge("a"), "a minute later the window is empty")
        // A released source slot frees ONLY the per-source budget: the process-wide charge stays.
        val released = budget(perSource = 1, global = 2)
        assertNull(released.charge("a"))
        released.releaseSource("a")
        assertNull(released.charge("a"), "the source has its slot back")
        assertEquals(SsoTokenBudget.REASON_GLOBAL, released.charge("b"), "both calls still count process-wide")
    }

    @Test
    fun `the callback reads its query only through the guarded decode`() {
        // A real request cannot express this: a test client never sends a lone `%`, and Netty answers it before any handler. So the
        // source is pinned: the callback's query comes from `callbackQuery()`, which is `guardedQuery { request.queryParameters }`, and
        // that is the ONLY place `SsoRoutes.kt` reads the query.
        val source = File(System.getProperty("repo.root") ?: "..", "server/src/main/kotlin/auth/sso/SsoRoutes.kt").readText()
        val reads = Regex("""(request\.)?(queryParameters|rawQueryParameters)\b|request\.uri|request\.queryString\(""")
            .findAll(source).map { it.value }.toList()
        assertEquals(listOf("request.queryParameters"), reads, "the query is read in exactly one place")
        val decode = Regex("""fun ApplicationCall\.callbackQuery\(\): Parameters = guardedQuery \{ request\.queryParameters \}""")
        assertTrue(decode.containsMatchIn(source), "callbackQuery() decodes inside guardedQuery")
        assertTrue("flow.callback(cookie.read(call), call.callbackQuery()," in source, "the callback route passes callbackQuery()")
    }
}
