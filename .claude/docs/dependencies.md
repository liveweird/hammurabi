# Dependency maintenance

Dependency declarations, lockfiles and `gradle/verification-metadata.xml` are the source of truth.
Keep Gradle and the two npm workspaces (`web/`, `e2e/`) independent; do not upgrade to the newest
major merely because it is available. `.claude/docs/dependency-reproducibility.md` describes the
Gradle lock/checksum mechanism itself (what is covered, the hard empty-`GRADLE_USER_HOME` rule for
regenerating verification metadata, and how to review a regenerated file) — this doc stays focused
on the maintenance workflow: grouping, compatibility pins, and acceptance checks.

## Update automation

`.github/dependabot.yml` checks Gradle, each npm workspace, GitHub Actions, Dockerfiles,
Kubernetes image references, and Compose weekly. Ordinary minor/patch updates are grouped by
workspace. Vitest and its coverage plugins form a separate group so their exact-version peers move
together. The Gradle bulk group excludes Exposed and the Netty/Reactor/OpenTelemetry families:
their pins need individual compatibility review before integration. Exclusion from a group does
not ignore an update or exempt it from review.

Dependabot vulnerability alerts and security update PRs are separate GitHub repository settings
from the version-update configuration, and are **off** on `liveweird/hammurabi` (the `vulnerability-alerts` endpoint answers 404, checked 2026-11-21, checkup C-GATE-5); Flow's were disabled too when last checked (2026-10-06).
Check with `gh api repos/liveweird/hammurabi --jq .security_and_analysis` and the `vulnerability-alerts` endpoint; enabling them is the owner's call.
Once on, security updates still need the normal checks; never auto-merge a breaking migration to
clear an alert.

Dependabot does not cover every declaration here. At each monthly maintenance pass, inspect the
exact JDK pin in `mise.toml`, Ktor's imported catalog in `settings.gradle.kts`, and the runtime
versions actually used by cached images and local tools. Compare official release metadata, not
just open PRs. The CI toolchain pins (`.nvmrc`, the `java-version` in `ci.yml`, the wrapper checksum,
the kubeconform version/sha) are in that same manual list — see "CI toolchain pins and scans".

**The PostgreSQL image is pinned in THREE places that must move together:** `docker-compose.yaml`,
`k8s/postgres-deployment.yaml` and `PostgresTestSupport.IMAGE`
(`server/src/test/kotlin/PostgresTestSupport.kt`). Dependabot only sees the first two, and as
separate PRs (the `docker-compose` and `docker` ecosystems cannot share a group; the `postgres`
group in `dependabot.yml` merges the `/` and `/k8s` `docker` directories at most). So a Postgres
tag/digest bump lands in ONE hand-assembled PR touching all three literals — close or redo
Dependabot's split PRs into it, re-deriving the digest per the provenance rule below. The
Testcontainers literal is no longer a monthly manual inspection item: `PostgresImagePinTest`
asserts it equals the compose and k8s `image:` values, so a partial bump fails the build.

## Compatibility boundaries

- Keep TypeScript on the supported shared major across web and E2E. TypeScript 7 needs a
  coordinated migration: the current ESLint tooling requires TypeScript below 6.1, and
  `openapi-typescript` uses the compiler API and declares TypeScript 5. The existing web
  `--legacy-peer-deps` exception permits TypeScript 6; it is not permission to bypass arbitrary
  peer conflicts. In particular, all Mantine packages must use the same release.
- Match `@types/node` to the Node runtime major. Keep production on an LTS line; newer types can
  expose APIs missing at runtime even if the build passes.
- Upgrade React/React DOM and their type packages together. Upgrade Vitest and
  `@vitest/coverage-v8` together and validate coverage without lowering floors.
- Read the current rationale in `gradle/libs.versions.toml` before moving Exposed,
  Netty/Reactor Netty, or OpenTelemetry. Inspect published BOMs/POMs as well as release notes.
  `:server:checkDependencyAlignment` must pass, but alignment alone does not prove compatibility.

## Runtime and image verification

