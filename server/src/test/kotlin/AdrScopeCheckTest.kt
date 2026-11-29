package ch.nokillswit

import ch.nokillswit.adrs.AdrRecord
import ch.nokillswit.adrs.AdrStatus
import ch.nokillswit.adrs.CheckedScope
import ch.nokillswit.adrs.ConformanceFailure
import ch.nokillswit.adrs.ScopeCheck
import ch.nokillswit.adrs.ScopeDiagnostic
import ch.nokillswit.adrs.requireChecked
import ch.nokillswit.adrs.requireClean
import ch.nokillswit.adrs.requireSlot
import ch.nokillswit.adrs.unavailableRefusal
import ch.nokillswit.infra.RollingWindowLimiter
import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.ServiceUnavailableException
import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.infra.ProblemTypes
import ch.nokillswit.toadie.ToadieFailure
import io.ktor.server.plugins.BadRequestException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The pure half of the review gate: what a scope check's answer becomes (no database, no Toadie). */
class AdrScopeCheckTest {
    /** Toadie's own limit, our own cap on calls to it and a busy slot: the three typed `toadie-busy` `429`s. */
    private val busyFailures = setOf(ConformanceFailure.RATE_LIMITED, ConformanceFailure.LOCAL_LIMIT, ConformanceFailure.BUSY)

    @Test
    fun `the ADR side's failure codes are the client's, one for one`() {
        // Ours alone: RULE_LOST (Toadie answered 404 for a rule this deployment delivered).
        assertEquals(ToadieFailure.entries.map { it.name }.toSet() + "RULE_LOST", ConformanceFailure.entries.map { it.name }.toSet())
    }

    @Test
    fun `every failure but a busy one is the typed 503 with a fixed sentence`() {
        val sentences = mutableSetOf<String>()
        for (failure in ConformanceFailure.entries) {
            if (failure in busyFailures) continue
            val refusal = assertFailsWith<ServiceUnavailableException>("$failure") { ScopeCheck.Unavailable(failure, 99).requireClean() }
            assertEquals(ProblemTypes.TOADIE_UNAVAILABLE, refusal.problemType)
            assertTrue(refusal.message.orEmpty().isNotBlank())
            sentences += refusal.message.orEmpty()
        }
        assertTrue(sentences.size >= 8, "each distinct cause has its own words: $sentences")
    }

    @Test
    fun `a rate limit is a 429 with Toadie's Retry-After or 60, a busy slot 5, never over two minutes`() {
        fun retry(failure: ConformanceFailure, after: Long?) =
            assertFailsWith<TooManyRequestsException> { ScopeCheck.Unavailable(failure, after).requireClean() }.retryAfterSeconds
        assertEquals(60, retry(ConformanceFailure.RATE_LIMITED, null))
        assertEquals(7, retry(ConformanceFailure.RATE_LIMITED, 7))
        assertEquals(5, retry(ConformanceFailure.BUSY, null))
        assertEquals(1, retry(ConformanceFailure.RATE_LIMITED, 0))
        assertEquals(120, retry(ConformanceFailure.RATE_LIMITED, 86_400))
    }

