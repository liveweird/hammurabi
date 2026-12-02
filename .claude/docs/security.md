### Security posture: development vs production mode

`ktor.development` is env-overridable (`$KTOR_DEVELOPMENT:true`): local `:server:run`/tests
default to development mode; **the Docker image ships `KTOR_DEVELOPMENT=false`** (production
mode), and `docker-compose.yaml` explicitly sets it back to `true` because it is the local
plain-HTTP demo. Production mode activates HSTS + HTTPS redirect and **fail-closed startup
checks**:

- **JWT secret** (`plugins/Security.kt`): production requires a private 64-character hex key
  generated with `openssl rand -hex 32`. Blank, malformed, repeated-character and publicly
  committed values (including the compose demo key and Kubernetes template placeholder) refuse
  startup. Development warns and retains its demo behavior. The format check cannot establish
  randomness; generate and store the key privately.
- **Seed passwords** (`infra/db/Bootstrap.kt`, module `configureBootstrap`, runs after
  `configureDatabase`): in production mode, if any active account still carries the well-known
  `changeme` bcrypt hash the app **refuses to start**. The seed admin is also checked against
  known plaintexts so a freshly salted hash of an unsafe initial password from an older build
  cannot pass that hash-equality check. Setting `ADMIN_INITIAL_PASSWORD` (config
  `bootstrap.adminInitialPassword`) rotates the V3 seed admin's password at startup — idempotent:
  only applied while the admin still has the seed hash, so an admin-chosen password is never
  overwritten. Before rotating in production, bootstrap rejects the known `changeme`/`CHANGE-ME`
  values and applies the normal account password length and bcrypt byte limits. Covered by
  `BootstrapTest`; seed-mutating tests restore state via `TestSeedState.restoreSeedAccounts()`
  (`TestEnvironment.kt`).
- **Mail transport** (`infra/mail/Mail.kt`): `mail.transport=log` writes outbound email (including
  password-reset links and MFA codes) into the application log — permitted with a warning in development,
  **refuse to start** in production; `smtp` with a blank host refuses to start in **any** mode.
  A non-blank `mail.appUrl` that is not the deployment's `https` origin (`http` only in development; no
  path, query, fragment or userinfo) refuses to start in **any** mode (blank is allowed: the reset answers 503
  and boot warns). See "Outbound email" below.
- **Data-encryption key** (`infra/crypto/Crypto.kt`, module `configureCrypto`, right after
  `configureMail` and BEFORE `configureDatabase`): blank or the burned repo-committed dev default
  → warn in development, **refuse to start** in production; a malformed key (not 64 hex chars —
  the k8s template placeholder included) refuses in ANY mode. See "Encryption at rest" below.
  Covered by `CryptoBootTest`; every production-mode boot test overrides
  `security.encryption.key` with `strongEncryptionKey()`.
- **Toadie** (`toadie/ToadieConfig.kt`, module `configureToadie`, after `configureCrypto` and BEFORE `configureFlyway`): `TOADIE_ENABLED=true` with a
  missing `TOADIE_BASE_URL` or `TOADIE_API_KEY`, a blank `MAIL_APP_URL`, or - in production - an `http` or address-literal base URL refuses
  startup; a malformed URL (the base URL or the optional link-only `TOADIE_BROWSER_URL`), a malformed `TOADIE_EVIDENCE_HOSTS` entry (or more than 50), a bad CIDR or an out-of-range interval refuses in ANY mode.
  See "Outbound HTTP calls" below; covered by `ToadieBootTest`.
- **Okta sign-in** (`auth/sso/SsoConfig.kt`, module `configureSsoConfig`, right after `configureToadie` and BEFORE `configureFlyway`, so the order is JWT, mail,
  crypto, Toadie, SSO, DB password, seed passwords): `SSO_ENABLED` is a strict boolean (`true` or `false`, anything else refuses startup in ANY mode, enabled or
  not). Enabled, a missing `SSO_ISSUER`, `SSO_CLIENT_ID` or `SSO_CLIENT_SECRET`, a redirect URI that is neither `SSO_REDIRECT_URI` nor derivable from
  `MAIL_APP_URL`, an issuer over 512 characters or not an absolute URL without credentials, query or fragment, an `SSO_LABEL` over 50 characters, and an issuer, label, client id or secret with a control or hidden direction character, and - in production -
  an `http` issuer or one whose host is not a DNS name (an address literal) refuses startup in any mode; development takes `http` and a literal that is loopback
  or private, never link-local or a metadata address. The messages name the key, never the value. See "Outbound HTTP calls" below; covered by `SsoBootTest`.
- **Postgres password** (`infra/db/DatabasePassword.kt`, called at the head of `configureFlyway`, the first module to open a
  connection, so nothing ever connects with a public password; checkup C-ARCH-1): a blank password, the shipped default `hammurabi`
  (the `postgres.password` default in `application.yaml` and the compose demo database) or the k8s template placeholder
  `CHANGE-ME` (also `changeme`; trimmed, case-insensitive) → warn in development, **refuse to start** in production. The
  message names `POSTGRES_PASSWORD`, never the value. Compose is unaffected: it runs development mode (`KTOR_DEVELOPMENT=true`) on the
  `hammurabi` demo password, so `docker compose up --build` still works untouched; a real deployment creates the database with a
  private `POSTGRES_PASSWORD` (k8s: the `hammurabi-secrets` Secret, `openssl rand -hex 16`) and an existing database whose role
  still has `hammurabi` needs `ALTER ROLE hammurabi PASSWORD '…'` first. The test container's password is deliberately NOT `hammurabi`
  (`PostgresTestSupport`), so production-mode boot tests reach the later checks; `DatabasePasswordBootTest` pins this one.

**JWT model** (`auth/Tokens.kt` + `plugins/Security.kt`): login issues an access/refresh **pair**,
both carrying `email`, `userId`, a `roles` array, a `typ` claim (`"access"`/`"refresh"`), a
`credentialRevision` and a random `jti`. The `jwt {}` verifier requires audience (`hammurabi-api`), issuer
(`http://0.0.0.0:8090/` by default), `typ == "access"`, and a PRESENT `jti` (a jti-less token could never be
revoked, so both the verifier and `/refresh` reject it outright). **Every authenticated request then runs ONE
uncached database statement** (`TokenBlocklistService.accessVerdict`, ported from Lettuce's `isSessionLive` and
extended; `revoked_tokens` is written by `/logout` and by the refresh rotation, the revoke path prunes expired
rows): it reads the token's user row (`role`, `credential_revision`, `marked_as_deleted`) and whether the `jti` is
blocklisted, and the token is accepted only when the account exists and is not deleted, the `jti` is not
blocklisted, the token's `credentialRevision` equals the stored one and its `roles` equal the stored role. Anything else is a `401`
audited `access.rejected` with a `reason` (`user_gone`, `revoked`, `credential_changed`, `roles_changed`, and
`malformed` for a signed access token lacking `roles` or `exp` (the verifier alone would accept an `exp`-less token that never expires; `accessPrincipal` is the one place that refuses it, for every bearer route), or whose `userId` (1..4294967295) or `credentialRevision` (non-negative) is not an integral JSON
number - the same `strictLongClaim` rule as `/refresh`, so `1.0`, `1e0` and a numeric string are rejected on both paths -
a pre-deploy token, which the SPA silently refreshes), all with ONE response text ("Access token is no longer
valid - refresh or sign in again"; the audit event is coalesced to one per user and reason per minute with a `suppressed` count, like
`rate_limit.exceeded`, so a client replaying a stale token writes a line a minute, not a line per request). Structural rejections (junk, expired, wrong audience/`typ`, no `jti`) stay
unaudited and never reach the database. Nothing is cached: a logout, an admin delete, a demotion/promotion or a
password change/reset ends the token on its very next request, on any replica (the old 30-second verdict cache,
`REVOCATION_CACHE_TTL_MS`, is gone); the price is one primary-key read per request (about 1 ms). A role change does NOT bump the
credential revision, so the SPA's `401` -> `/refresh` succeeds with the new roles (**exception:** on an account that holds an Okta identity, any role change, an email change and enabling MFA bump it, as does assigning or removing the identity itself: `persistence.md` "The Okta identity (V29)"). Not compared: the MFA flag and
other feature flags (they ride the token until the next refresh), lockout, name/email/language. Pinned by
`StaleAccessTokenTest`. **A lookup that THROWS inside the JWT `validate` block
(database unreachable, pool acquire timeout) is an outage, not a bad token:** ported from
Lettuce, `validate` runs the lookup through `catchingFailures` (`infra/Failures.kt`)
and, on failure, stashes the cause on the call (`BlocklistFailureKey` in `plugins/Security.kt`);
Ktor's JWT provider turns any throw out of `validate` into a plain challenge, so the challenge
answers the catch-all's logged `500` (`respondInternalError`, `plugins/ErrorHandling.kt`) instead
of `401` — the SPA reads a `401` as session expiry and would sign the user out over a transient
outage. A malformed/expired/wrong-audience/wrong-`typ` token never reaches the lookup and stays
the uniform `401`. Pinned by `BlocklistOutageTest`; the OpenAPI spec already declares `500` on
every operation and the coverage gate ignores it (`CROSS_CUTTING_STATUSES` in
`OpenApiConformance.kt`), so no spec change is needed. Full token/refresh/logout semantics: see
"Authorization model" in `.claude/docs/authorization.md`.

