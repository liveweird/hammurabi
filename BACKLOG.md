# Product backlog

Updated 2026-12-01. This file tracks **outstanding work only**. Implemented behaviour and release history belong elsewhere:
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
- [new] **Pending waiver requests in My work.** An Approver learns of a request from the bell only; My work could list the requests waiting for their decision (port Covenant's `ReviewInbox`) (P4 plan, 2026-12-01).
- [new] **A waiver expiry reminder.** A requester learns that a waiver expired only afterwards; a notice a few days before its last day (as the ADR expiry reminder does) would let them ask again in time (P4 plan).
- [new] **"Overdue" in the weekly conformance report under mixed modes.** With per-asset overrides a rule can mix automated and manual assets; the report's "overdue" counts manual reviews only, and should say so or count stale automated results too (P4 plan).
- [new] **Extend a waiver in one step.** Today a holder asks again and the Approver approves a second waiver after the first ends; an "extend until" on an approved waiver would keep its history in one row (P4 plan).
- [new] **Show the waiver's last day on an Exempt row.** In an ADR's list of assets the Waiver column stays empty for an exempt asset: the row reads Toadie's `status` only and never draws the record's `waiver` (`{waiverId, until}`). "Exempt until 2026-12-11" there, linking to the waiver's card, would spare opening the Waivers section to see how long it lasts (seen at S6, 2026-12-01).