Keep PostgreSQL on the same tested major/minor across Compose, Kubernetes and Testcontainers.
External images use exact release tags and reviewed multi-platform digests where available;
refresh both together. The tag describes the intended version, while the digest selects bytes. A
local rebuild without an updated base digest does not pick up security fixes. Verify
`java -version`, `node --version`, and `postgres --version` inside the selected images when
changing runtime pins. A `mise` version identifier may differ from the Java version it installs;
record the actual binary version when verifying a JDK patch.

Use the build-specific local Kubernetes image workflow in `.claude/skills/run-stack/SKILL.md`. Do
not redeploy a mutable `latest` tag and assume every node has the same image. Never remove
development database volumes as part of an update.

## Acceptance checks

Refresh each changed workspace from its committed lockfile. For Gradle changes, regenerate the
project and buildscript locks with the command below and review their diff. Run each changed
workspace's documented lint, dead-code, type, test/coverage and build gates; regenerate frontend
API types and confirm there is no unexplained schema drift. Run `npm audit` in both workspaces and
distinguish runtime advisories from development-only exposure. For Gradle changes, run the
complete build and alignment gate on the pinned JDK; database changes need a fresh Testcontainers
database and the complete server suite, including concurrency cases.

Build the application image, verify health, and run the full Playwright journeys after
cross-stack updates. Existing Dependabot PR checks are evidence for their recorded commit only;
refresh against current main before merging. A version check or npm audit is not a comprehensive
JVM/container vulnerability scan.

Regenerate the Gradle project/buildscript/plugin lockfiles with:

```
./gradlew :buildEnvironment :core:buildEnvironment :server:buildEnvironment \
  :dependencies :core:dependencies :server:dependencies --write-locks
```

then review the diff; do not hand-edit generated locks (`--write-locks` keeps the entries of a configuration that no longer exists, so after removing one delete that lockfile and regenerate it). `.github/workflows/ci.yml`'s
`gradle-vulnerability-scan` job scans all seven Gradle lockfiles (root/settings/core/server,
project + buildscript) with Trivy and fails on a HIGH or CRITICAL advisory (it only reads the committed files: no JDK, no Gradle run); the Docker build
copies the locks before resolving server dependencies.

A dependency or plugin change also needs `gradle/verification-metadata.xml` regenerated in the
same commit — Gradle's separate SHA-256 checksum gate on every resolved artifact. This step has a
hard rule: it **must** run from an empty `GRADLE_USER_HOME` (a warm one silently omits checksums
for anything already cached), so it is a separate command from the plain `--write-locks` one above,
not an extra flag tacked onto it:

```
export JAVA_HOME=$(mise where java)
export DOCKER_HOST=unix://$HOME/.orbstack/run/docker.sock
GRADLE_USER_HOME=$(mktemp -d) ./gradlew --write-verification-metadata sha256 \
  :buildEnvironment :core:buildEnvironment :server:buildEnvironment \
  :dependencies :core:dependencies :server:dependencies \
  build :server:installDist
```

Then validate from a second, also-empty `GRADLE_USER_HOME` with
`./gradlew --dependency-verification strict build` before committing. See
`.claude/docs/dependency-reproducibility.md` for what this covers, why the task list must resolve
every configuration CI and the Docker build resolve, and how to review the generated checksums.
`.github/workflows/ci.yml`'s `server` job checks `gradle/verification-metadata.xml` is present,
runs `--dependency-verification strict`, and diffs it (with the lockfiles) after the build; the
Docker build's `server` stage copies the whole `gradle/` directory, so it picks up the file
automatically once it exists.

## CI toolchain pins and scans

`.github/workflows/ci.yml` and `e2e.yml` run on the toolchain the repo was verified on, and scan what
ships. Dependabot covers none of the pins in the first three rows — bump them by hand, together.

