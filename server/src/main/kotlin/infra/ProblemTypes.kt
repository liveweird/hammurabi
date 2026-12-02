package ch.nokillswit.infra

/**
 * The ONE registry of the typed RFC 7807 problems (`ProblemDetail.type`, `urn:hammurabi:problem:<name>`): every throw site that types a
 * problem takes its URI from here (a per-feature `*_PROBLEM_TYPE` constant is an alias of these), so the set the SPA branches on is
 * one list. `ProblemTypesTest` scans the main sources for a `urn:hammurabi:problem:` literal outside this file and diffs [ALL]
 * against the list `ProblemDetail.type` documents in `openapi/documentation.yaml`; a new type lands here, in [ALL] and in that list
 * in the same commit. Every other problem is `about:blank`. Adder's fifteen types are chat problems (room-busy, search-timeout, ...):
 * the ADR increments add their own here as they arrive (0.2.0: the illegal lifecycle move and the content freeze; 0.3.0: a closed
 * discussion; 0.5.0: the search's timeout and busy; 1.4.0: the conformance service's unavailability and busyness; 1.7.0: the waiver
 * conflicts; 1.9.0: the three Okta identity conflicts).
 */
object ProblemTypes {
    /** A stale `X-Expected-Revision` (409). */
    const val REVISION_CONFLICT = "urn:hammurabi:problem:revision-conflict"

    /** A lifecycle move the map does not allow, or one only the system makes (409; `adrs/AdrLifecycle.kt`). */
    const val ILLEGAL_TRANSITION = "urn:hammurabi:problem:illegal-transition"

    /** A write to an ADR the content freeze closes: content once `ACTIVE`, anything once terminal (409; `adrs/AdrLifecycle.kt`). */
    const val ADR_FROZEN = "urn:hammurabi:problem:adr-frozen"

    /**
     * A discussion write the ADR's status does not take: comments and questions once `ACTIVE`, issues and escalations before it
     * (409; `adrs/AdrDiscussionAccess.kt`).
     */
    const val DISCUSSION_CLOSED = "urn:hammurabi:problem:discussion-closed"

    /** A search outran its deadline (429 + `Retry-After`; `adrs/AdrSearchProblems.kt`): narrow it. */
    const val SEARCH_TIMEOUT = "urn:hammurabi:problem:search-timeout"

    /** The process already runs its maximum of concurrent searches (429 + `Retry-After`; `adrs/AdrSearchProblems.kt`): retry shortly. */
    const val SEARCH_BUSY = "urn:hammurabi:problem:search-busy"

    /** The process already runs its maximum of concurrent bulk exports (429 + `Retry-After`; `adrs/AdrExportRoutes.kt`): retry shortly. */
    const val EXPORT_BUSY = "urn:hammurabi:problem:export-busy"

    /**
     * A successor cannot replace a decision in force until that decision's Approver (or an administrator) accepted the link (409;
     * `adrs/AdrLifecycle.kt`): ask the predecessor's Approver to open the predecessor and accept it.
     */
    const val SUCCESSOR_NOT_ACCEPTED = "urn:hammurabi:problem:successor-not-accepted"

    /**
     * A demotion or deletion that would leave no active administrator (409; `users/UserRoutes.kt`). Every other 409 of the users API is
     * `about:blank` (an email already in use), so the SPA's editor tells the two apart by this URI.
     */
    const val LAST_ADMINISTRATOR = "urn:hammurabi:problem:last-administrator"

    /**
     * The conformance service (Toadie) cannot give the answer a write needs: disabled, unreachable, refusing this deployment's key, failing
     * (503; `adrs/AdrScopeCheck.kt`). A busy or rate-limited one is [TOADIE_BUSY], not this.
     */
    const val TOADIE_UNAVAILABLE = "urn:hammurabi:problem:toadie-unavailable"

    /**
     * Every 429 the conformance service causes (429 + `Retry-After`; `adrs/AdrScopeCheck.kt`): its own limit, this process's cap on
     * calls to it, its busy slots and the caller's `scope-check` budget. A client tells it from our own `adr-write` / `conformance`
     * buckets (plain 429).
     */
    const val TOADIE_BUSY = "urn:hammurabi:problem:toadie-busy"

    /**
     * A waiver request the ADR cannot take: it is not `ACTIVE`, has no scope, or the conformance integration is off (409;
     * `adrs/AdrWaiverAccess.kt`).
     */
    const val WAIVER_CLOSED = "urn:hammurabi:problem:waiver-closed"

    /** The asset already has a waiver request pending on this ADR (409; `adrs/AdrWaiverService.kt`). */
    const val WAIVER_DUPLICATE = "urn:hammurabi:problem:waiver-duplicate"

    /** The requester already holds the most pending waiver requests one person may on this ADR (409; `adrs/AdrWaiverService.kt`). */
    const val WAIVER_REQUEST_LIMIT = "urn:hammurabi:problem:waiver-request-limit"

    /** A waiver that is no longer a pending request, so it cannot be withdrawn (409; `adrs/AdrWaiverService.kt`): revoke it instead. */
    const val WAIVER_SETTLED = "urn:hammurabi:problem:waiver-settled"

    /** The ADMIN assigned an Okta identity while the deployment has the sign-in off (409; `users/SsoIdentity.kt`). Unlinking stays open. */
    const val SSO_DISABLED = "urn:hammurabi:problem:sso-disabled"

    /** The account cannot use the Okta sign-in: an ADMIN or an email-MFA account keeps the password (409; `users/SsoIdentity.kt`). */
    const val SSO_INELIGIBLE = "urn:hammurabi:problem:sso-ineligible"

    /** Another active account already holds this Okta identity (409; `users/SsoIdentity.kt`). */
    const val SSO_IDENTITY_CONFLICT = "urn:hammurabi:problem:sso-identity-conflict"

    /** Every registered URI; the spec's list and the main sources are diffed against it. */
    val ALL: Set<String> = setOf(
        REVISION_CONFLICT, ILLEGAL_TRANSITION, ADR_FROZEN, DISCUSSION_CLOSED, SEARCH_TIMEOUT, SEARCH_BUSY, EXPORT_BUSY,
        SUCCESSOR_NOT_ACCEPTED, LAST_ADMINISTRATOR, TOADIE_UNAVAILABLE, TOADIE_BUSY, WAIVER_CLOSED, WAIVER_DUPLICATE, WAIVER_REQUEST_LIMIT,
        WAIVER_SETTLED, SSO_DISABLED, SSO_INELIGIBLE, SSO_IDENTITY_CONFLICT,
    )
}
