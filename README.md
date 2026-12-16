# Hammurabi

Hammurabi creates and manages **Architecture Decision Records** (ADRs) across their full lifecycle: a problem is raised, a solution is drafted, reviewed and decided
(`PROBLEM_RAISED` → `SOLUTION_DRAFT` → `IN_REVIEW` → `ACTIVE`); while the decision is in force people report how it works; eventually it expires or a successor replaces it.
Responsibility on every ADR follows **DACI**: one Driver, one Approver, any number of Contributors and Informed. Each ADR has a unique readable id, a name, the problem, its context,
the decision, the alternatives considered and the accepted consequences; every change lands in its dated history; ADRs are tagged, searchable by several criteria, discussed before
they are active (comments and questions) and challenged after (issues and escalations). The name is Hammurabi of Babylon, whose stele carried one of the oldest written codes:
decisions written down so that they bind and can be looked up.

## What's here today (1.10.0 — guided tutorials)

Hammurabi's repository started as an exact copy of [Flow](https://github.com/liveweird/flow) (1.57.1, `4e43e480`), trimmed to its generic foundation (0.1.0); 0.2.0 built the ADR core on it, 0.3.0 added the discussion, 0.4.0 the tags and successors, 0.5.0 the search, 0.6.0 the notifications, 0.7.0 the send back and the withdrawal of a decision, 0.8.0 the Markdown export, 0.9.0 the decision log page, 1.0.0 the checkup (the hardening, the frozen API names, a decision in force ends only by its Approver), 1.1.0 the visual Markdown editor and the Lifecycle diagram, 1.2.0 the safety net (the mail budget, the write bucket, backup and restore), 1.3.0 My work, the personal landing page, and 1.4.0 Applies to, the link to Toadie's conformance checks, 1.5.0 Manual conformance, the review of each asset and the weekly report, 1.6.0 Automated conformance, the results of CI checks and how long they stay fresh, 1.7.0 Waivers, an asset exempted from a decision for a while, 1.8.0 Waiver follow-ups, the requests in My work, extending a waiver and a reminder before one ends, 1.9.0 Okta sign-in, signing in with Okta beside the password, and 1.10.0 guided tutorials:

- **ADRs** (`/api/v1/adrs`; the list, create and detail pages): a gapless `ADR-0001` key, a name, the problem, context, decision, alternatives and consequences in Markdown, an expiry date, and the
  lifecycle `PROBLEM_RAISED` → `SOLUTION_DRAFT` → `IN_REVIEW` → `ACTIVE`, with `CANCELLED`, `WITHDRAWN`, `SUPERSEDED`, and `EXPIRED` as endings. The expiry sweep runs at startup and hourly by default. **DACI** decides who may do what — one Driver, one
  Approver, Contributors and Informed — and the server serves each caller's allowed moves, including **sending an ADR back** from review to the draft (the Approver or the Driver) and **withdrawing a decision** in force (the Approver), each with an optional reason the history shows. Content freezes once an ADR is active; concurrent edits are guarded by `X-Expected-Revision`; every
  change is an event in a paged, localized **history**. The list filters by name or key, status and the ADRs you take part in, with the filters in the URL.
- **Discussion** (`/api/v1/adrs/{id}/discussion`; the Discussion and Issues tabs of the ADR page): while an ADR is being drafted and reviewed anyone signed in can post a **comment** or ask a
  **question** (a question is marked answered by its author, the Driver, the Approver or an ADMIN); once it is active anyone can raise an **issue** or an **escalation**, which the Driver, the
  Approver or an ADMIN resolves (with an optional note) and reopens. Markdown bodies, authors edit their own, an author or an ADMIN deletes (a tombstone stays), everything stays readable in every
  status, and the ADR list counts the open issues.
- **Find** (`GET /api/v1/adrs`, `/api/v1/lenses`; the search box, the Filters panel and the lens picker of the ADR list): **full-text search** over the name, problem, context, decision, alternatives and
  consequences (accent- and case-insensitive, ranked by where the words occur, with highlighted snippets), next to filters for status, tags, participants and roles, created and updated date
  ranges, expiry, open issues and successor links; the whole filtered view lives in the URL, so it is a shareable link. **Lenses** save a combination of filters under a name, private or shared with everyone.
- **Notify** (`/api/v1/notifications`; the bell in the header and the Notification preferences page): being given or losing a DACI role, a status change, a comment, question, issue or escalation, an
  answer or resolution, an expiry or a supersede, a successor linked or detached, a pending successor's predecessor ending, an **expiry reminder** (`ADRS_EXPIRY_REMINDER_DAYS`, 14 by default, `0` off), a **waiver expiry reminder** to the person who requested a waiver that ends soon (`ADRS_WAIVERS_REMINDER_DAYS`, 7 by default, `0` off; needs the Toadie integration) and, with the Toadie integration on, a weekly **conformance report** (`CONFORMANCE_REPORT_INTERVAL_SECONDS`) for a decision with non-compliant or overdue records reach the people it concerns, never
  the person who caused it. Every notice is made in the same transaction as the change; an **email digest** (`NOTIFICATIONS_EMAIL_*`) in the recipient's language follows what stays unseen, through
  the configured mailer (at most 200 notices a day per account reach email, `NOTIFICATIONS_EMAIL_MAX_NOTICES_PER_ACTOR_PER_DAY`), and each kind can be switched off for the bell and for email.