    @Test
    fun `every 429 Toadie causes is the typed toadie-busy - its limit, a busy slot, our cap on calls to it and the scope-check budget`() {
        for (failure in busyFailures) {
            val refusal = assertFailsWith<TooManyRequestsException>("$failure") { ScopeCheck.Unavailable(failure, 3).requireClean() }
            assertEquals(ProblemTypes.TOADIE_BUSY, refusal.problemType)
            assertEquals(3, (unavailableRefusal(failure, 3) as TooManyRequestsException).retryAfterSeconds)
        }
        // Every other failure is the 503 of `toadie-unavailable`, whoever asks (the gate, the PUT, the proxies).
        for (failure in ConformanceFailure.entries - busyFailures) {
            val refusal = unavailableRefusal(failure, 3)
            assertEquals(ProblemTypes.TOADIE_UNAVAILABLE, (refusal as ServiceUnavailableException).problemType, "$failure")
        }
        var now = 0L
        val budget = RollingWindowLimiter<UInt>(limit = 1, clock = { now })
        budget.requireSlot(1u)
        val exhausted = assertFailsWith<TooManyRequestsException> { budget.requireSlot(1u) }
        assertEquals(ProblemTypes.TOADIE_BUSY, exhausted.problemType)
        assertEquals(60, exhausted.retryAfterSeconds)
        budget.requireSlot(2u)
        now += 3_600_000
        budget.requireSlot(1u)
        val longWait = RollingWindowLimiter<UInt>(limit = 1, windowMillis = 3_600_000, clock = { now })
        longWait.requireSlot(1u)
        val over = assertFailsWith<TooManyRequestsException> { longWait.requireSlot(1u) }
        assertEquals(120, over.retryAfterSeconds, "never over two minutes")
    }

    @Test
    fun `a rejected key says so in plain words, for a 401 and a 403 alike, and names neither the key nor the address`() {
        for (failure in listOf(ConformanceFailure.UNAUTHORIZED, ConformanceFailure.FORBIDDEN)) {
            val detail = unavailableRefusal(failure, null).message.orEmpty()
            assertTrue("rejected" in detail && "integration key" in detail && "administrator" in detail, detail)
        }
    }

    @Test
    fun `diagnostics become codes and positions - a hostile code is not echoed, a long list is cut`() {
        val findings = listOf(
            ScopeDiagnostic("SYNTAX_ERROR", 2, 5),
            ScopeDiagnostic("no spaces <script> allowed", 1, 1),
            ScopeDiagnostic("WORKSPACE_TOO_LARGE", null, null),
        ) + List(10) { ScopeDiagnostic("EXTRA_$it", 9, 9) }
        val detail = assertFailsWith<BadRequestException> { ScopeCheck.Diagnostics(findings).requireClean() }.message.orEmpty()
        assertTrue("SYNTAX_ERROR at 2:5" in detail, detail)
        assertTrue("UNKNOWN at 1:1" in detail && "<script>" !in detail, detail)
        assertTrue(", WORKSPACE_TOO_LARGE," in detail, "a finding with no position is its code alone: $detail")
        assertTrue(detail.endsWith("and 3 more"), detail)
        ScopeCheck.Clean.requireClean()
    }

    @Test
    fun `the deadline diagnostic is Toadie's own overload - a retry (503) even beside other findings, the other limits stay 400`() {
        val overload = assertFailsWith<ServiceUnavailableException> {
            val findings = listOf(ScopeDiagnostic("SYNTAX_ERROR", 1, 1), ScopeDiagnostic("DEADLINE_EXCEEDED", null, null))
            ScopeCheck.Diagnostics(findings).requireClean()
        }
        assertEquals(ProblemTypes.TOADIE_UNAVAILABLE, overload.problemType)
        assertTrue("retry" in overload.message.orEmpty())
        for (code in listOf("BINDING_LIMIT", "WORKSPACE_TOO_LARGE")) {
            assertFailsWith<BadRequestException> { ScopeCheck.Diagnostics(listOf(ScopeDiagnostic(code, null, null))).requireClean() }
        }
    }

    @Test
    fun `a verdict is trusted only for the revision and the scope it saw`() {
        val record = AdrRecord(1u, 1, "n", "p", "c", "d", "a", "q", AdrStatus.SOLUTION_DRAFT, null, 5, 1u, 0, 0, 0, scopeQuery = "Q")
        requireChecked(CheckedScope(5, "Q"), record.revision, "Q")
        for (checked in listOf(null, CheckedScope(4, "Q"), CheckedScope(5, "other"))) {
            val conflict = assertFailsWith<ConflictException> { requireChecked(checked, record.revision, "Q") }
            assertEquals(ProblemTypes.REVISION_CONFLICT, conflict.problemType)
            assertFalse(conflict.message.orEmpty().isBlank())
        }
    }
}
