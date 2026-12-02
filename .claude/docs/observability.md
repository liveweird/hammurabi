### Observability

`plugins/OpenTelemetry.kt` installs `KtorServerTelemetry` and obtains the SDK via
`getOpenTelemetry("hammurabi")` from the `core` module. `plugins/Monitoring.kt` separately installs
Dropwizard metrics (dumped to the `metrics` logger by a `Slf4jReporter` every `monitoring.reporterIntervalSeconds`, env
`METRICS_REPORT_INTERVAL_SECONDS`: default **300**, `0` = reporter off with the meters still collected, otherwise 30..3600, anything
else fails startup via `requireConfigInt`; it was a fixed 10 s in Flow, a main source of idle allocation and
log volume, since each dump formats the whole registry into dozens of lines the console logs exporter re-emits; nothing in the repo —
docs, e2e, tests — reads those lines, they are a look-back aid; pinned by `MonitoringReporterConfigTest`; the registry is a `TelemetryRegistry` — timers on a true sliding window of `telemetry.sampleIntervalSeconds`, capped at 300 s (the reservoir keeps ~16 bytes per timer update until it ages out of the window, so the cap bounds the memory cost per request) — published as `MetricRegistryKey`, and Ktor's JVM metric sets are OFF (`registerJvmMetricSets = false`: its thread-states gauge dumped every thread on each reporter run; the telemetry sampler reads the MXBeans itself), see "Telemetry") and the `CallId` plugin using `X-Request-Id`
(client-supplied ids are honored only when ≤64 URL-safe chars — they reach logs and OTel
attributes, so junk is ignored rather than propagated). The SDK is also wired for **logs**: a
Logback `OpenTelemetryAppender` (`server/src/main/resources/logback.xml`, the sole root appender
— re-adding STDOUT would double every line, since the interim `console` logs exporter already
prints to System.out) bridges every SLF4J log into the OTel logs SDK, and
`configureOpenTelemetry` (`plugins/OpenTelemetry.kt`) installs the appender (flushing the
pre-install boot-log buffer) while `getOpenTelemetry` (`core/.../OpenTelemetry.kt`) sets the
interim exporter to `console`. Defaults are set via `addPropertiesSupplier` (the lowest-precedence
config tier) **on purpose**, so the sink can be redirected to a collector by env alone with no
code change — set `OTEL_LOGS_EXPORTER=otlp` + `OTEL_EXPORTER_OTLP_ENDPOINT` (the
`opentelemetry-exporter-otlp` dep is already on the classpath); `OTEL_TRACES_EXPORTER` likewise.
Metrics and traces exporters default to `none` (`otel.metrics.exporter`/`otel.traces.exporter`).
**Shutdown ordering (the SDK closes LAST).** JVM shutdown hooks run concurrently and unordered. The
OpenTelemetry autoconfigure SDK registers its own hook (flush + close the logs pipeline) and Ktor's
`start(wait = true)` registers another (it fires `ApplicationStopping`, where a component may audit a final event); with both live, the SDK often closed first and every audit line
emitted during Ktor's stop was silently dropped (the DB release still happened — only the log line
vanished). So `getOpenTelemetry` (`core`) calls `disableShutdownHook()` and `configureOpenTelemetry`
registers `TelemetryShutdown`'s hook instead: it waits (bounded, 20 s) for `ApplicationStopped` — the end of
Ktor's stop — and only then closes the SDK. Ktor raises an event's handlers in subscription order, so the
latch handler is subscribed from inside the `ApplicationStarted` handler (after every module has subscribed its
own `ApplicationStopped` work — the pool dispose) and therefore runs last. The 20 s sits
in a budget: Ktor grace + timeout ≈ 11 s by default, and 20 s + the SDK's ≤10 s `close()`
is exactly the Kubernetes default `terminationGracePeriodSeconds` (30 s), so `k8s/app-deployment.yaml` sets 45 s
(`JvmMemoryFlagsTest` asserts it is at least `STOP_WAIT_SECONDS` + 10 s + 15 s) — raising Ktor's shutdown timeout or
lowering the pod's grace must revisit `STOP_WAIT_SECONDS`; if the application never finished starting (a boot failure)
there is no Ktor stop to wait for and it flushes at once, so the failure's own lines still export. Anything
that must log during a stop belongs in an `ApplicationStopping`/`ApplicationStopped` handler, never in its
own JVM hook (it would race the SDK again). Pinned by `ShutdownAuditTest`: a forked child JVM (a real Netty
server + the real `configureOpenTelemetry`) gets `kill -TERM` and its stdout must hold the line its
`ApplicationStopping` handler audited (not `Process.destroy()`, which closes the child's pipes first).

**Convention for non-fatal "this should never happen" events:** emit a WARN with the
`SHOULD_NEVER_HAPPEN` marker (`MarkerFactory.getMarker`) plus key/value attributes — they flow
through the appender to OTel. Reserve it for branches that are genuinely unreachable by ordinary
requests (no current usage — Lettuce's history shows how easily an "unreachable" branch turns out
to be a routine denial path).

**The client-address fallback (WARN log, no audit event; `security.md` "The client address is NUMERIC").** Logger `ch.nokillswit.infra.ClientAddress`: WARN `the trusted X-Forwarded-For hop is not an IP address (N call(s) in this window): ...` at most once per ten minutes per process, N the calls folded since the last line, no client text (it is attacker-chosen).

**The 500 line (`plugins/ErrorHandling.kt`, `plugins/ScrubbedFailure.kt`).** The catch-all logs ERROR `Unhandled exception while processing <METHOD> <path>` (no query string) with the failure as its throwable. When the cause chain holds a database exception (`R2dbcException`, which Exposed's `ExposedR2dbcException` extends, or `java.sql.SQLException`), OR any link has suppressed exceptions, OR the chain is deeper than the walk's 32-link bound (fail closed: a database exception could hide in either), the throwable is replaced by `ScrubbedFailure`s mirroring the chain: each link is `<exception class name> [SQLSTATE <state>]` with the original stack frames and NO message and no suppressed exceptions, because a driver or Exposed message can carry bound values (Exposed expands the statement's arguments into the message when the transaction's `debug` flag is on; Postgres echoes values into some messages), and a message body, a title or a search term is such a value. Any other failure is logged unchanged. Two one-line sites that render a failure without a stack use `scrubbedSummary()` (the links joined by ` <- `): the telemetry collector WARN/DEBUG and the readiness probe's DEBUG. `LogHygieneTest` pins it (the echo test proves the leak is closed; the 57014 test only pins that the line still names the driver class and the SQLSTATE); `ScrubbedFailureTest` pins the rendering. **No logger below INFO prints a failure's message:** DEBUG statement logging of the driver stays off, and `logback.xml` pins the two other loggers that would print a cause below INFO, `Exposed` (its DEBUG `Transaction attempt #N failed: ${cause.message}`) and `io.ktor.server.plugins.statuspages` (its TRACE line with the URI and `cause.toString()`), to INFO.

**Spans carry an exception's type only.** The Ktor instrumentation records the RAW throwable of a failed request (`Span.recordException`: `exception.message` and `exception.stacktrace` with every "Caused by" message). `core`'s `getOpenTelemetry` wraps whichever exporter `OTEL_TRACES_EXPORTER` selects in `ScrubbedSpanExporter` (`addSpanExporterCustomizer`), which drops those two attributes from every span event, empties a span status description and drops the request's query string (`url.query`, with the full-URL spellings `url.full`, `http.url`, `http.target`: it holds what a user typed into a search or a filter); `exception.type` and every other attribute stay. Pinned by `ScrubbedSpanExporterTest` (the wrapper, and the real `getOpenTelemetry` wiring through a test-only exporter SPI). The OTel logs appender needs no wrapper: the 500 catch-all hands it the scrubbed throwable.

**Database connection guards (WARN logs, no audit event; `persistence.md` "Connection pool").** Logger
`ch.nokillswit.infra.db.LeakedSocketGuard`: `closed the socket of a broken database connection the driver had left open (backend pid
<pid>; its transaction rolls back)` each time the guard disposes a socket r2dbc-postgresql gave up on without closing (the r2dbc-postgresql
1.1.3 driver bug; it follows the driver's own `Connection Error` ERROR, e.g. "Response queue is full"); `leaked-socket guard disabled:
r2dbc-postgresql internals not found` once at boot (pool setup), if a driver upgrade renamed the internals it reads. A pooled session
the server ends under `idle_in_transaction_session_timeout` surfaces in Hammurabi only as a generic connection-closed error on its next
statement (in its own request or job); the `FATAL 25P03` naming the idle timeout is in the PostgreSQL log alone.

**Audit trail.** Security-relevant events are structured INFO logs on the dedicated
`ch.nokillswit.audit` logger with the `AUDIT` marker, emitted via `audit("area.event", "key" to value, …)`
(`audit/Audit.kt`) — they ride the same Logback→OTel pipeline, so shipping them to a
collector/SIEM is env-only. Fields travel as SLF4J key/values, not in the message text (assert
with `hasKeyValue` from `TestEnvironment.kt`). Emitted today:

- `login.success` / `login.failure` (with `reason`: unknown_email/wrong_password) /
  `login.lockout` (the throttle tripping) / `login.rejected_locked` (an attempt against a locked
  account) / `login.capacity_rejected` (an unseen identity cannot be admitted into the full
  throttle: `/login` only); **login audits name the identity by `email` ONLY when an account with that address exists, and by the
  fixed-size, KEYED `emailDigest` (`auth/AuditDigest.kt`: HMAC-SHA256 of the folded address, hex) when none does** (C-SEC-7): the failure
  (`reason=unknown_email`), the lockout and both refusals of an identity with no account carry the digest, an oversized submission
  included (it cannot match an account and is not looked up). What is typed into the email box can be anything, a password included,
  so it never reaches a log in the clear; a known account keeps `email` on the same lines (`AuthAuditIdentityTest`). `/login` therefore
  runs ONE fixed-shape existence query (`UserService.accountExists`, `SELECT id ... LIMIT 1` over active accounts) BEFORE the lock
  check, only to pick the identity of the line: the same single statement for a known and an unknown address, so the 429 refusals
  (locked, capacity) still say nothing about existence; the full lookup (the account and its features) stays AFTER the check. An
  address longer than 254 characters cannot match an account and is not probed. **The digest is keyed, not a plain hash**: a pasted
  weak password under an unsalted SHA-256 is recoverable offline by trying candidates, so the key is derived from the JWT secret
  (`HMAC-SHA256(jwtSecret, "hammurabi.audit-digest.v1")`, then HMAC of the folded address): the one secret every mode already requires
  (production refuses a missing or public one), no new setting, and the fixed label keeps the key a different value from the token
  signing secret. Repeated attempts at one address carry one digest within a deployment (an operator can correlate a guessing run);
  rotating the JWT secret changes every digest. The in-memory lockout key (`loginIdentityKey`, an unkeyed hash) is never logged.
  `login.lockout` and `login.rejected_locked` are also written, with `userId` and `source` (`mfa` or
  `password_change`) instead of the email, when a wrong MFA code or a wrong current password on the self password change trips or
  meets that one throttle (`auth/AccountLockout.kt`); those two routes act on a KNOWN account, which the throttle counts even at a
  full store, so they never write `login.capacity_rejected`. **`login.lockout` also carries `lockSeconds` (the length of the lock just
  set, a number) and `escalationLevel`** (0 = the flat window, a window of wrong passwords only at `/login` or on the change; n >= 1 = the
  n-th consecutive lock whose window held a wrong emailed code, whichever failure tripped it, whose length doubles per level up to the cap: `security.md` "progressive for
  MFA codes ONLY"). These two fields exist only in this audit line; the 429 answer is identical for every cause and discloses neither,
  and `login.rejected_locked` is unchanged. An `escalationLevel` of 2 or more means someone holding the password is guessing codes,
- `login.mfa_challenge` (email/userId — correct credentials, second factor pending) /
  `login.mfa_success` / `login.mfa_failure` (with `reason`:
  unknown_challenge/expired/wrong_code/too_many_attempts/user_gone/credential_changed, and `userId` whenever the challenge was
  found, i.e. every reason but unknown_challenge) /
  `login.mfa_unavailable` (MFA enabled on a mail-less deployment → 503) /
  `login.mfa_capacity_rejected` (the pending challenge store is full → 429, no code sent) /
  `login.mfa_send_failed` (email/errorType),
- `logout`,
- `password_reset.requested` (emailDigest) / `password_reset.unknown_email` (emailDigest) / `password_reset.throttled` (emailDigest) /
  (the route answers a uniform 202 before it can tell an account from a guess, so every line written before the lookup names the typed
  address by its digest only; a line written after it finds the account carries `userId`/`email`) /
  `password_reset.capacity_rejected` (emailDigest - new identity at the full cooldown store, no async task started) /
  `password_reset.link_sent` (userId/email) / `password_reset.capped` (userId - the account already holds the maximum of 5
  unexpired links: nothing minted, nothing sent, the request still answered 202) / `password_reset.stale_account` (userId - the
  account changed between the async task's lookup and the grant insert: nothing minted, nothing sent) / `password_reset.send_failed` (email, or emailDigest if the lookup had not found the account yet / errorType - the link never left; its grant is
  revoked) / `password_reset.rejected` (no fields - a confirm against an invalid, expired, used or stale grant, uniform) /
  `password_reset.completed` (userId, `lockoutCleared` - the confirm; true when it also lifted a held failure counter, lock or MFA escalation level of the account, `security.md`) / `password_reset.notification_failed` (userId/errorType - the post-reset
  notice; the reset stands) - the self-service reset trail, none of it carrying a token or a password; the async task's events
  double as test barriers,
- `refresh.rejected` (with `reason`: invalid_or_expired/wrong_token_type/revoked/malformed/
  user_gone/credential_changed/replayed — `replayed` is a rotated refresh token presented again after the replay grace,
  `revoked` a logout-revoked one or a rotation this instance no longer remembers),
- `access.rejected` (with `reason`: user_gone/revoked/credential_changed/roles_changed/malformed, `userId` - the
  token's claim, null when absent OR out of range - and `suppressed`; `plugins/Security.kt`) - the per-request access check (`TokenBlocklistService.accessVerdict`)
  refused an otherwise valid signed access token: the account was deleted, the token was logged out, the password was
  changed, the role was changed, or the token lacks a claim the check needs (`roles`, `exp`, an invalid `userId`/`credentialRevision`: a pre-deploy token or a hand-signed one). **Coalesced** like `rate_limit.exceeded` (its own `RateLimitAuditThrottle`): at most ONE event per user and reason per 60 s, `suppressed`
  counting the rejections folded into it since the previous one (0 on the first), so a stale token replayed on every request writes a line a minute;
  the keys are bounded by the accounts that ever held a signed token. Junk, expired, wrong-audience/`typ` and jti-less tokens never reach the check and emit nothing. Never the token,
- `refresh.replay_grace` (userId — a rotated refresh token presented again inside the grace
  (`security.refresh.replayGraceSeconds`) and answered with a fresh pair, at most twice per token; a lost response or a racing tab, or a replay),
- `password.changed` (targetUserId/byUserId/selfChange) / `password.change_denied` (wrong or
  missing current password; a wrong one also counts into the login lockout) / `password.change_rejected_locked`
  (targetUserId/byUserId - a self change refused because the account is locked out, before any password check),
- `user.features_changed` (byUserId/targetUserId/featuresFrom/featuresTo — only on an actual
  change),
- `user.notification_preferences_changed` (byUserId/targetUserId/`from`/`to` as sorted `TYPE:CHANNEL` lists; only on an actual change; the bell and digest switches, V17; `NotificationRoutesTest`),
- `notification.email_sent` (userId/count - one digest left; the count is the notices it lists) and `notification.email_failed` (userId/errorType - the class name only, never the provider's message; the notices stay claimed and are not retried): emitted by `notifications/NotificationDigest.kt` per recipient, never a subject, body or address,
- `notification.email_budget_exceeded` (byUserId/adrId/budget/withheld - a write's notices went past the per-account mail budget of V21 (`notifications.email.maxNoticesPerActorPerDay`, default 200): `withheld` of them got the bell notice but will never be mailed. Emitted by EVERY write that withholds something, not only the first of the day (a silencer leaves a line per write; the `adr-write` bucket caps it at 120 lines a minute per account), and never by a write that withholds nothing; `byUserId` is the CHARGED account: the actor, or for a notice the system makes (the expiry sweep's, the reminders) the ADR's current Approver; emitted from `notifications/NotificationEmailBudget.kt` inside the write's transaction, so a rolled-back write may repeat it; ids and counts only. An ADMIN actor is not exempt; an ADR with no active Approver, charged to nobody, never emits it; `NotificationEmailBudgetTest`),
- `adr.expiry_reminded` (adrId/number/expiresOn/recipients - NO `byUserId`: the system; the reminder pass made the Driver's and Approver's notices for that expiry date, once per date; `ExpiryRemindersTest`),
- `adr.waiver_expiry_reminded` (1.8.0: adrId/number/count/recipients - NO `byUserId`: the system; the waiver reminder pass reminded `count` waivers of one ADR in one transaction (at most 1,000) and made `recipients` notices for their requesters, one per requester and day, `recipients` counting the rows really inserted: 0 when the requester switched the bell off. Emitted once per transaction that marked something, never for a day already reminded; never the asset, the reason, a waiver id or a day; `WaiverRemindersTest`),
- `adr.conformance_reported` (adrId/number/nonCompliant/stale/recipients - NO `byUserId`: the system; the weekly report pass made the Driver's and Approver's `CONFORMANCE_REPORT` notices for one period, once per ADR per period; `recipients` counts the notices really inserted. Only when something was owed: a report with nothing owed stamps its marker and says nothing. Toadie's failures are a WARN with the failure CODE only (`Conformance reports paused ...`), never an answer's text or an address; `ConformanceReportsTest`),
- `user.language_changed` (the per-user language — byUserId/targetUserId + `from`/`to` codes;
  emitted only on an actual change; `user.created` additionally carries `language` when
  non-default),
- `user.created` (byUserId/newUserId/email/roles — roles as STORED, i.e. the folded
  additional-roles set) / `user.updated` (name/email deltas, only when changed) /
  `user.roles_changed` (rolesFrom/rolesTo, both as stored) / `user.deleted`
  (byUserId/targetUserId) — the user events (`/api/v1/users`),
- `team.created` (byUserId/teamId/name/managerUserId, nullable; the audit key keeps its name, the wire says `managerId`) / `team.updated`
  (byUserId/teamId/name) / `team.manager_changed` (byUserId/teamId/managerFrom/managerTo, nullable ids as STORED —
  only when a PUT actually changes the manager; a manager assignment can grant team-scoped rights, so it is its own
  trail line, the `user.roles_changed` precedent) / `team.deleted` (byUserId/teamId) — every team mutation; a rejected save
  emits nothing,
- `adr.created` (byUserId/adrId/number/participants - the count of initial participants) / `adr.updated` (byUserId/adrId/number/revision/fieldsChanged -
  comma-joined field names, never a value; only when the document PUT changed something, a no-op audits nothing) / `adr.transitioned`
  (byUserId/adrId/number/revision/from/to/reasoned - whether the move carried a reason, never the text) / `adr.participants_changed` (byUserId/adrId/number/revision/added/removed/changed - `userId:ROLE` lists, `userId:FROM>TO` for a
  role change, so a Driver or Approver handover is on the trail; only on an actual change) / `adr.deleted` (byUserId/adrId; ADMIN soft delete) /
  `adr.expired` (adrId/number/expiresOn - NO `byUserId`: the system, the expiry sweep) / `adr.enforcement_changed` (byUserId/adrId/number/revision/changed/amended - the comma-joined field names of "Applies to" that changed and whether the ADR was `ACTIVE` (an amendment); NEVER the scope query, the instructions or the reason; only on a real change, a no-op, a refusal and a failed Toadie check audit nothing, a 403 is the generic `authz.denied`) / `adr.tags_changed` (byUserId/adrId/number/revision/added/removed - comma-joined tag names, never content; only on a real change) / `adr.successor_changed` (byUserId/adrId/number/revision/supersedesFrom/supersedesTo - predecessor ids, null for none; only on a real change) / `adr.successor_detached` (byUserId/adrId/number/successorId/successorNumber/successorRevision - the predecessor's owner removed its pending successor; adrId is the PREDECESSOR, successorRevision the successor's bumped revision) / `adr.successor_accepted` (byUserId/adrId/number/successorId/successorNumber - the predecessor's Approver or ADMIN accepted its pending successor; adrId is the PREDECESSOR, no revision moves; only on a real change: accepting twice, or a refusal, audits nothing, a 403 is the generic `authz.denied`) / `adr.superseded` (byUserId/adrId/number/revision/successorId/successorNumber - the predecessor an activation moved to SUPERSEDED, after `adr.transitioned` of the successor; byUserId is the activator) / `tag_category.created` (byUserId/categoryId/name/tags - the count) / `tag_category.updated` (the same) / `tag_category.deleted` (byUserId/categoryId) - a stale-revision `409` on either emits none / `adr.discussion_posted` (byUserId/adrId/number/entryId/kind) /
  `adr.discussion_edited` (the same fields; only when the text changed) / `adr.discussion_deleted` (the same plus `byAdmin` - a moderation delete is visible) / `adr.discussion_state_changed` (the same plus `from`/`to`; only when the state really changed, or - `from == to` - when a RESOLVED entry's note did) - the discussion's four, never the
  text; `adr.waiver_requested` (byUserId/adrId/number/waiverId) / `adr.waiver_deleted` (the same plus `byAdmin` - a moderation withdrawal is visible) / `adr.waiver_decided` (byUserId/adrId/number/waiverId/`from`/`to` - the waiver's states -/`until` - the granted last day of an approval, or the one a revocation ended, null for a rejection - /`waiverRevision` - the ADR's new waiver-set revision, null when the decision left the pushed set alone: a rejection, or a revocation on an ADR no longer `ACTIVE`; only when the state really changed, a no-op audits nothing) / `adr.waiver_extended` (1.8.0: byUserId/adrId/number/waiverId/`from` - the last day the waiver had - /`until` - the new one - /`noted` - whether the extension gave a note, never the text - /`waiverRevision` - the ADR's new waiver-set revision; only when the day really moved, a same-day no-op audits nothing) / `adr.waivers_expired` (adrId/number/count/waiverRevision - NO `byUserId`: the system, the waiver expiry pass moved `count` approvals to `EXPIRED` in one transaction and bumped the set once; a pass that moves nothing audits nothing) - the waivers' four, 1.7.0, and `adr.waiver_extended`, 1.8.0, IDS, DAYS AND COUNTS ONLY: never the asset, its title, the reason or a note; every ADR mutation after its commit; a refused or conflicting
  write (403/409/400) emits none, a 403 is the generic `authz.denied`; content (the name and the Markdown fields) is never a field,
- `adr.exported` (byUserId/adrId/number) / `adr.exported_bulk` (byUserId/count/adrIds - the ids as a comma-joined list, up to 500) - the Markdown export (0.8.0), emitted when the export is accepted, just before the first byte; NEVER a name, a filter, the search term or content; a `404`, a refused filter or a `429` emits none. **`adr.exported_bulk` is audited on acceptance, before the stream: an export aborted mid-stream may have sent fewer ADRs than `count` says** (the client got a failed download, not a short archive). `export.busy` (byUserId) - a bulk export refused by the process cap (`adrs.export.maxConcurrent`); `HEAD` on either route is `405` and audits nothing,
- **`GET /adrs/overview` (0.9.0) emits no audit event**: a read of what every signed-in user can already read, and it exports nothing. **`GET /adrs/my-work` (1.3.0) emits none either**: a read of the caller's own DACI view of ADRs they can already read; only its `429` is audited (the generic `rate_limit.exceeded`, bucket `my-work`).
- `lens.created` (byUserId/lensId/visibility) / `lens.updated` (the same) / `lens.deleted` (byUserId/lensId/byAdmin - true when an ADMIN moderated a PUBLIC lens of someone else) - the saved ADR-list filters (`/api/v1/lenses`, V16); NEVER the name or the filters (a search term is user content),
- `search.timeout` (byUserId) / `search.busy` (byUserId) - a full-text search (`GET /adrs?text=`) outran `search.timeoutSeconds` (the cancelled statement or a deadline spent between two statements) or met the `search.maxConcurrent` cap: the typed `429`s, ids only, the throwable neither logged nor attached (`adrs/AdrListService.kt`, `security.md` "Search"),
- `outbound.blocked` (scheme/host ONLY - never a URL, a query, a header or the API key; `infra/outbound/OutboundGuard.kt`) - the outbound guard refused a call to Toadie or to the Okta identity provider (`auth/sso/SsoHttp.kt`, the issuer's origin; an endpoint of its discovery document on any other host): a host other than the configured one, an origin (scheme, host or port) that is not the configured one, an IP-literal URL, a caller-set `Host` header, or an address the rule refuses (loopback, link-local, a private one outside `TOADIE_ALLOWED_CIDRS`...). NO `byUserId`: the system, or a proxy call made for a user (a later increment). The WARN `DNS resolution failed for allow-listed outbound host <host>` (logger `ch.nokillswit.outbound`, host only, no stack) is a DNS fault, not a block, and is not audited. `ToadieOutboundGuardTest`, `OutboundGuardTest`,
- `toadie.rule_pushed` (adrId/key/revision/applied - Toadie APPLIED the push of an ADR's rule; `key` is the ADR key (`ADR-0042`); `applied: false` at an equal revision (Toadie already held exactly this) is counted in telemetry and not audited; NO `byUserId`: the outbox sweep, `toadie/ToadieSweep.kt`) / `toadie.push_rejected` (adrId/key/code - a push refused for good: a `400` (`BAD_REQUEST`), a row that cannot be sent as it stands (`UNBUILDABLE`), or a `404` on the PUT (`NOT_FOUND`, deployment-wide: it also ends the tick); the row waits the 1 h cap) / `toadie.auth_rejected` (code - `UNAUTHORIZED` or `FORBIDDEN`: Toadie rejected the integration key) - the deployment-wide refusals (a rejected key, a `404` on the PUT) park their row, END the tick and pause the sweep, so there is at most one line per tick - / `toadie.registry_full` (adrId/key/code - Toadie answered `urn:toadie:conformance-registry-full`: its rule mirror is full (1000 rules or 64 MiB) and it will take no rule until room is made there; the row, not the deployment, is refused: parked for the hour, the panel's registry-full flag raised, no tick end, no pause, never woken by another delivery, so a tick may write one line per due rule) / `toadie.push_diverged` (adrId/key/sentRevision/acknowledgedRevision - Toadie answered `applied: false` with a revision ABOVE the one we sent, or answered for another key: its history is not ours (it was restored, or holds another deployment's rules); the row is parked at the cap with `last_error` `DIVERGED`, never settled; see `persistence.md` "Backup and restore") - and the waiver SET's (1.7.0, `toadie/ToadieWaiverPush.kt`): `toadie.waivers_pushed` (adrId/key/revision/count - Toadie APPLIED the set of an ADR, `count` the number of waivers in it, 0 for the closing `[]`; `applied: false` at an equal revision is counted in telemetry and not audited; no `byUserId`) / `toadie.waivers_rejected` (adrId/key/code - a set refused for good: `BAD_REQUEST` (a `400` or a `413`), `REGISTRY_FULL` (the typed registry-full `400`, Toadie's 64 MiB of waiver text; it also raises the panel's registry-full flag), `MALFORMED_RESPONSE` (an acknowledged revision above 2^53 or more than a million above the one sent: never lifted towards) or `UNBUILDABLE` (over 1000 waivers or 4 MiB, or a row Toadie would refuse); the row waits the 1 h cap, the sweep is NOT paused, never a retry loop) / `toadie.waivers_diverged` (adrId/key/sentRevision/acknowledgedRevision - Toadie holds the set at a revision above ours, or answered for another key; unlike the rule's it repairs itself when the key is ours, ONCE per owed set: our revision is lifted past Toadie's and the set owed again (`last_error` `LIFTED`), otherwise - another key, or a second divergence of the same owed set - the row is parked `DIVERGED`); a waiver set's `401`/`403` is the shared `toadie.auth_rejected`, and its `404` (the rule is missing on Toadie: the rule is requeued, the set retries) audits NOTHING. NEVER the scope query, the instructions, an amendment's reason, a URL, Toadie's text or the API key; transient failures audit nothing (they are the WARN below and `toadie_outbox.last_error`). `ToadieOutboxSweepTest`, `ToadieSweepLogTest`.
- `bootstrap.admin_password_rotated` (userId/email — the fixed seed-admin email, never the password or
  its hash; `infra/db/Bootstrap.kt`, only when `ADMIN_INITIAL_PASSWORD` actually replaced the seed
  hash, so an idempotent re-boot emits nothing) — the boot-time credential event, so an admin-password reset leaves a trail beyond a log line
  (Flow's `crypto.reencrypted` boot-backfill event comes back with `EncryptedAtRest`/`Reencrypt`, `security.md` "Encryption at rest"),
- `authz.denied` (every 403, from the `ForbiddenException` handler in `plugins/ErrorHandling.kt`,
  with method/path/byUserId/detail — `path` is the request path only, never the query string),
- `rate_limit.exceeded` (bucket/method/path/suppressed, plus `byUserId` on the per-USER `telemetry`, `directory`, `my-work`, `read-state`, `export`, `password-change`, `adr-write` and `conformance` buckets — a token bucket (`plugins/RateLimits.kt`: per-IP login, refresh,
  password-reset, password-reset-confirm, mfa, ready; per-user telemetry, directory, my-work, read-state, export, password-change, adr-write and conformance) rejected the request with a 429, emitted from the 429 status handler in
  `plugins/ErrorHandling.kt`; `bucket` is stamped by the bucket's own `requestKey`. **Coalesced**
  (`RateLimitAuditThrottle`): at most ONE event per bucket per 60 s, `suppressed` counting the rejections folded into it
  since the previous event (0 on the first), so an unauthenticated flood writes a line a minute per bucket instead of one
  per request; keyed by bucket only (per-IP buckets), so memory is bounded whoever floods. The per-USER `telemetry`, `directory`, `my-work`, `read-state`, `export`, `password-change`, `adr-write` and `conformance` buckets are keyed by
  `telemetry:<userId>` / `directory:<userId>` / `my-work:<userId>` / `read-state:<userId>` / `export:<userId>` / `password-change:<userId>` / `adr-write:<userId>` / `conformance:<userId>` instead and carry `byUserId` -- the server-minted claim of a verified token, never client text; only a signed-in
  account reaches that key, so the key space is the account count. The client address is deliberately NOT a field
  (it is `X-Forwarded-For`-derived behind a proxy, i.e. attacker-chosen text; the ingress log has it), and neither is the
  query string. The per-account lockout's 429s are their own `login.lockout`/`login.rejected_locked` events and do not
  emit this).

Field-naming convention: the acting caller is `byUserId` everywhere except the auth lifecycle
events (`login.*`, `logout`, `refresh.rejected`, `access.rejected`, `password_reset.*`), where `userId` identifies the account being
authenticated.

Never log secrets (passwords, tokens); emails/ids are fine. When adding a security-relevant
mutation or denial path, emit an `audit(...)` event alongside it and extend this list in the same
change (Toadie's one sanctioned exception was a per-user view-state PUT written on every drag —
pure view state may stay unaudited, with a documented justification) — the catalog grows with every ADR mutation
(adr, participant, transition, discussion entry, tag, successor link: each gets its `area.event` names here in the commit that adds the route). Tested in
`AuditTest` via a Logback `ListAppender` on the audit logger (the shared `LogCapture` helper in
`TestEnvironment.kt`).

**Notices themselves are not audited (0.6.0).** A notice is a CONSEQUENCE of an audited ADR write (`adr.transitioned`, `adr.participants_changed`, `adr.discussion_posted`, `adr.expired`, `adr.superseded`, the successor events), made in that write's transaction from its history event; the trail already says who did what, so a line per recipient would only multiply it. `POST /notifications/{id}/seen`, `.../seen-all` and the retention are view state / housekeeping: no audit line (the bound is the `read-state` bucket, `security.md`). The sweep's logger is `ch.nokillswit.notifications.NotificationSweep`: INFO `notification retention: N notice(s) deleted` when a pass deleted any, WARN `notification retention failed, the rows stay until the next pass: <class names and SQLSTATE>`, WARN `expiry reminders failed: ...`, `waiver expiry reminders failed: ...` (1.8.0) and `notification email digest failed: ...` (all scrubbed, `scrubbedSummary`); the digest (`...NotificationDigest`) logs INFO `notification email digest: N notice(s) claimed, N email(s) sent, N failed, N released` per non-empty run and once `notification email digest is off` without a mailer; the reminder pass (`...ExpiryReminders`) WARNs `Could not remind about the expiry of ADR <id>: <exception class>` and the waiver reminder pass (`...WaiverReminders`, 1.8.0) `Could not remind about the waivers of ADR <id>: <exception class>` (that ADR's transaction rolled back whole; the rest still run). No ADR name, text or email address reaches any of them.

**The ADR expiry sweep (WARN logs, `adrs/AdrExpirySweep.kt`, logger `ch.nokillswit.adrs.AdrExpirySweep`).** `Could not expire ADR <id>: <exception class>` when one ADR's own transaction fails (the rest still run; the class name only, a driver message can carry values) and `The ADR expiry sweep failed: <exception class>` when a whole pass fails (retried at the next interval). The sweep audits `adr.expired` per ADR it moves (above); a pass that moves nothing logs nothing. **The waiver expiry pass** (1.7.0, `adrs/AdrWaiverExpiry.kt`) runs in the SAME loop right BEFORE the ADR sweep (`runExpiryPass`: the waiver pass first, so an approval ending on the ADR's own last day is still expired and told, `adr-model.md` "Expiry"), in its own try/catch (logger `ch.nokillswit.adrs.AdrWaiverExpiry` for one ADR, `AdrExpirySweep` for the whole pass): WARN `Could not expire the waivers of ADR <id>: <exception class>` (that ADR's transaction rolled back; the rest still run) and `The waiver expiry pass failed: <exception class>` (a whole pass; retried at the next interval), classes only like the ADR sweep's; it audits `adr.waivers_expired` per transaction that moved something (above) and logs nothing otherwise. An ADR that expires with a PENDING successor also writes `PREDECESSOR_ENDED` on it (1.2.0) and so makes the successor's Driver and Approver a notice, charged to the expired ADR's Approver; that adds no audit line (a notice is a consequence of the audited expiry), and each candidate now takes the link advisory lock for its short transaction (`persistence.md` "Successor links (V14)"). Config `adrs.expiry.enabled` (env `ADRS_EXPIRY_ENABLED`, default true) and `adrs.expiry.intervalSeconds` (`ADRS_EXPIRY_INTERVAL_SECONDS`, default 3600, 1..86400), validated on every boot, enabled or not; the loop runs on `backgroundScope("hammurabi-adr-expiry")`. Tests: `AdrExpirySweepTest`.

**The Okta sign-in's boot line (INFO, `auth/sso/SsoConfig.kt`).** `Okta sign-in is on: issuer host <host>` once at boot when `SSO_ENABLED=true`: the host only, never the URL, the client id or the secret (`SsoBootTest` searches every line for the secret). The provider client logs nothing per call; a refusal is the `outbound.blocked` line above.

**The Toadie client's boot line (INFO, `toadie/Toadie.kt`).** `Toadie conformance integration is on: host <host>` once at boot when `TOADIE_ENABLED=true`: the host only, never the URL or the key. `HttpToadieClient` logs nothing per call (a failure is a `ToadieFailure` code the caller reports); the guard's own lines are `outbound.blocked` above and the DNS WARN.

**The Toadie outbox sweep (logger `ch.nokillswit.toadie.ToadieSweep`, `toadie/ToadieSweep.kt`).** WARN `Toadie rule push failed: ADR <adrId> <CODE> (attempt <n>)` for every transient failed try, `Toadie rule push refused: ADR <adrId> <CODE> (attempt <n>)` for a permanent one (`BAD_REQUEST`, `UNBUILDABLE`), `Toadie refused the push of ADR <adrId> for the whole deployment: <CODE> (sweep paused)` (`UNAUTHORIZED`, `FORBIDDEN`, `NOT_FOUND`: once per tick; a full registry is the row's own `Toadie rule push refused: ADR <adrId> REGISTRY_FULL (attempt <n>)`), `Toadie holds ADR <adrId> at another revision than ours` and `Toadie rule push could not read ADR <adrId>: <exception class> (attempt <n>)` (one ADR's exception, isolated to its row, code `LOAD_FAILED`); **a waiver SET's lines say "waivers" where the rule's say "rule"** (`Toadie waivers push failed|refused: ADR <adrId> <CODE> (attempt <n>)`, `Toadie waivers push could not read ADR <adrId>: <exception class> (attempt <n>)`, `Toadie refused the waivers push of ADR <adrId> for the whole deployment: <CODE> (sweep paused)`, `Toadie holds the waivers of ADR <adrId> at another revision than ours (attempt <n>)`) plus two of its own: `Toadie waivers push waits for its rule: ADR <adrId> (attempt <n>)` (code `RULE_PENDING`: Toadie has not acknowledged the rule yet, which is queued) and `Toadie waivers push found no rule: ADR <adrId> (attempt <n>); the rule is queued again` (Toadie's `404`, code `NOT_FOUND`, transient: not an audit line, not a pause); WARN `Toadie outbox could not lease its rows|settle a push|count its rows|wake its parked rows: <exception class>` (our own database) and `The Toadie outbox sweep failed|The Toadie resync failed: <exception class>` (every sweep log site names an exception by CLASS only, like `AdrExpirySweep`: never its message, which can carry bound values); INFO `Toadie resync: <n> push(es) queued` (rules and waiver sets together) when a resync added rows. The ADR id, the code and the attempt number are ALL a line carries (never the key, the query, the instructions, a reason or a URL). Audit lines: `toadie.rule_pushed|push_rejected|auth_rejected` and the waivers' three above. Config `toadie.outbox.enabled|intervalSeconds` and `toadie.resyncIntervalSeconds` (`security.md` "Outbound HTTP calls"); the suite sets `toadie.outbox.enabled=false` (`TestEnvironment.configureApp`).

**The conformance proxies (WARN, no audit event; `adrs/AdrConformanceService.kt`, logger `ch.nokillswit.adrs.AdrConformanceService`).** WARN `The conformance service gave no answer to a proxied call: <CODE>` when a proxy read or the scope preview ends in the typed `503` (`CODE` is a `ConformanceFailure`: `UNREACHABLE`, `TIMEOUT`, `UNAUTHORIZED` (a rejected integration key: an operator must look), `FORBIDDEN`, `NOT_FOUND`, `BAD_REQUEST`, `REGISTRY_FULL`, `SERVER_ERROR`, `BLOCKED`, `MALFORMED_RESPONSE`, `RULE_LOST` (Toadie answered `404` for a rule this deployment delivered; the rule is queued again at once)), at most once a minute per code per process; the code is ALL it carries (never the key, the query, the team filter, Toadie's text or an address). A disabled deployment, a `429` (`toadie-busy`), a plain bucket `429` and Toadie refusing a filter (a plain `400`) write none. **Audit:** `adr.scope_previewed` (byUserId/outcome, plus total/diagnostics when the outcome is `answered` - who ran a preview that was SENT to Toadie and how it ended: `answered`, or the failure code (`SERVER_ERROR`, `TIMEOUT`, `UNAUTHORIZED`, ...); NEVER the query, which is user text; at most 20 a minute per user; a preview refused before it was sent (the body `400`, a bucket `429`, a busy slot, our own cap, a disabled deployment, the guard) audits nothing). The two reads audit nothing. A query's text, the `team` filter and Toadie's diagnostic text reach no log line, span attribute or event (`AdrConformanceLimitsTest`, `AdrConformanceRoutesTest`).

**Health probes** (`plugins/Health.kt`): `GET /api/v1/health` answers `{status: ok}` whenever the
process serves requests (the image's `HEALTHCHECK`, the compose healthcheck and the k8s liveness
probe); `GET /api/v1/ready` additionally round-trips the database (one `SELECT` on `users`, 3 s
budget) and answers a `503` problem while it fails (the k8s readiness probe and the e2e global
setup wait on it). Both are public and unaudited — they are called every few seconds and disclose
nothing. `/ready` alone rides a per-IP bucket (`ready`, 60/min, security.md; the kubelet needs 12/min), so an over-limit caller gets a `429` (the generic `rate_limit.exceeded` audit, bucket `ready`); `/health` does no I/O and is unbucketed. Tests: `HealthTest` (the `ReadinessProbeKey` seam swaps the database probe for a failing
one).

### Telemetry

`telemetry/` (the `ops` schema, `persistence.md` "Telemetry (V9)") is how Hammurabi measures itself: **the process samples itself into
Postgres, and the ADMIN read API ("Read API" below) and the panel read the rows.** Hammurabi is ONE process (the process `role` is the constant `app`), but the
design is multi-process-safe (two replicas, a rolling deploy) and kept that way on purpose. `configureTelemetry` runs after the database and monitoring seams (`application.yaml`); `telemetry.enabled` (env
`TELEMETRY_ENABLED`, default true) switches the sampler off, the suite sets it false (`TestEnvironment.configureApp`). The
`telemetry.*` block is validated on every boot, enabled or not: `sampleIntervalSeconds` 60..1800 and a divisor of 3600 (default 300; it is the stored raw `resolution`; validated by
`plugins/Monitoring.kt`, which needs it for the timers' window) and `storageIntervalSeconds` 900..86400 (3600), the cadence of the storage collector below; env `TELEMETRY_*` (README).

- **Per process, every tick** (`TelemetrySampler`, a `SupervisorJob` scope on `Dispatchers.IO`; the first tick 5 s after
  `ApplicationStarted`, then aligned to the interval; cancelled on `ApplicationStopping`, before the pool is disposed): `JvmProbe` —
  heap used/committed, the old generation's peak since the previous tick (`MemoryPoolMXBean` peak, reset after each read), non-heap, direct
  buffers, process CPU as a fraction of the available processors (CPU-time delta over wall delta), `ThreadMXBean.threadCount` (never a
  thread dump), GC count and time per collector as deltas; `CgroupProbe` — `/proc/self/status` `VmRSS`, and the memory of the process's OWN cgroup (from `/proc/self/cgroup`, joined under
  the mount root, falling back to the root itself; v2 `memory.current`, `memory.stat` `anon` and `inactive_file`, `memory.peak` — a LIFETIME peak, unlike the per-interval `mem.old_gen_peak` — `memory.max`; v1 fallback; "working set" =
  current − inactive_file, the figure the kubelet evicts on); the connection pool (`PoolStatsKey`: acquired, idle, pending, allocated); `LatencyCollector` (below) and `OutboundCollector` (the outbound pushers, below). A missing
  file (macOS, no memory controller, an old kernel without `memory.peak`) is a null figure and no row, never an error. The metric
  registry (names ≤ 48 chars, kind GAUGE|DELTA|PERCENTILE, unit, group) is `TelemetryMetrics.kt` — a new metric needs no migration.
- **Cluster section, one process per interval.** After its own samples a tick tries `pg_try_advisory_xact_lock(TELEMETRY_LOCK_KEY)`
  (`persistence.md`); the holder runs the cluster collectors in ONE transaction, each in a savepoint (a
  failing collector is undone alone and the rest still run), and commits their readings with a `telemetry.cluster_ms` marker row. A process that
  loses the try-lock, or finds the marker already at this interval's bucket, skips — so two replicas do the work
  once. The cluster collectors (`ClusterCollector`; per-process ones are `ProcessCollector`): **retention** (the hourly rollup, below, and the prune); the storage collector is the heavy one.
- **Requests (`LatencyCollector.kt`, `LatencyCollectorTest`).** Every tick it reads Ktor's Dropwizard TIMERS and status METERS from the registry (`MetricRegistryKey`;
  never its gauges) and writes, per normalised route (label `/api/v1/users/{id}`) and for `*` (every `/api/` route except `/api/v1/telemetry` and the `/api/v1/health` / `/api/v1/ready` probes),
  `http.count` (delta of the timer count against the value kept in memory; the first tick counts since process start), `http.p50`/`http.p95` (ms; the windowed snapshots of the
  timers that saw a request, merged into one set of observations per label, so `*` is a real percentile) and `http.5xx`/`http.429` (deltas of the per-status meters). A label has
  rows only in an interval it saw something (a 5xx/429 row only when non-zero). Series names are `ktor.calls.<route>.timer|meter|<status>` with `<route>` the whole selector chain
  (`/(authenticate "default")/api/v1/users/{id}/(method:GET)`); `normaliseRoute` strips every parenthesised selector (pinned by a test against the
  names Ktor 3.6 writes). Only ROUTED series are read: a `.<status>` meter counts when its route also has a `.timer` (the timer is stopped in the same hook that marks the
  status meter; the all-status `.meter` is marked earlier, when the routed call starts, and is not used), and a name containing `?` (Ktor's fallback name for a
  response it did not route: the URI, query included) is ignored. **Ktor marks a response each time the response pipeline runs**, and `ErrorHandling`'s `status(429)`
  handler answers the RateLimit plugin's bodiless 429 a second time: on a route with wrapping selectors that second mark lands under the URI-named fallback (ignored), on
  a bare route it lands twice in the `429` meter, so the surplus of a route's status meters over its timer delta is taken off its 429 count (a thrown exception is
  counted once; a 5xx needs no correction). `previous` keeps only the names seen in the latest tick.
- **Outbound pushes (`OutboundCollector.kt`, `infra/outbound/OutboundStats.kt`, `OutboundCollectorTest`).** The Toadie outbox sweep counts into `OutboundStats` (published as `OutboundStatsKey`, registered with the target `toadie` only when the integration is enabled); every tick the collector writes, per registered target (the label), `outbound.delivered` (an acknowledged push, applied or not), `outbound.failed` (a try that will be retried, a rejected key included) and `outbound.rejected` (refused for good: a `400`/`404` of a rule, a `400`/`413` or an unbuildable set) as DELTAS of the cumulative counters (zeros included, so a quiet integration shows), `outbound.diverged` (a DELTA: pushes Toadie answered at another revision or key, counted in none of the others), `outbound.registry_full` (a GAUGE, 1 while Toadie says its registry is full - a rule's `400` or a waiver set's -, cleared by the next tick that delivers while no row is left parked as registry-full (`last_error` `REGISTRY_FULL`, rule or set: one cheap `EXISTS` at the end of such a tick), never by a delivery in the tick that raised it, while such a row waits for its hour, or in a tick that ended in a deployment-wide refusal) and `outbound.pending` (GAUGE: the rows still in `toadie_outbox`, rules AND waiver sets, counted at the end of each sweep tick; no row until the first count). A waiver set counts in the same figures as a rule (`delivered`, `failed` - a set waiting for its rule or answered `404` is a `failed` try -, `rejected`, `diverged`); the telemetry panel does not tell the two kinds apart, `SELECT kind, adr_id, attempts, last_error FROM toadie_outbox` does. No user, ADR or URL data: counts and the label.
- **Heavy collector: storage (cluster, outside the lock transaction).** The cluster transaction does only the cheap work
  (retention) and DECIDES whether the heavy collector is due (its marker, `telemetry.storage_ms`, is at least its interval older than the
  current bucket); a due one is CLAIMED by a marker row of value 0 committed with the cheap readings, so a heavy run is attempted at most once per interval whatever its
  outcome (a failure is not retried before the next interval, a rollback of the light phase claims nothing). After that commit the heavy phase runs under
  its own budget (`TelemetryConfig.heavyBudgetMillis` = 2/5 of the interval, so light + heavy fit in an interval), every statement in a SHORT transaction of its own
  (`HeavyReader`; `queryTimeout` 30 s, at most 3/4 of the heavy budget - 18 s at a 60 s interval), the readings inserted in one more transaction, and the marker set to the run's
  duration in milliseconds (at least 1; a marker still at 0 is a claim that did not complete). A failure is one WARN per collector then "recovered"; the heavy phase
  overrunning its budget is the collector `heavy`. No lock or long transaction spans the scans, so a deploy's `ALTER` is never queued behind them.
  **Storage** (every `storageIntervalSeconds`): `db.size` (`pg_database_size`) and `db.schema.size` per `public`/`ops` (and every schema a later migration adds): the sum of
  `pg_total_relation_size` (heap + TOAST + indexes) over relations of kind r/m. Catalog reads only.

- **Resolution and retention.** A raw sample (`resolution` = the sample interval in seconds, so any value below 3600) is `(ts = the interval bucket, process, metric, label, n = 1, avg = max =
  value)`, written with `ON CONFLICT DO NOTHING` (a repeated tick in a bucket adds nothing). Once an hour ended at least `max(10 minutes, interval / 2)` ago, the
  next cluster section folds every complete hour after the newest hourly row into hourly rows (`resolution` 3600: `n` = sum of the samples,
  `avg` = their n-weighted mean, `max` = the largest max, so a 5-minute peak survives; for a DELTA metric `avg * n` is the hour's total) — one idempotent
  `INSERT … SELECT … GROUP BY … ON CONFLICT DO NOTHING`. Raw rows are deleted after 7 days, hourly rows after 90, and a process unseen for 90 days
  with its samples (`ON DELETE CASCADE`). The prune runs only after a rollup that INSERTED rows (about once an hour); a rollup that fails throws before it, so raw rows are never pruned while the rollup keeps failing.
- **Failure isolation (it must never be the reason something else is slow or down).** Every collector runs in `catchingFailures` and is
  independent of the others; the whole tick runs under `withTimeoutOrNull(interval / 2)`; every statement under the transaction's
  `queryTimeout` (a quarter of the interval, 15..60 s; the only way a statement timeout may be set). Per collector, the FIRST failure is one WARN
  (`Telemetry collector <name> failed: <exception toString>`, no stack; a database failure renders as class names and SQLSTATE only, `scrubbedSummary()`), repeats are DEBUG, and the first success afterwards one INFO
  `Telemetry collector <name> recovered` (logger `ch.nokillswit.telemetry.TelemetrySampler`; the tick budget is the collector `tick`). It touches neither
  `/ready` nor any other probe, and no audit event: it records no user action. Pinned by `TelemetrySamplerTest`.
- **Never recorded:** JVM arguments, environment variables, system properties, request paths with identifiers, any user or ADR data. A process
  row holds the role, the instance (`HOSTNAME`, else the resolver's host name, ≤ 100 chars), the JVM start, the build version and commit
  (the image's `HAMMURABI_BUILD_VERSION`/`HAMMURABI_BUILD_COMMIT`, stamped with `--build-arg`; null outside the image), the available processors,
  the heap maximum and the container memory limit. The `ops` tables hold only numbers and these labels.
- **Seams** (lower layers publish, `telemetry/` reads; nothing imports it — `PackageBoundaryTest`): `plugins/Monitoring.kt`'s `MetricRegistryKey`
  and `infra/db/Database.kt`'s `PoolStatsKey` (pinned present for r2dbc-pool 1.0.2 by `PoolStatsTest`); `OutboundStatsKey` (`infra/outbound/`, published by `configureToadie`); the test seams are
  `TelemetryOverridesKey` (clock, probes, identity, first-tick delay) and `TelemetrySamplerKey` (the running sampler).
- **Read API (ADMIN; `TelemetryRoutes.kt`, `TelemetryReads.kt`, `TelemetryCurrent.kt`, `TelemetryHistory.kt`, `TelemetryWire.kt`; `authorization.md`).** Two GETs, registered with the feature
  routes, every statement under a 5 s `queryTimeout`. `GET /api/v1/telemetry/current` answers `{generatedAt, sampleIntervalSeconds, processes[], storage, requests, outbound[]}`:
  `processes` = every process seen in the last 24 h that is live, every stale one seen within the last hour (a wedged replica, a just-replaced pod), plus per role the newest older stale one when none is alive (`stale` = no tick, or no sample, for more than 3 sample intervals: `last_seen` or the newest sample's bucket that old, or no sample at all for a process older than that), each with the figures of ITS newest raw
  bucket (a figure that bucket did not write is null, never carried over): the `memory` block (heap used/committed/max, old-gen peak, non-heap, direct, rss, cgroup current/anon/working set/peak,
  `containerLimitBytes`, `percentOfLimit` = working set / limit in percent, one decimal, null without a limit) and the `jvm` block (cpu ratio, threads, GC count/time summed over collectors, the four pool figures);
  `storage` = the newest `db.size` / `db.schema.size` measurement; `requests` = the newest bucket of the live processes (counts and errors add up, p50 weighted by the requests of the processes that wrote one, p95 the largest): the `*` total and the 15 busiest routes; `windowSeconds` is the counts' window (the sample interval), `percentileWindowSeconds` the p50/p95 window (the interval capped at 300 s, the timers' reservoir); `outbound` = per target, over the live processes' newest samples, `{target, delivered, failed, rejected, diverged, registryFull, pending}` (only the NEWEST bucket of the live processes, as `requests`: deltas add up, `registryFull` is true when any says so, `pending` is the largest figure, null until counted; the list is empty while no integration is on and the panel then shows no Outbound section; a true `registryFull` shows a warning line there and a non-zero `diverged` is a row an administrator must look at). `GET /api/v1/telemetry/history?group=memory|storage|requests|jvm&range=24h|7d|90d`
  (both required, a `400` otherwise) answers `{group, range, bucketSeconds, from, to, historyFrom, truncated, series[{key, metric, label, role, connectionId, unit, kind, points[{t, avg, max}]}]}`.
  Buckets: 24h = the sample interval (widened to a whole multiple of it only if 24 h would exceed 400 points, i.e. an interval under 216 s), 7d = 3600 s (hourly rows PLUS the raw rows after the newest hourly row, so the
  current hours are never missing and nothing is counted twice), 90d = 21600 s (hourly rows grouped to six hours in SQL). Per-process groups (memory, jvm, requests) merge the processes of one `role` into one series
  (`key` = `<role>:<metric>[:<label>]`) so a trend survives a restart; `requests` series merge ALL serving roles per route (`key` = `<metric>:<route>`, `role` null); storage is cluster-wide (`role` null). A GAUGE/PERCENTILE point is the n-weighted mean and the largest sample; a DELTA point's `avg` is the bucket's
  TOTAL and `max` the largest single interval. `requests` keeps `*` (all five metrics) and the ten busiest routes of the range (count, p50, p95 only: the series cap).
  At most 400 points per series and 40 series (`truncated` when more matched, in registry then label order). `historyFrom` = the oldest instant the range can hold, clipped to the range: the first process start. Both reads ride the per-user `telemetry` bucket (30/min, security.md). Pinned by `TelemetryRoutesTest` (clock pinned through `TelemetryOverridesKey`).
- **Registry bound:** the `TelemetryRegistry` never registers a `ktor.calls.` name containing `?` and registers at most 2,000 `ktor.calls.` names (security.md "Telemetry"); the Slf4jReporter filters `?` names.
- **Tests:** `CgroupProbeTest`, `JvmProbeTest`, `TelemetryConfigTest`, `TelemetryStoreTest` (insert, rollup, prune boundaries, cascade, the lock),
  `LatencyCollectorTest`, `TelemetrySamplerTest` (the storage collector too), `TelemetryRoutesTest` (the read API), `PoolStatsTest`, `TelemetryRegistryTest` (the sliding window, no JVM gauge sets).

### Not yet ported

Flow's sync-job, data-source, metrics and capacity audit events (`data_source.*`, `sync_job.*`, `team.capacity_*`, `public_holiday.*`,
`crypto.reencrypted`) were dropped with their features. The ADR events are added above in the commit that adds the route. Flow's "code-read refusals" paragraph (a row-budget refusal
that is neither an audit event nor a log line of its own) came with its report features and is not ported.
