// Regenerates server/cds/classlist.txt, the class list the Dockerfile dumps its AppCDS archive from
// (the archive cuts the JVM's cold start, build-times.md). The list is what a REAL run of the image loads: this script boots the image against a throwaway
// compose project (own containers, volume and ports), drives a representative workload
// through the API (login, MFA-free admin lists, users and teams, feature flags, language, telemetry, password reset mail, and the ADR
// domain: an ADR raised, edited, tagged, discussed and taken through the lifecycle by its Driver and Approver, a successor link, lenses,
// the list/search/overview/my-work reads, the bell and its switches, both exports),
// waits for the telemetry sampler's first aligned tick after the workload (polls the ADMIN read API for a fresh sample, up to 120 s, else fails: a ~10 s run would otherwise drop ~35 telemetry classes),
// stops the app gracefully and keeps the JVM's `-XX:DumpLoadedClassList` output in canonical form (sorted, deduplicated, no ids).
// Classes missing from the list are simply loaded from the jars at runtime, so a stale list only costs startup time and
// ~metaspace, never correctness; regenerate when CdsClassListTest warns, before a release, or after a big dependency/code move.
//
//   node scripts/cds-classlist.mjs [--image <tag>] [--keep]
//
// A new feature area (`server/src/main/kotlin/<area>/`) needs its routes in the workload below: CdsClassListTest fails a list with no class of a
// package. The Toadie integration is off in the training stack, so `toadie/` is represented by what the boot and the sweeps load, not by a run of the client.
//
// By default it BUILDS the image itself from the working tree under its own project (`docker compose -p hammurabi-cds-train build app`, the
// image `hammurabi-cds-train-app`, removed again with the project), so the list can never be trained on a stale image. The build needs a
// plain checkout: `COPY .git` fails in a git worktree (its .git is a file), where you pass `--image <tag>` of an image built from a
// scratch copy instead. `--keep` leaves the project up for inspection. The list is only written when the run looks healthy (see
// `validate`): a truncated or unhealthy run never overwrites the committed file.
// Needs Docker, Node >= 24 and free loopback ports 8591 (app) / 5942 (postgres) / 8535 (mailpit). Never touches another compose project.
import { execFileSync } from "node:child_process";
import { chmodSync, mkdirSync, mkdtempSync, readFileSync, renameSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const args = process.argv.slice(2);
const flag = (name) => args.includes(name);
const option = (name, fallback) => (args.includes(name) ? args[args.indexOf(name) + 1] : fallback);
const image = option("--image", null);
const project = "hammurabi-cds-train";
const base = "http://127.0.0.1:8591";
const work = mkdtempSync(join(tmpdir(), "hammurabi-cds-"));
const cdsDir = join(work, "cds");
const override = join(work, "compose.override.yaml");

mkdirSync(cdsDir);
chmodSync(cdsDir, 0o777); // the image runs as uid 10001
writeFileSync(
  override,
  `services:
  postgres:
    container_name: ${project}-postgres
    ports: !override
      - "127.0.0.1:5942:5432"
  mailpit:
    container_name: ${project}-mailpit
    ports: !override
      - "127.0.0.1:8535:8025"
  app:${image ? `\n    image: ${image}\n    pull_policy: never` : ""}
    container_name: ${project}-app
    ports: !override
      - "127.0.0.1:8591:8090"
    volumes:
      - ${cdsDir}:/cds
    environment:
      MAIL_APP_URL: ${base}
      TELEMETRY_SAMPLE_INTERVAL_SECONDS: "60"
      # Record every class the JVM loads; the image's own archive is switched off so the list is the full set, not what it served.
      JAVA_OPTS: "-XX:DumpLoadedClassList=/cds/classes.lst"
      SERVER_OPTS: ""
`,
);

const compose = (...a) => execFileSync("docker", ["compose", "-p", project, "-f", join(root, "docker-compose.yaml"), "-f", override, ...a], { stdio: ["ignore", "inherit", "inherit"] });
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const log = (m) => console.log(`[cds-classlist] ${m}`);
// A run is only worth committing when it looks like the real thing (a half-started or half-failed run would write a truncated list).
const MIN_READ_SUCCESS = 0.85; // share of the GETs of the read sweep answering 2xx
const MIN_CLASSES = 8_000;
const MIN_APP_CLASSES = 300; // `ch/nokillswit/` entries; the same floor as CdsClassListTest
const fail = (m) => {
  throw new Error(`refusing to write server/cds/classlist.txt: ${m}`);
};

let token = "";
const tokens = new Map(); // the ADR workload's people, by email; `token` stays the administrator's
// `opts.as` calls as that person (default: the administrator), `opts.revision` sends X-Expected-Revision, `opts.raw` skips the JSON parse.
const call = async (method, path, body, opts = {}) => {
  const bearer = opts.as ? tokens.get(opts.as) : token;
  if (opts.as && !bearer) throw new Error(`no session for ${opts.as}: only the people who act in the ADR workload log in`);
  const res = await fetch(`${base}${path}`, {
    method,
    headers: {
      "content-type": "application/json",
      ...(bearer ? { authorization: `Bearer ${bearer}` } : {}),
      ...(opts.revision === undefined ? {} : { "x-expected-revision": String(opts.revision) }),
    },
    body: body === undefined ? undefined : JSON.stringify(body),
    signal: AbortSignal.timeout(10_000), // a hung connection must not block past the bound (an abort throws: loud, except in the telemetry polls)
  });
  const text = opts.raw ? Buffer.from(await res.arrayBuffer()).toString("latin1") : await res.text();
  let json = null;
  if (!opts.raw) {
    try { json = JSON.parse(text); } catch { /* HTML or empty body */ }
  }
  return { status: res.status, json, text };
};
const must = (res, what) => {
  if (res.status >= 300) throw new Error(`${what} answered ${res.status}: ${JSON.stringify(res.json)?.slice(0, 300)}`);
  return res.json;
};
const until = async (what, probe, seconds) => {
  for (let i = 0; i < seconds; i++) {
    const v = await probe();
    if (v) return v;
    await sleep(1000);
  }
  throw new Error(`timed out waiting for ${what}`);
};
let ok = false;
try {
  if (image === null) {
    log(`building the app image under project ${project} (a git worktree needs --image, see the header)`);
    compose("build", "app");
  }
  compose("up", "-d", "postgres", "mailpit");
  compose("up", "-d", "--no-deps", "app");
  await until("the app to answer /health", async () => (await fetch(`${base}/api/v1/health`).catch(() => null))?.ok, 90);

  log("workload: auth");
  await call("POST", "/api/v1/login", { email: "admin@hammurabi.local", password: "wrong-password-0" }); // the failure path
  const session = must(await call("POST", "/api/v1/login", { email: "admin@hammurabi.local", password: "changeme" }), "login");
  token = session.token;
  await fetch(`${base}/`); // the SPA catch-all

  log("workload: user + team + feature flags + language");
  const user = must(await call("POST", "/api/v1/users", { name: "CDS Training", email: "cds-training@hammurabi.local", password: "cds-training-pass-1" }), "creating the user").id;
  const team = must(await call("POST", "/api/v1/teams", { name: "cds-training-team", description: "trained", managerId: user }), "creating the team").id;
  must(await call("PUT", `/api/v1/teams/${team}`, { name: "cds-training-team", description: "renamed", managerId: user }), "updating the team");
  must(await call("PUT", `/api/v1/users/${user}/features`, { disabledFeatures: ["MFA"] }), "setting the feature flags");
  must(await call("PUT", `/api/v1/users/${user}/language`, { language: "pl" }), "setting the language");
  must(await call("PUT", `/api/v1/users/${user}`, { name: "CDS Training 2", email: "cds-training@hammurabi.local", roles: ["USER"] }), "updating the user");
  await call("POST", "/api/v1/password-reset", { email: "cds-training@hammurabi.local" }); // renders and sends the mail (Mailpit)

  log("workload: the ADR domain (tags, ADRs, lifecycle, discussion, successor, lenses, search, exports, the bell)");
  const PASSWORD = "cds-training-pass-1";
  const people = {};
  for (const key of ["driver", "approver", "contributor", "informed"]) { // the Informed person only receives: it never logs in
    const email = `cds-${key}@hammurabi.local`;
    const created = must(await call("POST", "/api/v1/users", { name: `CDS ${key}`, email, password: PASSWORD, roles: [], language: "en" }), `creating ${key}`);
    if (key !== "informed") tokens.set(email, must(await call("POST", "/api/v1/login", { email, password: PASSWORD }), `${key} login`).token);
    people[key] = { id: created.id, email };
  }
  const driver = people.driver.email;
  const approver = people.approver.email;
  const contributor = people.contributor.email;
  const category = must(await call("POST", "/api/v1/tag-categories", { name: "CDS training", description: "trained", tags: ["cds-one", "cds-two"] }), "creating the tag category");
  must(await call("PUT", `/api/v1/tag-categories/${category.id}`, { name: "CDS training", description: "renamed", tags: ["cds-one", "cds-two", "cds-three"] }, { revision: category.revision }), "updating the tag category");
  const doc = (name) => ({ name, problem: "Where do the tortoises live?", context: "The reserve is full.", decision: "Move them to the north pasture.", consequences: "The north pasture needs a fence." });
  const adrRead = async (id, as = driver) => must(await call("GET", `/api/v1/adrs/${id}`, undefined, { as }), `reading ADR ${id}`);
  const move = async (id, as, to, reason) =>
    must(await call("POST", `/api/v1/adrs/${id}/transitions`, reason ? { to, reason } : { to }, { as, revision: (await adrRead(id, as)).revision }), `moving ADR ${id} to ${to}`);
  const participants = [{ userId: people.approver.id, role: "APPROVER" }, { userId: people.contributor.id, role: "CONTRIBUTOR" }];
  const first = must(await call("POST", "/api/v1/adrs", { ...doc("Zolw CDS training ADR"), participants }, { as: driver }), "creating the ADR");
  must(await call("PUT", `/api/v1/adrs/${first.id}/tags`, { tags: ["cds-one", "cds-two"] }, { as: driver, revision: (await adrRead(first.id)).revision }), "tagging the ADR");
  const current = await adrRead(first.id);
  must(await call("PUT", `/api/v1/adrs/${first.id}`, { ...doc("Zolw CDS training ADR"), consequences: "The fence is cheap.", expiresOn: "2099-01-01" }, { as: driver, revision: current.revision }), "editing the ADR");
  const standing = await adrRead(first.id);
  must(
    await call(
      "PUT",
      `/api/v1/adrs/${first.id}/participants`,
      { participants: [...standing.participants.map(({ userId, role }) => ({ userId, role })), { userId: people.informed.id, role: "INFORMED" }] },
      { as: driver, revision: standing.revision },
    ),
    "replacing the participants",
  );
  await move(first.id, driver, "SOLUTION_DRAFT");
  await move(first.id, driver, "IN_REVIEW");
  await move(first.id, approver, "SOLUTION_DRAFT", "Needs another look."); // send back
  await move(first.id, driver, "IN_REVIEW");
  const question = must(await call("POST", `/api/v1/adrs/${first.id}/discussion`, { kind: "QUESTION", body: "Who pays for the fence?" }, { as: contributor }), "posting the question");
  must(await call("PUT", `/api/v1/adrs/${first.id}/discussion/${question.id}`, { body: "Who pays for the north fence?" }, { as: contributor }), "editing the question");
  must(await call("PUT", `/api/v1/adrs/${first.id}/discussion/${question.id}/state`, { state: "ANSWERED" }, { as: driver }), "answering the question");
  must(await call("POST", `/api/v1/adrs/${first.id}/discussion`, { kind: "COMMENT", body: "Looks fine to me." }, { as: contributor }), "posting the comment");
  await move(first.id, approver, "ACTIVE");
  const issue = must(await call("POST", `/api/v1/adrs/${first.id}/discussion`, { kind: "ISSUE", body: "The fence rots." }, { as: contributor }), "posting the issue");
  must(await call("PUT", `/api/v1/adrs/${first.id}/discussion/${issue.id}/state`, { state: "RESOLVED", resolution: "Treated timber." }, { as: driver }), "resolving the issue");
  const successor = must(await call("POST", "/api/v1/adrs", { ...doc("The successor of the CDS training ADR"), participants }, { as: driver }), "creating the successor");
  must(await call("PUT", `/api/v1/adrs/${successor.id}/supersedes`, { supersedesId: first.id }, { as: driver, revision: (await adrRead(successor.id)).revision }), "linking the predecessor");
  await move(successor.id, driver, "SOLUTION_DRAFT");
  await move(successor.id, driver, "IN_REVIEW");
  must(await call("POST", `/api/v1/adrs/${first.id}/successor/accept`, { successorId: successor.id }, { as: approver }), "accepting the successor");
  await move(successor.id, approver, "ACTIVE"); // supersedes the predecessor
  const cancelled = must(await call("POST", "/api/v1/adrs", doc("A CDS training ADR to cancel"), { as: driver }), "creating the ADR to cancel");
  await move(cancelled.id, driver, "CANCELLED");
  const lens = must(await call("POST", "/api/v1/lenses", { name: "cds lens", visibility: "PRIVATE", filters: { status: ["ACTIVE"], tag: ["cds-one"] } }, { as: driver }), "creating the lens");
  must(await call("POST", "/api/v1/lenses", { name: "cds public lens", visibility: "PUBLIC", filters: { hasOpenIssues: false } }, { as: approver }), "creating the public lens");
  must(await call("PUT", `/api/v1/lenses/${lens.id}`, { name: "cds lens renamed", visibility: "PRIVATE", filters: { status: ["ACTIVE", "IN_REVIEW"] } }, { as: driver }), "updating the lens");
  // Every read of the sweep has its EXPECTED status (200, except the two refusals the people's roles make): any other answer fails the
  // run, so a route broken for every user can never hide behind a share of 2xx. A private lens is its creator's alone (404 for the others),
  // and the switches are the account's own (403 for the others).
  const adrReads = [
    "/api/v1/adrs", "/api/v1/adrs?status=ACTIVE&status=IN_REVIEW&sort=-number", "/api/v1/adrs?sort=status,-updatedAt&pageSize=5", "/api/v1/adrs?tag=cds-one&q=zolw",
    "/api/v1/adrs?text=zolw&sort=relevance", `/api/v1/adrs?participantId=${people.approver.id}&participantRole=APPROVER`, "/api/v1/adrs?hasSuccessor=true&hasOpenIssues=false",
    "/api/v1/adrs?expiresBefore=2100-01-01", "/api/v1/adrs/overview", "/api/v1/adrs/my-work", `/api/v1/adrs/${first.id}/events`, `/api/v1/adrs/${first.id}/discussion?kind=QUESTION&state=ANSWERED`,
    "/api/v1/lenses", ["GET", `/api/v1/lenses/${lens.id}`, { [approver]: 404, [contributor]: 404 }], "/api/v1/lenses?mine=true", "/api/v1/tag-categories", "/api/v1/users/directory?q=cds", "/api/v1/notifications", "/api/v1/notifications?seen=false",
    ["GET", `/api/v1/users/${people.approver.id}/notification-preferences`, { [driver]: 403, [contributor]: 403 }],
  ].map((r) => (typeof r === "string" ? ["GET", r, {}] : r));
  const mismatches = [];
  for (const as of [driver, approver, contributor]) {
    for (const [method, path, exceptions] of adrReads) {
      const { status } = await call(method, path, undefined, { as });
      const expected = exceptions[as] ?? 200;
      if (status !== expected) mismatches.push(`${as} ${method} ${path} answered ${status}, expected ${expected}`);
    }
  }
  if (mismatches.length > 0) fail(`${mismatches.length} of ${adrReads.length * 3} ADR reads answered otherwise than expected:\n${mismatches.join("\n")}`);
  log(`all ${adrReads.length * 3} ADR reads answered as expected`);
  const bell = must(await call("GET", "/api/v1/notifications", undefined, { as: approver }), "reading the approver's bell");
  if (!(bell.items?.length > 0)) throw new Error("the approver's bell is empty: the workload made no notice");
  must(await call("POST", `/api/v1/notifications/${bell.items[0].id}/seen`, undefined, { as: approver }), "marking one notice seen");
  must(await call("POST", "/api/v1/notifications/seen-all", undefined, { as: approver }), "marking every notice seen");
  const prefs = must(await call("GET", `/api/v1/users/${people.approver.id}/notification-preferences`, undefined, { as: approver }), "reading the switches");
  must(await call("PUT", `/api/v1/users/${people.approver.id}/notification-preferences`, { kinds: prefs.kinds }, { as: approver }), "saving the switches");
  const single = await call("GET", `/api/v1/adrs/${first.id}/export`, undefined, { as: driver, raw: true });
  const bulk = await call("GET", "/api/v1/adrs/export?status=ACTIVE", undefined, { as: driver, raw: true });
  if (single.status !== 200 || bulk.status !== 200 || !bulk.text.startsWith("PK")) throw new Error(`the exports answered ${single.status} / ${bulk.status}`);
  must(await call("DELETE", `/api/v1/lenses/${lens.id}`, undefined, { as: driver }), "deleting the lens");

  log("workload: reads");
  const paths = [
    "/api/v1/users", "/api/v1/teams", "/api/v1/ready", `/api/v1/users/${user}`, `/api/v1/teams/${team}`,
    "/api/v1/users?sort=-name&name=cds", "/api/v1/teams?name=cds",
    "/api/v1/telemetry/current", ...["memory", "jvm", "requests", "storage"].map((g) => `/api/v1/telemetry/history?group=${g}&range=24h`),
  ];
  const statuses = {};
  for (let round = 0; round < 2; round++) {
    for (const p of paths) {
      const { status } = await call("GET", p);
      statuses[status] = (statuses[status] ?? 0) + 1;
    }
  }
  log(`reads answered ${JSON.stringify(statuses)}`);
  const answered = Object.values(statuses).reduce((a, b) => a + b, 0);
  const good = Object.entries(statuses).filter(([code]) => code.startsWith("2")).reduce((a, [, n]) => a + n, 0);
  if (good / answered < MIN_READ_SUCCESS) fail(`only ${good} of ${answered} reads answered 2xx (need ${MIN_READ_SUCCESS * 100} %): ${JSON.stringify(statuses)}`);
  await call("DELETE", `/api/v1/teams/${team}`);
  await call("DELETE", `/api/v1/users/${user}`);
  must(await call("POST", "/api/v1/refresh", { refreshToken: session.refreshToken }), "refreshing the session");
  await call("POST", "/api/v1/logout", {});

  // The sampler's first tick lands 5 s after boot, the next aligned one up to a full interval later (60 s, the floor): a run of ~10 s would stop
  // before the aligned tick and silently drop the classes it loads (~35 telemetry ones). So wait, with the app's own telemetry read, for a
  // sample whose bucket lies AFTER the one the workload ended in: a whole tick (the process samples and the cluster section) has then run
  // after the workload. The storage measurement is NOT waited on: its heavy collector runs on the first tick and then only every
  // storageIntervalSeconds (3600), so the boundary tick never runs it (its state is only logged). Server-side timestamps only, never compared
  // with this machine's clock. Fails loudly on timeout.
  log("waiting for a telemetry sample taken after the workload (up to ~120 s)");
  // The telemetry reads share one per-user bucket of 30 a minute (plugins/RateLimits.kt), and the sweep above spent some: poll every ~3 s, a 429 just reads as "not yet".
  const telemetry = async () => {
    await sleep(2_000);
    try {
      return (await call("GET", "/api/v1/telemetry/current")).json;
    } catch {
      return null; // an aborted or refused request (the 10 s bound, a reset socket) reads as "not yet"
    }
  };
  token = must(await call("POST", "/api/v1/login", { email: "admin@hammurabi.local", password: "changeme" }), "login before the telemetry wait").token; // the workload logged out
  const before = await until("the telemetry read to answer after the workload", async () => {
    const r = await telemetry();
    return r?.generatedAt && r?.sampleIntervalSeconds ? r : null;
  }, 20);
  const intervalMs = before.sampleIntervalSeconds * 1000;
  const sampleAfter = before.generatedAt - (before.generatedAt % intervalMs) + intervalMs; // the first bucket after the workload's
  const sampled = await until(
    "a telemetry sample after the workload (did the sampler tick? is telemetry enabled?)",
    async () => {
      const now = await telemetry();
      return (now?.processes ?? []).some((p) => !p.stale && p.sampledAt >= sampleAfter) ? now : null;
    },
    40, // polls of ~3 s each: about 120 s
  );
  await sleep(5_000); // the tick commits its sample before its cluster section finishes: let the rest of it load its classes
  log(`a telemetry sample was written after the workload (storage measurement ${sampled.storage == null ? "absent" : "present"})`);

  log("stopping the app so the JVM flushes the class list");
  compose("stop", "-t", "30", "app");
  const lines = readFileSync(join(cdsDir, "classes.lst"), "utf8").split("\n");
  const unique = (xs) => [...new Set(xs)].sort((a, b) => (a < b ? -1 : a > b ? 1 : 0)); // code-point order, locale-free
  const plain = lines.filter((l) => l && !l.startsWith("#") && !l.startsWith("@")).map((l) => l.replace(/ id: \d+$/, ""));
  const proxies = lines.filter((l) => l.startsWith("@lambda-proxy"));
  const invokers = lines.filter((l) => l.startsWith("@lambda-form-invoker"));
  const header = ["# AppCDS class list, generated by scripts/cds-classlist.mjs from a real run of the image:", "# classes, then lambda proxies, then lambda-form invokers, each sorted. Regenerate it, never edit it."];
  const classes = unique(plain);
  const appClasses = classes.filter((c) => c.startsWith("ch/nokillswit/")).length;
  if (classes.length < MIN_CLASSES) fail(`only ${classes.length} classes were recorded (need ${MIN_CLASSES}): did the app stop cleanly?`);
  if (appClasses < MIN_APP_CLASSES) fail(`only ${appClasses} application classes were recorded (need ${MIN_APP_CLASSES})`);
  if (unique(proxies).length === 0 || unique(invokers).length === 0) fail("no lambda proxies / form invokers were recorded");
  const out = [...header, ...classes, ...unique(proxies), ...unique(invokers)].join("\n") + "\n";
  const target = join(root, "server", "cds", "classlist.txt");
  writeFileSync(`${target}.tmp`, out);
  renameSync(`${target}.tmp`, target); // never a half-written list
  log(`wrote server/cds/classlist.txt: ${classes.length} classes (${appClasses} application), ${unique(proxies).length} lambda proxies, ${unique(invokers).length} invokers`);
  ok = true;
} finally {
  if (!flag("--keep")) {
    try { compose("down", "-v", "--rmi", "local", "--remove-orphans"); } catch { /* best effort: the project is throwaway */ }
    rmSync(work, { recursive: true, force: true });
  } else {
    log(`--keep: project ${project} is still up (app ${base}); remove it with: docker compose -p ${project} down -v --rmi local`);
  }
}
process.exit(ok ? 0 : 1);