| Pin / gate | Where | Bump rule |
|---|---|---|
| JDK `21.0.13` (`actions/setup-java` `java-version`, the `server` job) | `ci.yml` | the exact patch of `mise.toml`'s `java` (`temurin-21.0.13.1+2.0.LTS`) and the Dockerfile's `eclipse-temurin:21.0.13.1_2-jdk-noble` / `-jre-noble` tags — one PR moves all three. Use the exact respin identifier listed by `mise ls-remote java`; `setup-java` resolves the patch to its newest respin, so `ci.yml` names the patch only, while the Dockerfile tag names the respin. `node scripts/check-toolchain-pins.mjs` (an `e2e-static` step) fails the build with one line per mismatch if the JDK or node pins diverge |
| Node `24.24.0` (`node-version-file: .nvmrc`, web/e2e-static/e2e jobs) | `.nvmrc` | mirrors `mise.toml`'s `node`, the Dockerfile's `node:24.24.0-alpine` and the `image:` of the e2e `fake-toadie` in `docker-compose.yaml` and of the SSO overlay's `stub-idp` in `e2e/compose.sso.yaml` (same tag and digest, all guarded by the same script; Dependabot's compose ecosystem reads only the root file, so the overlay moves with it by hand); `.nvmrc` holds the bare version, no `v` |
| Gradle `distributionSha256Sum` | `gradle/wrapper/gradle-wrapper.properties` | the wrapper validates the downloaded distribution against it (CI, local, and the Docker build's `./gradlew --version`). On a Gradle bump take the value from `https://services.gradle.org/distributions/gradle-<version>-bin.zip.sha256` (the `bin` type the URL uses), confirm it against a `shasum -a 256` of the downloaded zip, and change URL and checksum in the same commit |
| `npm audit --omit=dev --audit-level=high` | `ci.yml` `web` | runtime dependencies only (a dev-tool advisory never reaches the bundle). The LAST step of the job, so an overnight advisory cannot hide the real gate results |
| `npm audit --audit-level=high` | `ci.yml` `e2e-static` | every e2e dependency is a dev tool, so the whole tree. Also the last step |
| `trivy image` (HIGH/CRITICAL, `--ignore-unfixed`, exit 1) | `ci.yml` `images` (master pushes) and `e2e.yml` (nightly, the last step) | the same digest-pinned `trivy:0.74.0` as the Gradle lockfile scan — three copies of the pin, bump them together; run against the compose-built `hammurabi-app`. The nightly copy catches an advisory published between merges. A red step is a fixable OS-package or JAR advisory: refresh the base-image digests (see "Runtime and image verification") or the dependency. It cannot be waived per-CVE without a `.trivyignore` with a dated justification — there is none |
| `kubeconform v0.8.0` (`-strict`, Kubernetes 1.33.0) | `ci.yml` `k8s-static` | the tarball is pinned by sha256 in the workflow (`CHECKSUMS` file of the release); bump version and sha together. Kubernetes version follows the local OrbStack cluster |
| `actions/cache` | `ci.yml` `web` (the ESLint cache), `e2e.yml` (the Playwright browsers) — the BuildKit layer cache and `docker/setup-buildx-action` are not used by either image build | SHA-pinned like every action; Dependabot's `github-actions` ecosystem updates it |
| `kubeconform -schema-location` (`yannh/kubernetes-json-schema@8df8a883…`) | `ci.yml` `k8s-static` (`KUBECONFORM_SCHEMAS`) | the schema repo is pinned to a commit so an upstream schema change cannot redden the job; move it with the kubeconform version |

The npm audits are a moving gate: a newly published advisory can turn an unrelated PR red. That is the
point — fix the dependency, or (if it is a false positive for how the package is used) record a
justified, dated exception here and adapt the audit step in the same PR (`npm audit` has no built-in
allow-list); never lower `--audit-level` to get green. Measured state on 2026-09-30: `npm audit` reports 0 vulnerabilities in
`web` (full and `--omit=dev`) and in `e2e`; the locally built image scans clean (no fixable
HIGH/CRITICAL) — those are the baselines the gates started from.

**Image build cache: none.** Both image builds (`ci.yml` `images` on master pushes, the nightly `e2e`) are a plain
`docker compose build`. A BuildKit `type=local` layer cache persisted with `actions/cache` was tried in Flow and removed: it cost more than it saved, and each ~1 GB cache entry pushed
the repository over GitHub's 10 GB cache quota and evicted the Playwright browser cache. Do not re-add one without re-measuring both.

## Buildscript advisory follow-up (inherited from Flow, 2026-09-26)

CI scans reported CVE-2026-84939 in the root plugin classpath's transitive
`org.freemarker:freemarker` 2.3.32 (caught in Covenant first). A root buildscript constraint selects
Apache FreeMarker 2.3.35, and the regenerated root buildscript lockfile records that version. This is a
build-time dependency; it is not packaged in the application runtime.

## Lessons ported from Toadie's Dependabot rounds (2026-09-26)

Sibling project Toadie hit these in its own weekly Dependabot rounds; they generalize to any
workspace here running the same tools:

- **A `knip` bump can add or drop findings with no change to this repo's code.** Toadie's 6.36
  started counting an export used only inside its own declaring file as unused, and separately
  raised a "Configuration hint … Remove from ignore" finding for an `ignore` entry that no longer
  suppressed anything. Read the whole `npm run knip` output on a Dependabot `knip` bump, not just
  a `grep knip` on the CI log — the failure can hide behind an unrelated-looking hint line. Fix by
  dropping the now-needless `export` keyword or `knip.json` ignore entry; do not silence the new
  rule. Flow's own `knip.json` carried exactly this stale entry (`ignore: ["src/api/schema.ts"]`)
  by the time this section was written — `schema.ts` is now fully consumed, so the entry was
  removed rather than kept as a no-op.
- **A required "Quality gate" style status check makes Dependabot PR merges serial, not
  parallel.** If branch protection requires every PR to contain the target branch's current HEAD,
  update-branch a Dependabot PR, wait for its checks, merge, then update-branch the next one —
  merging cheapest/most-likely-green first keeps a later red PR attributable to its own diff
  rather than a stale base. A config-only PR (`.github/**`) that doesn't change a Docker image can
  have its downstream image rebuild run in parallel with its own CI, since nothing about the image
  input changed.

## Dependency history

Flow's batch-by-batch bump log (2026-09 .. 2026-11) is not carried over: Hammurabi starts from the dependency set Flow 1.57.1 resolved at `4e43e480` (minus WireMock and the
integration-only clients), and its own rounds are recorded below, newest first, as they happen. The v0.1.0 lockfiles and
`gradle/verification-metadata.xml` were regenerated from an empty `GRADLE_USER_HOME` per `dependency-reproducibility.md`.