**Token storage & response headers (the XSS posture).** The SPA keeps BOTH tokens in
`localStorage` under `hammurabi.auth.*` (`web/src/api/session.ts` — access, refresh, roles, userId,
disabledFeatures and a random session identity; no password is ever persisted; everything else in
localStorage is view state). A deliberate trade-off, documented rather than hidden: any script
running on the origin can read the REFRESH token, i.e. a renewable session unbound to device/IP — so the
real control is keeping foreign script out. **The refresh token's lifecycle (rotation with a short replay grace):**
`POST /api/v1/refresh` verifies the presented refresh token (signature, issuer, audience, a PRESENT `exp`, `typ`, a
present `jti`, not blocklisted, the user still active, `credentialRevision` current) and then CLAIMS it: an atomic
`INSERT .. ON CONFLICT DO NOTHING` of its `jti` into `revoked_tokens` (until the token's own expiry;
`TokenBlocklistService.revokeIfAbsent`, pinned directly by `TokenBlocklistRotationTest`), after which a fresh
access/refresh pair is minted. Only the claim is atomic; delivery of the response is not, so of any number of
concurrent calls with one token exactly one inserts the row (`CLAIMED`) and the rest are decided by the grace below.
**Replay grace** (`security.refresh.replayGraceSeconds`, `$REFRESH_REPLAY_GRACE_SECONDS`, default 60, 0 = strict
one-time use): a `/refresh` response can be lost after the claim committed (the SPA's 30 s deadline, a dropped VPN, a
reload mid-flight), leaving the client holding the already-retired token. So a replay of a token THIS instance rotated
less than the grace ago is answered with another fresh pair (audit `refresh.replay_grace`, `userId`) instead of a `401`
that would sign the user out; the same grace answers the loser of two tabs refreshing at once (the rotation is
recorded inside the claim's transaction, before its commit, so a racing loser, which only resumes after that commit,
always finds it). One token gets at most 2 such re-mints (`MAX_GRACE_REUSES`; a lost response or a racing tab needs one);
after that, or after the window, a replay is rejected. **A logout that REACHES the route body ends the grace**: it
drops every rotation record of the access principal's user and of the presented refresh token's own user
(`TokenBlocklistService.forgetRotations`), so a copy of a recently rotated token cannot mint after sign-out and its replay
is `reason=revoked` (it also ends the grace of that user's other devices, whose next lost-response retry then signs out:
strict, never lax). `/logout` sits behind `authenticate {}`, so it needs a valid ACCESS token: the SPA's `logout()`
(`web/src/api/auth.ts`) therefore, on a `401` (the stored access token expired after idle or a lost refresh response),
exchanges the captured refresh token for a new pair without touching the already-cleared local session
(`refreshPairDetached`) and calls `/logout` again with the NEW pair, so the live refresh token is the one revoked; if that
refresh fails the sign-out stays local only and the refresh token lives until its own expiry (<= 1 h). A direct API caller
that logs out with an expired access token gets the plain `401` and revokes nothing. Known limitation: a refresh and a
logout racing within the same few milliseconds can leave the freshly minted pair unrevoked, bounded by the refresh TTL. The rotation records (`auth/RefreshRotations.kt`, `RefreshRotationsTest`) are in memory
and per instance like the lockout/MFA state (single replica, see "Per-process state") and capacity-bounded at 10,000: when full, records whose
token has expired or whose grace has passed are evicted first and, if it is still full, the NEW record is dropped. A
restart, or a dropped record, loses them and the behaviour falls back to strict. Outside the grace, a replay of a rotated token the instance still remembers is a `401`
audited as `refresh.rejected reason=replayed`; a token blocklisted by logout (or whose rotation is not remembered) is
`reason=revoked`, so the trail separates theft/replay from logout. The accepted cost of the grace: a stolen token replayed
within the grace of its legitimate rotation also gets a pair, at most twice (the window is short, the replay is audited and a logout ends it). There is
deliberately NO family-wide revocation and no "sign out everywhere": a replay outside the grace does not end the live
chain, and a stolen token that refreshes FIRST makes the victim's next refresh the rejected replay (the victim is signed
out and the trail shows `replayed`). The access token a rotation supersedes is not revoked: it stays valid until its
own expiry (<= 15 min; only a logout blocklists an access token, and the per-request check above ends it on any
delete, role change or password change). `POST /api/v1/logout` revokes the access token it is
called with and the one refresh token the client sends in the body (best-effort; both jtis go to the blocklist); it does
NOT end other pairs of the same user. What does end every outstanding refresh token of a user is a password
change/reset/bootstrap rotation (the `credential_revision` bump; for an account with an Okta identity also its assignment, removal, an email or role change and enabling MFA, `persistence.md` "The Okta identity (V29)") or an admin deleting the account (`/refresh` re-reads
the user), and the same events end the ACCESS token at its next request (the per-request check above); an idle session
also ends at the refresh TTL. The cost is one `revoked_tokens` row per refresh (about one per
15 minutes per active session, pruned at the next revoke once expired). The SPA copes with two tabs sharing one session
(`web/src/api/http.ts`, `web-internals.md`). The keep-script-out control is `plugins/SecurityHeaders.kt`, installed unconditionally and pinned by
`ServerTest`: a strict CSP (`script-src 'self'`, `style-src 'self' 'unsafe-inline'`,
`object-src 'none'`, `base-uri 'self'`, `frame-ancestors 'none'` — the whole string is pinned
verbatim in `ServerTest`), `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`,
`Referrer-Policy: no-referrer`, `Permissions-Policy: geolocation=(), camera=(), microphone=(), payment=()`
(also pinned verbatim), and — production mode only, `plugins/Http.kt` — `Strict-Transport-Security`
(`max-age=31536000; includeSubDomains`, pinned by `ServerTest`'s production-mode boot behind
`http.behindProxy` with `X-Forwarded-Proto: https`; absent in development). Every `/api/` JSON and problem+json answer additionally carries
`Cache-Control: no-store` (`plugins/Http.kt`'s `CachingHeaders`, pinned by `ServerTest` together
with the unchanged caching of the SPA's static assets), so per-user data never lands in a browser
or proxy cache ("Caching" below). `text/html` (index.html and every SPA deep link answered with it) carries `Cache-Control: no-cache`
(revalidate every time, so a deploy's new hashed asset names are never masked by a stale shell), while the content-hashed
CSS/JS keep `max-age=86400`. The `Server` header is the fixed generic `hammurabi` (`install(DefaultHeaders) { header(Server, …) }`
in `Http.kt`) — Ktor's default `Server: Ktor/<version>` disclosed the framework and its exact version; pinned in `ServerTest`
(no `Ktor` in it).

**Caching -- a settled decision (the owner chose `no-store`).** Every `/api/` answer (JSON and `problem+json`) is `Cache-Control: no-store`, so nothing lands in a browser or proxy cache. No route answers through cache validators: Flow's report GETs were the donor's only consumer, and its `ETag` seam (`ResponseValidators`) was removed unused (Adder's checkup C-SMELL-2, ported); the first view GET that wants one ports it back. The rejected alternative was `private, no-cache` + `Vary: Authorization` + a logout `Clear-Site-Data: "cache"`, which would leave response bodies on disk between logins on the same profile (best-effort clearing only). Cross-user safety of any future `304` rests on two rules: authentication runs BEFORE any validator logic (an unauthenticated request is `401` with no validator, so a `304` is never a way to probe for data), and a validator never covers content that depends on the caller unless the caller's verdict is folded into the `ETag`.


`style-src` carries `'unsafe-inline'` deliberately: Mantine's style props/CSS variables render
inline `style` attributes and runtime `<style>` tags, and the app uses `style={{}}` itself — a
STYLES-only concession; it does not reopen script injection.

The Swagger UI is the ONLY CSP exemption (it bootstraps with inline script/style), and it applies
only when `http.exposeOpenApi` is on (`Application.exposesOpenApi()`, the same definition that
mounts the UI: the property when set, else development mode) AND the path is exactly `/openapi` or
starts with `/openapi/`. With it off — production by default — `/openapi`, `/openapi/x` and
look-alikes such as `/openapiX` are ordinary paths (the SPA catch-all answers them with
`index.html`) and carry the full CSP. The exempt paths still get the non-CSP hardening headers.
All of it is pinned in `ServerTest`.

Consequences: never weaken `script-src` (no CDN scripts, no `unsafe-inline` for scripts — Vite
bundles everything same-origin, fonts included), and the SPA must stay free of
`dangerouslySetInnerHTML`/`eval` sinks (currently zero). Moving tokens to httpOnly cookies would
trade this for CSRF machinery — revisit only with that full picture.

**Login timing equalizer** (`auth/AuthRoutes.kt` + `TIMING_EQUALIZER_HASH` in
`auth/Passwords.kt`): an unknown email pays a full, discarded bcrypt verify against a fixed
cost-12 hash so its 401 takes as long as a wrong password's — without it, response timing is an
account-enumeration oracle (the reset path equalizes via async processing; login equalizes
in-line).

**Per-account login lockout** (`auth/LoginThrottle.kt`, built by `configureLoginThrottle` in `auth/AccountLockout.kt`, published as
`LoginThrottleKey`; the module loads BEFORE the user routes, which share it): after
`security.lockout.threshold` (default 5, `$LOGIN_LOCKOUT_THRESHOLD`) consecutive failures for one
submitted email, `/login` answers `429` for `security.lockout.durationSeconds` (default 900,
`$LOGIN_LOCKOUT_DURATION_SECONDS`; longer when wrong emailed codes tripped it, see "progressive for MFA codes ONLY" below) — even with the correct password, and regardless of whether the
account exists (no enumeration signal). A success resets the counter. The in-memory, per-instance (so the app runs ONE replica — `ci.yml` `k8s-static` pins it)
store has a hard `security.lockout.maxTracked` limit (default 10,000,
`$LOGIN_LOCKOUT_MAX_TRACKED`): expired state is reclaimed through an expiry index (`infra/ExpiringIndex.kt`, the one TTL index the reset cooldown and the MFA challenges share), but fresh
counters and active locks are never evicted to admit a new identity. At capacity, an untracked
identity receives an audited `429` before password verification, so saturation cannot bypass the
account throttle; tracked identities can still finish their normal flow. A fixed-size digest of
the canonical submitted identity bounds retained key size even for malformed login input;
oversized identities are also digested in audit fields instead of logged in full. The deployment
is single-replica; a restart resets the throttle. This complements the per-IP `RateLimit` bucket,
which rotating hosts sidestep. The 429 is **thrown** (`TooManyRequestsException`), never
`respondProblem`ed directly — StatusPages' generic 429 status handler rewrites any non-StatusPages
429, so only the exception path keeps the specific detail. Tests: `LoginThrottleTest` (unit,
injected clock) + `LoginLockoutTest` (route). The SPA shows a neutral temporary sign-in limit for
either 429 cause.

**ONE counter for every guess at an account's credentials (C-SEC-5).** A wrong password at `/login`, a wrong emailed code at
`/login/mfa` and a wrong `currentPassword` on the self password change (`PUT /users/{id}/password`) all feed the same
`LoginThrottle` counter, so N wrong guesses across the three lock the account exactly as N failed logins would
(`AccountGuess` in `auth/AccountLockout.kt`). What each answers: the locking failure answers what
that route always answers (401 at login and the MFA step, 403 on the change); every LATER attempt answers the lockout's specific
`429` (thrown, see above), the change BEFORE any bcrypt (preflight), and an unseen identity at a full store the audited capacity
`429` - **but only where the account is not yet known (Adder's 1.0.0 security audit, M1, ported).** The MFA step (the challenge's subject) and the
self password change (the signed-in caller) act on an account that EXISTS, so their failures are counted even at a full store
(`AccountGuess.knownAccount`, `LoginThrottle.preflight/recordFailure(knownAccount = true)`): otherwise a password holder could fill
the store with junk logins (about 670 a minute) and then guess emailed codes without ever locking. **The memory bound stays:** the
key space of those extra entries is the user table (one digest per EMAIL an account held during a failure window, each expiring after the lock window; an ADMIN email change adds a key, so the bound is per email, not strictly per account), so a full store can
hold at most `maxTracked` unknown identities plus one entry per such email. The capacity refusal stays for an UNKNOWN identity, and at
`/login` it stays for every untracked email: the refusal comes BEFORE any password is compared and answers the same `429` for a known
and an unknown email, so it leaks nothing and lets no guess through, whereas counting a wrong password for a known account there
would have to answer differently from an unknown one (an existence oracle). **The accepted cost:** the above-cap entries can only be made for REAL accounts, so while an attacker holds the store full, a `/login` probe of an email flips from the capacity `429` to `401` once that account's owner mistypes an MFA code or their current password. That proves the account exists, and the probe then counts a failure against it. It needs the owner's own mistake inside the lock window plus a sustained fill that already denies sign-in to everyone untracked, so it is accepted. A correct password (non-MFA), a correct code or a correct current password clears the counter; a MISSING `currentPassword`
is a plain 403 that does not count (nothing was guessed). An admin resetting ANOTHER user's password verifies nothing, so it neither
counts nor is refused by the target's lock; the cost is that a locked owner with a live session cannot change their own
password until the window ends. The ways out: the emailed reset link (`POST /password-reset` is not behind the lock and a confirmed reset
changes the password without `currentPassword`), or an admin resetting the password; with `MAIL_TRANSPORT=disabled` (no reset mail) only
an admin can. For an MFA account the password step does NOT clear the counter (it is only the first factor: a
caller holding the password could otherwise log in afresh after every few wrong codes and never lock); an accepted code does.
**Pending MFA challenges and a lock:** a lock tripped by the MFA step (or met by a wrong code there) drops the account's pending
challenges; a lock tripped by wrong passwords at `/login` or on the change does NOT, but no pending code can finish a sign-in
during it (a correct code answers the lockout's `429`, `AccountGuess.recordSuccess`) and the challenges expire on their own TTL.
**The lock is progressive for MFA codes ONLY (the owner's 2026-11-20 decision in Adder's checkup, ported; `LoginThrottle`).** Someone who HOLDS the
password and guesses emailed codes used to get `threshold` (5) guesses per flat 15-minute window indefinitely (about 175,000 guesses
a year against a 6-digit code, roughly a 16 % chance per year). Now a lock whose failure window held ANY wrong emailed code
(`AccountGuess.mfaCode`, set by the MFA step alone; `State.codeFailed`) doubles per consecutive such lock: the n-th lasts `durationSeconds x 2^(n-1)`
(900 s, 1800, 3600, ... ), capped at `security.lockout.mfaMaxDurationSeconds` (`$LOGIN_LOCKOUT_MFA_MAX_DURATION_SECONDS`, default
86,400 = 24 h, never below `durationSeconds`, 1..30 days boot-validated). **The bound that results (with the pacing
counter of rule (6) and the one-step decay of rule (2)):** the climb to the top costs 7 locks (15 min ... 16 h, about 32 h in all,
35 guesses); after that every lock is the 24 h cap, and a guess round is either a lock (5 guesses, then 24 h) or a paced period (4
guesses, no lock, 24 h): the best mix is 5 + 4 guesses per 48 h, about 4.5 a day, about 1,650 a year against a 6-digit code (10^-6
each), roughly a 0.17 % chance per year, down from the roughly 16 % of the flat window (35,000 windows x 5 guesses). Waiting does
not buy the cheap bottom of the ladder back: the level loses one step per quiet day, so a guesser who waits a day and climbs again is
back at the top. Each guess round also costs a
fresh login and a sign-in code email to the owner and a `login.lockout` line with a rising `escalationLevel`. **A lock whose window held wrong passwords ONLY (`/login`, the password change) is ALWAYS the
flat `durationSeconds`**: a username alone must never buy a longer lock-out of the real owner, because a wrong code needs a live
challenge, which needs the password. **Rules:** (1) the level is the count of consecutive code-escalated locks and lives in
its OWN map with its own `ExpiringIndex` (`escalations`/`escalationExpiries`), because the lock entry is pruned the instant the lock
ends; (2) it **decays ONE STEP per full `security.lockout.mfaDecaySeconds`** (`$LOGIN_LOCKOUT_MFA_DECAY_SECONDS`, default 86,400 = 24 h,
1..30 days) without an escalated lock, counted from the END of the last one (computed lazily from that instant; the expiry slot is
`end + level x decay`, where the level reaches 0 and the entry goes), not straight to 0: dropping to 0 let a guesser wait one period and
climb the cheap bottom of the ladder again, about 22 guesses a day, roughly 0.8 % a year. It is dropped at once by a
confirmed password reset (below) or a success that clears the counter: the accepted code (the full login), and also a correct password for a non-MFA account or a
correct current password on the change, both of which prove a full sign-in or a live session; a success REFUSED by an active lock
clears nothing; (3) a password-only window neither escalates NOR resets the level (decided: no reset, no escalation: otherwise the
holder of an MFA-escalated account could reset the ladder with five wrong passwords), and a failure that meets an active lock
(`ALREADY_LOCKED`) changes nothing; (4) **the window decides, not the tripping failure**: the counter remembers whether ANY of its
failures was a wrong code (`State.codeFailed`, dropped with the counter: when it trips, expires or a success clears it), and a
window with one escalates whatever failure then trips it. Otherwise a password holder would send four wrong codes and trip the lock
with a wrong password at `/login`, staying on the flat 15 minutes forever. This is safe for the owner: a wrong code needs a live
challenge, so someone who knows only the username cannot START an escalating window. They can CONTINUE one the owner left open with a
single code typo, but only inside that typo's 15-minute window and for at most one level per owner typo; (5) **memory**: the escalation map and the code
counter of rule (6) are written only by `recordFailure(mfaCode = true)`, which requires a `knownAccount` (the MFA challenge's
subject), so their key space is the user table (one digest per email an account held during an escalated lock or a code failure, each
entry gone `lock + decay` / `decay` later through its own `ExpiringIndex`, like the above-cap entries), and neither counts against
`maxTracked`: the capacity rule for unknown identities is unchanged; (6) **pacing**: the shared counter's window is only the flat
15 minutes, so a guesser who stays one short of the threshold and waits would never trip a lock. A SEPARATE per-account counter of
wrong CODES only (`codeGuesses`) closes that: it lives `mfaDecaySeconds` from the FIRST code failure of its period (a fixed window,
deliberately not sliding: a sliding one would let two typos a day apart keep it alive for ever), and at `threshold` it trips an
escalated lock whatever the shared counter says, then starts over. So pacing buys at most `threshold - 1` guesses per decay period
before an escalating lock. A success, a confirmed reset (`clear`) and an escalated lock drop it. The shared counter is NOT given a
longer life: with that, an owner's single typo would let a username-only attacker escalate them with wrong passwords for 24 h. The owner
cost: five mistyped codes within 24 h (not within 15 minutes) earn the first, 15-minute escalated lock; (7) **stale challenges**: a
challenge minted before a password change or a confirmed reset is dead ("invalidates any pending MFA challenge"): its wrong
codes are NOT counted (`MfaRoutes.staleChallengeReason`, one primary-key read per wrong code; audited `login.mfa_failure`
`reason=credential_changed`, the challenge dropped), so an old challenge cannot re-lock the owner right after a reset lifted the lock. The level counter is clamped (32) and the doubling is step-wise against the cap,
so nothing overflows. **Nothing new is disclosed:** the 429 is the same `accountLockedException` for every cause and carries no
`Retry-After` today either; only the audit line carries the length and level. **Cost, accepted:** a real owner who mistypes codes
repeatedly can sit locked out for up to 24 h; the ways out are the lock's end, a restart of the single replica and **a confirmed
password reset (the owner's 2026-11-20 decision in Adder's checkup, ported: it lifts the lock AND the level)**: the reset link goes to the same mailbox as the
sign-in codes, so completing it proves the very factor a code guesser lacks (`LoginThrottle.clear`, keyed on the account's email,
called by the confirm route after `PasswordResetService.complete` succeeded, keyed on the email `complete` verified under the user-row
lock, `PasswordResetService.Completion`; the audit says so with `lockoutCleared`, below). Only
the CONFIRM does this: an unconfirmed `POST /password-reset` mails a link and clears nothing, so asking for mail cannot lift a lock;
`login.lockout` with `escalationLevel >= 2` is the operator's signal that a password
holder is guessing codes.
Audit: `login.lockout` (now with `lockSeconds` and `escalationLevel`, below)/`login.rejected_locked` (with `userId` and `source` for the MFA and change
routes; on `/login` the identity is the `email` of an account that exists and the keyed `emailDigest` (HMAC under a key derived from the JWT secret, `observability.md`) of a guess at none, C-SEC-7), `login.capacity_rejected` (`/login` only), `password.change_rejected_locked` (`targetUserId`/`byUserId`). Tests: `AccountGuessTest` (the race branches), `PasswordChangeTest`, `MfaLockoutTest`, `LoginThrottleProgressiveTest` (the ladder, the flat password lock, reset, decay, capacity, overflow on an injected clock).


**Self-service password reset by confirm link** (`auth/PasswordResetRoutes.kt`, `auth/PasswordResetService.kt`, V8; SPA:
"Forgot password?" on `/login` → `/reset-password`, the emailed link opens `/reset-password/confirm`; Toadie's design, 2D3).
The public `POST /api/v1/password-reset` takes `{email}` and answers a uniform `202` for any well-formed request - the
lookup, grant issuance and email delivery run **asynchronously** after the response (uniform latency, no existence oracle),
and the request **changes nothing**: no password, no session. An unknown or soft-deleted account (`findWithIdByEmail`
filters active rows) sends nothing. Each link carries a 256-bit `SecureRandom` token (43-char base64url); only its SHA-256
digest is persisted in `password_reset_tokens` with the user id, the **account snapshot** (`credential_revision` AND
`email`) and the expiry. Lookup is SQL equality on the digest, so no constant-time compare is needed (OWASP Forgot-Password
cheat sheet). The lifetime is `security.passwordReset.tokenTtlSeconds` (`$PASSWORD_RESET_TOKEN_TTL_SECONDS`, default 900,
boot-validated 1..3600). **Several links may coexist** - a newer request never revokes a usable one, or anyone typing an
address into the form could kill the owner's link; a failed delivery revokes only the grant it just minted
(`password_reset.send_failed`); expired rows are pruned on every issue. **An account holds at most 5 unexpired grants** (a constant in
`PasswordResetService`, counted under the user-row lock so concurrent requests cannot slip past it): at the cap `issue` mints
nothing, the async task sends no email and audits `password_reset.capped` (userId only), and the request route still answers `202`
(no oracle). Earlier links stay valid. This bounds the remaining nuisance of the unauthenticated form - anyone who knows an
address can still make the owner receive reset mail, but at most 5 live links per lifetime (15 min by default) per account,
on top of the one-request-per-minute throttle. The async task that finds the account moved between its lookup and the grant insert
audits `password_reset.stale_account` (userId) and sends nothing. A grant dies on **use** (confirming deletes every grant
of that user), a **password change** (the captured `credential_revision` no longer matches), an **email change** (the captured
`email` no longer matches - a Flow deviation from Toadie, whose `auth_version` moves on email edits; the credential revision moves
only on password changes and must stay that way, except for the Okta-identity events of an account that holds one: `persistence.md` "The Okta identity (V29)"), an account **soft delete** and **expiry**; a role change does not
invalidate it (except on an account holding an Okta identity). The email renders through `LocalizedText` in the RECIPIENT'S stored language (V1 `users.language`, EN fallback);
no email carries a password.

The link is `<mail.appUrl>/reset-password/confirm#token=…`. The token sits in the URL **fragment**, which never reaches the
server, its access logs or `Referer`; the SPA strips it from history and keeps it in component memory, and loading the page
consumes nothing (there is deliberately no token pre-check endpoint - an invalid token is learned at submit). The origin is
`mail.appUrl` (`$MAIL_APP_URL`), **configured, never derived from the request `Host`**, and validated at boot by
`configureMail` in any mode: a non-blank value must be an `https` origin (`http` only in development), with a host and no
path beyond `/`, userinfo, query or fragment, at most 2048 characters - otherwise startup is refused (a wrong origin would mail
reset tokens to another host). A **blank** value is allowed: the request route then answers `503` ("set MAIL_APP_URL") and boot
logs ONE `warn` when the transport is not `disabled`. `503` also when the deployment has no outbound email
(`MAIL_TRANSPORT=disabled`).

Public `POST /api/v1/password-reset/confirm` takes `{token, password}`. The grant is checked FIRST (`isUsable`, before any
bcrypt: a junk token never costs a hash; for the PASSWORD rules the 401 wins over a 400 - a body that fails to decode is a
400 first), then `validatePassword` (a refused password is a `400`
that does **not** consume the grant), then `PasswordResetService.complete` does consumption, the password write
(`updatePasswordInTransaction`, conditional on the captured revision) and the deletion of every sibling grant in **one
transaction**, under a `FOR NO KEY UPDATE` lock of the user row (persistence.md "Row locks vs. FK locks"), so competing confirmations (across instances too) have exactly one
winner. An unknown, malformed, expired, used or stale grant is one uniform `401` (`password_reset.rejected`). Success is `204`
with **no auto-login**: the `credential_revision` bump signs every other session out through the per-request access check and
kills pending refresh tokens and MFA challenges, while MFA stays as it was, so the next login still asks for the code. A
best-effort localized notice ("your password was reset, sessions signed out"; no token, no password) is emailed after the
response; its failure (`password_reset.notification_failed`) cannot undo the reset. A confirmed reset **clears the
per-account lockout** (the counter, an active lock of ANY cause and the MFA escalation level; the owner's 2026-11-20 decision in
Adder's checkup, ported; "Per-account login lockout" above; the `password_reset.completed` line carries `lockoutCleared`). A lost 204 can make a retry answer `401`: sign in with the
chosen password or request another link.

Throttling: per submitted email - one request per `security.passwordReset.minIntervalSeconds` (default 60,
`$PASSWORD_RESET_MIN_INTERVAL_SECONDS`) - uniformly for existing and unknown addresses (`auth/PasswordResetThrottle.kt`,
in-memory/per-instance like the lockout), with the hard `security.passwordReset.maxTracked` limit (default 10,000,
`$PASSWORD_RESET_MAX_TRACKED`: elapsed cooldowns are reclaimed, a fresh one never evicted; saturation rejects a new identity with
an audited `429` before any task starts); the per-IP `password-reset` bucket (`security.rateLimit.passwordResetPerMinute`,
`$PASSWORD_RESET_RATE_LIMIT_PER_MINUTE` - blank follows the mode: 5/min production, 100/min development); and the confirm
step's own per-IP `password-reset-confirm` bucket, 10/min in every mode (not configurable - the MFA idiom). `Cache-Control:
no-store` already rides every `/api/` JSON and problem+json answer (`plugins/Http.kt`, StatusPages' 429s included); the bodiless
`204` has nothing to cache. The development `log` mail transport prints the link: it must stay inaccessible outside a local
demo (production refuses it). Tests: `PasswordResetServiceTest` (injected-clock expiry, digest storage, the single-use race,
revision/email/delete staleness, the 5-grant cap, the revision-conditional write that lets only one of two competing writers win, and
a completed reset followed by an admin password write: both succeed, the admin's password is the final one), `PasswordResetConfirmationTest` (the confirm route, its own
bucket, the byte ceiling, MFA, notification failure, the `mail.appUrl` boot contract), `PasswordResetTest` (the request route and
the full link roundtrip incl. the session revocation), `PasswordResetThrottleTest`, `LocalizedEmailTest`.


**Per-IP login bucket** (`security.rateLimit.loginPerMinute`, `$LOGIN_RATE_LIMIT_PER_MINUTE`;
every bucket is installed by `plugins/RateLimits.kt`, which also owns the bucket names — today
`login`, `refresh`, `password-reset`, `password-reset-confirm`, `mfa`, `ready`, and the per-USER `telemetry`, `directory`, `my-work`, `read-state`, `export`, `password-change`, `adr-write`, `scope-check`, `toadie-read` and `conformance` below): blank **follows the mode** — 10/min in production,
1000/min in development — and an explicit number pins it in either mode (the `http.exposeOpenApi`
idiom). Development is lifted because the e2e suite drives its logins from one host and would
otherwise sleep out the bucket; **the per-account lockout above is the actual brute-force defence
and is identical in both modes**. The sibling `refresh` bucket defaults to 30/min in both modes and
is pinnable via `security.rateLimit.refreshPerMinute` (`$REFRESH_RATE_LIMIT_PER_MINUTE`). The anonymous
`GET /api/v1/ready` (one pooled DB round trip per call) rides the `ready` bucket, 60/min in both modes, pinnable via
`security.rateLimit.readyPerMinute` (`$READY_RATE_LIMIT_PER_MINUTE`): the kubelet probes it every 5 s (12/min) and the
e2e global setup every 2 s (30/min), so probers stay far under it; `/api/v1/health` does no I/O and has no bucket.

`RateLimitResponseTest` and `LoginTest` pin the value to `10` explicitly, since tests run in
development mode.

**Per-USER telemetry bucket** (`telemetry`, a fixed 30/min in every mode, `RateLimits.TELEMETRY`) -- keyed by the verified user id, not the client IP, so a NAT'd office is not one bucket -- for
`GET /api/v1/telemetry/current` and `/history` (ADMIN only): `configureTelemetryRoutes` mounts `rateLimit(RateLimitName(RateLimits.TELEMETRY))`
once INSIDE `authenticate {}` around both reads, so the key is the verified user id (`TelemetryRoutesTest`). The panel polls `current` once a
minute and fetches a history per expanded section, a handful a minute; each call is a few `ops` aggregations, so the
bound is for a runaway client. The rejection is the generic `429` problem and the coalesced `rate_limit.exceeded` audit event (bucket `telemetry`, `byUserId`).

**Per-USER read-state bucket** (`read-state`, a fixed 240/min in every mode, `RateLimits.READ_STATE`, 0.6.0; Adder's) for every `/api/v1/notifications` route (the list, `POST .../{id}/seen`, `POST .../seen-all`) and `GET`/`PUT /api/v1/users/{id}/notification-preferences`: the calls that read or move only the caller's OWN view. `NotificationRoutes.kt` and `NotificationPreferenceRoutes.kt` mount `rateLimit(RateLimitName(RateLimits.READ_STATE))` INSIDE `authenticate {}` and BEFORE every guard (an unknown id or a forbidden target spends a token), keyed by the verified user id. The SPA polls the unseen count once a minute and marks a notice on a click; the bound is for a runaway client or a script sweeping ids through the `404`. The rejection is the generic `429` problem plus the coalesced `rate_limit.exceeded` event (bucket `read-state`, `byUserId`). Unlike Adder the LIST rides it too (Hammurabi has no live channel, so the bell polls). `NotificationRoutesTest`.

**Per-USER export bucket** (`export`, a fixed 20/min in every mode, `RateLimits.EXPORT`, 0.8.0) for `GET /api/v1/adrs/{id}/export` and `GET /api/v1/adrs/export` (one bucket for both): `configureAdrExportRoutes` mounts `rateLimit(RateLimitName(RateLimits.EXPORT))` INSIDE `authenticate {}`, keyed by the verified user id. A bulk export reads up to 500 ADRs (25 per transaction, streamed) and every ADR is readable by every signed-in user, so the bound is for a runaway script, not a person (one click is one token); the response is the generic `429` problem plus the coalesced `rate_limit.exceeded` event (bucket `export`, `byUserId`). A bulk export with `text` also rides the search's deadline and process cap (`search-timeout`, `search-busy`). `Compression` skips `application/zip`. **Bulk concurrency cap** (`adrs.export.maxConcurrent`, env `ADRS_EXPORT_MAX_CONCURRENT`, default 2, boot-validated 1..16): a slow reader of a download parks a blocking IO thread for as long as it reads, so one process streams at most that many bulk exports; the next is refused AT ONCE (a `tryAcquire` before the plan, never a wait) with the typed `429` `urn:hammurabi:problem:export-busy` + `Retry-After: 5`, audited `export.busy` (the search-busy pattern). The slot is released by the stream's end or failure (`ExportPermit`), never by the handler returning, which happens while the body is still being written. **A failed stream aborts** (the channel is cancelled with the cause, the zip never finished), so a client never receives a valid-looking short archive. `HEAD` on either export is `405` (the auto-HEAD would otherwise run the plan and the audit).

**No bucket on the decision log** (`GET /api/v1/adrs/overview`, 0.9.0): like `GET /adrs` it rides `authenticate {}` alone. Every section is capped (`list-endpoints.md`), the answer is a constant number of indexed statements in one transaction with no user text in any of them, and the SPA reads it once per page load; a per-user bucket would add a 429 path for a read that costs about what one list page does.

**`password-change`, 5/min (`RateLimits.PASSWORD_CHANGE`, C-SEC-5),** per signed-in user, fixed in every mode (the telemetry idiom, no config key): `PUT /api/v1/users/{id}/password`, mounted INSIDE `authenticate {}` by `configurePasswordChangeRoutes` (`auth/PasswordChangeRoutes.kt`: it shares the login counter, so `users/` never imports `auth/`; `PackageBoundaryTest` pins the no-cycle rule). The self change runs a bcrypt verify of `currentPassword` per request, so the bucket stops a stolen session guessing at dispatcher speed and any user occupying the small default dispatcher; the per-account lockout above is the actual guessing bound. The bucket sits BEFORE the guards (a refused or invalid change spends a token; it is also an admin's budget for resetting others, a few a minute at the very most). Rejection: the generic `429` problem plus the coalesced `rate_limit.exceeded` (bucket `password-change`, `byUserId`). Pinned by `PasswordChangeTest`.

**`adr-write`, 120/min (`RateLimits.ADR_WRITE`, C-SEC-4, 1.2.0),** per signed-in user, fixed in every mode (the `directory` idiom, no config key): ONE bucket for the 18 writes under `/api/v1/adrs` — `POST /adrs`, the document `PUT` and the ADMIN `DELETE`, the transitions, the participants, tags, enforcement (1.4.0) and successor-link `PUT`s, the successor `DELETE` and its accept, the four discussion writes (post, edit, delete, state) and the waiver request, withdrawal and decision (1.7.0) and extension (1.8.0) — mounted INSIDE `authenticate {}` and BEFORE every guard by `configureAdrRoutes`, `configureAdrDiscussionRoutes` and `configureAdrWaiverRoutes` around the write groups only (the reads on the same paths stay outside). Every one takes the ADR's row lock and a pooled connection and makes history rows and notices, so before this bucket one account's script could queue unlimited writers and flood the notice table and the mail digest. 120 is the `directory` figure: a person drafts, moves and discusses a few times a minute, 2 a second is a script. A refused or invalid write spends a token too (the bucket is checked before the ADR is looked up, so a write now answers 401, then 429, then 404/403/400/409). Lenses and tag categories stay unbucketed (guard-gated, one row each). The rejection is the generic `429` problem with `Retry-After` plus the coalesced `rate_limit.exceeded` event (bucket `adr-write`, `byUserId`). **`scope-check`, 20/min (`RateLimits.SCOPE_CHECK`, 1.4.0),** per signed-in user: the calls to Toadie's scope check (the review gate, a new scope on the enforcement PUT and `POST /adrs/scope/preview`) all spend ONE integration key's 120 a minute, which `adr-write` (also 120) could drain alone. It is NOT mounted on a route: `checkedScope` charges it (`infra/RollingWindowLimiter.kt`, rolling window, in memory per process) exactly where a call is about to be made, so a refused caller, a stale revision and a move without a scope spend nothing; exhausted it is a `429` typed `urn:hammurabi:problem:toadie-busy` with `Retry-After` (no audit line; the budget is Toadie's shared limit, the SPA says "Toadie is busy" for that type only). Behind it the Toadie client keeps a process-wide cap of 110 calls per rolling minute over ALL traffic (`TOADIE_MAX_CALLS_PER_MINUTE`, of which a person's calls may use 80, `conformance` below): over it a call is `RATE_LIMITED` with the seconds until a slot frees and nothing is sent (`ToadieClientFailureTest`). Pinned by `AdrWriteLimitsTest` (120 across the 18, then `429` on each, the audit line, another account and every read untouched).

**`conformance`, 60/min (`RateLimits.CONFORMANCE`, 1.4.0),** per signed-in user, fixed in every mode (the `directory` idiom, no config key): ONE bucket for `GET /api/v1/adrs/{id}/conformance` and `.../conformance/records`, mounted INSIDE `authenticate {}` before the id is looked up (a `404` spends a token; a `401` never reaches it). It counts REQUESTS, cached or not: it is for a runaway client or a script. The rejection is the PLAIN `429` problem with `Retry-After` plus the coalesced `rate_limit.exceeded` event (bucket `conformance`, `byUserId`). What a read costs Toadie is bounded by `toadie-read`, not by this bucket: **`toadie-read`, 30/min (`RateLimits.TOADIE_READ`, 1.4.0),** per signed-in user, a `RollingWindowLimiter` charged (like `scope-check`) only where a call is about to be sent: a summary that missed its cache and every records page that missed its 10 s memory (a records page is never a summary hit, and 60 requests a minute alone would let one account take over half of the client's 110). An ADR whose rule was never owed to Toadie, a cache hit and a follower of a single-flight summary spend nothing. Exhausted it is the typed `toadie-busy` `429` with `Retry-After`, no audit line. **One call in flight per user** (`UserFlights`, in `adrs/AdrScopeCheck.kt`): across the review gate, the enforcement PUT, the preview and the two reads, a user's second concurrent call to Toadie is the typed `toadie-busy` `429` (5 s) and is never sent, so one account cannot hold the client's slots with parallel requests. Everything Toadie's limit causes (its own `429`, the client's process cap, a busy slot, `scope-check`, `toadie-read`, the in-flight rule) is the typed `toadie-busy`, so the SPA tells it from our plain bucket `429`s. **The client's reserve** (`ToadiePriority`, `toadie/HttpToadieClient.kt`): it holds in BOTH directions: of the 110 calls in the rolling minute each priority may use at most 80 of its OWN kind (a call over either limit is `LOCAL_LIMIT`, nothing sent, nothing spent), so INTERACTIVE (the proxies, the gate, the PUT: a person waits) and BACKGROUND (the outbox and the resync) are each guaranteed 30 whatever the other does; an interactive call also holds the ONE interactive slot of the two, background may use both. A burst of people can therefore never starve the push of a rule, and a full-speed drain of the outbox (20 rows every 15 s is 80 calls a minute, why `toadie.outbox.intervalSeconds` is at least 15) can never starve a person (`ToadiePriorityTest`). Pinned by `AdrConformanceLimitsTest`, `AdrConformanceBudgetTest`.

**The conformance proxies give every signed-in user read access to Toadie's catalogue (decision of the user, 2026-11-29).** `POST /adrs/scope/preview`, `GET /adrs/{id}/conformance` and `.../records` have no guard beyond authentication (every user reads every ADR): any signed-in user can run any scope query through the preview and see the counts and up to 20 matching assets per call (20 calls a minute), which amounts to read access to Toadie's catalogue, including properties a predicate can reveal; Hammurabi and Toadie logins are not linked (D8). Accepted by the user (2026-11-29); every preview SENT to Toadie is audited (`adr.scope_previewed`: who and the `outcome`, `answered` with its counts or the failure code; a preview refused before it was sent - the body, a bucket, a busy slot, our own cap, a disabled deployment - is not audited; never the query). Bounded, not prevented: the sample is at most 20 entities, a records page at most 100, the preview spends the per-user 20-a-minute `scope-check` budget, the reads the per-user `toadie-read` and `conformance` limits above, and the client caps ALL traffic at 110 a minute. A diagnostic's `message` and `suggestion` are Toadie's text and reach only the preview's `200` body; an error body is always our fixed sentence, and the query, the `team` filter, Toadie's text and the key reach no log line (a failure is WARNed by its code, at most once a minute per code). A record's `evidenceUrl` is passed on only as an http(s) URI. Pinned by `AdrConformanceRoutesTest`, `AdrConformanceLimitsTest`, `ConformanceBoundsTest`.

**`my-work`, 120/min (`RateLimits.MY_WORK`, 1.3.1),** per signed-in user, fixed in every mode (the `directory` idiom, no config key): `GET /api/v1/adrs/my-work`, mounted INSIDE `authenticate {}` by `configureAdrMyWorkRoutes` before the parameter check (so a `400` spends a token too; a `401` never reaches it). It is the landing page after sign-in and each call runs two capped statements with per-ADR lateral subqueries over every ADR the caller is on, which makes it the dearest read a signed-in user can repeat. 120 is the `directory` figure: no person reaches it by navigation (the page loads once, a role-filter switch or a focus refetch is a call), but every sign-in lands on the page, and the e2e suite signs the shared ADMIN in ~190 times in ~2.5 min over 4 workers (`accessibility.spec.ts` alone ~26 serial sign-ins), so 60 risked throttling the nightly run; two a second is a script. The rejection is the generic `429` problem with `Retry-After` plus the coalesced `rate_limit.exceeded` event (bucket `my-work`, `byUserId`). Pinned by `AdrMyWorkTest` (120 then `429` with `Retry-After`, the audit line, another account untouched).

**Per-USER directory bucket** (`directory`, a fixed 120/min in every mode, `RateLimits.DIRECTORY`) for `GET /api/v1/users/directory`, the ONE read that lets
any signed-in user (not just an ADMIN) list accounts. `configureUserRoutes` mounts `rateLimit(RateLimitName(RateLimits.DIRECTORY))` INSIDE
`authenticate {}` (the telemetry idiom), keyed by the verified user id: a NAT'd office is not one bucket and changing IP buys nothing. A user picker
makes a debounced lookup per keystroke pause (a handful a minute). The route adds two bounds of its own: `q` is REQUIRED and at least 2 code points after
trimming (max 100; code points, `codePointCount`, never UTF-16 units), and a page holds at most 20 rows (`400` beyond). **Honest scope: these slow and audit a
bulk harvest, they do not prevent one.** A signed-in insider can still walk the directory with two-letter queries inside the bucket (up to 120 pages of 20 rows, i.e. 2,400
rows, a minute), and every rejection is the generic `429` problem plus the coalesced `rate_limit.exceeded` audit event (bucket `directory`, `byUserId`, one per user per
minute). `UserDirectoryTest` pins the bounds, 120 then `429`, per user, and the audit event.

**What the user directory discloses, and to whom** (a deliberate widening of the ADMIN-only user list; Adder's decision D2, carried over as a Hammurabi assumption, `product.md`): to every signed-in user, the `id`, `name` and `email` of every ACTIVE account, searchable by name or email
(case- and accent-insensitive). Never roles (who is an ADMIN), feature flags, language, MFA state, timestamps or the password hash: `UserDirectoryEntry` is a
three-field projection built in the service, not the `User` row filtered afterwards, and `UserDirectoryTest` pins the exact key set. A soft-deleted account is
absent (its email is freed for reuse). `%` and `_` in `q` are literal (`containsNormalized` escapes them AFTER the unaccent fold, in SQL: unaccent maps the fullwidth `％ ＿ ＼` to ASCII, so an earlier escape would be undone; `ContainsPatternTest`). **Residual risk:** the email is the login identifier, so
a signed-in colleague who harvests emails can (a) aim failed sign-ins at a victim's account to trigger the per-account lockout, bounded by the per-IP `login` bucket
(10/min in production) and the lockout's own window, and (b) request password-reset mail for a victim, bounded by the per-IP `password-reset` bucket and the
per-email reset throttle (`PasswordResetThrottleTest`). Neither reveals or changes a credential, and the reset link goes only to the account's own mailbox. Collapse
the projection to `{id, name}` if that trade changes.

**Email MFA (opt-in)** (`auth/MfaChallenges.kt` + `auth/MfaEmail.kt`, wired in
`configureAuthRoutes`): a per-user second factor behind the `MFA` feature flag — **the one
inverted-default flag**: `V5` seeds every existing user as MFA-disabled and `UserService.create`
inserts the disabled row for every new user (admin create and test seeds both funnel through it),
so MFA is OFF until an admin removes the row via the features PUT (the per-user editor or the
`/feature-flags` bulk screen; mind the wholesale-replace semantics — a PUT whose disabled set
omits `MFA` ENABLES it, including the "empty array re-enables everything" idiom). With MFA
enabled, `POST /login` with correct credentials normally answers
`200 MfaChallengeResponse {mfaRequired, challengeId, expiresAt}` instead of tokens (the branch runs
AFTER `verifyPassword`, so nothing about enumeration changes; the lockout counter is checked but NOT cleared there, see "ONE counter"
above; `login.success` is deliberately NOT emitted); a 6-digit code (`generateMfaCode`, `auth/Passwords.kt`) is held in the
in-memory challenge store (config `security.mfa.codeTtlSeconds` default 300
`$MFA_CODE_TTL_SECONDS`, `security.mfa.maxAttempts` default 5 `$MFA_MAX_ATTEMPTS`; per-instance
like the throttles — a restart just means signing in again) and emailed in the user's stored
language (V1 `users.language`, EN fallback). Its hard `security.mfa.maxTracked` limit (default
10,000, `$MFA_MAX_TRACKED`) first drops expired challenges, then rejects new issuance with an
audited `429` at capacity; existing codes remain verifiable and no rejected code is emailed. A
failed or cancelled delivery discards its challenge so a retry can use that slot. **An account holds at most 3 live
challenges** (`MfaChallenges.DEFAULT_MAX_PER_USER`, a constant, no config key): a further login REPLACES the oldest (refusing would
let anyone holding the password stop the owner signing in; the replacement needs no spare capacity). **The accepted cost:** a password holder can therefore evict the owner's pending code with three logins of their own; the owner signs in again (a fresh code), and the password reset ends the holder's access. Eviction is no guess: the per-account lockout still bounds every guess at a code ("ONE counter"). The per-challenge attempt cap bounds
one code; **every wrong code also counts into the per-account lockout** (`auth/MfaRoutes.kt`, "ONE counter"), so the guesses across
challenges add up and a fresh login never resets them. The failure that locks the account, and every later wrong code, also drops the account's pending
challenges (`discardUser`), and a correct code arriving while the account is locked is refused with the lockout's `429`
(the counter restarts when a lock expires: the long-run bound is stated in "ONE counter").
Consequence: with the default threshold 5, five wrong codes (the default per-challenge cap) lock the account for 15 minutes.
`POST /api/v1/login/mfa` `{challengeId, code}` (own per-IP bucket `"mfa"`, hardcoded 10/min in
every mode) exchanges it for the ordinary `LoginResponse` — one fresh `userService.read` first
(the `/refresh` precedent: current roles/flags; a user deleted in between → the uniform 401
`user_gone`); every failure mode (unknown/expired/wrong code/attempt cap) is a **uniform 401**,
reasons live only in the `login.mfa_failure` audit event (which names the account by `userId` whenever the challenge was found); challenges are single-use and bound to
the credential revision verified at the password step; a subsequent password change/reset
invalidates the pending challenge. **Mail-less deployments fail closed**: on
`MAIL_TRANSPORT=disabled` an MFA-enabled login answers `503` (`login.mfa_unavailable`) — don't
enable MFA flags on the k8s default `disabled` transport; the features PUT keeps working, so an
admin can always flip the flag back. SPA: the Login card's second step (`PinInput`, `auth.mfa*`
keys). Tests: `MfaChallengesTest` (pure store) + `MfaLoginTest` (route matrix) + `MfaLockoutTest` (the lockout, the per-user cap, the audit `userId`); e2e `mfa.spec.ts`
drives the emailed code through Mailpit.

**Swagger/OpenAPI gate** (`plugins/Routing.kt`): `/openapi` (UI + spec) is served only in development
mode, or when `http.exposeOpenApi` (`$HTTP_EXPOSE_OPENAPI`) is explicitly `"true"` — blank follows
the mode, `"false"` hides it even in dev (the mount lives in `configureRouting`; the CSP exemption follows the same condition). Bearer auth cannot protect a browser-loaded UI (page
loads carry no `Authorization` header), hence a gate rather than `authenticate {}`.

**Accounts are admin-managed.** There is no self-signup: administrators create accounts at
`/users/new`. The initial password is generated CLIENT-side (`web/src/utils/password.ts`, 96
bits) and shown to the admin exactly once in the reveal modal — the server stores only the bcrypt
hash and no response ever carries plaintext; users rotate it via the Change password page (the
existing `PUT /users/{id}/password` rules). Deletion is the soft-delete convention plus two
guards: no self-delete (403) and the last active administrator can be neither deleted nor demoted
(409).

**Canonical email identity.** Emails are folded to `trim().lowercase()` (`canonicalEmail` in
`users/Validation.kt`) at EVERY entry point — login and `findWithIdByEmail` itself (defense-in-
depth) today, and every future create/update/import — so one mailbox is one account and a
padded/case-variant login matches (and shares one lockout bucket). The V1 partial unique index
stays byte-wise (all writes are canonical).

**Request body ceiling.** `RequestBodyLimit` (installed in `plugins/Http.kt`,
the limit is chosen per call by `requestBodyLimit`) rejects oversized bodies with a 413 problem (mapped in
`plugins/ErrorHandling.kt`) before any receive/validation work — a memory-DoS backstop, not a
business rule (the body is buffered before it decodes, so a few concurrent big bodies would otherwise pin real heap); field-level
`maxLength` validation rejects oversized values far earlier on ordinary payloads. **`MAX_REQUEST_BODY_BYTES` = 512 KiB** is the global
ceiling (the foundation's bodies are a few hundred bytes; a feature whose documents outgrow it, the ADR body, sizes its own ceiling from
its field maxima in `requestBodyLimit`, the way Adder sized its thread and message writes), and **`MAX_SMALL_REQUEST_BODY_BYTES` = 16 KiB**
applies to `POST` on the anonymous auth routes (`/login`, `/login/mfa`, `/refresh`, `/password-reset`, `/password-reset/confirm`): an
unauthenticated caller reaches them, and their bodies are a handful of short fields, and to the ADR transition `POST` and the ADR participants `PUT`
(`/adrs/{id}/transitions`, `/adrs/{id}/participants`: one status name and an optional reason of at most 1000 code points - 12 000 bytes even when every one is a `\u`-escaped surrogate pair - or at most 100 `{userId, role}` entries) and (1.7.0) to the waiver request `POST /adrs/{id}/waivers` (the asset's blueprint of at most 100 ASCII characters and identifier of at most 200 units, an optional title of 200, a one-line reason of 2,000 and a day: about 7.5 KB raw at 3 bytes a unit and about 15 KB with every unit `\u`-escaped, still under the ceiling; `AdrWaiverTest` sends the widest request and the oversize one) and to the waiver decision `PUT /adrs/{id}/waivers/{waiverId}/state` (`{state, until?, note?}`, a note of at most 2,000 units: about 12 KB with every unit `\u`-escaped; `AdrWaiverDecisionTest` sends the widest one and an oversize one) and (1.8.0) to the waiver extension `PUT /adrs/{id}/waivers/{waiverId}/until` (`{until, note?}`, the same note and the same ceiling; `AdrWaiverExtensionTest` sends the widest one and an oversize one; the id segments are covered by the same `hasMalformedIdSegment` table). **`MAX_ADR_REQUEST_BODY_BYTES` = 384 KiB** sizes the
ADR document writes (`POST /adrs`, `PUT /adrs/{id}`) and (1.4.0) the enforcement PUT (`PUT /adrs/{id}/enforcement`: a scope of 2,000 units, 200 overrides of two 200-unit entity parts plus 20,000 units of instructions, about 345 KB at 3 bytes a unit; `AdrEnforcementTest` sends the widest honest body and the 413 beyond it): five Markdown fields of at most 20,000 UTF-16 units, 3 bytes each as raw UTF-8, is about 300 KB
plus the name and at most 99 participants (the arithmetic is on the constant); a client that `\u`-escapes every non-ASCII character of five maximal fields
(~600 KB) is not covered on purpose. `AdrTest` posts the maximal document and the oversize bodies of all four routes. The ceilings match the path as ROUTING sees it
(`routedPath` in `Http.kt`: segments percent-decoded, empty segments dropped), so `/api/v1/%6Cogin` or `/api/v1//login/` meets the same
ceiling as its plain spelling instead of slipping to the global one (`PayloadValidationTest`). **An id segment that is not ASCII digits is refused before routing** (1.7.0 fix round, `hasMalformedIdSegment` in `plugins/ErrorHandling.kt`, beside the negative-id 400): Ktor parses an id with `Integer.parseInt`, which also takes a leading `+` and any Unicode decimal digit, so `POST /adrs/+5/waivers` (or an Arabic-Indic `٥`) routed to ADR 5 while every ceiling above matches `[0-9]+` and let the call through to the 512 KiB global one. The pre-routing intercept (before authentication and before any body is read, judged on the ROUTED path) answers `400` for a non-`[0-9]+` id at every id position the routes parse as a number: the segment after `users`, `teams`, `tag-categories`, `adrs`, `lenses` and `notifications` (but for their literal sub-routes `directory`, `export`, `overview`, `my-work`, `scope`, `seen-all`) and the entry or waiver id under `/adrs/{id}/discussion|waivers` (`PayloadValidationTest`). **Request bodies are never decompressed** (checkup C-SEC-1, Adder's, ported): `Compression` is installed in `CompressResponse` mode, because its default also inflates a `Content-Encoding: gzip` request body after the ceiling counted only the wire bytes (8 KiB of gzip inflated to megabytes); and a request that carries any `Content-Encoding` other than `identity` is refused up front with a `415` problem (a `Setup`-phase interceptor in `plugins/Http.kt`, before any ceiling or parser), so a compressed or merely labelled body is never decoded and never parsed (`PayloadValidationTest`). Declared in the spec on every body-taking operation (33 today; the spec is the source of the count) and covered by the one
`PayloadValidationTest` case.

**Request payload validation (convention — API-SEC-003/API-ERR-005).** Mutating routes validate
payloads up-front and throw `BadRequestException` (→ `400` + `ProblemDetail`) instead of letting
oversized/blank values die in the DB as `500`s. One cross-cutting example: password ≥
`MIN_PASSWORD_LENGTH` (10) chars AND ≤ 71 UTF-8 bytes (`validatePassword` in `users/UserRoutes.kt`
+ `MAX_PASSWORD_BYTES` in `infra/crypto/PasswordHashing.kt` — **the bcrypt ceiling**: longer input makes bcrypt
throw, and the 500-vs-401 split would be an account-enumeration oracle, so login's
`verifyPassword` guards it too). Declare limits as `maxLength` in the OpenAPI spec. Keep new
validators feature-local and enforce them **after** the authz guard (403 wins over 400). Covered
by `PayloadValidationTest`. **Hidden formatting characters** (`isHiddenFormatting`, `infra/validation/Text.kt`: the bidirectional embeddings, overrides and isolates U+202A..U+202E and U+2066..U+2069, and the line and paragraph separators U+2028/U+2029, the "Trojan Source" family) are refused wherever a control character is: `sanitizeSingleLine` (names, titles) and `sanitizeMultiLine` (free text that wraps, `\n`/`\t` kept; `SanitizeMultiLineTest`). The zero-width joiner of an emoji sequence stays allowed. **The three bidirectional MARKS U+061C, U+200E and U+200F are NOT in that predicate** (`isBidiMark`, the same file): a right-to-left name legitimately carries them, and widening `isHiddenFormatting` would refuse it in every `sanitizeSingleLine` caller (about forty). Text that LEAVES the deployment for a peer that refuses them is checked on top: a waiver's `reason` is a `400` at the request (`normalizedWaiverRequest`), the builder refuses them as the backstop and strips them from the approver's name; `plainName` (mail) drops them too.

**Outbound HTTP calls (SSRF posture; ported from Flow's `infra/outbound/` in 1.4.0, minus its Atlassian and GitLab parts, `CaBundle` and `SourceHttp`, plus Flow's `fetch/NodeCeiling` as `infra/json/JsonCeiling.kt`).** Toadie, the conformance service (`toadie/`, `adr-model.md` "Applies to and enforcement"), is one of TWO hosts the application code calls (SMTP aside; an OTLP exporter an operator turns on, `observability.md`, is configured by the OTel SDK and not guarded by this section); the other is the Okta identity provider, only when `SSO_ENABLED=true` (the paragraph after this one). **Config** (`toadie.*`, `readToadieConfig`, `ToadieConfig`): `TOADIE_ENABLED` (default `false`), `TOADIE_BASE_URL`, `TOADIE_API_KEY`, `TOADIE_ALLOWED_CIDRS`, `TOADIE_BROWSER_URL` and `TOADIE_EVIDENCE_HOSTS` (optional, LINK-ONLY: see below), `TOADIE_RESYNC_INTERVAL_SECONDS` (21600, 300..604800), `toadie.outbox.enabled|intervalSeconds` (15, 15..3600: 20 rows a tick must fit the 80 calls a minute the background priority may use; env `TOADIE_OUTBOX_*`). Validated on EVERY boot: the numbers, and a non-blank base URL through the `mail.appUrl` rule (`validatedAppUrlOrigin`: an `https` origin, `http` only in development, no path, query, fragment or userinfo). **`TOADIE_BROWSER_URL` is never fetched.** It is the origin a user's BROWSER reaches Toadie's web app at (the base URL may be an internal name), read through the same `validatedAppUrlOrigin` rule on every boot (an `https` origin, `http` only in development, no path, query, fragment or userinfo; a malformed value refuses startup, naming `toadie.browserUrl` and not the value) and used for exactly one thing: the server concatenates it with a numeric `entity.id` or our own ADR key into `entityUrl` on a records row and `ruleUrl` on the summary (`ToadieConformanceGateway`: `{origin}/entities/{id}/edit`, `{origin}/ontology/conformance/{key}`, contract 6.12 (`conformance-contract/v1/CONTRACT.md`)), so nothing in an answer of Toadie can steer a link: there are no links into Toadie unless `TOADIE_BROWSER_URL` is set, a non-positive id or a key that is not `ADR-` and four or more digits gives null, and the SPA draws a link only through `webLink` (http(s), ASCII, no credentials, the raw text starting with the scheme, a host within the DNS limits). It is not part of the SSRF guard because nothing connects to it: no client, no DNS lookup, no `outbound.blocked` (`AdrConformanceRoutesTest` pins that a read with an origin set audits none). **Evidence links are an operator opt-in (`TOADIE_EVIDENCE_HOSTS`, the 1.5.0 audit's M1).** A result's evidence address is a URL its reporter chooses: any Toadie user (D2) or any runner key can plant one, and Toadie logins are not linked to Hammurabi users (D8), so without a control it would be a clickable link, with the app's own credibility, in front of every Hammurabi reader (a phishing path). The server (`ToadieConformanceGateway`) therefore keeps `latest.evidenceUrl` only when the address passes the bound (`webAddress`: `https`, `http` in development only; ASCII; at most 2000 characters; no credentials; a host that passes `isDnsName` and has at least two labels, so no IP literal and no single-label name) AND its lower-cased host matches the comma-separated list (`EvidenceHosts`: an exact ASCII DNS name, or `*.` and a DNS name for any subdomain at any depth, never the apex; at most 50 entries, a malformed one refuses startup in any mode naming `toadie.evidenceHosts` and the entry's position, never its value). Unset (the default) means NO evidence link. Whenever the address passes the bound, listed or not, the server also sends its host alone as `latest.evidenceHost`, which the SPA draws as plain text ("Evidence: host", no anchor, cut from the START when long) so a reader sees that evidence exists and where it lives without a click-through. Pinned by `ConformanceBoundsTest`, `AdrConformanceRoutesTest` and `ToadieBootTest`. **Enabled, it refuses startup** on a missing URL or key, a blank `MAIL_APP_URL` (the push's `url` is built from it), a key that is not printable ASCII without spaces (at most 512), a `MAIL_APP_URL` too long for Toadie's `url` bound (its length + `/adrs/` + 10 digits + `/waivers/` + 10 digits over 2000: the longest link is a waiver's, so since 1.7.0 the check is 19 characters stricter than the rule's link alone needed: an address within 19 characters of the old bound now refuses startup), and in production on `http` or a host that is not a DNS name (no address literal; in development a literal must be loopback or private, never link-local or a metadata address); the messages name the key, never the value. `ToadieConfig`/`ToadieConnection` mask the key in `toString` (`SecretToStringTest`) and no line ever carries it (`ToadieSecretTest`). Disabled, `ToadieClientKey` holds `DisabledToadieClient` (every call answers `DISABLED`, nothing leaves the process). **The rule** (`buildGuardedToadieHttpClient`): (1) the host is EXACTLY the base URL's host (`GuardedDns.allowedHost`, checked before any resolution); (2) the origin (scheme, host AND port) is checked on every request, so an IP-literal URL (OkHttp never resolves one), another port and `http` against an `https` origin are refused, and so is a caller-set `Host` header; (3) addresses: `SelfManagedHosts.addressAllowed`, i.e. a public address, or a private one only inside `TOADIE_ALLOWED_CIDRS`; never, whatever the CIDRs say (`isNeverAllowed`, which `isBlockedAddress` includes): loopback, link-local (`169.254.169.254`), any-local, multicast, `0.0.0.0/8`, `240.0.0.0/4` (`255.255.255.255` with it), `::/96`, 6to4, Teredo, the local-use NAT64 `64:ff9b:1::/48`, the IPv4-translated `::ffff:0:0:0/96` and the metadata addresses outside link-local: `100.100.100.200` (Alibaba), `168.63.129.16` (Azure) and `fd00:ec2::254` (AWS IPv6) (boot refuses a range that overlaps the reserved ones, `/0`, IPv4 wider than /8, IPv6 wider than /32, host bits, a malformed entry or CIDRs without a host; an entry that is not host- or CIDR-shaped is named by position only); the lookup is all-or-nothing and re-run for every new connection; (4) **development mode ONLY: the configured host may be loopback or private** (Flow's dev-stub precedent: compose reaches `http://host.docker.internal:18081`, the in-process `FakeToadie` is on loopback) without `TOADIE_ALLOWED_CIDRS`, and only that host; link-local, the metadata addresses and every other never-allowed range stay refused (`isDevelopmentReachable`; an address-literal base URL, which is never resolved, is judged the same way at boot); production passes `false` and refuses what that needs, and `KTOR_DEVELOPMENT=true` is therefore NOT a setting for a deployment holding a real key (the key travels over `http` there, and since 1.7.0 so does the waiver text: a requester's reason and an approver's display name, which Toadie stores and shows); (5) no redirects (OkHttp and Ktor's plugin both off, so a `3xx` is returned and never followed), `Proxy.NO_PROXY` backed by `DirectSocketFactory`, HTTP/1.1 only, no connection-failure retries (pinned on the client Ktor's engine actually runs, observed by `OutboundTransportTest` with a server whose connections die) and so an idle connection kept only 4 s (OkHttp keeps one 5 minutes by default; a far end that closes its idle keep-alives sooner made the first call after a quiet spell fail), no cookies, no `fastFallback`; (6) connect 5 s, the whole call 10 s, at most 2 calls in flight (one per priority kind, below): a call waits at most 2 s for a slot and is then `BUSY` with nothing sent (`Semaphore`, bounded acquire, the `search-busy` pattern; row "Toadie permits" below), a response read of at most 1 MiB with the identity encoding, scanned for structural size (one token per 8 bytes) and depth (512) BEFORE it is decoded (`jsonCeilingBreach`: a breach is `MALFORMED_RESPONSE`; the 6.7 `waiver` is an opaque `JsonElement`), the body of a failing status never read and the connection released by `prepareRequest {}.execute {}`. `io.ktor.client` and `okhttp3` are pinned to INFO in `logback.xml`. Production trusts the JVM's CAs only (`TOADIE_CA_BUNDLE` is deferred, `BACKLOG.md`: until then a Toadie with an internal-CA certificate needs a JVM truststore, `JAVA_OPTS=-Djavax.net.ssl.trustStore=…`); the key is a bearer, so https is the only transport production allows. **A DNS failure is NOT a guard rejection**: a resolver that throws or answers nothing for the allowed host is a plain `UnknownHostException` (`UNREACHABLE`), audited nothing, ONE WARN with the host. **The client never throws** (cancellation aside): every outcome is a `ToadieResult`, a failure a bare `ToadieFailure` code (`UNREACHABLE`, `TIMEOUT`, `UNAUTHORIZED`, `FORBIDDEN`, `NOT_FOUND`, `BAD_REQUEST` for any other `4xx` except `408` (Toadie's request deadline, `TIMEOUT`), `RATE_LIMITED` with Toadie's numeric `Retry-After` when it sent one, clamped to 3600 s (Toadie limits each key to 120 a minute and sends none today), `LOCAL_LIMIT` (OUR cap on calls to it was spent: nothing sent, the seconds until a slot frees), `REGISTRY_FULL` (a `400` whose problem `type` is `urn:toadie:conformance-registry-full`: the ONLY failing body read, at most 8 KiB under the JSON ceiling, and only its `type` is looked at; any other `400` stays `BAD_REQUEST`), `SERVER_ERROR` for `5xx` and `3xx`, `BLOCKED`, `MALFORMED_RESPONSE`, `DISABLED`, `BUSY`), never a message, a body or a URL (the request holds the scope query and the key, a problem body can echo it). **Audit:** every guard refusal is `outbound.blocked` (`scheme` and `host` ONLY, `observability.md`). **Callers so far (1.4.0):** all through `adrs/ConformanceGateway`, adapted in `infra/db/ToadieConformanceGateway.kt` (a composition-root file: neither `adrs/` nor `toadie/` may name the other). (1) The review gate of `POST /adrs/{id}/transitions` and a new scope on `PUT /adrs/{id}/enforcement`: the scope query leaves for Toadie only when the write would otherwise be accepted, OUTSIDE any transaction or lock, and no Toadie text reaches an answer (diagnostics become codes and positions, every failure one fixed sentence). (2) The three proxies, for any signed-in user: `POST /adrs/scope/preview`, `GET /adrs/{id}/conformance` and `.../records` (`adrs/AdrConformanceService.kt`; `adr-model.md` "Applies to and enforcement"); ONLY the preview's `200` carries Toadie's own diagnostic `message` and `suggestion` (as data for the editor, capped at 500 characters), every error body is a fixed sentence of ours. (3) **The delivery of the rules** (C5, `toadie/ToadieSweep.kt`, `adr-model.md` "Delivery"): the outbox sweep pushes a rule (`PUT .../rules/{key}`, the 6.4 document: the scope query, the enforcement, the instructions and a link back to the ADR) with priority BACKGROUND, from a loop, never from a request; the document is built from the ADR as it is at send time and refused before sending when it breaks a bound Toadie answers `400` to; a push's result is a failure CODE that reaches `toadie_outbox.last_error`, the audit lines `toadie.rule_pushed|push_rejected|auth_rejected` and a WARN, never the query, the instructions, a reason, the URL or the key (`ToadieSweepLogTest`). (4) **The delivery of the waiver sets** (1.7.0, `toadie/ToadieWaiverPush.kt`, `adr-model.md` "Waivers" > "Delivery"): the same sweep, the same BACKGROUND priority and bounds, `PUT .../rules/{key}/waivers` with at most 1000 waivers in at most 4 MiB. **What leaves the deployment is new: a waiver's `reason` (up to 2000 characters a requester typed), the approver's DISPLAY NAME (up to 50, a person's name) and a link to the waiver in this application, beside the asset's `blueprint` and `identifier` and the day.** Toadie is another trust domain and stores them (up to 64 MiB of waiver text across all rules) and shows them to its own users, so a reason is written for readers beyond Hammurabi; the builder refuses (unbuildable, never cut; the ONE exception is the approver's display name, truncated to 50 characters, a label and not a statement) what Toadie would refuse and never sends a control or hidden direction character (the bidirectional marks U+061C, U+200E and U+200F included), the key's `rules` scope is all the authority a push needs, and a refusal or failure is a CODE in `last_error`, the audit lines `toadie.waivers_pushed|waivers_rejected|waivers_diverged` (ids, key, revisions and a count) and a WARN, **never the reason, the name, the asset or the link** (`ToadieSweepLogTest` plants markers in a reason and an approver's name and searches every line). What comes BACK is bounded the same way: a records row's `waiver` (6.7) now carries Toadie's copy of the reason, name and link, and `ToadieConformanceGateway` keeps only its `waiverId` and `until` for the SPA, so none of that text is re-served. **Toadie is another trust domain: the adapter BOUNDS every answer** (a sample cut to the size asked, a page to its size and OUR page numbers, at most 50 diagnostics and 100 teams, strings capped at 300, `evidenceUrl` kept only as an http(s) URI with a host, no userinfo and at most 2048 characters; a negative count, another rule's key or a status or mode that is not ours is `MALFORMED_RESPONSE`, a 503). **What one account can take of the shared 120-a-minute key** is bounded in four layers: an ADR whose rule was never owed (never `ACTIVE` with a scope) is answered locally (no call); a summary is cached 60 s with single flight and a records page 10 s; a call that is really made needs the caller's ONE in-flight place (`UserFlights`: a second concurrent call is the typed `toadie-busy` 429 and never sent) and one of their 30 `toadie-read` calls a minute (the preview: 20 `scope-check`); and the client reserves capacity for background work (`ToadiePriority`: each priority may use at most 80 of the 110 calls a minute, so each keeps 30; the two in-flight slots are split the same way: an INTERACTIVE call may hold ONE, and all BACKGROUND callers TOGETHER (the outbox sweep, the resync and the weekly conformance report pass) may hold the OTHER, so a person is never held up by background work and the report pass cannot make a person's preview a `429 toadie-busy`; a background caller that finds its slot taken is `BUSY` after the 2 s wait, which ends the outbox tick without an attempt and ends the report pass without a pause, so the next tick retries). Tests: `OutboundGuardTest`, `OutboundTransportTest`, `SelfManagedHostsTest`, `JsonCeilingTest` (Flow's, ported), `ToadieOutboundGuardTest` (the production wiring through the real OkHttp engine), `ToadieClientContractTest`/`ToadieClientFailureTest` (against `FakeToadie` and the `conformance-contract/v1` fixtures), `ToadieBootTest`, `ToadieSecretTest`. K8s: `k8s/app-deployment.yaml` reads `TOADIE_API_KEY` from `hammurabi-secrets` (`optional`), and a Toadie on a private address needs its own egress rule (the commented example in `k8s/network-policies.yaml`) AND `TOADIE_ALLOWED_CIDRS`.

**The Okta provider client (1.9.0, `auth/sso/SsoHttp.kt`; the sign-in flow itself comes with its routes).** The guard's "one allowed host" is per client instance, so SSO builds a SECOND `guardedOkHttpClient` (`GuardedSsoHttp`, published as `SsoHttpKey` by `configureSsoConfig` only when enabled, closed on `ApplicationStopped`) whose only origin is the issuer's; Toadie's client is untouched. (1) The issuer is used EXACTLY as configured (no trimming or slash folding: it is compared with the discovery document's `issuer`, the ID token's `iss` and the issuer stored on an account), `https` in production. (2) **Every endpoint the discovery document names (authorization, token, JWKS) must be on the issuer's own origin** (scheme, host and effective port, no credentials, no fragment: `SsoDiscovery`), and both the discovery parse and the client refuse AND audit `outbound.blocked` (scheme and host only) any URL off that origin, so the client secret, sent to the token endpoint as `client_secret_basic`, can never go to a host the operator did not configure; a provider that splits its endpoints across hosts (Google) is unsupported by design. (3) **An address-literal issuer would bypass the guarded DNS** (OkHttp never resolves a literal), so production refuses one at boot (`readSsoConfig`: the host must pass `isDnsName`) AND `GuardedSsoHttp` will not be built for one in production; development judges a literal at boot (`isDevelopmentReachable`: loopback or private, never link-local or a metadata address), and a DNS name resolves under the same rule at lookup (the issuer host only, never any other). Production resolves to public addresses only (`publicAddressesOnly`), with the JVM's CAs. (4) No redirects, no proxy, no retries, no cookies, connect 5 s and the whole call 10 s, an answer of at most 1 MiB read with the identity encoding and scanned for structural size and depth BEFORE it is decoded (`jsonCeilingBreach`: the JWKS is parsed by hand and never fetched by `jwks-rsa`, whose own client would bypass this guard). (5) **At most 4 provider calls in flight** (`Semaphore(4)`, `GuardedSsoHttp`): a call waits 2 s for a slot and is then an `SsoHttpException` with nothing sent, so a slow provider cannot park every IO thread. A failure carries the host only, never a URL, a body or provider text. (6) The discovery document is cached an hour and the JWKS an hour, each served stale for up to a day while the provider is down, a refresh attempt at most once a minute, loaded single-flight outside any lock (`StaleServingCache`, ported from Toadie WITH its fix `bb49618`: a refresh abandoned by a disconnected caller does not count as an attempt, so a key rotated at the provider is not refused for a minute; a caller's own deadline does count). Tests: `SsoHttpTest` (the production wiring through the real OkHttp engine and a source pin that only `toadie/ToadieHttp.kt` and `auth/sso/SsoHttp.kt` call `guardedOkHttpClient`), `SsoVerificationTest`, `StaleServingCacheTest`, `SsoBootTest`.

**CORS is off by default** (`plugins/Http.kt`): the plugin is installed only when
`http.corsHosts` (`$CORS_ALLOWED_HOSTS`, comma-separated hosts) is non-empty. Production is
single-origin (Ktor serves the SPA) and dev goes through the Vite proxy, so no cross-origin caller
exists by default — no `anyHost()`. **Reverse proxy**: set `HTTP_BEHIND_PROXY=true` (config
`http.behindProxy`) when TLS terminates at an ingress/proxy — it installs `XForwardedHeaders`,
configured to honour ONLY the canonical `X-Forwarded-Host`/`X-Forwarded-Proto` (Ktor's defaults
also read `X-Forwarded-Server`/`X-Forwarded-Protocol`/`X-Forwarded-SSL`/`Front-End-Https`, which a
proxy that sets just the canonical ones passes through from the client untouched — Lettuce's
v3.6.2 finding, ported) and never `X-Forwarded-Port` (a client-supplied non-numeric value used to
throw a 500 out of `CallSetup` before any route ran; nothing reads it, since the scheme-derived
default port is all the HTTPS redirect needs), so rate-limit buckets key on the real client IP and
the HTTPS redirect sees the real scheme; the proxy must set (and strip client-supplied)
`X-Forwarded-For`/`X-Forwarded-Proto`. **`X-Forwarded-For` is folded before Ktor ever reads it**:
Ktor's `XForwardedHeaders` resolves a for-header via `Headers.get(name)` — the FIRST header LINE
only — so a proxy that APPENDS a fresh `X-Forwarded-For` line instead of merging into one the
client already sent (HAProxy's `option forwardedfor`) would leave the client-supplied first line as
the trusted value. `resolveForwardedForOrigin` (`plugins/Http.kt`) runs at the `Setup` phase —
strictly before `XForwardedHeaders`' own `Plugins`-phase `onCall` — reads every
`X-Forwarded-For` header line via `getAll`, folds them into one hop-ordered list (RFC 2616: same-
name header fields may be combined by joining their values with a comma, in the order received),
and resolves the trusted hop itself directly into the call's `MutableOriginConnectionPoint`;
`XForwardedHeaders` is then configured with an empty `forHeaders` so it never overwrites that
result with its own unfolded, first-line-only read. The hop selection itself is unchanged: read
from the END of the combined list, keyed on `HTTP_PROXY_HOPS` (config `http.proxyHops`,
boot-validated ≥ 1 via `requireConfigInt` — a config error, not a runtime concern): 1 (the default,
one TLS-terminating proxy that APPENDS) trusts the value the last proxy wrote; N skips the N-1
addresses trusted proxies appended after the client's — never the first value, which is
client-supplied and spoofable. A hop count in excess of what the request actually carries falls
back to the last available value (the same fallback Ktor's own `useLastProxy()`/
`skipLastProxies()` apply) rather than throwing. Off by default because honoring these headers
from direct clients lets them spoof both. Covered by `ForwardedHeadersTest`; the multi-line fold
itself needs a real Netty engine to pin (`RawForwardedForLinesTest` writes the raw HTTP/1.1
request by hand — ktor-client's own request writer folds repeated `header()` calls into one wire
line before send, so `testApplication`'s client cannot reproduce two genuinely distinct lines).

**The client address is NUMERIC, with or without a proxy** (Adder's 0.4.0 audit, ported). Every per-IP bucket (the `login`, `refresh`, `mfa`, `password-reset`, `password-reset-confirm` and `ready` rate limits; the login LOCKOUT is per account, not per IP) keys by `clientAddressKey()` (`infra/ClientAddress.kt`, checkup C-SEC-4): `call.request.origin.remoteHost` folded to an IPv4 address whole (a `:port` suffix dropped, the form Azure Application Gateway and IIS ARR write), an IPv6 one by its /64, an IPv4-mapped one as IPv4; a value that is NOT an address literal (junk forwarded text, a hostname) is never a key of its own, it counts under the TCP peer (`call.request.local.remoteAddress`), so rotating `X-Forwarded-For` text mints no buckets (`ClientAddressKeyTest` pins the precedence, `ForwardedHeadersTest`). The fallback is logged: one WARN per ten minutes (logger `ch.nokillswit.infra.ClientAddress`, the number of calls folded, never client text) when the trusted hop is no address. `origin.remoteHost` itself defaults on Netty to `InetSocketAddress.getHostName()`, a REVERSE-DNS lookup: a client with forward-confirmed PTR records for many addresses would get one key per address (and an IPv6 /64 would not group), and one whose PTR is shared or slow would share a key. So `configureHttp` registers a `Setup`-phase interceptor FIRST, before anything reads `remoteHost` (the JDK caches the resolved name), that copies `call.request.local.remoteAddress` (`getHostString()`, the literal) into the origin's `remoteHost`; behind a proxy, `resolveForwardedForOrigin` (registered after it) overrides that with the trusted hop, and a request with no `X-Forwarded-For` keeps the proxy's numeric address. The helper is `numericClientHost` (`NumericClientHostTest`, played by hand because a test host cannot make Netty resolve a name; the proxy-trust tests `ForwardedHeadersTest` and `RawForwardedForLinesTest`, the latter on the real Netty engine, still hold).

**Trust the address or the buckets degrade.** The per-IP buckets are only as good as `remoteHost`. Behind a plain proxy with `http.behindProxy=false`, or through an SNAT load balancer (`externalTrafficPolicy: Cluster`), every client arrives as the proxy's or the node's address and they all share ONE bucket per limit; with `behindProxy=true` and no proxy that strips client-supplied `X-Forwarded-For` (a LoadBalancer or NodePort straight to the pod: the shipped manifests no longer have one, `k8s/ingress.yaml`), a client can still claim any REAL address literal (a fresh IPv4 address per request, or an IPv6 /64 of its own) and so pick its own key; junk text cannot. Fix the trust (a proxy that sets the header and `behindProxy=true`, or `externalTrafficPolicy: Local`). **Behind a proxy the peer IS the proxy**: clients whose trusted hop is not an address (a header format `clientAddressKey()` does not read, or `http.proxyHops` pointing at a hop that is not the client) are all counted under the proxy's address and share ONE bucket per limit, a global lockout; the WARN above says so, so check the proxy's `X-Forwarded-For` format.

CSRF install is gated behind `security.csrf.enabled` (default **`false`** in `application.yaml`,
env-overridable via `SECURITY_CSRF_ENABLED`); the configured `originMatchesHost()` +
`allowOrigin("http://localhost:8090")` + `checkHeader("X-CSRF-Token")` combo is unsatisfiable from
both the Ktor test client and the dev SPA on `:5181`, and CSRF protection is anyway moot for this
app's bearer-JWT auth model — browsers do not auto-attach `Authorization` headers, so cross-site
forms cannot forge an authenticated request. Re-enable only if you move to cookie-based session
auth and fix the allow-list accordingly.

**Default admin.** Migration `V3__seed_admin.sql` inserts a single bootstrap administrator on
first boot: `admin@hammurabi.local` / `changeme` (role `ADMIN`), idempotent via `ON CONFLICT DO
NOTHING`. The migration is kept **unchanged** (dev + e2e depend on it; checksums must not change)
— production neutralizes it at startup via the bootstrap above. There are no demo seed users.
**Kubernetes secrets** live in the `hammurabi-secrets` Secret in the `hammurabi` namespace
(`k8s/secret.yaml` is a placeholder template — create the real one out-of-band with the
`kubectl create secret generic` command in its header; the `app` Deployment consumes it via
`secretKeyRef`).

**Probes and the plain-HTTP crash-loop** (`k8s/app-deployment.yaml`, ported from Toadie): every
probe (`startupProbe`/`readinessProbe`/`livenessProbe`) sends `X-Forwarded-Proto: https` — the
header the TLS-terminating ingress sets, which `HTTP_BEHIND_PROXY`/`HTTP_PROXY_HOPS` above makes
the app trust. Without it, production mode answers the kubelet's plain-HTTP probe request with a
301 to `https://<pod-ip>/`, which the kubelet FOLLOWS (same host) into a refused `:443` — every
probe fails and the pod crash-loops (Lettuce's v3.6.1 incident, reproduced in production).
`startupProbe` (30 x 5s = ~150s) covers JVM boot + Flyway migrations before the liveness clock
starts, so a slow first boot cannot trigger a restart.

**Kubernetes pod and network hardening** (`k8s/*.yaml`, validated by ci.yml's `k8s-static`
job — `kubeconform -strict` over the raw manifests and over what `k8s/apply-local.sh` renders):

- **Pods.** Both (`app`, `postgres`) set `automountServiceAccountToken: false` — nothing
  calls the Kubernetes API, so no token is mounted. `app`: uid 10001, `runAsNonRoot`, seccomp
  `RuntimeDefault`, read-only root filesystem (only `/tmp`; the AppCDS archive `/app/cds/hammurabi.jsa` is a root-owned 0444 file baked into the image and only ever read), no privilege escalation, `drop: [ALL]`.
  `postgres` runs the same way minus the read-only root filesystem: `runAsNonRoot` as the alpine image's
  own `postgres` user (**uid/gid 70** — 999 in the Debian image, so change `runAsUser`/`runAsGroup`/
  `fsGroup` together with the image variant), `fsGroup: 70` with `fsGroupChangePolicy: OnRootMismatch`,
  seccomp `RuntimeDefault`, `allowPrivilegeEscalation: false`, `drop: [ALL]` (a non-root start needs no
  capability: the entrypoint's chown/gosu step only runs as root). `readOnlyRootFilesystem` stays off for
  postgres — it writes its socket/lock files under `/var/run/postgresql` and temp files under `/tmp`.
- **`k8s/network-policies.yaml`.** `default-deny-all` (ingress AND egress for every pod in `hammurabi`), then:
  `postgres` accepts 5432 only from `app`; `app` accepts 8090 only from the ingress-nginx controller's pods (the front-door bullet below);
  `app` may egress to `postgres:5432`, to cluster DNS (kube-system `k8s-app=kube-dns`, 53
  UDP/TCP) and to public addresses on 443, 587/465/25 (SMTP) — RFC 1918,
  link-local (cloud metadata `169.254.169.254`) and CGNAT ranges excluded, so a compromised pod cannot
  reach other namespaces or cluster services. Things that need their own extra policy:
  an in-cluster/private SMTP relay, an OTLP collector (`OTEL_*_EXPORTER=otlp`; the default is console),
  any private upstream. **Cluster assumptions:** DNS is
  matched as pods labelled `k8s-app: kube-dns` in the `kube-system` namespace (stock CoreDNS); a
  NodeLocal DNSCache (link-local resolver address) or OpenShift (`openshift-dns` namespace, different
  labels) needs the DNS rule adjusted, or every lookup times out; SMTP submission on port 2525 and any
  IPv6 destination are not covered (the `ipBlock` is IPv4 only) and need their own rule. Enforcement needs a CNI that
  implements NetworkPolicy (OrbStack's local cluster does). A CNI that does not enforce leaves the objects inert, which is harmless. New
  pods take a few seconds to be programmed, so a very fast first connection can fail once — the
  `startupProbe` window absorbs it.
- **The front door: an ingress-nginx Ingress** (`k8s/ingress.yaml`; ported from Adder's `b15e01e`, 2026-11-20, C-SEC-6 of this repository's 1.0.0
  checkup; Adder verified the contract live on OrbStack, **this repository's copy has not been re-run on a cluster**). The `app` Service is
  `ClusterIP` (no LoadBalancer/NodePort path around the proxy) and `allow-app-ingress` admits `:8090` only from the controller's pods
  (namespace `kubernetes.io/metadata.name: ingress-nginx` AND pod labels `app.kubernetes.io/name: ingress-nginx`,
  `app.kubernetes.io/component: controller`, ONE `from` item); the kubelet's probes need no rule. The two halves belong
  together: `HTTP_PROXY_HOPS=1` makes the app trust the LAST `X-Forwarded-For` entry, which is only the controller's
  when nothing else can reach the pod; the policy is what turns "trust one hop" into "trust only the ingress"
  (the app has no CIDR allow-list; the CNI's policy is that list). CI's `k8s-static` fails on any `LoadBalancer`/`NodePort`
  Service, `hostPort` or `hostNetwork`, requires the app Service to be `ClusterIP` and the policy to name the controller's namespace.
  **Which entry is taken:** ingress-nginx's defaults (`use-forwarded-headers: false`) REPLACE `X-Forwarded-For` with the address of the
  connection nginx accepted (the client's own value moves to `X-Original-Forwarded-For`), so the app sees one entry and
  `resolveForwardedForOrigin` takes it; a client-sent `X-Forwarded-For: 1.2.3.4` never reaches the app as such. With
  `use-forwarded-headers: true` + `compute-full-forwarded-for: true` the controller APPENDS (`client-sent..., peer`) and the last
  entry is still the peer the controller saw; trust more hops only when a real proxy sits in front of the controller (a cloud LB that
  appends: `HTTP_PROXY_HOPS=2`), and never raise the count without that proxy, or a client-written entry becomes the key.
  `use-forwarded-headers: true` is safe only with `proxy-real-ip-cidr` narrowed to the trusted front proxy and together with
  `compute-full-forwarded-for`; it also passes the client's `X-Forwarded-Proto`/`-Host` through, which skips the ssl-redirect. F5's
  NGINX Ingress Controller ignores the `nginx.ingress.kubernetes.io/*` annotations and carries other labels, so with it the policy
  admits nothing and the app answers 502/504 (fail closed). **What "the peer the controller saw" is** depends on the cluster: with an
  SNAT in front of the controller it is the node's or gateway's address, not the browser's, and every client shares one per-IP bucket
  (Adder measured exactly that on OrbStack: the pod-network gateway for every request, `externalTrafficPolicy: Local` or not; no
  audit line carries an address, so read the controller's access log). TLS ends at the controller (`ssl-redirect` 308, HSTS overwritten
  by the controller's own policy); the host, the certificate SAN and `MAIL_APP_URL` move together; `http.corsHosts` stays empty (single
  origin). Body ceiling: the largest app ceiling is 512 KiB (`MAX_REQUEST_BODY_BYTES`), the Ingress pins `proxy-body-size: 1m` so the
  app's own problem+json 413 answers. Community ingress-nginx was retired in March 2026: a production cluster re-verifies this
  paragraph against whichever controller it runs (the contract, not the name, is what the app needs: replace XFF, set Proto/Host,
  60 s+ timeouts). `kubectl port-forward svc/app 8090` and a node-local process still reach the pod, as in any cluster.

**Log hygiene.** Every data class that carries a password, token, MFA code, password hash or signing key
(`LoginRequest`, `LoginResponse`, `MfaVerifyRequest`, `RefreshRequest`, `LogoutRequest`, `User`,
`UserCreateRequest`, `PasswordUpdateRequest`, `PasswordResetConfirmRequest`, `JwtConfig`, `ToadieConfig`, `ToadieConnection`, the MFA challenge types, `IssuedToken`)
overrides `toString()` and prints each secret
through `maskedSecret` (`infra/Secrets.kt`: `***`, or `null` when absent), so templating one into a log line or an
exception message never reveals it; a new secret-bearing class does the same. Pinned by `SecretToStringTest`. `infra/db/Flyway.kt`'s startup log line renders the operator-supplied JDBC URL
through `jdbcUrlForLogging()` — `host:port/db` only, no userinfo or query string — so a
`jdbc:postgresql://host/db?user=...&password=...` form never lands a credential in the log
(`.claude/docs/observability.md`, "never log secrets"); covered by `FlywayLogTest`. `POST
/api/v1/logout`'s malformed-body debug line (`auth/AuthRoutes.kt`) logs only the parse failure's
exception CLASS NAME, never the throwable — the cause chain can embed a body excerpt (kotlinx's
decode-error message), the same `errorType`-only rule as `login.mfa_send_failed`/
`password_reset.send_failed`; covered by `LogoutTest`. The delivery-failure ERROR lines (`auth/MfaEmail.kt`, both of `auth/PasswordResetEmail.kt`'s) log the class name (the MFA one also the user id), never the address or the throwable (an SMTP refusal can echo the recipient and server detail); `MfaLoginTest` pins the MFA line against a server that does exactly that. **A failed database statement never logs its bound values**: a database exception's MESSAGE is unsafe (Exposed's `ExposedR2dbcException.getMessage()` appends the failed statements with their arguments expanded whenever the transaction's `debug` flag is on, and Postgres itself echoes values into some messages: an input-syntax failure, a `RAISE`, a malformed tsquery), so the 500 catch-all logs a chain holding one (or any suppressed exception, or a chain past the walk's bound: fail closed) as class names, the SQLSTATE and stack frames only (`plugins/ScrubbedFailure.kt`, `observability.md` "The 500 line"); any new log site for a throwable that may come from the database does the same (`scrubbedForLog()` for a throwable, `scrubbedSummary()` for one line), or logs `javaClass.simpleName`; the telemetry collector failure line and the readiness probe's DEBUG line already do. Two loggers that print a cause below INFO (`Exposed`, `io.ktor.server.plugins.statuspages`) are pinned to INFO in `logback.xml`, and so are the R2DBC driver (`io.r2dbc.postgresql`: its QUERY and PARAM loggers print every statement with its bound values at DEBUG) and Ktor's authentication and rate-limit loggers (they trace `request.uri`, the query string included). **Spans too:** `core`'s `ScrubbedSpanExporter` wraps every configured trace exporter so a recorded exception leaves as `exception.type` only, never `exception.message`/`exception.stacktrace` (`ScrubbedSpanExporterTest`); the exporter drops the request's query string (`url.query` and its full-URL spellings) too, since it holds what a user typed into a search or a filter. `LogHygieneTest`'s echo test makes a team INSERT fail with a database message that carries the name and asserts it in no ROOT-logger event (it fails on the unscrubbed catch-all); its cancelled-statement (57014) test is only a shape pin that the line still names the driver class and the SQLSTATE, not a leak proof.

**Outbound email** (`infra/mail/`, ported from Lettuce): `configureMail` (registered at the top of
the infrastructure group, before Flyway) publishes `MailerKey` holding a `Mailer` or null.
`mail.transport` (`$MAIL_TRANSPORT`) selects `log` (dev default — the full message, **including
reset links and MFA codes**, goes to the `ch.nokillswit.mail` logger; **production mode refuses to
start on it**), `smtp` (Jakarta/Angus Mail over `mail.smtp.*` / `$SMTP_HOST` etc.; a blank host
refuses startup in any mode), or `disabled` (the Docker image default via
`ENV MAIL_TRANSPORT=disabled` — email features answer 503 through `respondMailUnavailable`). The
compose demo wires `smtp` → the bundled Mailpit (`http://localhost:8031` — 8025–8029 belong
to sibling stacks); k8s ships `disabled` with `SMTP_USER`/`SMTP_PASSWORD` read (optional) from
`hammurabi-secrets`. Consumers: self-service password reset and email MFA. The recipient-language
content layer (`LocalizedText`) lives beside the transports; `mail.appUrl` is validated here too (above). Tests:
`MailTransportTest` (the transport matrix + both refusals + LogMailer delivery via the
`ch.nokillswit.mail` LogCapture); production-mode boot tests must override `mail.transport` with
`"disabled"`, since the dev-default `log` transport is refused in production.

**Encryption at rest** (`infra/crypto/`, Lettuce's, ported; no column stores an encrypted value yet (the field cipher has no consumer; its production boot check is live) — the first consumer will be a stored credential, e.g. a bot token). Sensitive columns are encrypted application-side with AES-256-GCM (`FieldCipher`: a
fresh 12-byte nonce per value, 128-bit tag, envelope `enc:v1:<base64(nonce||ciphertext)>`), so a
database-level attacker — SQL access, `pg_dump`, a stolen volume or backup — sees ciphertext; the
key lives with the app (`DATA_ENCRYPTION_KEY`, 64 hex chars from `openssl rand -hex 32`; compose
ships a burned demo key, k8s reads `hammurabi-secrets`), never in the database. **Losing the key loses
every encrypted value** — back it up apart from the DB (a `pg_dump` does not hold it: `persistence.md` "Backup and restore"). Rotation: set the OLD key as
`DATA_ENCRYPTION_KEY_PREVIOUS` (decrypt-only fallback — a wrong-key attempt fails cleanly on GCM's
tag, then the previous key is tried) and the new one as `DATA_ENCRYPTION_KEY`, then re-encrypt every row under the
current key and remove the previous key. **Not ported yet:** Flow's `EncryptedAtRest` registry (a service owning encrypted columns registers
in `infra/db/Bootstrap.kt`; never remove a registration once one lands — a rotation would strand that feature's rows) and `Reencrypt.kt` (`reencryptRows`,
the boot backfill/rotation body, selecting through the ONE sanctioned SQL predicate over an encrypted column: `notLike "enc:v1:%"`) have no consumer here and
come back with the first encrypted column. **Never filter or sort on an encrypted column in SQL** — ciphertext carries no order or equality (every value has its own nonce).
A credential column is write-only end to end: accepted on create/update, never returned, never in an audit line (the response carries a `has…` boolean instead).
Tests: `FieldCipherTest` (roundtrip, fresh nonces, legacy passthrough, tamper, wrong key, rotation, malformed keys), `CryptoBootTest`.

**Trusted PostgreSQL extensions.** `unaccent` (V4) is a contrib extension trusted since PG13: `CREATE EXTENSION IF NOT EXISTS` needs only `CREATE` on the
database, no superuser. Any further contrib extension a migration needs is checked for the same trust before it is relied on.

### Search (`GET /api/v1/adrs?text=`, V15, 0.5.0)

The list's full-text `text` is the surface that reads ADR text in bulk (Adder's search hardening, ported and trimmed to one table: every ADR is readable by every signed-in user, so there is no scope to leak, only cost to bound). Bounded three ways. (1) **ONE deadline per request** (`search.timeoutSeconds`, `$SEARCH_TIMEOUT_SECONDS`, default 5, boot-validated 1..30; `infra/db/SearchBudget.kt`): each statement's `queryTimeout` (the only way a statement timeout may be set, `persistence.md`) is the whole seconds LEFT of the request's budget, so the sum of the statements is bounded; a cancelled statement (`57014`) or a deadline already spent between two statements is the typed `429` `urn:hammurabi:problem:search-timeout` with `Retry-After: 2`, audited `search.timeout` (`byUserId`; ids only), and the throwable is not logged. (2) **A process-wide concurrency cap** (`search.maxConcurrent`, `$SEARCH_MAX_CONCURRENT`, default 4, boot-validated 1..16; a PRODUCTION boot refuses a value that reaches `postgres.pool.maxSize`): a `Semaphore` `tryAcquire` BEFORE a pool connection is asked for; a search past it is refused at once, never queued, as `429` `urn:hammurabi:problem:search-busy` with `Retry-After: 1`, audited `search.busy`. A plain list (no `text`) takes no permit. (3) **Page size 20 and a 100-character term** (2 to 100 code points, a letter or digit, no control character: `400`). There is deliberately NO per-user token bucket on `GET /adrs` (the SPA lists on every filter change; the cap and the deadline bound the cost, and the whole table is one GIN-indexed `tsvector` match, not Adder's per-thread probe). **No input is a query error or an injection**: the tsquery is built by the database from `to_tsvector`'s own lexemes (`infra/db/Fts.kt`), the text is only ever a bound argument, and `&`, `|`, `!`, quotes and `:*` are punctuation. **Snippets are typed segments `{text, hit}`, never markup**: `ts_headline` returns its input untouched, so the server headlines with the control markers U+0002/U+0003 (unforgeable: every name and Markdown field refuses control characters), splits on them and the SPA renders `text` as text. **A search term is user content**: it travels in the query string and reaches no log line, no audit line and no problem body beyond the requester's own `400` (which never echoes it; `AdrSearchTest` plants a marker in every path). A saved lens holds the term in its stored filters and never in an audit line. **No span carries the query string**: Ktor's server spans record it as `url.query`, so `core`'s `ScrubbedSpanExporter` drops `url.query` (and `url.full`, `http.url`, `http.target`) from every span before any exporter sees it (`ScrubbedSpanExporterTest`); the path and route stay. Tests: `AdrSearchTest`, `SearchBudgetTest`, `FtsTest`, `AdrSearchSchemaTest`.

### Notices (`/api/v1/notifications`, V17, 0.6.0)

Adder's notices, reshaped from chat to ADRs (`adr-model.md` "Notifications"). The surface is the caller's OWN rows, so it needs no guard and has nothing to disclose (every ADR is readable by every signed-in user anyway). (1) **A notice is ids and one short detail**: the actor, the ADR (and the second ADR of a successor notice) and a role, status (the send back is its own word, `SENT_BACK`), entry kind or date; no name, ADR text, discussion body, transition reason or search term is stored, so none can leak, be scrubbed or reach a log; the actor's name and the ADR's key and name are read when a page is read. (2) **Flooding is bounded by what already bounds the write** (the `adr-write` bucket, 120 writes a minute per user, since 1.2.0, and (5) below for the mail): a notice is made inside an ADR write (a participants PUT reaches at most 198 people: it can remove 99 and add 99 in one request, and each is a history row and a bell notice), as ONE multi-row `INSERT ... SELECT FROM unnest(...)` of constant text for ALL the events of that write (`AdrEventService.recordAll` hands them over together and `NotificationService.makeAll` inserts them in a single statement - a creation or a participants PUT with 100 people is one insert, not 100, which matters most for the creation that holds the numbering advisory lock; the recipient audiences are resolved first, by one short read per role-audience plan and none for a named person; the 1.0.0 `EXPIRY_CHANGED` notice of an `ACTIVE` ADR's changed date is one more role-audience plan, its status condition an `EXISTS` inside that same read, so it adds no statement and a draft's date makes none; only the Approver or ADMIN can change a decision in force's date, so a Driver cannot make it at all); **accepted residual (the bucket counts requests, not fan-out)**: 120 writes a minute at 198 people each still allows up to 23,760 `adr_events` rows and as many bell notices a minute from one account (about 34 million a day; history is append-only, notices go with the 90-day retention), and the mail budget below spends at most 200 of it; charging the bucket by fan-out is a filed backlog item; **a recipient's rows are not capped, so their READS are**: the list's count reads at most 1,001 rows and the API answers `total` capped at 1000, a page starting at row 1000 or later is empty without the OFFSET, and `seen-all` works in chunks of 1,000 rows, each its own short transaction. (3) Rows are deleted with their ADR or user (foreign keys) and `notifications.retentionDays` (90, 1..3650) after they were made, by the sweep's hourly housekeeping in batches of 1,000 (`FOR UPDATE SKIP LOCKED`, off `idx_notifications_created`), never inside an ADR write. A notice of a soft-deleted ADR is hidden by the list. (4) The kind is a persisted enum name with no CHECK: a name this build does not know is invisible, never fatal. (5) **The per-actor mail budget (V21, C-SEC-4, 1.2.0; Adder's V24 with a counter of notices).** The 0.6.0 reasoning behind leaving Adder's budget out was right about CONTENT: no ADR name or free text reaches a mail, so a Driver cannot make the digest say anything of their choosing. It missed VOLUME through the shared mailer: a Driver re-adding 98 participants every digest interval mails each of them up to 96 times a day, naming the actor, and the provider's quota is what MFA codes and password resets share. So `NotificationEmailBudget` (`notifications.email.maxNoticesPerActorPerDay`, `$NOTIFICATIONS_EMAIL_MAX_NOTICES_PER_ACTOR_PER_DAY`, default 200, boot-validated 1..10000) counts the notices an account's writes make in a UTC day: the first N stay eligible for the email, every later one is made for the bell (never dropped) and its email is withheld for good (`emailed_at` stamped with `created_at` at insert; not delayed, no "+N more" summary). The unit is the NOTICE, not Adder's distinct recipient (an ADR's audience is up to 99 people, so a count of people neither fits honest use nor closes the lever); EVERY notice made counts, even a second one to the same person and a kind its recipient switched email off for (that switch is read at send time, so it cannot be known at insert). An ADMIN actor is NOT exempt. **System-made notices are charged too** (the expiry sweep's `ADR_EXPIRED` to every role, the reminders; no actor): a Driver and an Approver (or one ADMIN) could otherwise create an ADR with 99 participants and an expiry date of today, activate it and have the sweep mail all of them unbudgeted at midnight, or toggle the date inside the 14-day window to re-arm a reminder. They are charged to the ADR's CURRENT Approver (the person who decides when a decision in force ends: activation and, once `ACTIVE`, the expiry date are the Approver's or ADMIN's), the event's actor staying null (history and "never notify the actor" unchanged; only the charged account differs, and the audit line's `byUserId` names it); an ADR with no active Approver (none, or soft-deleted) is the one exemption. A reminder is also re-armed at most once per ADR per UTC day (`adr-model.md`). A role audience is admitted Driver, Approver, Contributors, Informed, then user id, so the leads are the ones mailed when the budget runs out inside one audience. The row is `notification_email_budget (actor_id, day)` (`persistence.md` "Notifications"), locked `FOR UPDATE` as the FIRST lock of every write that can make notices (before the ADR rows and before the numbering and link advisory locks, so a write queued behind the account's other writes never holds a global lock while it waits, and the order is the same everywhere: no cycle; the reservation is transaction-scoped and fixes the account and the UTC day, so a later change of the Approver or the passing of midnight cannot ask for another row late), so concurrent writes charged to one account never overshoot; removing and re-adding participants cannot reset it; a rolled-back write spends nothing. **Every write that withholds something is audited** (`notification.email_budget_exceeded`, `observability.md`: `byUserId`, `adrId`, `budget`, `withheld`; at most 120 writes a minute per account by the `adr-write` bucket), so a run that silences a recipient leaves a line per write, not one per day. What else bounds mail: one digest per person per `notifications.email.minIntervalSeconds`, at most `maxPerRun` mails a tick, the per-kind email switch, and the `adr-write` bucket above on the writes that make notices. `NotificationEmailBudgetTest`. (6) **The weekly conformance report (1.5.0, V25) is a system notice made from Toadie's answer, so its content is bounded here.** The only thing of Toadie's that reaches a notice is two counts: `detail` is `"<nonCompliant>,<stale>"`, built from the gateway's already-bounded integers (a negative or non-numeric count is `MALFORMED_RESPONSE` and makes nothing), never a team, a scope, a status text or a link; the mail composes its sentence from those two numbers or, for a `detail` that is not two plain digit groups, from a number-free fallback. It costs Toadie at most 10 summary calls a sweep tick, one at a time, at BACKGROUND priority (the client's own cap of 80 a minute per priority applies), never inside a transaction and outside the 30-a-minute per-user `toadie-read` budget (no user is asking); a failure that is not one rule's ends the pass and pauses it for `min(15 minutes, interval)`, so a Toadie that is down or refuses the key is asked about once, not once per ADR. Volume is bounded by what is owed (one notice per lead per ADR per period, and nothing at all while nothing is owed); the mail is charged to the ADR's Approver under the 200-a-day budget like every system notice (an Approver of more than 100 reporting ADRs hits it on a Monday: the bell is kept, the email withheld, audited), and the notice is reserved first like the reminders (`NotificationEmailBudgetTest`). The marker table is a hard-deleted fact about a notice already made. `ConformanceReportsTest`. (7) **The waiver notices (1.7.0) carry no free text and no name.** `WAIVER_REQUESTED` has no `detail` at all; `WAIVER_DECIDED`'s is a state word from the server's own enum (or, 1.8.0, `EXTENDED`: the extension of a waiver in force), then at most a day that must match `YYYY-MM-DD` (`NotificationPlan.kt` drops anything else, so it always fits the 40-character column and a malformed event param can neither fail someone else's write nor reach a mail), never the asset, the reason, the title or the decision note (the event itself holds none of them: `adr-model.md` "Waivers"). The recipient of an outcome is the requester named in the event, never the actor, and a deleted account is skipped like any other. A request is the one way to make a person's mail: anyone signed in can file one, so it is bounded where every write is: the `adr-write` bucket (120 a minute per user) and the 200-a-day mail budget, charged to the REQUESTER (at most the ADR's Driver and Approver, two notices a request), reserved first (the waiver request, decision and expiry pass take the budget row before the ADR row; `NotificationEmailBudgetTest`); the decision's notice is the decider's, and the expiry pass's the ADR's current Approver's, like every system notice. The mail sentences name the ADR key only, and the link is the configured `mail.appUrl` origin plus `/adrs/{id}#waivers`. **The request is also bounded per requester and ADR: at most 20 pending (`REQUESTED`) requests, the 21st is the typed `409 urn:hammurabi:problem:waiver-request-limit`, counted under the ADR row lock after the budget row (the lock order is unchanged).** It closes the waiver half of residuals (2) and (7) in the number of rows, history events and Approver-list entries one account can leave standing on an ADR (without it 120 a minute, unbounded, for distinct assets); it does not bound the RATE (a withdrawal or a decision makes room, and the `adr-write` bucket and the 200-a-day mail budget remain the rate bounds). **An extension (1.8.0) is a repeatable source of notices to the requester** (assumed, change on request): each day-moving extension of a waiver in force writes one `WAIVER_DECIDED` notice to the requester, charged to the EXTENDER (the budget row first). There is NO horizon or frequency cap beyond the ADR's own `expiresOn` (and the last day a date can spell, 9999-12-31) and the `adr-write` bucket: an Approver or ADMIN can extend one day at a time, 120 a minute, and the 200-a-day mail budget (bell kept, email withheld) is the bound on mail; only the Approver or an ADMIN can do it, never the holder, and a no-op (the same day) makes nothing. `AdrWaiverTest`, `AdrWaiverExtensionTest`. `NotificationPlanTest`, `NotificationEmailTest`, `NotificationsTest`. (8) **The waiver expiry reminder (1.8.0, V28) is a system notice made from the table alone, so its content and its volume are bounded here.** `WAIVER_EXPIRY_REMINDER` carries only the waiver's last exempt day as `detail` (read from `adr_waivers.until`, which the CHECK holds to `YYYY-MM-DD`; the mail composes its sentence from it only when it matches that shape, else a day-free one), never the asset, the reason, the title or a note; it reaches the REQUESTER alone (a deleted account is skipped by the scan and by the insert) and links to the configured `mail.appUrl` origin plus `/adrs/{id}#waivers`. **It is not a lever for anyone but the Approver:** a notice exists only for a waiver an Approver or ADMIN approved (or extended) and that ends within `adrs.waivers.reminderDays`, at most one per requester, ADR and day, and once more per extension, at most once a UTC day per waiver (the marker's day gate, so extending A, B, A re-arms nothing more than once a day). Volume is therefore bounded by the approvals themselves (themselves under the `adr-write` bucket and the 1,000-in-force cap), and the notices are charged to the ADR's current Approver's 200-a-day budget like every system notice (the bell kept, the email withheld and audited past it); the budget row is the FIRST lock of every ADR's transaction, before the ADR row, `NotificationEmailBudgetTest`. The pass makes no call to Toadie, runs only with the integration on and `reminderDays` above 0 (0 = no query), is one short transaction per ADR on the sweep's own scope (never inside a user's write), and a failing ADR is a WARN naming the exception class only. The marker table is a hard-deleted fact about a notice already made. `WaiverRemindersTest`.

**The notices' email digest** (`notifications/NotificationDigest.kt` + `NotificationEmail.kt`, the third `Mailer` consumer after MFA and the reset). The user's decision (Adder's): a digest, on by default; a notice still unseen after `notifications.email.delaySeconds` (300; 0..86400) is mailed, at most one email per person per `notifications.email.minIntervalSeconds` (900; 0..86400), both boot-validated on every boot and refused together when the larger plus `notifications.sweepIntervalSeconds` reaches 86400 (nothing older than a day is mailed). (1) **What it may say**: who (the actor's name, or "Hammurabi" for the system), what, the ADR's KEY and a link, in the recipient's stored language; **never an ADR name or any ADR or discussion text**: `DigestEntry` has no field that could carry one. Names pass `mailSafe` (Adder's, verbatim: format characters dropped, NFC, control characters to a space, `@`, `://`, backslashes and every continuing full stop made unclickable), the subject is a count with the Polish plural rule and holds no name. (2) **Links** use the configured `mail.appUrl`. ADR links use the ADR id, and expiry reminders append the fixed `#validity` fragment. The preferences link opens `/notification-preferences`. A blank app URL omits links. (3) **Who is mailed**: re-checked at SEND time in one short read: the account is active, the notice still exists unseen, the ADR still exists and the kind is not switched off for email at that moment; what fails is skipped silently and stays claimed. (4) **Claim, then send** (Adder's, unchanged): one statement stamps `emailed_at` per PERSON (`FOR UPDATE SKIP LOCKED`) BEFORE any send, so a notice is mailed at most once and a failed send is audited (`notification.email_failed`, the class name only) and not retried; three failures in a row end the run and release the unattempted claims; at most `notifications.email.maxPerRun` (100, 1..1000) mails a tick protect the MFA and reset mails that share the `Mailer`. (5) **A null mailer** (`mail.transport=disabled`) makes the digest do nothing and say so once; the bell is unaffected and startup is never refused for it. `NotificationDigestTest`, `NotificationEmailTest`.

### Telemetry

`telemetry/` (`observability.md` "Telemetry") records Hammurabi's own vital signs into `ops.*` and serves them to ADMINs only (`GET /api/v1/telemetry/current`
and `/history`, `authorization.md`; per-user bucket `telemetry`, 30/min). What it discloses, and to whom — every ADMIN, nobody else (a USER gets the
uniform `403`):

- **Process identity:** the role (the constant `app`), the pod / host name (`HOSTNAME`, up to 100 control-free characters), the JVM start, the image's build version and
  commit, the processor count, the heap maximum and the container memory limit - and the live memory, CPU, thread, GC and connection-pool figures.
  NEVER JVM arguments, environment variables, system properties, request paths with identifiers or any user or ADR data (pinned: the `ops` tables hold
  numbers and these labels only).
- **Route usage:** the normalised API routes (`/api/v1/users/{id}`, path parameters as written, never an identifier) with their request counts,
  latencies and 5xx / 429 counts. The telemetry routes themselves and the probes are excluded.

**Metric-name cardinality is bounded.** Ktor's `DropwizardMetrics` (3.6) names a meter after `request.uri` - query string included - for every response it
could not route and for every second response of a call (the StatusPages re-answer of the RateLimit plugin's bodiless `429`, routing's `405`), and a
registered Dropwizard instrument is never evicted: an unauthenticated client (`POST /api/v1/login?x=<random>` past the login bucket, random unrouted
paths or methods) could mint one meter per distinct URI until the heap is gone, and the periodic `Slf4jReporter` would print each of them, query
strings included. So `plugins/Monitoring.kt`'s `TelemetryRegistry` registers NO `ktor.calls.` name containing a `?` (the caller gets a detached,
unregistered instrument), caps the whole `ktor.calls.` family at 2,000 registered names (past it: detached instruments and one WARN), and the reporter
filters out any name with a `?` as defence in depth. Pinned by `TelemetryRegistryTest` (a flood of unrouted, 405 and rate-limited requests with varying
query strings registers none). The sampler reads the registry's timers and meters only, so detached instruments cost it nothing.

### Per-process state (why the deployment is ONE replica)

The ONE list of what lives in a process's memory (checkup C-ARCH-5; the sections above, `persistence.md`, `ci.md`, `README.md` and `application.yaml` point here instead of repeating it). `k8s/app-deployment.yaml` pins `replicas: 1` with `Recreate` updates and `ci.yml` `k8s-static` checks it; every row below says what N processes behind one address would do instead. Nothing in the list is persisted: a restart empties all of it.

| State | Where | Holds | With N replicas |
|---|---|---|---|
| Login lockout | `auth/LoginThrottle.kt` (`security.lockout.*`, three maps over `ExpiringIndex`) | failure counters, active locks, the MFA-code escalation level and code-guess counts, per identity digest; at most `maxTracked` | each replica counts alone: a guesser gets the threshold times N, and a lock set on one replica is not seen by the others (the password change and the MFA step share the counter, so they weaken together) |
| MFA challenges | `auth/MfaChallenges.kt` (`security.mfa.*`) | pending emailed-code challenges, their attempt counts, at most `maxTracked` | a code posted to another replica finds no challenge: the user signs in again; the attempt cap is per replica |
| Password-reset cooldown | `auth/PasswordResetThrottle.kt` (`security.passwordReset.*`) | one cooldown stamp per requested identity | the cooldown is per replica: N requests per cooldown reach the mailbox |
| Refresh rotations | `auth/RefreshRotations.kt` (`security.refresh.*`) | which `jti`s this process rotated, for whom and when, at most 10,000 (the replay grace and `replayed` vs `revoked`) | the revocation itself is a database row and holds everywhere; only the grace is local: a replay landing on another replica is strict (a `401`, `reason=revoked`) |
| Rate buckets | `plugins/RateLimits.kt` (Ktor `RateLimit`, one limiter per key) and `RateLimitAuditThrottle` | the per-IP and per-user token buckets and the coalescing window of `rate_limit.exceeded` | every limit is multiplied by N, and so is the audit line per window |
| Export slots | `adrs/AdrExportRoutes.kt` (`adrs.export.maxConcurrent`) | the semaphore of running bulk exports | N times as many streams, each parking a blocking IO thread |
| Search permits | `adrs/AdrListService.kt` (`search.maxConcurrent`) | the semaphore of running full-text searches | N times as many; the pool size must still cover `maxConcurrent` per replica |
| Digest spacing | `notifications/NotificationDigest.kt` (`mailedAt`, `notifications.email.minIntervalSeconds`) | who this process mailed inside the interval | the claim is row-locked in the database (`FOR UPDATE SKIP LOCKED`, `emailed_at`), so a notice is mailed once; the SPACING per person is per replica |
| Request timers and samples | `plugins/Monitoring.kt` (`TelemetryRegistry`), `telemetry/` | the sliding-window timers, the JVM deltas, the collector failure log | by design per process: every row is keyed by the process instance and merged on read (`observability.md` "Telemetry") |
| Per-IP log throttle | `infra/ClientAddress.kt` | two counters that rate-limit the "junk address" warning | one warning per replica |
| Conformance report pause | `notifications/ConformanceReports.kt` (`pausedUntil`) | the instant before which the report pass leaves Toadie alone after a failure that was not one rule's and not local (`min(15 minutes, interval)`; `BUSY` and `LOCAL_LIMIT`, where nothing was sent, end the pass without setting it) | each replica pauses alone, so N replicas ask Toadie N times after an outage; the marker (`adr_conformance_reports`, a row lock and an upsert) still decides, so no report is made twice |
| Conformance memory | `adrs/ConformanceCache.kt` (a summary 60 s, a records page 10 s, at most 1000 of each) and the single-flight map of `AdrConformanceService` | the last answer of Toadie's summary per ADR and of each records page (an answer or "never pushed", never a failure), the generation of the last invalidations (bounded) and the summary calls in flight | each replica keeps its own: a delivered push drops the entries on ITS replica only, the others serve the old answer for up to a minute; N times as many calls to Toadie |
| Toadie budgets | `infra/RollingWindowLimiter.kt` via `adrs/AdrService` (`scopeChecks` 20 a minute, `toadieReads` 30 a minute, `toadieFlights` one in flight per user) and the client's 110 a minute (each priority at most 80, so each keeps 30) | the call instants per user and the process-wide call instants, the users with a call running now | every limit is multiplied by N, against Toadie's single 120-a-minute limit per key |
| Toadie permits | `toadie/HttpToadieClient.kt` (one `Semaphore(1)` per `ToadiePriority`, a 2 s wait) | the two in-flight slots of the one Toadie client: one for people (every preview and proxy read), one for ALL background callers together (the outbox push, the report pass) | N times as many calls to Toadie, against Toadie's own four query permits and its 120-a-minute limit per key |
| Toadie outbox sweep and resync | `toadie/ToadieSweep.kt` (`toadie.outbox.*`, `toadie.resyncIntervalSeconds`) and `toadie/ToadieOutcomes.kt` | two loops, their per-tick tallies and the sweep-level pause after a deployment-wide refusal (`PushOutcomes.pausedUntil` in `ToadieOutcomes.kt`, a count of such refusals in a row; a tick that ended in such a refusal never resumes it, whatever it delivered earlier); the queue itself is the `toadie_outbox` table (rows leased `FOR UPDATE SKIP LOCKED` for 60 s, settled by generation) | a row is leased by one replica at a time and the resync is idempotent (`ON CONFLICT DO NOTHING`), but every replica runs its own sweep: N times the calls to Toadie (80 a minute each at the defaults) against its single 120-a-minute limit per key, and the client's per-priority reserve is per process; a second sweep can also make a push answered after a newer one from another replica read as `toadie.push_diverged` (a false alarm: the row is generation-guarded and not parked) |
| SSO flow state | `auth/sso/SsoStores.kt` | the attempt `state`s a callback already redeemed (until their cookie's own 10 minutes, at most 10,000: when full the OLDEST is dropped, never a sign-in refused) and the single-use 60 s hand-off codes (at most 10,000: a new one is refused when full), each bound to a browser | a state redeemed on one replica is unknown to the others (one attempt cookie could drive one token request per replica) and a hand-off code minted on one is unknown to the others, so the exchange must reach the same replica |
| SSO provider caches | `auth/sso/SsoDiscovery.kt`, `IdTokenVerifier.kt` (`StaleServingCache`) | the provider's discovery document and JWKS (an hour, stale up to a day on a failed refresh, a refresh attempt at most once a minute) | each replica fetches and refreshes alone: N times the calls to the provider |
| SSO provider permits | `auth/sso/SsoHttp.kt` (`Semaphore(4)`, a 2 s wait) | the four in-flight slots of the one provider client | N times as many calls to the provider |
| Outbound counters | `infra/outbound/OutboundStats.kt` | cumulative delivered, failed and rejected counts and the pending gauge per target (`toadie`), read by the telemetry sampler | by design per process: the panel adds the live processes' deltas and takes the largest pending figure |
| Statement-timeout cache | `infra/db/StatementTimeoutCache.kt` | the value last set on each PHYSICAL pooled connection | per pool, harmless; the pool itself is `maxSize x replicas` against Postgres (`persistence.md` "Connection pool") |

**Background loops** (`Application.backgroundScope`: the ADR expiry sweep, the notification sweep with the digest, the conformance reports, the expiry reminders and the retention purge, the telemetry sampler) run in EVERY replica and are safe to: each re-reads what it changes under the row lock (`FOR NO KEY UPDATE`) and the telemetry cluster work takes an advisory try-lock, so two replicas do the work once (`adr-model.md` "Expiry", `observability.md`). What N replicas multiply is the work they look for, not what they write.

**What is already shared** (so it needs no row above): the access-token verdict (one uncached statement, `TokenBlocklistService.accessVerdict`), the token blocklist, the credential revision, the per-actor mail budget (V21), the ADR number (advisory lock), every row lock, the audit-digest key (derived from the JWT secret, identical everywhere) and the Flyway migration (its own database lock). **To scale out**, move the first five rows (lockout, MFA, reset cooldown, rotations, rate buckets) to a shared store first, then re-read the export and search rows against the pool size; the loops need nothing.

### Not yet ported

Flow's `EncryptedAtRest` registry / `Reencrypt` boot backfill ("Encryption at rest") have no consumer here and come back with the first feature that needs
them; new subsystems arrive with their own section in this file.
