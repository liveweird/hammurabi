# Product backlog

Updated 2026-12-02. This file tracks **outstanding work only**. Implemented behaviour and release history belong elsewhere:
- [README.md](README.md);
- the [application changelog](web/src/changelog/entries.ts);
- the topic guides under `.claude/docs/` (the roadmap: `.claude/docs/product.md`).

Entries are proposals, not delivery commitments.

**Status tags.** Every top-level item under a `##` section opens with one tag:
- `[next]`: what comes next;
- `[todo]`: confirmed, to do;
- `[new]`: proposed, not yet confirmed. That includes the decisions only the user can take. Claude adds items as
  `[new]`, and only the user promotes them;
- `[parked]`: deliberately set aside until a trigger;
- `[blocked]`: waiting on someone or something else.

The `backlog` mod (`liveweird/claude-mods`) summarises the tags on the status line and in `/backlog`.

## Foundation follow-ups

- [new] **External systems writing ADRs.** Port Flow's `integration/` service tokens when an external system should create or update ADRs.

- [new] **Toadie on an internal CA** (`TOADIE_CA_BUNDLE`): port Flow's `CaBundle.kt` so a Toadie with an internal-CA certificate works in production without a JVM-wide truststore; until then, a truststore through `JAVA_OPTS` (`-Djavax.net.ssl.trustStore=…`).

- [new] **Maven Central rate-limits the Docker image build (`429 Too Many Requests`).** The CI `images` job and the e2e "Build images" step failed 7 times on 2026-12-13/14 resolving `io.ktor:ktor-version-catalog:3.6.2`; every rerun minutes later passed. The logs say `Received status code 429 from server: Too Many Requests` (run 49196427991, attempt 1): Central throttles the shared GitHub runner addresses, and the image build downloads every dependency fresh (no layer cache, on purpose: `ci.yml` "images"). `gradle-retry` already retries it (`Could not GET`) but gives up after 15 s and 30 s pauses. Recommended: treat a 429 as its own case in `scripts/gradle-retry.sh` with a longer, growing pause (about 60, 120, 240 s) and 5 attempts, which costs nothing on a green build. Alternatives, heavier: warm the image build from the CI host's Gradle cache, or a mirror ahead of Central in `settings.gradle.kts` (a supply-chain change; verification metadata still pins every artifact).

- [new] **Don't log a client's cancelled response as an ERROR.** When the browser goes away mid-response (a tab closed while `/logo-light.svg` streams), `ErrorHandling.respondInternalError` logs `Unhandled exception ... Response was cancelled` at ERROR with a stack trace; it is noise that hides real errors. Classify a cancelled or closed response channel as a debug line (seen at sync point S3, 2026-11-30).

## 1.0.0 checkup follow-ups

Source: `.claude/docs/audit-status.md` (the findings table has the evidence and the proposed fix of every id).

