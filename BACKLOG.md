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

- [new] **Don't log a client's cancelled response as an ERROR.** When the browser goes away mid-response (a tab closed while `/logo-light.svg` streams), `ErrorHandling.respondInternalError` logs `Unhandled exception ... Response was cancelled` at ERROR with a stack trace; it is noise that hides real errors. Classify a cancelled or closed response channel as a debug line (seen at sync point S3, 2026-11-30).

- [new] **Stop the foojay plugin miss from failing CI.** On 2026-12-12 the Gradle Plugin Portal refused to serve `org.gradle.toolchains.foojay-resolver-convention` 1.0.0 to GitHub's runners several times: in master's `gradle-vulnerability-scan` (`:verifySettingsPluginAudit`, run 48994314780), in the Docker `server` stage of a manual `e2e.yml` run (48995331507), and in the `images` build of Dependabot #46. Maven Central and the portal also returned 429 to the PR #43 and #48 runs and to master `db5bf4e`. Each time all three `scripts/gradle-retry.sh` attempts failed within about a minute, and a manual rerun passed. A retry pause of 15 s then 30 s is too short for a rate limit. The likely cause is cold caches: `cache: gradle` and the Docker build start cold after any lockfile change. Options:
  - a longer retry schedule for the plugin-portal and 429 signatures only;
  - a Docker BuildKit cache mount for `GRADLE_USER_HOME` in the `server` stage;
  - drop foojay from CI: CI already provides JDK 21 through `setup-java`, and the image has the Temurin 21 JDK as its base, so toolchain auto-provisioning is never used there. The plugin would then be needed only for local development (`settings.gradle.kts`, the `foojayResolverVersion` property and `:verifySettingsPluginAudit` would move together).

  Measure first: count the reruns across a week of master and PR runs (`gh run list`, attempt > 1).

## 1.0.0 checkup follow-ups

Source: `.claude/docs/audit-status.md` (the findings table has the evidence and the proposed fix of every id).

- [new] **Run the backup drill nightly in `e2e.yml`.** `node scripts/db-drill.mjs` (backup, restore, `--replace`, the forward migration) was run once at 1.2.0 and is recorded in `persistence.md` "Backup and restore"; a scheduled run would catch a migration that a dump cannot round-trip (a new schema or extension) before a restore does. Needs a built image in the job and the throwaway ports free (user decision D4, 2026-11-21).
- [new] **Charge the `adr-write` bucket by fan-out.** The bucket counts requests, not the people a request reaches: a participants PUT that swaps two disjoint sets removes 99 and adds 99, so one account at 120 requests a minute can still write about 24,000 bell notices and as many history rows a minute (email stays capped by the 1.2.0 budget). Weigh a request by its diff (Ktor's `requestWeight`) or add a per-actor notices-per-minute counter beside the budget row (security review of C-SEC-4, 2026-11-21).
- [new] **Tell the actor when a write went over the mail budget.** Over the daily budget the email is withheld silently: the actor does not learn that the people a write affected got a bell notice only. Surface it in the write's response or in the UI (security review of C-SEC-4, 2026-11-21).
- [new] **Checkup tier 2.** The findings that can follow 1.0.0: C-SEC-8 (hardening lows), C-SEC-9 (export slots, search shares, the successor chain walk); C-ARCH-3 (regenerate the AppCDS list with a workload that calls the ADR routes, and assert every main package has a listed class), C-ARCH-4 (direct-memory cap, `preStop`); C-GATE-5 (the Dependabot round; alerts are the owner's call), C-GATE-7 (re-measure `server/test-weights.tsv`); C-TEST-2 (a migration test on a populated database), C-TEST-3 (two concurrent sweeps), C-TEST-4, C-TEST-5 (e2e journeys); C-UI-3 (axe states), C-UI-4 (heading outline on the ADR pages); C-DRY-1 (one guarded-write block), C-DRY-2 (`catchingFailures` everywhere), C-DRY-3 (`ExpiringIndex`, `optionalBoundedString`), C-DRY-4 (`useAdrWrite`, one word module); C-API-4 (declare the 400s, type the four 409s); C-CONV-1 (publish the preference service).
- [new] **C-GATE-6: guardrail gaps.** The 400-line cap covers server main only; no feature-to-feature import rule beyond the no-cycle check of the domain packages (1.2.1); no `noUncheckedIndexedAccess`; no lock-drift check locally.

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
- [new] **Warn before an Okta session reaches its limit, and say why it ended.** 1.9.4 ends an Okta session an absolute `SSO_SESSION_MAX_HOURS` (12) after the sign-in, silently: the next request fails, the SPA signs the person out and unsaved text is lost, with no notice of the cause. Needs a nullable `LoginResponse.sessionExpiresAt` (a spec, `schema.ts` and `session.ts` change), a timer that warns a few minutes before the end and a specific sign-in notice afterwards, both with EN/PL copy (the user's decision D2, 2026-12-12). The cap also only forces a round trip to Okta: a live Okta browser session signs the person straight back in, so send `max_age`/`prompt=login` at the cap.
- [new] **Approve-and-link, or SSO-only accounts.** 1.9.0 links an Okta subject only when an ADMIN assigns it to an existing regular account (no just-in-time creation, no link-by-email on the first sign-in, no account without a password). Flow and Covenant approve and link by verified email on the first sign-in; Toadie and Lettuce create passwordless accounts. Both change login, reset and bootstrap (1.9.0 decision 1).
- [new] **An identity provider on a private address or behind an internal CA.** Production refuses an issuer that is an address literal, is not on a public address or needs a certificate outside the JVM's CAs (`SsoHttp`, `infra/outbound`). Port an allow-list like `TOADIE_ALLOWED_CIDRS` and a CA bundle (see "Toadie on an internal CA") for a self-hosted IdP; until then a truststore through `JAVA_OPTS` is the only route.
- [new] **Identity providers whose endpoints sit on other hosts than the issuer.** Every endpoint the discovery document names (authorization, token, JWKS) must be on the issuer's own origin, so a provider that splits them across hosts (Google) is unsupported by design: the client secret goes only to a host the operator configured. Supporting one needs an explicit endpoint-host allow-list in the config.
- [new] **A dormant Okta identity becomes live again on demotion or MFA-off.** An account that became an ADMIN or turned on email MFA keeps its stored identity, which is ignored while it is ineligible (and every session ended when it changed); demoting it or switching MFA off makes the old link usable again without an ADMIN touching it. A product call: clear the identity on promotion or MFA, or keep it and say so in the UI.