- **Export** (`GET /api/v1/adrs/{id}/export`, `GET /api/v1/adrs/export`; the Export Markdown button of the ADR page and the Export (ZIP) button of the list): any signed-in user downloads an ADR as one
  Markdown file in the [adr-tools](https://github.com/npryce/adr-tools) layout (status, context, decision, consequences, plus the alternatives, the DACI roles and the tags), named
  `ADR-0042-use-postgresql.md`, or a ZIP of every ADR the list's current search and filters select (at most 500) with an `index.md` in number order.

- **My work** (`/my-work`, the signed-in landing page) shows the ADRs you take part in, recent activity, and what needs attention. Filter all sections by your DACI role. Review, expiry and stalled draft signals show why an ADR surfaced and link back to the relevant section.
- **Applies to** (the Applies to tab of the ADR page; off by default, `TOADIE_ENABLED`): an ADR names what it applies to with a Toadie scope query, how it is checked and an optional comply-by date, with a live preview of the matching assets. A scope must be accepted by Toadie before the ADR enters review; a decision in force is pushed to Toadie as a rule and its scope can be amended with a reason, never emptied. The Conformance panel shows the covered assets and the scope's health, and (1.5.0) lists the assets in scope, worst first and filterable by status and team, each with its latest review and when the next is due. Every week the Driver and Approver of a decision in force with a rule are told, in the bell and the email digest, how many assets are non-compliant and how many reviews are overdue. This needs Toadie 2.40.0 or later. (1.6.0) An asset under an automated check shows its runner's latest result and how long it stays fresh, or since when it is out of date, with its own label when the check could not run (Toadie 2.41.0 or later). (1.7.0) Anyone signed in can request a waiver for an asset; once the Approver approves it until a day, Toadie reads the asset as Exempt until then (Toadie 2.42.0 or later). The form also edits per-asset overrides. (1.8.0) An exempt asset shows its last day; the Approver (or an ADMIN) can extend a waiver in force in one step; the Approver sees the requests waiting for their decision in My work; and the person who asked is reminded `ADRS_WAIVERS_REMINDER_DAYS` days (7 by default, `0` = off) before the last day.
- **Decision log** (`GET /api/v1/adrs/overview`): a read-only overview for every signed-in user: the number of ADRs per status, **what waits for a
  decision** (ADRs in review, longest wait first, with the ones waiting for you highlighted), **what expires soon** (`ADRS_OVERVIEW_EXPIRING_SOON_DAYS`, 30 by default), **what was decided recently**
  and **what is in force by tag category and tag**; every row opens its ADR and every "+N more" opens the ADR list filtered to what the section covers.

- **Okta sign-in** (off by default, `SSO_ENABLED`; "Connecting to Okta" below): an ADMIN links an account to its Okta user on the user edit page, and that person can then sign in with Okta beside the password form. Accounts are never created on first sign-in; ADMIN and email-MFA accounts keep the password.

- **Validity**: open it from an expiring decision or an expiry reminder. The Approver or an administrator can extend a dated decision in force to a later day. Lifecycle shows the new last day, History records the change, and the Decision log and expiry filters use the new date.

- **Sign-in** with a JWT access/refresh pair, a server-side revocation blocklist, per-account lockout and per-IP rate limits; opt-in **email MFA**; **self-service password reset** by an
  emailed single-use link.
- **Users** (ADMIN-managed, `/api/v1/users`) with per-user **feature flags** and a synced UI/email **language** (English and Polish).
- **Teams** — a flat registry with an optional manager.
- The React **shell**: navigation model, command palette, light/dark theme in the lapis lazuli Hammurabi brand with the "Stele" logo, a changelog, and the ADMIN **telemetry panel** (memory, JVM,
  requests and storage of the running process, 90 days of history).
- **Guided tutorials**: the question mark beside Search explains the current sidebar page. Tutorials in the account menu opens the full permission-aware library and quick app tour. The English and Polish guides are read-only and include localized diagrams.
- The quality gates, the Docker/Compose/Kubernetes deployment and a Playwright e2e suite, all inherited from Flow.

## Roadmap

0.2.0 ADR core (ids, lifecycle, DACI, history, expiry) · 0.3.0 discussion (comments, questions, issues, escalations) · 0.4.0 tags and successors · 0.5.0 find (full-text search, the remaining filters, URL-synced filters, saved lenses) · 0.6.0 notify (the bell, email digest, preferences, expiry reminders) · 0.7.0 send back and withdraw · 0.8.0 Markdown export · 0.9.0 the decision log page · 1.0.0 checkup · 1.1.0 write and see (the visual editor, the Lifecycle tab) · 1.2.0 safety net (the mail budget and write bucket, the predecessor-ended notice, backup and restore) · 1.3.0 My work (personal ADR queue, activity and DACI filters) · 1.4.0 Applies to (scope, review gate, rules pushed to Toadie, the Conformance panel) · 1.5.0 Manual conformance (the assets in scope with their latest review, links into Toadie, the weekly conformance report) · 1.6.0 Automated conformance (CI results, freshness, check errors) · 1.7.0 Waivers (request, decide, expire; per-asset overrides) · 1.8.0 Waiver follow-ups (requests in My work, extend, expiry reminder) · 1.9.0 Okta sign-in (OIDC, ADMIN-linked accounts) · 1.10.0 guided tutorials (contextual help, account library, quick tour, localized diagrams).
The scope of each version and the decisions behind it: `.claude/docs/product.md`; the domain model: `.claude/docs/adr-model.md`; open items: `BACKLOG.md`. `CLAUDE.md`'s "Product" and
"Donors" sections say which sibling project each capability ports from.

## The stack

- **Backend**: Kotlin + [Ktor](https://ktor.io) (Netty), JWT auth with refresh tokens and a
  server-side revocation blocklist, PostgreSQL with [Flyway](https://flywaydb.org) migrations and
  [Exposed](https://github.com/JetBrains/Exposed) (R2DBC), OpenTelemetry, RFC 7807 problem-detail
  errors, Swagger UI at `/openapi` (development mode). Application-level encryption at rest
  (`infra/crypto/FieldCipher`, AES-256-GCM) is in place for the first stored credential. One process serves everything.
- **Frontend**: [Vite](https://vite.dev) + React 19 + TypeScript + [Mantine](https://mantine.dev),
  react-i18next (English + Polish), a typed API client generated from the OpenAPI contract.
- **Quality gates**: detekt (zero findings), Kover coverage floors, dependency-family alignment,
  ESLint + sonarjs, knip, Vitest coverage floors, runtime OpenAPI conformance in the server test
  suite, and Playwright e2e with axe accessibility scans. Pushes to `master` and pull requests run
  the server/web gates and E2E static/setup checks; the full browser suite runs nightly and on
  demand.

## Running the whole stack (one command)

```bash
docker compose up --build
```

Then open <http://localhost:8090> and sign in as `admin@hammurabi.local` / `changeme`. This compose
file runs in development mode (`KTOR_DEVELOPMENT=true`), which tolerates the seed admin's
well-known `changeme` password (the V3 seed migration); any real deployment ships `KTOR_DEVELOPMENT=false` (the Docker
image's default) and **refuses to start** while any active account still carries that password —
set `ADMIN_INITIAL_PASSWORD` to rotate it at first boot instead (see "Configuration" below and
`.claude/docs/security.md`). Swagger UI: <http://localhost:8090/openapi>. Mailpit (reset and MFA
email): <http://localhost:8031>.

**Sample data.** `node scripts/sample-data.mjs` fills a fresh local stack with a year of demo content to assess the app with: 10 users
(`alice` and `oliver` are ADMINs; the shared password is `SAMPLE_PASSWORD` at the top of the script), 7 teams, tags, 16 ADRs in every
status with their discussion and history, and saved lenses. It goes through the API as each user (so every rule, event and notice is
real), restarts the app container once so the expiry sweep expires one ADR, and finally spreads the run's timestamps over the past year
in the database. It requires a local Compose stack with no ADRs. Before writing, it checks that `PG_CONTAINER` and `APP_CONTAINER` belong
to the same Compose project and that the app publishes the endpoint named by `HAMMURABI_URL`.

Ports are chosen to coexist with the sibling stacks on the same machine (the full table is in
`.claude/docs/ci.md`): the app is on **8090**, Postgres is host-mapped to **5440**, the Vite dev server uses **5181**,
Mailpit **8031**. All host ports bind to 127.0.0.1.

On a cold start the app waits for Postgres rather than exiting: Flyway retries its boot connection
(`POSTGRES_CONNECT_RETRIES`, default 10 — about a minute of backing-off attempts; see "Configuration"),
so `docker compose up` and Kubernetes restarts need no manual ordering.

**Backup and restore.** `scripts/db-backup.sh` dumps the database (`pg_dump -Fc`, taken inside the Postgres container, so
nothing to install) and `scripts/db-restore.sh` loads a dump into an EMPTY database — it refuses a non-empty one unless you
pass `--replace`. Both also work against Kubernetes (`HAMMURABI_PG_EXEC='kubectl -n hammurabi exec -i deploy/postgres --'`).
`node scripts/db-drill.mjs` proves the whole round trip on a throwaway compose project. The runbook, with the restore order and what
a dump does not hold (`JWT_SECRET`, `DATA_ENCRYPTION_KEY`, the Postgres password), is in `.claude/docs/persistence.md`
"Backup and restore".

## Running on Kubernetes (local)

Two Deployments, each a single replica with `Recreate` updates (the old pod stops before the
new one starts, so an upgrade briefly interrupts it): `postgres` and `app` (the HTTP API and the SPA; one process, because of the in-memory state listed in `.claude/docs/security.md` "Per-process state"). The application pod migrates on boot and runs in production mode
(`KTOR_DEVELOPMENT=false`), in the `hammurabi` namespace.

With a local cluster that shares the Docker image store (e.g. OrbStack):

```bash
HAMMURABI_IMAGE_TAG="dev-$(git rev-parse --short=12 HEAD)-$(date +%s)"
docker build -t "hammurabi-app:${HAMMURABI_IMAGE_TAG}" .
kubectl create namespace hammurabi
# create the hammurabi-secrets Secret — see the header comment in k8s/secret.yaml
./k8s/apply-local.sh "$HAMMURABI_IMAGE_TAG"
```

The helper renders the deployment image with the selected build tag and excludes the Secret
template. Use a new tag for each rebuild; do not apply `k8s/` directly, since the checked-in image
name is a placeholder. An existing installation already has the namespace and Secret.

The manifests are hardened: no ServiceAccount token in any pod, non-root/seccomp/`drop: [ALL]` on the
app and postgres containers, and `k8s/network-policies.yaml` — default-deny plus only
app → postgres:5432, DNS and public egress on 443 (the one deliberately open egress: Toadie and the Okta issuer) / 587, 465, 25 (SMTP), and 8090 into
the app from the ingress-nginx controller only. NetworkPolicy is enforced only by a CNI that implements it (OrbStack's cluster does). Details
in `.claude/docs/security.md` ("Kubernetes pod and network hardening"). CI validates every manifest and
the `apply-local.sh` render with `kubeconform` (`k8s-static` job).

**The front door is an ingress-nginx Ingress** (`k8s/ingress.yaml`). The `app` Service is `ClusterIP`, so
no Service path reaches the pod except the Ingress, and `allow-app-ingress` admits only the ingress-nginx
controller's pods (a node-local or `hostNetwork` process and `kubectl port-forward` can still reach it, as in any cluster). The cluster needs the ingress-nginx controller in its `ingress-nginx` namespace (not part of
`k8s/`; community ingress-nginx was retired in March 2026, so this is a local reference, not a production
recipe). Then open <https://hammurabi.k8s.orb.local> (OrbStack resolves `*.k8s.orb.local` ingress hosts). With no
`secretName` under `tls:` the controller serves its self-signed fake certificate, so the browser warns once;
plain HTTP is answered with a `308` to https.

- **Install the controller once per cluster** (OrbStack: enable Kubernetes first, `orbctl config set k8s.enable true`, then restart
  OrbStack once). Pinned to the last community release; the manifest pins the controller image by digest:
  `kubectl --context orbstack apply -f https://raw.githubusercontent.com/kubernetes/ingress-nginx/controller-v1.15.1/deploy/static/provider/cloud/deploy.yaml`, then
  `kubectl --context orbstack -n ingress-nginx wait --for=condition=Ready pod -l app.kubernetes.io/component=controller --timeout=240s`.
  Undo: the same command with `delete -f` (removes the `ingress-nginx` namespace, its cluster RBAC, the `nginx` IngressClass
  and the admission webhook). The cloud-provider manifest creates a `LoadBalancer` Service with `externalTrafficPolicy: Local`;
  OrbStack gives it an address of its own and resolves `*.k8s.orb.local` ingress hosts to it.
- The app trusts exactly one `X-Forwarded-For` hop (`HTTP_PROXY_HOPS=1`): ingress-nginx's defaults replace
  the header with the address it saw, and the NetworkPolicy keeps every other pod away from the app, so a
  client-sent `X-Forwarded-For` never becomes the rate-limit key (`.claude/docs/security.md`).
- **OrbStack shows every client as one address.** The controller sees the pod-network gateway as the peer of every
  request, even with `externalTrafficPolicy: Local`, so the app's per-IP rate-limit buckets are shared by everyone on the
  cluster. Fine for one local user; there is no OrbStack-side fix (the audit trail carries no client address by design,
  so check the controller's access log, whose first field is that peer). A real cluster keeps the browser's address when
  its load balancer preserves it.
- A real host needs three edits in step: the host in `ingress.yaml` (twice), a certificate Secret named under
  `tls: secretName` whose SAN has that host, and `MAIL_APP_URL` in `app-deployment.yaml` when mail is on. CORS
  stays empty (single origin).
- `kubectl -n hammurabi port-forward svc/app 8090` bypasses the Ingress for debugging: production mode answers
  plain HTTP with its `301` to https there. For throwaway plain-HTTP testing, edit `k8s/app-deployment.yaml`
  yourself — `apply-local.sh` only substitutes the image tag — setting `KTOR_DEVELOPMENT` to `"true"` (and
  `HTTP_BEHIND_PROXY` to `"false"`), and never commit or apply that in a shared or production
  cluster. Development mode is a different posture, not just "HTTP allowed": it also tolerates
  the burned demo credentials, exposes `/openapi` and the Swagger UI, and lifts the login per-IP
  bucket from 10/min to 1000/min when it is left blank.

## Local development

Run each long-lived process in a separate terminal from the repository root:

```bash
docker compose up postgres mailpit   # database on :5440 and local mail on :8031
./gradlew :server:run                # API on :8090
(cd web && npm install --legacy-peer-deps && npm run dev)    # SPA on :5181
```

The local JDK and Node runtime are pinned in `mise.toml` (Temurin 21 and Node 24 LTS). Run
`mise install` and use `mise exec -- <command>` or activate mise in your shell. If `./gradlew`
resolves the wrong JDK (a system JRE ahead of the mise shim on `PATH`; Gradle does not download a JDK 21, so `Cannot find a Java installation ... languageVersion=21` means this), point it explicitly:
`JAVA_HOME=$(mise where java) ./gradlew build`. If server tests need a Docker daemon and you use
OrbStack without `/var/run/docker.sock`, export `DOCKER_HOST=unix://$HOME/.orbstack/run/docker.sock`
first. See [dependency maintenance](.claude/docs/dependencies.md) for compatibility pins,
automated updates, and runtime verification. The gates, timed the way CI runs them: `scripts/gates.sh [server|web|e2e|all]`.

## Connecting to Okta

Hammurabi can offer **Sign in with Okta** beside the password form. It is off by default (`SSO_ENABLED=false`): the login page shows
no button and the three sign-in routes answer `404`. When it is on, an **existing** account that an ADMIN has linked to an Okta
identity signs in through Okta and gets the ordinary Hammurabi session (which ends a fixed number of hours after the sign-in, 12 by
default: `SSO_SESSION_MAX_HOURS`); roles, language and every guard stay in Hammurabi, and the
password keeps working (it is the break-glass if Okta is down). Nothing creates an account from Okta (no just-in-time provisioning).

This was built and tested against an in-repo **stub identity provider** (`e2e/stub-idp`, the isolated stack in
[`e2e/README.md`](e2e/README.md) "Okta sign-in journey"), not against a live Okta tenant: before relying on it, check step 1's claims
against your own tenant and sign in once with a throwaway account.

**1. Create the Okta application.** In the Okta admin console: Applications → Applications → Create App Integration → **OIDC - OpenID
Connect** → **Web Application**. Then:

- Grant type: **Authorization Code** (Hammurabi always sends PKCE, S256; turn on **Require PKCE** if your tenant offers it).
- Client authentication: **client secret** (Hammurabi sends it to the token endpoint as `client_secret_basic`).
- Sign-in redirect URI: `https://<your-hammurabi-host>/api/v1/login/sso/callback`, exactly that path. It is `SSO_REDIRECT_URI`, which
  defaults to `MAIL_APP_URL` plus that path, so with `MAIL_APP_URL` set to your public origin you need not set it.
- No sign-out redirect URI is needed: signing out of Hammurabi is local only and never calls Okta.
- Assign the users or groups who may sign in (Assignments tab). An unassigned person is refused by Okta before Hammurabi sees them.
- Copy the client ID and the client secret from the General tab.
- Hammurabi asks for the scopes `openid email` (fixed, not configurable). **The ID token must carry `email` and `email_verified`
  (`true`)**: a sign-in is matched on the account's linked subject AND a verified email equal to the account's email. The default
  custom authorization server (`https://<org>.okta.com/oauth2/default`) does this for the `email` scope; **confirm it for your own
  authorization server** (decode a test ID token, or use Okta's token preview) before you roll this out. Hammurabi also sends `max_age`
  (the session limit in seconds) and requires the ID token to carry **`auth_time`** no older than that: **the provider must honour `max_age`
  and put `auth_time` in the ID token** (Okta does for the authorization code flow). A provider that omits it fails every sign-in.

**2. Find the issuer.** `https://<org>.okta.com/oauth2/default` for the default custom authorization server, or
`https://<org>.okta.com` for the org authorization server (use your custom domain if you have one and Okta reports it). Tenants on `oktapreview.com` and `okta-emea.com` work the same way. Open
`<issuer>/.well-known/openid-configuration` and copy its `issuer` value **exactly**: Hammurabi compares it byte for byte (no trailing-slash
folding) with the discovery document and the ID token's `iss`. Every endpoint the discovery document names must sit on the issuer's own
origin, which holds for Okta — check this in your tenant's discovery document (`<issuer>/.well-known/openid-configuration`).

**3. Configure Hammurabi.** Set `SSO_ENABLED=true`, `SSO_ISSUER`, `SSO_CLIENT_ID` and `SSO_CLIENT_SECRET` (and `SSO_REDIRECT_URI` unless
`MAIL_APP_URL` is your public origin); the full list is in the table below. Keep the client secret in a secret store, never in git:
`docker-compose.yaml` passes it through from your shell or an `.env` file, and `k8s/app-deployment.yaml` reads it from the
`hammurabi-secrets` Secret (`SSO_CLIENT_SECRET`, optional; the other values are plain `value:` entries there). With the sign-in on and a
value missing or malformed, **startup is refused** and the log names the setting (never its value). In production the issuer and the
redirect URI must be `https`, and the issuer's host must be a public DNS name that resolves to public addresses (an address literal,
a private address and an internal CA are refused; see `BACKLOG.md`). Production egress needs 443 to the issuer's origin, which
`k8s/network-policies.yaml` already allows for public addresses. The issuer must be on the default https port (443), or the network policy needs an egress rule for its port.

**4. Check it.** `curl -s https://<your-hammurabi-host>/api/v1/login/options` answers `{"sso":{"label":"Okta"}}` when the sign-in is on and
`{"sso":null}` when it is off.

**5. Link each person.** An ADMIN opens **Users → the person → Edit** and, in the *Single sign-on* panel, enters the person's Okta
**subject** (the `sub` claim of their ID token; for Okta it is the user's ID, `00u…`, shown in the user's profile in the Okta admin
console; confirm it against a token, it is case-sensitive). There is no approve-on-first-sign-in step: an unlinked person is refused.

- **Who can be linked.** Regular (`USER`) accounts without email MFA only. An **ADMIN** or an **email-MFA** account cannot be linked
  (the assignment answers `409`) and keeps using its password; an identity stored before an account was promoted or got MFA is kept and shown as
  **Inactive**, with the reason, in the *Single sign-on* panel; it works again, without a new assignment, when the account is eligible again
  (remove it if that should not happen).
- **What signs the person out.** Linking, unlinking, an email change, a role change and switching email MFA on for a linked account end every session the person
  has (password sessions too). A sign-in through Okta needs the account's saved email to equal Okta's verified one, so change the email
  in both places together.
- **An identity is unique per active account.** Deleting an account frees its Okta subject for another account.
- **Password sign-in always stays**, for every account. Lockout is neither consulted nor counted by an Okta sign-in.
- **Sign-out is local only.** It ends the Hammurabi session; the person's Okta browser session stays open (provider sign-out is in
  `BACKLOG.md`).
- **An Okta session has an absolute limit.** It ends `SSO_SESSION_MAX_HOURS` (12 by default, 1 to 720) after the person signed in, however
  much they use Hammurabi, and they then sign in with Okta again (text typed into an open form and not saved is lost). Five minutes before the end Hammurabi shows a notice with the end time on every page (it cannot extend the session), and the sign-in page that follows says the limit was reached. A password session is
  unaffected. Removing someone in Okta therefore ends their Hammurabi session within that limit, not at once: to end it now, unlink them (or
  delete the account) in Hammurabi, which does. Removing a person in Okta does **not** remove their Hammurabi password: delete the account when
  someone leaves. Sessions that Okta started before the upgrade to 1.9.4 keep the old behaviour (they slide for as long as they are used) until they end; to end them at once, change `JWT_SECRET`
  (this signs everyone out). Switching `SSO_ENABLED` off does not end a session early. Rolling back to 1.9.3 stops enforcing the limit, and one refresh on
  1.9.3 leaves that session uncapped even after you upgrade again: change `JWT_SECRET`, or unlink and re-assign the person's identity, to cap it. The limit
  makes the person authenticate again: Hammurabi asks Okta for an authentication no older than the limit (`max_age`) and refuses an ID token whose
  `auth_time` is older, so a live Okta browser session older than the limit asks for the credentials again (Okta's own policies still apply).
  **After upgrading to 1.9.5, try one Okta sign-in:** if it fails and the audit log shows `login.sso_failure` with `reason=auth_time_missing`, your provider
  does not put `auth_time` in the ID token; `auth_time_too_old` means it ignored `max_age`. Until that is fixed, people sign in with their password.
- **Turning it off.** Set `SSO_ENABLED=false` and restart: the button and the routes go away, and a linked account keeps its password.
  An identity can still be removed while it is off. Existing sessions run to their normal expiry unless the identity is removed.
- **Behind a reverse proxy,** the callback URL carries the provider's one-time `code` and `state` in its query string: keep them out of
  the proxy's access-log format. The app's own traces and logs never hold them.

The design, the checks of every step and the audit events are in `.claude/docs/security.md` "SSO login (OIDC)".

## Configuration (environment variables)

`server/src/main/resources/application.yaml` is the authoritative reference — every setting there
is a `$VAR:default` pair, and the table below lists them (defaults as shipped; the
Docker image additionally sets `KTOR_DEVELOPMENT=false`, `MAIL_TRANSPORT=disabled` and
`WEB_STATIC_DIR=/app/web`). Production mode refuses the burned demo keys and the `log` mail
transport at startup (`.claude/docs/security.md`).

JVM options are not in the table: the image bakes its heap/GC flags (`server/build.gradle.kts`), so size a deployment with
`JAVA_OPTS` (the baked heap is `-Xmx256m`, and off-heap buffers are capped at `-XX:MaxDirectMemorySize=48m`: raise the memory limit with either). Leave `SERVER_OPTS` unset — the image uses it to switch on its
class-data-sharing (AppCDS) archive, and setting it drops the archive. Build-time identity for the telemetry panel: the image build args `HAMMURABI_BUILD_VERSION` and `HAMMURABI_BUILD_COMMIT`.

| Variable | Default | Purpose |
|---|---|---|
| `KTOR_DEVELOPMENT` | `true` | Development mode (`true`) vs production mode — HSTS/HTTPS redirect and the fail-closed startup checks. The image ships `false`. |
| `KTOR_STARTUP_TIMEOUT_MILLIS` | `140000` | How long Ktor waits for every module (Flyway included) to start. A database whose migrations outrun it cannot boot: raise it together with the k8s startupProbe's `failureThreshold` (`k8s/app-deployment.yaml`), never one alone. |
| `LOGIN_LOCKOUT_THRESHOLD` | `5` | Consecutive failures per account before `/login` answers 429. |
| `LOGIN_LOCKOUT_DURATION_SECONDS` | `900` | How long a locked account stays locked. |
| `LOGIN_LOCKOUT_MFA_MAX_DURATION_SECONDS` | `86400` | Ceiling of the progressive lock: a lock tripped by wrong emailed codes doubles per consecutive such lock (15 min, 30, 60, ...) up to this; wrong passwords keep the flat duration. |
| `LOGIN_LOCKOUT_MFA_DECAY_SECONDS` | `86400` | How long after the last escalated lock ends its level is forgotten, and the period of the per-account wrong-code counter (a fixed window from its first failure: threshold wrong codes inside it trip an escalated lock even when paced). A successful sign-in or a confirmed reset forgets both at once. |
| `LOGIN_LOCKOUT_MAX_TRACKED` | `10000` | Maximum in-memory login identities; new identities receive 429 at capacity while active counters and locks remain. |
| `LOGIN_RATE_LIMIT_PER_MINUTE` | *(blank)* | Per-IP login bucket; blank follows the mode (10 prod / 1000 dev). |
| `REFRESH_RATE_LIMIT_PER_MINUTE` | *(blank)* | Per-IP refresh bucket (blank = 30). |
| `READY_RATE_LIMIT_PER_MINUTE` | *(blank)* | Per-IP bucket on `GET /api/v1/ready` (blank = 60; the kubelet probes 12/min). |
| `PASSWORD_RESET_RATE_LIMIT_PER_MINUTE` | *(blank)* | Per-IP reset bucket; blank follows the mode (5 prod / 100 dev). |
| `REFRESH_REPLAY_GRACE_SECONDS` | `60` | How long a rotated refresh token may be replayed (a lost `/refresh` response, two racing tabs) before the replay is a 401; `0` = strict one-time use. In-memory, per instance (`.claude/docs/security.md` "Token storage"). |
| `PASSWORD_RESET_MIN_INTERVAL_SECONDS` | `60` | One reset request per submitted email per interval. |
| `PASSWORD_RESET_MAX_TRACKED` | `10000` | Maximum in-memory reset cooldowns; new identities receive 429 at capacity. |
| `PASSWORD_RESET_TOKEN_TTL_SECONDS` | `900` | Lifetime of the emailed single-use reset link, 1–3600 seconds. |
| `MFA_CODE_TTL_SECONDS` | `300` | Lifetime of an emailed MFA code. |
| `MFA_MAX_ATTEMPTS` | `5` | Wrong-code attempts before a challenge dies. |
| `MFA_MAX_TRACKED` | `10000` | Maximum pending email-MFA challenges; new issuance receives 429 at capacity. |
| `DATA_ENCRYPTION_KEY` | *(dev key, burned)* | AES-256-GCM key (64 hex) for stored credentials (none stored yet; reserved for the first stored credential) — the dev default is burned, production refuses it. Back it up apart from the database. |
| `DATA_ENCRYPTION_KEY_PREVIOUS` | *(blank)* | Decrypt-only fallback during a key rotation (boot once, then remove). |
| `SECURITY_CSRF_ENABLED` | `false` | CSRF plugin gate — off (bearer JWT, no cookies). A strict boolean (blank = `false`). |
| `JWT_SECRET` | `secret` | HMAC key for the access/refresh pair — production requires a private 64-hex key (`openssl rand -hex 32`); the placeholders and compose demo key are burned. |
| `JWT_ISSUER` | `http://0.0.0.0:8090/` | The `iss` claim the verifier requires. |
| `JWT_AUDIENCE` | `hammurabi-api` | The `aud` claim the verifier requires. |
| `JWT_REALM` | `hammurabi-api` | The `WWW-Authenticate` realm. |
| `JWT_ACCESS_EXPIRES_IN_SECONDS` | `900` | Access-token lifetime (the API bearer). |
| `JWT_REFRESH_EXPIRES_IN_SECONDS` | `3600` | Refresh-token lifetime — the idle-session window. |
| `ADMIN_INITIAL_PASSWORD` | *(blank)* | Rotates the V3 seed admin's `changeme` at startup while it still carries the seed hash; production rejects known placeholders and passwords outside the ordinary account limits. |
| `HTTP_BEHIND_PROXY` | `false` | Honour `X-Forwarded-*` from a TLS-terminating proxy (rate-limit keys, HTTPS redirect). A strict boolean (blank = `false`): a typo such as `True` or `yes` now refuses startup instead of reading as `false`. |
| `HTTP_PROXY_HOPS` | `1` | Trusted proxies in front of the app when `HTTP_BEHIND_PROXY=true`; `X-Forwarded-For` is trusted from the END of the list (1 = the last proxy's value). |
| `CORS_ALLOWED_HOSTS` | *(blank)* | Comma-separated cross-origin hosts (no scheme); blank = CORS not installed. Production admits `https` origins of these hosts only; development also `http`. A `*.example.com` entry admits that domain's subdomains; a bare `*` refuses startup. |
| `HTTP_EXPOSE_OPENAPI` | *(blank)* | Serve Swagger UI + the spec at `/openapi`; blank follows the mode. Otherwise a strict boolean (`true`/`false`; anything else refuses startup). |
| `METRICS_REPORT_INTERVAL_SECONDS` | `300` | How often the Dropwizard metrics registry is dumped to the `metrics` logger: `0` = off, otherwise 30..3600 seconds (`.claude/docs/observability.md`). |
| `TELEMETRY_ENABLED` | `true` | The per-process telemetry sampler (JVM, container memory and connection-pool figures into the `ops` schema, 7 days raw and 90 days hourly): `false` starts none (`.claude/docs/observability.md` "Telemetry"). |
| `TELEMETRY_SAMPLE_INTERVAL_SECONDS` | `300` | How often a process samples itself, 60..1800 and a divisor of 3600. |
| `TELEMETRY_STORAGE_INTERVAL_SECONDS` | `3600` | How often database/schema sizes are measured, 900..86400. |
| `ADRS_EXPIRY_ENABLED` | `true` | The ADR expiry sweep: moves every `ACTIVE` ADR whose expiry date is before today (UTC) to `EXPIRED` (`.claude/docs/adr-model.md` "Expiry"); `false` starts no loop. |
| `ADRS_EXPIRY_INTERVAL_SECONDS` | `3600` | How often the sweep runs, 1..86400 (validated on every boot). |
| `ADRS_WAIVERS_REMINDER_DAYS` | `7` | A waiver in force whose last exempt day is this many days away or fewer tells its requester once per waiver and day (an extension re-arms it); `0` = off, 0..365, validated on every boot. Runs in the notification sweep and only with the Toadie integration on (`.claude/docs/adr-model.md` "Notifications"). |
| `ADRS_EXPORT_MAX_ADRS` | `500` | The most ADRs one bulk export (`GET /api/v1/adrs/export`) holds; over it the export answers `400` before the first byte (`.claude/docs/adr-model.md` "Export"). |
| `ADRS_EXPORT_MAX_CONCURRENT` | `2` | The most exports one process streams at once (one user holds at most one of them); past it the export answers a typed `429`. |
| `ADRS_EXPORT_DEADLINE_SECONDS` | `300` | How long one bulk export may stream (1..3600); past it the stream is cut (the download fails, the slot is freed) and `export.timeout` is audited. |
| `NOTIFICATIONS_RETENTION_DAYS` | `90` | How long a notice is kept before the sweep deletes it, 1..3650. |
| `NOTIFICATIONS_SWEEP_INTERVAL_SECONDS` | `60` | How often the notification sweep wakes (reminders, the digest, the purge), 10..3600. |
| `NOTIFICATIONS_SWEEP_ENABLED` | `true` | `false` starts no notification sweep (the test harness); the keys are validated either way. |
| `NOTIFICATIONS_EMAIL_DELAY_SECONDS` | `300` | A notice still unseen after this many seconds is mailed in the digest, 0..86400 (0 = at the next tick); with `MAIL_TRANSPORT=disabled` no digest is sent and the bell is unaffected. |
| `NOTIFICATIONS_EMAIL_MIN_INTERVAL_SECONDS` | `900` | At most one digest email per person per this many seconds, per process, 0..86400 (0 = no spacing). |
| `NOTIFICATIONS_EMAIL_MAX_PER_RUN` | `100` | The most digest emails one sweep tick sends (the mailer is shared with MFA codes and password resets), 1..1000. |
| `NOTIFICATIONS_EMAIL_MAX_NOTICES_PER_ACTOR_PER_DAY` | `200` | The most notices one account's ADR writes make eligible for the email digest in a UTC day, 1..10000 (every notice counts; the expiry sweep's and the reminders' are charged to the ADR's Approver); over it the bell notice is still made and only its email is withheld for good (one audit line per write that withholds). |
| `CONFORMANCE_REPORT_INTERVAL_SECONDS` | `604800` | The weekly conformance report (needs `TOADIE_ENABLED`): the length of a report period, counted from a Monday 00:00 UTC (a calendar week by default), `0` off, otherwise 60..2592000 (validated on every boot). An `ACTIVE` ADR whose rule Toadie holds is read once per period, ten ADRs a sweep tick at most, and its Driver and Approver are told when it has non-compliant or overdue records; nothing is sent when there are none, and nothing at all while Toadie does not answer. |
| `SEARCH_TIMEOUT_SECONDS` | `5` | The deadline of one full-text search request, 1..30; past it the search answers the typed `429` `search-timeout` (`.claude/docs/security.md` "Search"). |
| `SEARCH_MAX_CONCURRENT` | `4` | The most full-text searches one process runs at once, 1..16 (production boot refuses a value that reaches the pool size); past it the typed `429` `search-busy`. |
| `WEB_STATIC_DIR` | *(blank)* | Directory of the built SPA to serve; blank in local dev (Vite serves it). The image sets `/app/web`. |
| `MAIL_TRANSPORT` | `log` | `log` (dev only — production refuses it), `smtp`, or `disabled` (email features answer 503; the image default). |
| `SMTP_HOST` | *(blank)* | SMTP server (required for `smtp`). |
| `SMTP_PORT` | `587` | SMTP port. |
| `SMTP_USER` | *(blank)* | SMTP user (optional). |
| `SMTP_PASSWORD` | *(blank)* | SMTP password (optional). |
| `SMTP_STARTTLS` | `true` | STARTTLS on the SMTP connection (port 587). A strict boolean: anything but `true`/`false` refuses startup. Production refuses `smtp` with this and `SMTP_SSL` both `false` (a plaintext session would carry MFA codes and reset links); development, and the compose demo's Mailpit, still allow it. The certificate's name is always checked against `SMTP_HOST` when TLS is on. |
| `SMTP_SSL` | `false` | Implicit TLS from the first byte (port 465; a warning at startup if paired with 587 or 25); wins over `SMTP_STARTTLS` when both are `true`. A strict boolean. |
| `MAIL_FROM` | `hammurabi@localhost` | Sender address of every outbound email. |
| `MAIL_APP_URL` | *(blank)* | The deployment's public **origin** (`https://host[:port]` in production — `http` only in development; no path, query or credentials) — the self-service password reset emails a link built from it. A malformed value refuses startup; blank = the reset answers 503. |
| `TOADIE_ENABLED` | `false` | The Toadie conformance integration (`toadie/`; 1.4.0): off keeps every Toadie call answering unavailable and sends nothing. When `true`, `TOADIE_BASE_URL` and `TOADIE_API_KEY` are required and `MAIL_APP_URL` must be set, or startup is refused. |
| `TOADIE_BASE_URL` | *(blank)* | Toadie's **origin** (`https://host[:port]` named by a DNS name in production; `http` and an address literal only in development, where that one host may resolve to loopback or a private address, e.g. `http://toadie-app:8081` on Toadie's compose network; link-local, the cloud metadata addresses and the rest of `0.0.0.0/8` stay refused). A Toadie running as its own compose stack: start this stack with the override `docker-compose.real-toadie.yaml`, which joins Toadie's network and sets this URL. `http://host.docker.internal:<port>` works on Docker Desktop but not on OrbStack, where that name resolves to `0.250.250.254`, inside the refused `0.0.0.0/8`. The only host the server's own code ever calls (SMTP, and an OTLP exporter an operator turns on, aside). A malformed value refuses startup. A Toadie with an internal-CA certificate needs a JVM truststore through `JAVA_OPTS` (`-Djavax.net.ssl.trustStore=…`) until `TOADIE_CA_BUNDLE` exists (`BACKLOG.md`). |
| `TOADIE_BROWSER_URL` | *(blank)* | OPTIONAL and **link-only**: the origin a user's *browser* reaches Toadie's web app at (`https://host[:port]`; `http` only in development), which may differ from `TOADIE_BASE_URL` (often an internal name). Set, the Conformance panel links the rule and each asset into Toadie; no links into Toadie unless it is set. The server never connects to it and never takes a link from Toadie. A malformed value refuses startup. |
| `TOADIE_EVIDENCE_HOSTS` | *(blank)* | OPTIONAL: comma-separated hosts whose evidence addresses are drawn as **links** (an exact DNS name, `ci.example.com`, or `*.` and a DNS name, `*.example.com`: any subdomain, not the apex; at most 50; a malformed entry refuses startup). Any Toadie user or runner can plant an evidence address, so no evidence link is drawn unless its host is listed here; the host of any acceptable address (https, `http` in development only, ASCII, no credentials, a DNS name) is shown as plain text. |
| `TOADIE_API_KEY` | *(blank)* | Hammurabi's Toadie integration key (scope `rules`). A **secret**: never logged, printed or returned; the Kubernetes manifest reads it from `hammurabi-secrets` (`TOADIE_API_KEY`, optional). |
| `TOADIE_ALLOWED_CIDRS` | *(blank)* | Comma-separated private ranges (`10.20.0.0/16`, at most /8) that Toadie's host may resolve to; needed only when Toadie sits on a private address. Never allowed, whatever it says: loopback, link-local (`169.254.169.254`), the metadata addresses `100.100.100.200`, `168.63.129.16` and `fd00:ec2::254`, any-local, multicast, `240.0.0.0/4` and the other reserved or translation ranges. |
| `TOADIE_RESYNC_INTERVAL_SECONDS` | `21600` | How often every rule is pushed to Toadie again, 300..604800 (validated on every boot). |
| `TOADIE_OUTBOX_ENABLED` / `TOADIE_OUTBOX_INTERVAL_SECONDS` | `true` / `15` | The delivery loop's switch and its tick, 15..3600 seconds (validated on every boot). Development mode (`KTOR_DEVELOPMENT=true`, the compose demo) alone accepts 1..3600, which only the e2e stack uses (`e2e/fake-toadie/e2e.env`); production refuses anything below 15 at startup, because the floor protects Toadie. |
| `SSO_ENABLED` | `false` | The optional Okta sign-in (`auth/sso/`; 1.9.0; see "Connecting to Okta"): a strict boolean (anything but `true`/`false` refuses startup). Off, the login page shows no button, the three `/api/v1/login/sso/*` routes answer `404` and nothing else below is read except `SSO_RATE_LIMIT_PER_MINUTE`, which is still validated on every boot. |
| `SSO_ISSUER` | *(blank)* | Required when enabled. The provider's issuer, used **exactly** as written: an absolute URL of at most 512 characters, without credentials, query or fragment, equal to the `issuer` of `<issuer>/.well-known/openid-configuration` (no trailing-slash folding). `https`; production also needs a public DNS name (an address literal, a private or loopback address and an internal CA are refused); development takes `http` and a loopback or private literal, never link-local or a metadata address. Every endpoint the provider names must be on this origin. |
| `SSO_CLIENT_ID` | *(blank)* | Required when enabled: the Okta application's client ID (at most 512 characters). |
| `SSO_CLIENT_SECRET` | *(blank)* | Required when enabled: the application's client secret (at most 4096 characters), sent as `client_secret_basic`. A **secret**: never logged, printed or returned; the Kubernetes manifest reads it from `hammurabi-secrets` (`SSO_CLIENT_SECRET`, optional). |
| `SSO_REDIRECT_URI` | *(blank)* | The sign-in redirect URI registered in Okta; it must end in exactly `/api/v1/login/sso/callback` (`https` in production). Blank defaults to `MAIL_APP_URL` plus that path; with both blank, startup is refused when the sign-in is on. |
| `SSO_LABEL` | *(blank = `Okta`)* | The provider name on the button ("Sign in with ..."), at most 50 characters. |
| `SSO_RATE_LIMIT_PER_MINUTE` | *(blank)* | Per-IP bucket on the sign-in routes (start, callback, exchange); blank follows the mode (120 prod / 300 dev); one browser sign-in is three requests. Validated on every boot, but no route rides it while the sign-in is off. |
| `SSO_TOKEN_CALLS_PER_SOURCE_PER_MINUTE` | `6` | Calls to Okta's token endpoint one source address may cause in a rolling minute (1..100000; a person's sign-in is one call). Checked first; over it the sign-in is refused with nothing sent. |
| `SSO_TOKEN_CALLS_PER_MINUTE` | `300` | The process-wide budget of token-endpoint calls in a rolling minute (1..100000); it only caps a distributed flood. |
| `SSO_SESSION_MAX_HOURS` | `12` | The absolute lifetime in hours (1..720) of a session an Okta sign-in started (1.9.4): it ends that long after the sign-in, however active the person is. The same number of seconds is sent to the provider as `max_age`, and the ID token's `auth_time` must be no older (1.9.5). Checked at every boot, enabled or not; a blank or out-of-range value refuses startup. Password sessions are unaffected. |
| `POSTGRES_JDBC_URL` | `jdbc:postgresql://localhost:5440/hammurabi` | Flyway's JDBC URL. |
| `POSTGRES_R2DBC_URL` | `r2dbc:postgresql://localhost:5440/hammurabi` | The runtime R2DBC URL. |
| `POSTGRES_USER` | `hammurabi` | Database user. |
| `POSTGRES_PASSWORD` | `hammurabi` | Database password. Production mode (`KTOR_DEVELOPMENT=false`) **refuses to start** on this default, on a blank value and on the k8s `CHANGE-ME` placeholder: set a private one on the database and the app (`openssl rand -hex 16`). The compose demo runs in development mode and keeps `hammurabi`. |
| `POSTGRES_CONNECT_RETRIES` | `10` | How many times Flyway retries its boot connection (doubling waits capped at 8 s, ~63 s at 10) so a cold start waits for Postgres instead of crash-looping; `0` fails fast (0..15 — 15 is ~2 min, inside the k8s startup-probe budget). |
| `POSTGRES_POOL_MAX_SIZE` | `20` | Ceiling on concurrent pooled R2DBC connections for this instance (1..1000). |
| `POSTGRES_POOL_INITIAL_SIZE` | `2` | Connections the pool fills up to on its first acquire (0..maxSize). |
| `POSTGRES_POOL_MAX_ACQUIRE_SECONDS` | `10` | How long a caller waits for a free pooled connection before failing (1..600). |
| `POSTGRES_POOL_MAX_IDLE_SECONDS` | `600` | How long an idle pooled connection may sit before recycling (1..86400). |
| `POSTGRES_POOL_IDLE_IN_TRANSACTION_TIMEOUT_SECONDS` | `300` | PostgreSQL's `idle_in_transaction_session_timeout` on every pooled connection: a session left idle inside an open transaction is ended and its locks released (0 = off, else up to 86400; `.claude/docs/persistence.md` "Connection pool"). |

## Useful Gradle tasks

| Task | What it does |
| ---- | ------------ |
| `./gradlew build` | Compiles everything and runs every gate: detekt, tests (Testcontainers), Kover verify, dependency alignment |
| `./gradlew :server:run` | Runs the API against the compose Postgres |
| `./gradlew :server:test` | Server test suite (needs a Docker daemon for Testcontainers) |
| `./gradlew detekt` | Static analysis only |
| `./gradlew :server:checkDependencyAlignment` | One version per aligned dependency family on the runtime classpath |
| `./gradlew :server:installDist` | Builds the runnable distribution (used by the Docker image; never `buildFatJar`) |

Frontend: `cd web && npm run build | lint | test | test:coverage | knip | gen:api`.
E2E: `cd e2e && npm ci && npx playwright install chromium && npm test`.

## License

MIT — see [LICENSE](LICENSE).