- [new] **Run the backup drill nightly in `e2e.yml`.** `node scripts/db-drill.mjs` (backup, restore, `--replace`, the forward migration) was run at 1.2.0 and again on 2026-12-14 at V29 (its forward step still modelled V26) and is recorded in `persistence.md` "Backup and restore"; a scheduled run would catch a migration that a dump cannot round-trip (a new schema or extension) before a restore does. Needs a built image in the job and the throwaway ports free (user decision D4, 2026-11-21).
- [new] **Charge the `adr-write` bucket by fan-out.** The bucket counts requests, not the people a request reaches: a participants PUT that swaps two disjoint sets removes 99 and adds 99, so one account at 120 requests a minute can still write about 24,000 bell notices and as many history rows a minute (email stays capped by the 1.2.0 budget). Weigh a request by its diff (Ktor's `requestWeight`) or add a per-actor notices-per-minute counter beside the budget row (security review of C-SEC-4, 2026-11-21).
- [new] **Tell the actor when a write went over the mail budget.** Over the daily budget the email is withheld silently: the actor does not learn that the people a write affected got a bell notice only. Surface it in the write's response or in the UI (security review of C-SEC-4, 2026-11-21).
- [new] **Checkup tier 2.** The findings that can follow 1.0.0: C-GATE-5 (the Dependabot round; alerts are the owner's call).
- [new] **C-GATE-6: `noUncheckedIndexedAccess`.** The one guardrail gap left (`web/tsconfig.app.json`): turning it on is a sweep of the SPA's indexed reads. The web size cap, the feature-to-feature import allow-list and the local lock-drift check are in.

## 1.3.x review follow-ups

- [new] **Check the stored lenses' tag filters.** Since 1.2.2 a `tag` filter must be a valid tag name, but no stored lens was checked: a lens saved through the API earlier with, say, `#frontend` answers `400` when opened (release-noted in 1.3.1). A one-off read of `lenses.filters` for tag values that fail the grammar (and a fix-up or a note to their owners) would close it (review of 1.2.2–1.3.0, 2026-11-22).
- [new] **Measure My work on a large participation set.** `GET /adrs/my-work` runs per-ADR lateral lookups for every ADR the caller is on (terminal ones included in the history lookup) and is the landing page after sign-in; 1.3.1 caps it at 120 calls a minute per user. Time it with a user on a few thousand ADRs before deciding whether it needs an index or a narrower scan (`adr-model.md` "My work") (same review).
- [new] **Small server tidy-ups.** `successorId=0` answers `404` although the spec says `minimum: 1` (a `400`); `ReadSnapshotTest` only greps source text, so it cannot tell which transaction a string sits in; `Database.kt` re-checks `adrs.expiry.reminderDays` against the same bounds as `NotificationSweep` (one check, one place); a repeated and a malformed `X-Expected-Revision` share one message, so their tests cannot tell the two paths apart (same review).
- [new] **Fold `AccountForm.module.css` into the theme.** 1.3.1 moved the shared styling into `theme.module.css` and listed every remaining module in `web/CLAUDE.md`; the account forms' padding and hairlines could use the new `surface`/`ruleAbove` classes, but those pages were not in the before/after screenshot set, so it waits for a visual check (same review).

## 1.4.x conformance follow-ups

- [new] **Cap rule activations per account.** Toadie's rule mirror holds at most 1000 rules (or 64 MiB), keeps closed and deleted rules, and refuses every new key once full (`urn:toadie:conformance-registry-full`, CR-B). Two cooperating users can activate about 20 scoped ADRs a minute, so a daily cap per Driver/Approver, and a way to retire rules on Toadie's side, would keep one pair from filling it (C2–C5 security audit, 2026-11-29).
- [new] **Small conformance tidy-ups.** The supersede's "predecessor changed while locked" `409` (`AdrTransitions.kt`) has no test (it needs a race seam); no test diffs the spec's `AdrEntityRef` patterns against `infra/validation/EntityGrammar.kt`; the outbox sweep does not refresh the pending gauge while it is paused after a deployment-wide refusal (C5 review, 2026-11-29).
- [new] **Type the enforcement PUT's 400s.** A scope Toadie reports problems in, clearing the scope of a decision in force, and a missing amendment reason are three plain `400`s, so the editor shows one shared sentence and points at the preview for the diagnostics. Typed `urn:hammurabi:problem:*` URIs (with the diagnostics in the body) would let it name the cause (C6, 2026-11-29).
- [new] **Tell the Approver when a rule's scope breaks.** A scope that stops validating (`SCOPE_INVALID`) or grows past Toadie's cap (`SCOPE_TOO_LARGE`) shows only in the ADR's Conformance panel; nobody is notified. The weekly conformance report (1.5.0) carries counts only; a notice or a line in that report would reach the Approver who has to amend the scope (P2 plan, 2026-11-29).

## 1.7.x waiver follow-ups

- [new] **ADMIN redaction of a decided waiver's text.** A decided waiver keeps its reason, title and decision note for good (only a withdrawn request is wiped), and an approved reason has also left for Toadie. Let an ADMIN blank the reason, the title and the note of a decided waiver (audited, ids only), and keep the approval's note beside a revocation's note instead of overwriting it (S6 L3).
- [new] **A lapsed REQUESTED row blocks a new request for the same asset until it is withdrawn.** A request whose `requestedUntil` has passed stays `REQUESTED`, so the V26 partial unique index (`uq_adr_waivers_requested`, one `REQUESTED` row per asset and ADR) refuses a fresh request for that asset with `waiver-duplicate` until somebody withdraws or rejects the old one. The index is frozen, so lapsing such requests (a state or a sweep) needs a new migration (S6).
- [new] **Tell waiver holders and pending requesters when their ADR leaves ACTIVE or is deleted.** Toadie is sent the closing `[]`, but the approved waivers stay `APPROVED` and their holders, and the requesters of the pending requests, are told nothing (the pending ones stay open for the Approver to reject) (S6).
- [new] **"Overdue" in the weekly conformance report under mixed modes.** With per-asset overrides a rule can mix automated and manual assets; the report's "overdue" counts manual reviews only, and should say so or count stale automated results too (P4 plan).

## 1.9.x Okta sign-in follow-ups

Source: the 1.9.0 plan and the user's decisions of 2026-12-02 (`.claude/docs/security.md` "SSO login (OIDC)" lists what was left out on purpose).

- [new] **Provider (RP-initiated) sign-out for Okta sessions.** Signing out of Hammurabi is local only: the person's Okta browser session stays open, so "Sign in with Okta" signs them straight back in. Ending it at Okta needs the ID token (or a server-side session row) kept at rest, an Okta sign-out redirect URI and a post-logout landing; Toadie, Lettuce and Covenant did it (1.9.0 decision 3a/4a: local only).
- [new] **Approve-and-link, or SSO-only accounts.** 1.9.0 links an Okta subject only when an ADMIN assigns it to an existing regular account (no just-in-time creation, no link-by-email on the first sign-in, no account without a password). Flow and Covenant approve and link by verified email on the first sign-in; Toadie and Lettuce create passwordless accounts. Both change login, reset and bootstrap (1.9.0 decision 1).
- [new] **An identity provider on a private address or behind an internal CA.** Production refuses an issuer that is an address literal, is not on a public address or needs a certificate outside the JVM's CAs (`SsoHttp`, `infra/outbound`). Port an allow-list like `TOADIE_ALLOWED_CIDRS` and a CA bundle (see "Toadie on an internal CA") for a self-hosted IdP; until then a truststore through `JAVA_OPTS` is the only route.
- [new] **Identity providers whose endpoints sit on other hosts than the issuer.** Every endpoint the discovery document names (authorization, token, JWKS) must be on the issuer's own origin, so a provider that splits them across hosts (Google) is unsupported by design: the client secret goes only to a host the operator configured. Supporting one needs an explicit endpoint-host allow-list in the config.
- [new] **Say outside the edit page that a stored Okta identity comes back.** 1.9.5 shows a dormant identity as Inactive on the user edit page only; switching email MFA off on the feature-flags pages (or demoting elsewhere) revives it with no panel in sight. Say so there (feature-flags pages), add a Users-list marker like Astrolabe's `ssoLinked`, and an audit line.