**Google's mirror of Maven Central first (2026-12-21):** `settings.gradle.kts` asks it before Central, because Central rate-limits GitHub's runners (`ci.md` "Transient resolution failures"). No coordinate, lockfile or checksum changed: a strict `resolveAllDependencies` from an empty `GRADLE_USER_HOME` took 1,188 files from the mirror, 7 from the plugin portal (Ktor's Gradle plugin and Jib) and none from Central.

**2026-12-26 Dependabot round (#89-#95):** merged as opened: the web (#93) and e2e (#92) minor/patch groups; #91 (the `Dockerfile`'s `node:24.24.0-alpine` digest) after the same digest went into `docker-compose.yaml` and `e2e/compose.sso.yaml` (`scripts/check-toolchain-pins.mjs`). **Gradle group (#94), redone by hand** (Dependabot leaves out `gradle/verification-metadata.xml`): Ktor catalog and plugin 3.6.2 -> 3.6.3, Flyway 13.14.0 -> 13.15.0, Logback 1.6.8 -> 1.6.10, r2dbc-postgresql 1.1.3 -> 1.1.4, r2dbc-pool 1.0.2 -> 1.0.3, `reactor-bom` 2026.0.0 -> 2026.0.1 (reactor-core 3.9.1, reactor-netty 1.4.1 built on Netty 4.2.22, read off its pom; reactor-pool 1.3.1), httpclient5 5.6.5 -> 5.6.6 transitively. **r2dbc-postgresql 1.1.4 fixed the socket leak** (pgjdbc/r2dbc-postgresql#759): the canary in `LeakedSocketGuardTest` went red as designed, so `infra/db/LeakedSocketGuard.kt` was deleted and the test became `BrokenConnectionTest`, which pins the fix (`persistence.md` "Connection pool"). Closed, not merged: **#89** (Node 24 -> 26 in `docker-compose.yaml` only) and **#90** (PostgreSQL 18 -> 19 in `k8s/` only) — majors that must move every pin together (and, for PostgreSQL, dump and restore existing data volumes), to be done as planned upgrades. **#95** (OpenTelemetry SDK 1.69.1, which replaced #80) still waits for the paired instrumentation BOM 2.35.x (absent from Maven Central on 2026-12-26).

**2026-12-21 Gradle round (Dependabot #79 and #81, redone by hand):** Exposed 1.6.1 -> 1.6.2, Flyway 13.13.0 -> 13.14.0, Jackson 2.23.0 -> 2.23.1 (with the buildscript constraints in `server/build.gradle.kts`). By hand because Dependabot leaves out `gradle/verification-metadata.xml` and, for Jackson, the buildscript lockfile. **OpenTelemetry SDK 1.69.0 (#80) waits:** it must pair with the instrumentation BOM, and 2.35.0 was not published yet (the newest, 2.34.0, pairs with SDK 1.68.0). The same day the runtime image gained an upgrade floor for Noble's `login` and `passwd` (CVE-2026-150246).

**Removed the foojay toolchain resolver (2026-12-13):** `org.gradle.toolchains.foojay-resolver-convention` 1.0.0 is gone from `settings.gradle.kts` (the `pluginManagement` entry, the `plugins {}` application and the `plugins.gradle.org/m2` repo in `dependencyResolutionManagement`), with its `foojayResolverVersion` property and the root `settingsPluginAudit` configuration / `:verifySettingsPluginAudit` task that existed only to lock it. Why: the Gradle Plugin Portal refused it to GitHub's runners in about five runs on 2026-12-12/13 (the `server` job, `gradle-vulnerability-scan`, the Docker `server` stage in `images` and `e2e.yml`; all three `gradle-retry` attempts failed inside a minute) (its artifacts were the ones named in the failures). Nothing is lost where the build runs: CI has JDK 21 from `actions/setup-java`, the Docker `server` stage is an `eclipse-temurin:21-jdk` image, local dev has `mise.toml`'s JDK, and Gradle running on JDK 21 satisfies `jvmToolchain(21)` (`server/build.gradle.kts`; `core` declares none) without provisioning. What is lost is auto-provisioning: Gradle on another JDK with no JDK 21 installed fails with `Cannot find a Java installation on your machine ... matching: {languageVersion=21 ...}. Toolchain download repositories have not been configured.` (reproduced with a requested 25); the remedy is `JAVA_HOME=$(mise where java)`. `gradle-vulnerability-scan` no longer runs Gradle or sets up Java: it only copies and scans the committed lockfiles. **The portal stays** in `pluginManagement` because Ktor's Gradle plugin (`io.ktor.plugin:io.ktor.plugin.gradle.plugin` and `io.ktor.plugin:plugin`, 3.6.2) is not on Maven Central (a build without it fails `Plugin [id: 'io.ktor.plugin', version: '3.6.2'] was not found`); restricting it to that group fails the locked buildscript classpath too, so it is not restricted. Verified from empty `GRADLE_USER_HOME`s with `--dependency-verification strict`: `--write-locks` (only the root `gradle.lockfile` changed: the two `settingsPluginAudit` lines left; it had to be deleted and regenerated, because `--write-locks` keeps the entries of a configuration that no longer exists), a fresh `--write-verification-metadata sha256` run of the full task list (562 components against the committed 564: exactly the two foojay components, `org.gradle.toolchains:foojay-resolver` and its plugin marker, were removed and nothing was added or changed; `opentelemetry-bom` 1.67.0 stays), then a second empty home for `resolveAllDependencies` (58 configurations) and `build :server:installDist`. No `jdks` directory appeared in any Gradle home.

**Reactor 2026.0.0 (Dependabot #47, redone by hand), 2026-12-12:** `reactor-bom` 2025.0.8 -> 2026.0.0, a major release-train step in an aligned family. It moves reactor-core 3.8.8 -> 3.9.0, reactor-netty 1.3.8 -> 1.4.0 and reactor-pool 1.2.8 -> 1.3.0 (`io.projectreactor.addons`); `:server:checkDependencyAlignment` keeps checking all three against the BOM. Verified BEFORE the bump, from Maven Central: (1) **Netty:** reactor-netty-core/-http 1.4.0 are built on Netty 4.2.20.Final (the release notes say the same), so the train needs nothing above our `netty = "4.2.22.Final"` pin and Netty did not move (the BOM-wide pin lifts reactor-netty to 4.2.22, the 4.2 line it was built on; Ktor shares it). (2) **Java:** reactor-core 3.9.0's Gradle metadata declares `org.gradle.jvm.version` 8 (the jar carries a multi-release layer for 21), so JDK 21 is far above the baseline. (3) **Consumers:** the 2026.0 notes list the removed deprecated APIs `SslProvider$SslContextSpec#sslContext(ProtocolSslContextSpec)` and `MicrometerChannelMetricsRecorder#getTlsHandshakeTimer(String, String, String)` plus behaviour changes of reactor-netty-http's server (the `Forwarded` header, `HttpPredicate.prefix()`, io_uring); reactor-core 3.9.0 and reactor-pool 1.3.0 add nothing breaking (a NullAway/Error Prone upgrade, Micrometer 1.18, `onErrorContinue` consumer nullability). This build runs no reactor-netty-http server, and a bytecode check of r2dbc-postgresql 1.1.3 and r2dbc-pool 1.0.2 (every `reactor/...` method, constructor and field reference, 218 of them over 39 classes) found each one still present in reactor-core 3.9.0 / reactor-netty-core 1.4.0 / reactor-netty-http 1.4.0 / reactor-pool 1.3.0. Our own code only touches `Mono`, `CoreSubscriber`, `Context` and `reactor.netty.Connection` (`infra/db/`), all stable. The lockfile moved by four lines (`server/gradle.lockfile`); `gradle/verification-metadata.xml` was regenerated from scratch in an empty `GRADLE_USER_HOME` with the documented command and changed by exactly seven artifact entries (the 2025.0.8/3.8.8/1.2.8/1.3.8 swapped for the new ones; every surviving checksum is byte-identical, the new ones match the `.sha256` Maven Central publishes, and `opentelemetry-bom` 1.67.0 stays), then validated by `--dependency-verification strict build --rerun-tasks` from a second empty home.

**2026-12 Gradle round (Dependabot #41, redone by hand):** Kotlin 2.4.21 -> 2.5.0, Ktor 3.6.1 -> 3.6.2 (the `ktor-version-catalog` in `settings.gradle.kts`), Flyway 13.12.0 -> 13.13.0, Logback 1.6.6 -> 1.6.8, Jackson 2.22.4 -> 2.23.0 (the buildscript constraints in `server/build.gradle.kts` with it: jackson-core/databind/jsr310 2.23.0, jackson-annotations 2.23, plexus-utils 4.1.0 -> 4.3.0), swagger-parser 2.1.48 -> 2.1.49. Why by hand: the Dependabot PR moved the versions without the lockfiles or `gradle/verification-metadata.xml`, and a Ktor catalog bump never gets `settings-gradle.lockfile` from Dependabot (the `dependabot.yml` header). The locks and the verification metadata were regenerated per `dependency-reproducibility.md` from an empty `GRADLE_USER_HOME` and validated by `--dependency-verification strict build` from a second empty one (`--rerun-tasks`). Because the new catalog coordinate has no checksum yet, the first lock pass cannot run strict: it ran together with `--write-verification-metadata sha256` (the metadata mode records instead of failing), then the documented metadata command and the strict proof followed. The verification file was pruned of the coordinates no resolution references any more (the 2.22.x Jackson, the 3.6.1 Ktor, the 5.5.0 OkHttp metadata, netty-bom 4.2.19 and the like) by regenerating it from scratch in a third empty home: every coordinate that survived has the byte-identical checksum it had before. Notable: **Netty did not move** (Ktor 3.6.2 still rides the 4.2 line, our `netty = "4.2.22.Final"` pin stands; `checkDependencyAlignment` passes for every family). Kotlin 2.5.0 needed no source change (detekt 1.23.8 and Kover 0.9.11 ran as they were); it adds warnings only (the unused-return-value checker on `runCatching`/`decodeFromString`, `ExperimentalUnsignedTypes` opt-ins in the Ktor-built classes) and the AppCDS class list stayed valid. Ktor 3.6.2's security fixes were read against this repo: KTOR-10067 (servlet `webResources()`), KTOR-10054 (LDAP auth), KTOR-10051 (`verifier(issuer)` of the Ktor JWT plugin: Hammurabi builds its `JWTVerifier` with auth0's `withIssuer`), KTOR-9477 (the Sessions encrypt transformer: no Sessions plugin), KTOR-9905/9906 (client redirect headers and cookie storage: the guarded client never follows redirects and installs no `HttpCookies`) do not apply. KTOR-10089 (`ForwardedHeaders` put the source port into `remoteAddress` and split per-IP rate limits) does not reach `ClientAddress.kt` either: `configureHttp` clears `XForwardedHeaders.forHeaders` and resolves `X-Forwarded-For` itself, and `addressKey` already strips a `:port` from an IPv4 hop (`ForwardedHeadersTest`, `RawForwardedForLinesTest`, `ClientAddressKeyTest` stay green). Also moved with them: java-jwt 4.6.2, jwks-rsa 0.24.2, snakeyaml 2.7, slf4j-api 2.0.20, kotlinx-io 0.9.3, kotlinx-datetime back to 0.6.2 (KTOR-9930), httpclient5 5.6.5 (test classpath), swagger-core 2.2.55.

**2026-12-11/12 runtime and security round (Codex, PRs #33-#40, with Dependabot #1, #24, #29-#31):** Node 24.22.1 -> 24.24.0 and Temurin 21.0.13+9 -> 21.0.13.1+2 in every pin (`scripts/check-toolchain-pins.mjs` learned mise's `21.0.13.1+2` form); Noble `libc6`/`libc-bin` upgraded in the `Dockerfile` past CVE-2026-136270; PostgreSQL 18.6 -> 18.7 (one digest in `docker-compose.yaml`, `k8s/postgres-deployment.yaml` and `PostgresTestSupport.kt`); Mailpit v1.33.0 -> v1.34.1; Gradle wrapper 9.8.2 -> 9.9.4 (with a commented `j2objc-annotations:3.1` constraint in the `server` buildscript, because 9.9.4 otherwise inspects Jib's obsolete 1.3 request); Exposed 1.6.0 -> 1.6.1; pgjdbc 42.7.14 -> 42.7.15 and Netty 4.2.20 -> 4.2.22 (security patches; Netty above the 4.2.19 that reactor-netty 1.3.8 is built on, per the `libs.versions.toml` Netty comment); OpenTelemetry SDK 1.67.0 -> 1.68.0 with instrumentation 2.33.1 -> 2.34.0 (one pair); commons-lang3 3.21.0 -> 3.22.0 transitively; the Kotlin buildscript stdlib 2.4.10 -> 2.4.21. `gradle/verification-metadata.xml` keeps `opentelemetry-bom` 1.67.0 on purpose: Gradle still reads that candidate's module metadata while resolving the 1.68.0 pair (`7e15cdd`). Web: the web and e2e minor/patch groups, Vitest 5.1.2, and **i18next 26 -> 27 with react-i18next 17 -> 18**, a major step taken because react-i18next 18 requires `i18next >= 27.0.1` (see "Web runtime dependencies with a pairing rule"); no `web/src` change was needed and the shuffled coverage run passed on master. Recorded after the fact (2026-12-12): the round landed without an entry here.

**1.4.0 (conformance C2):** `ktorLibs.client.core` and `ktorLibs.client.okhttp` (Ktor 3.6.1) join `implementation` for the guarded Toadie client (`infra/outbound/GuardedKtorClient.kt`); OkHttp 5.5.0 -> 5.5.1 and Okio 3.18.1 -> 3.18.2 follow from `ktor-client-okhttp`'s own requirement (OpenTelemetry's sender uses them too), and `ktor-client-okhttp(-jvm)` is new on all four classpaths. `server/gradle.lockfile` and `gradle/verification-metadata.xml` regenerated per `dependency-reproducibility.md`.

A dependency kept for a future consumer stays on the classpath only while a test or source file uses it; knip/dependency analysis flags an orphan, and a consumer-less one is deleted
and re-added with its feature.

## Web runtime dependencies with a pairing rule

Installed with `npm install --legacy-peer-deps` (the existing web exception: recharts' React peers are tolerated the same way `openapi-typescript`'s TypeScript peer is).

- `@mantine/charts` (**exact**) — the telemetry panel's charts (and any later chart). Pinned to `@mantine/core`'s release, exactly like `@mantine/spotlight`:
  **every `@mantine/*` package must sit on one version** — a chart/spotlight package a minor behind core renders unstyled or throws on a changed prop contract. The
  `web-minor-patch` Dependabot group batches every `@mantine/*` bump into one PR; check the resulting lockfile diff shows one Mantine version.
- `recharts` — `@mantine/charts`' rendering engine (a peer it does not bundle). ~400 kB: it must only ever enter **lazy chunks** (`npm run build` shows it as its own chunk, and the main
  `index-*.js` stays free of it). Each chart component imports `@mantine/charts/styles.css` itself — without it the tooltip renders unstyled.
- `react-markdown` + `remark-gfm` + `remark-gemoji` — the markdown renderer behind `components/MarkdownView.tsx` (the changelog bodies; later the ADR and discussion bodies). Lazy-chunk-only: they must not enter the main bundle.
- `@mdxeditor/editor` (`^4.5.0`; Lettuce is on the same major, `^4.2.0`, locked at 4.2.5) — the visual editor behind `components/MarkdownRichEditor.tsx` (Lexical + Radix toolbar + the Markdown import/export). ~620 kB: it must only ever enter **lazy chunks** (`npm run build` shows `MarkdownRichEditor-*` and `lexical-*` as their own chunks, each under Vite's 500 kB warning, and the main `index-*.js` stays free of it; the `lexical` group in `vite.config.ts` carries the split). It brings its own `@lexical/*`, `@radix-ui/*` and CodeMirror packages as transitive dependencies; CodeMirror is never imported (the code block editor is the plain `MarkdownCodeBlock`), and nothing outside the editor chunk may import `@mdxeditor/editor`. Installing it moved two shared packages a patch/minor (`mdast-util-to-markdown` 2.1.2 to 2.2.4 and `mdast-util-gfm-strikethrough` 2.0.0 to 2.0.1, used by `react-markdown`'s tree too); `MarkdownView.test.tsx` (strikethrough, task lists, hard breaks) pins what reads the text and `MarkdownRichEditor.test.tsx` (the real-engine round trips) pins what writes it.
- **`react-is` override** (`web/package.json` `"overrides": { "react-is": "^19" }`): under React 19 the tree otherwise keeps `react-is@17` (pulled by `@testing-library/dom`'s
  `pretty-format` and `prop-types`), and recharts imports `isFragment` from `react-is` — which must match React's major. `npm ls react-is` must show one version; keep the
  override matched to React's major when React moves.
- `i18next` + `react-i18next` (a **major pair**): react-i18next declares a minimum i18next (18.x needs `>= 27.0.1`), so they move together in one commit, never one without the other; a major of either is a decision recorded in "Dependency history". The typed keys (`src/i18next.d.ts`, `CustomTypeOptions`) make `tsc` the first check of a new major.
- Not installed yet: `@mantine/dates` + `dayjs` (date pickers), `@dnd-kit/*` and `@tanstack/react-virtual`; add them with the first commit that imports them (knip flags an orphan), `@mantine/dates` pinned **exact** like the other `@mantine/*`.
