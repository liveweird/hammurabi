// A fake Toadie for the e2e stack (`docker-compose.yaml`, profile `e2e`): the `conformance/v1` calls Hammurabi makes (scope preview, rule push,
// waiver push, rule summary, rule records), answered from the contract fixtures (`server/src/test/resources/conformance-contract/v1/`, mounted
// read-only, never edited). Node's built-in `http` only: no dependency. The real joint journey runs against the real Toadie, later.
//
// What it is NOT: a Toadie. It reconciles nothing; the summary counts are the fixtures'. What it
// DOES keep is the pushed rule per key and its waiver set (each last-writer-wins on its own `revision`, in memory), because the panel's
// "Toadie holds revision N" and the 404-until-pushed rule are what the specs see, and a waiver in force is what turns a row EXEMPT (6.5, 6.7:
// the row of the asset, under a held ACTIVE rule, whose `until` is today or later; the row's `waiver` object is the contract's T-CR-6 one).
// A row whose asset has an OVERRIDE in the held rule takes the override's mode. The ONE place it makes data up: a MANUAL rule's records are four rows built from the
// `records-page-manual.json` row (a NON_COMPLIANT one with evidence, a STALE one three days overdue, an UNKNOWN one never reviewed, and the
// fixture row verbatim), and an AUTOMATED rule's are four built from the `records-page.json` row (its NON_COMPLIANT one re-dated to now, a STALE
// one whose result is out of date, an UNKNOWN one whose only report is an ERROR, a COMPLIANT fresh one), every date relative to now so a spec
// is clock-proof; both in the contract's worst-first order (6.7), honouring `team`, `status` and real paging, so the records table has
// something to show. Its summary stays the fixture's (9 non-compliant, 6 stale) whatever those rows are.
//
// Strictness (the point of a fake that checks): a push is validated the way Toadie validates it (unknown members at ANY level are a 400, `deleted`
// only with WITHDRAWN, the entity grammar of 6.2, the bounds of 6.4), so a malformed document from Hammurabi fails the push and the outbox row
// stays; the specs would then never see the panel arrive. Nothing the request carried is ever echoed back or logged (no body, no scope text).
//
// Markers: NO control channel. A marker in the scope query text selects a behaviour, so parallel specs never share a switch:
//   `__DENY__`      -> the preview answers 401 (the integration key was rejected)
//   `__DOWN__`      -> the preview answers 503 (Toadie is down)
//   `__DIAG__`      -> the preview answers 200 with one diagnostic and no counts (a query that does not validate)
//   `__SLOW_PUSH__` -> the push of a rule carrying it is answered, and stored, 4 s late, so "the rule is on its way" lasts long enough to be
//                      seen however the outbox tick falls (a call may take up to 10 s)
// The push itself ignores the first three (a rule must always arrive), a read ignores all four, and the preview ignores `__SLOW_PUSH__`, so one
// ADR can carry a marker through the review gate and into delivery.
//
// Environment: FAKE_TOADIE_API_KEY (required: the one bearer key; no default, so a stack started without one refuses instead of answering open),
// FAKE_TOADIE_PORT (8099), FAKE_TOADIE_HOST (127.0.0.1; the container sets 0.0.0.0), FAKE_TOADIE_FIXTURES (the fixtures directory).
// The evidence link of the NON_COMPLIANT row points at evidence.e2e.test, the host `e2e.env` lists in TOADIE_EVIDENCE_HOSTS: it is
// never fetched, by the app or by the specs.
import { createHash, timingSafeEqual } from "node:crypto";
import { readFileSync } from "node:fs";
import { createServer } from "node:http";
import { fileURLToPath } from "node:url";

const CONTRACT = "/integration/conformance/v1";
const MAX_BODY_BYTES = 1024 * 1024;
const MAX_WAIVER_BODY_BYTES = 4 * 1024 * 1024; // 6.5, T-CR-7
const MAX_WAIVERS = 1000;
const MAX_WAIVER_ID = 2 ** 31 - 1;
const MAX_REASON = 2000;
const MAX_APPROVED_BY = 50;
const MAX_QUERY_LENGTH = 2000;
const MAX_URL_LENGTH = 2000;
const MAX_OVERRIDES = 200;
const MAX_INSTRUCTIONS = 4000;
const SLOW_PUSH_MILLIS = 4000;

const key = process.env.FAKE_TOADIE_API_KEY ?? "";
if (key.trim() === "") {
  console.error("fake-toadie: FAKE_TOADIE_API_KEY is required (the e2e stack passes TOADIE_API_KEY on)");
  process.exit(1);
}
const port = Number(process.env.FAKE_TOADIE_PORT ?? 8099);
const host = process.env.FAKE_TOADIE_HOST ?? "127.0.0.1";
const fixtureDir = process.env.FAKE_TOADIE_FIXTURES ?? fileURLToPath(new URL("../../server/src/test/resources/conformance-contract/v1/", import.meta.url));

/** A contract fixture, parsed fresh per answer so one answer's edits never leak into the next. */
const fixture = (name) => JSON.parse(readFileSync(`${fixtureDir.replace(/\/$/, "")}/${name}`, "utf8"));

/** The pushed rules: rule key -> { revision, doc }. In memory; a restarted fake holds none (as a Toadie with an empty mirror). */
const rules = new Map();
/** The pushed waiver sets: rule key -> { revision, waivers }. Only for a key that holds a rule (a rule pushed as deleted keeps its row). */
const waiverSets = new Map();

// ---- the push validation -------------------------------------------------------------------------------------------------------------------

const RULE_KEY = /^ADR-\d{4,36}$/; // at most 40 characters, as Toadie caps a key
const BLUEPRINT = /^[A-Za-z0-9@_.:/=-]{1,100}$/;
const IDENTIFIER = /^[\p{L}0-9@_.+:\\/='-]{1,200}$/u;
const CHECK_ID = /^[a-z0-9][a-z0-9._-]{0,63}$/;
const STATUS_TOKEN = /^[A-Z_]{1,32}$/;
const DAY = /^(\d{4})-(\d{2})-(\d{2})$/;

const isObject = (value) => value !== null && typeof value === "object" && !Array.isArray(value);
const isInt = (value, min, max) => Number.isSafeInteger(value) && value >= min && value <= max;

/** An error text when `value` is not an object holding exactly the allowed members (an unknown member is a 400, the strict contract). */
function shape(value, where, required, optional = []) {
  if (!isObject(value)) return `${where} must be an object`;
  const extra = Object.keys(value).find((name) => !required.includes(name) && !optional.includes(name));
  if (extra !== undefined) return `${where} has an unknown member`;
  const missing = required.find((name) => !(name in value));
  return missing === undefined ? null : `${where} lacks a member`;
}

/** The first error of the checks, or null: each check is a thunk returning an error text or null. */
const firstError = (...checks) => {
  for (const check of checks) {
    const error = check();
    if (error !== null) return error;
  }
  return null;
};

const entityError = (entity, where) =>
  firstError(
    () => shape(entity, where, ["blueprint", "identifier"]),
    () => (typeof entity.blueprint === "string" && BLUEPRINT.test(entity.blueprint) ? null : `${where} blueprint is outside the grammar`),
    () => {
      const id = entity.identifier;
      // UTF-16 code units, as the contract counts; `.` and `..` are refused.
      return typeof id === "string" && id.length <= 200 && IDENTIFIER.test(id) && id !== "." && id !== ".." ? null : `${where} identifier is outside the grammar`;
    },
  );

const automatedError = (automated, where) =>
  firstError(
    () => shape(automated, where, ["checkId", "freshnessDays"]),
    () => (typeof automated.checkId === "string" && CHECK_ID.test(automated.checkId) ? null : `${where} checkId is invalid`),
    () => (isInt(automated.freshnessDays, 1, 365) ? null : `${where} freshnessDays is out of range`),
  );

const manualError = (manual, where) =>
  firstError(
    () => shape(manual, where, ["cadenceDays", "instructions"]),
    () => (isInt(manual.cadenceDays, 7, 730) ? null : `${where} cadenceDays is out of range`),
    () => (typeof manual.instructions === "string" && manual.instructions.length <= MAX_INSTRUCTIONS ? null : `${where} instructions is invalid`),
  );

/** `mode` decides which of `automated` and `manual` is present; the other must be absent or null (the document ALWAYS says null at the top level). */
function modeError(doc, where) {
  if (doc.mode !== "AUTOMATED" && doc.mode !== "MANUAL") return `${where} mode is invalid`;
  const [used, unused, check] = doc.mode === "AUTOMATED" ? ["automated", "manual", automatedError] : ["manual", "automated", manualError];
  if (doc[unused] !== undefined && doc[unused] !== null) return `${where} ${unused} must be null in ${doc.mode} mode`;
  return doc[used] === undefined || doc[used] === null ? `${where} lacks ${used}` : check(doc[used], `${where}.${used}`);
}

function complyByError(value) {
  if (value === null) return null;
  return isRealDay(value) ? null : "enforcement complyBy is not a date";
}

const enforcementError = (enforcement) =>
  firstError(
    () => shape(enforcement, "enforcement", ["mode", "automated", "manual", "complyBy"]),
    () => modeError(enforcement, "enforcement"),
    () => complyByError(enforcement.complyBy),
  );

function overridesError(overrides) {
  if (!Array.isArray(overrides) || overrides.length > MAX_OVERRIDES) return "overrides must be a list of at most 200";
  const seen = new Set();
  for (const [index, override] of overrides.entries()) {
    const where = `overrides[${index}]`;
    const error = firstError(
      () => shape(override, where, ["entity", "mode"], ["automated", "manual"]),
      () => entityError(override.entity, `${where}.entity`),
      () => modeError(override, where),
    );
    if (error !== null) return error;
    const identity = `${override.entity.blueprint}/${override.entity.identifier}`.toLowerCase();
    if (seen.has(identity)) return `${where} names an entity twice`;
    seen.add(identity);
  }
  return null;
}

function urlError(value) {
  if (typeof value !== "string" || value.length > MAX_URL_LENGTH) return "url is missing or too long";
  try {
    const url = new URL(value);
    return (url.protocol === "http:" || url.protocol === "https:") && url.username === "" && url.password === "" ? null : "url must be http(s) without userinfo";
  } catch {
    return "url is not absolute";
  }
}

const identityError = (doc, ruleKey) =>
  firstError(
    () => (doc.key === ruleKey ? null : "the body's key differs from the path's"),
    () => (isInt(doc.adrId, 1, Number.MAX_SAFE_INTEGER) ? null : "adrId must be at least 1"),
    () => (isInt(doc.revision, 0, Number.MAX_SAFE_INTEGER) ? null : "revision must be at least 0"),
    // 1-300 characters on a single line.
    () => (typeof doc.name === "string" && doc.name.trim() !== "" && doc.name.length <= 300 && !/[\r\n\u2028\u2029]/.test(doc.name) ? null : "name is invalid"),
    () => (typeof doc.status === "string" && STATUS_TOKEN.test(doc.status) ? null : "status is invalid"),
    () => urlError(doc.url),
    // Never the rule's own key, any status; `null` is always sent, never left out.
    () => (doc.supersededBy === null || (typeof doc.supersededBy === "string" && RULE_KEY.test(doc.supersededBy) && doc.supersededBy !== ruleKey) ? null : "supersededBy is invalid"),
    // Sent only when true, and then only with WITHDRAWN (H-CR-1); an explicit false means the same as absent.
    () => (doc.deleted === undefined || doc.deleted === false || (doc.deleted === true && doc.status === "WITHDRAWN") ? null : "deleted is only allowed with WITHDRAWN"),
  );

/** The 6.4 validation: an error text (a 400) or null. */
const ruleError = (doc, ruleKey) =>
  firstError(
    () => shape(doc, "the rule", ["key", "adrId", "revision", "name", "status", "url", "supersededBy", "scope", "enforcement", "overrides"], ["deleted"]),
    () => identityError(doc, ruleKey),
    () => shape(doc.scope, "scope", ["query"]),
    () => (typeof doc.scope.query === "string" && doc.scope.query.trim() !== "" && doc.scope.query.length <= MAX_QUERY_LENGTH ? null : "the scope query is invalid"),
    () => enforcementError(doc.enforcement),
    () => overridesError(doc.overrides),
  );

// ---- the waiver push validation (6.5, CR-C: our reading of the contract) ------------------------------------------------------------------

// Control characters, the line and paragraph separators, the bidirectional embeddings, isolates and marks (U+061C, U+200E, U+200F).
const FORBIDDEN_TEXT = /[\p{Cc}\u2028\u2029\u202A-\u202E\u2066-\u2069\u061C\u200E\u200F]/u;

/** One line, already trimmed, of `min` to `max` UTF-16 units, free of control and bidirectional characters. */
const lineOk = (value, max) => typeof value === "string" && value.length >= 1 && value.length <= max && value === value.trim() && !FORBIDDEN_TEXT.test(value);

function isRealDay(value) {
  const match = typeof value === "string" ? DAY.exec(value) : null;
  if (match === null) return false;
  const [year, month, day] = [Number(match[1]), Number(match[2]), Number(match[3])];
  const date = new Date(Date.UTC(year, month - 1, day));
  return date.getUTCFullYear() === year && date.getUTCMonth() === month - 1 && date.getUTCDate() === day;
}

/** Absolute http(s) address of at most 2000 characters with a host and no userinfo. */
function waiverUrlError(value) {
  const error = urlError(value);
  if (error !== null) return error;
  return new URL(value).hostname === "" ? "url has no host" : null;
}

/** The identity two waivers (or a waiver and a record) share: the asset's blueprint and identifier, case-insensitively. */
const assetKey = (entity) => `${entity.blueprint}/${entity.identifier}`.toLowerCase();

const waiverError = (waiver, where) =>
  firstError(
    () => shape(waiver, where, ["waiverId", "entity", "until", "reason", "approvedBy", "url"]),
    () => (isInt(waiver.waiverId, 1, MAX_WAIVER_ID) ? null : `${where} waiverId is out of range`),
    () => entityError(waiver.entity, `${where}.entity`),
    // A waiver whose day has passed is ACCEPTED (and ignored when records are derived): a set that crosses midnight UTC in flight is never refused for it.
    () => (isRealDay(waiver.until) ? null : `${where} until is not a date`),
    () => (lineOk(waiver.reason, MAX_REASON) ? null : `${where} reason is invalid`),
    () => (lineOk(waiver.approvedBy, MAX_APPROVED_BY) ? null : `${where} approvedBy is invalid`),
    () => waiverUrlError(waiver.url),
  );

/** The 6.5 validation: an error text (a 400) or null. */
function waiversError(body) {
  const bad = firstError(
    () => shape(body, "the waivers", ["revision", "waivers"]),
    () => (isInt(body.revision, 0, Number.MAX_SAFE_INTEGER) ? null : "revision must be at least 0"),
    () => (Array.isArray(body.waivers) && body.waivers.length <= MAX_WAIVERS ? null : "waivers must be a list of at most 1000"),
  );
  if (bad !== null) return bad;
  const seen = new Set();
  for (const [index, waiver] of body.waivers.entries()) {
    const error = waiverError(waiver, `waivers[${index}]`);
    if (error !== null) return error;
    const identity = assetKey(waiver.entity);
    if (seen.has(identity)) return `waivers[${index}] names an entity twice`;
    seen.add(identity);
  }
  return null;
}

// ---- the answers ---------------------------------------------------------------------------------------------------------------------------

/**
 * One bounded JSON answer; problem answers carry a fixed title and never anything of the request. Every answer closes its connection: Node
 * drops an idle keep-alive connection after 5 s, and the app's client (which never retries a connection failure, by design) would meet that
 * dead connection on its next push and wait out a 30 s backoff.
 */
function send(res, status, body, type = "application/json") {
  const text = typeof body === "string" ? body : JSON.stringify(body);
  res.writeHead(status, { "content-type": type, "content-length": Buffer.byteLength(text), "cache-control": "no-store", connection: "close" });
  res.end(text);
}

const problem = (res, status, title) => send(res, status, { type: "about:blank", title, status }, "application/problem+json");

/** The bearer check, constant-time over a digest (no length leak). */
function authorized(req) {
  const header = req.headers.authorization ?? "";
  if (!header.startsWith("Bearer ")) return false;
  const digest = (text) => createHash("sha256").update(text).digest();
  return timingSafeEqual(digest(header.slice("Bearer ".length)), digest(key));
}

/** The request body as text, at most `limit` bytes; `null` after answering 413 (the connection is dropped, nothing more is read). */
function readBody(req, res, limit) {
  return new Promise((resolve) => {
    const chunks = [];
    let size = 0;
    req.on("data", (chunk) => {
      size += chunk.length;
      if (size > limit) {
        // Close only once the 413 is out: destroying at once could cut the answer short.
        res.once("finish", () => req.destroy());
        problem(res, 413, "Payload too large");
        resolve(null);
        return;
      }
      chunks.push(chunk);
    });
    req.on("end", () => resolve(Buffer.concat(chunks).toString("utf8")));
    req.on("error", () => resolve(null));
  });
}

/** The parsed JSON body, or `undefined` after answering 400 (not JSON), 413 (over `limit` bytes) or 415. */
async function jsonBody(req, res, limit = MAX_BODY_BYTES) {
  if (!(req.headers["content-type"] ?? "").startsWith("application/json")) return void problem(res, 415, "Unsupported media type");
  const text = await readBody(req, res, limit);
  if (text === null) return undefined;
  try {
    return JSON.parse(text);
  } catch {
    return void problem(res, 400, "The body is not JSON");
  }
}

const PREVIEW_DIAGNOSTIC = {
  code: "UNKNOWN_BLUEPRINT",
  message: "Unknown blueprint in the MATCH clause",
  line: 1,
  column: 8,
  endLine: 1,
  endColumn: 19,
  suggestion: "Did you mean 'service'?",
};

async function preview(req, res) {
  const body = await jsonBody(req, res);
  if (body === undefined) return;
  const bad =
    shape(body, "the preview request", ["query"], ["sampleSize"]) ??
    (body.sampleSize === undefined || isInt(body.sampleSize, 0, 50) ? null : "sampleSize must be 0 to 50");
  if (bad !== null) return problem(res, 400, "The preview request is invalid");
  const query = typeof body.query === "string" ? body.query : "";
  if (query.includes("__DENY__")) return problem(res, 401, "Unauthorized");
  if (query.includes("__DOWN__")) return problem(res, 503, "Service unavailable");
  const answer = fixture("preview-response.json");
  // A blank or over-long query is a diagnostic with a 200 (not a 400), as is a marked one: every count is 0 and the sample empty then.
  if (query.includes("__DIAG__") || query.trim() === "" || query.length > MAX_QUERY_LENGTH) {
    return send(res, 200, { ...answer, diagnostics: [PREVIEW_DIAGNOSTIC], total: 0, byBlueprint: [], byTeam: [], undetermined: 0, sample: [] });
  }
  answer.sample = answer.sample.slice(0, body.sampleSize ?? 20);
  return send(res, 200, answer);
}

async function putRule(req, res, ruleKey) {
  if (!RULE_KEY.test(ruleKey)) return problem(res, 400, "The rule key is invalid");
  const doc = await jsonBody(req, res);
  if (doc === undefined) return;
  if (ruleError(doc, ruleKey) !== null) return problem(res, 400, "The rule is invalid");
  if (doc.scope.query.includes("__SLOW_PUSH__")) await new Promise((resolve) => setTimeout(resolve, SLOW_PUSH_MILLIS));
  const held = rules.get(ruleKey);
  // Last-writer-wins: an equal or lower revision changes nothing and answers with the STORED one.
  if (held !== undefined && doc.revision <= held.revision) return send(res, 200, { key: ruleKey, revision: held.revision, applied: false, scopeHealth: null });
  rules.set(ruleKey, { revision: doc.revision, doc });
  return send(res, 200, { key: ruleKey, revision: doc.revision, applied: true, scopeHealth: null });
}

/**
 * The waiver set of a rule (6.5): 400 for a bad key or body, 413 over 4 MiB, 404 when no rule was ever pushed under the key (a rule pushed as
 * deleted keeps its row, so the closing `[]` is a 200), else last-writer-wins on the set's own `revision`: an equal or lower one changes nothing
 * and answers with the STORED one (H-CR-3).
 */
async function putWaivers(req, res, ruleKey) {
  if (!RULE_KEY.test(ruleKey)) return problem(res, 400, "The rule key is invalid");
  const body = await jsonBody(req, res, MAX_WAIVER_BODY_BYTES);
  if (body === undefined) return;
  if (waiversError(body) !== null) return problem(res, 400, "The waivers are invalid");
  if (!rules.has(ruleKey)) return problem(res, 404, "Not found");
  const held = waiverSets.get(ruleKey);
  if (held !== undefined && body.revision <= held.revision) return send(res, 200, { key: ruleKey, revision: held.revision, applied: false });
  waiverSets.set(ruleKey, { revision: body.revision, waivers: body.waivers });
  return send(res, 200, { key: ruleKey, revision: body.revision, applied: true });
}

/** A rule's read: the pushed rule, or 404 (answered here) until it is pushed. */
function heldRule(res, ruleKey) {
  const held = RULE_KEY.test(ruleKey) ? rules.get(ruleKey) : undefined;
  if (held === undefined) problem(res, 404, "Not found");
  return held;
}

/** The summary: the fixture with the held revision; a rule that is no longer ACTIVE has closed its records, so every count is 0. */
function summary(res, ruleKey) {
  const held = heldRule(res, ruleKey);
  if (held === undefined) return;
  const answer = { ...fixture("summary.json"), key: ruleKey, revision: held.revision, lastReconciledAt: Date.now() };
  if (held.doc.status !== "ACTIVE") {
    return send(res, 200, { ...answer, total: 0, byStatus: Object.fromEntries(Object.keys(answer.byStatus).map((name) => [name, 0])), byTeam: [], undetermined: 0 });
  }
  return send(res, 200, answer);
}

const STATUSES = ["COMPLIANT", "NON_COMPLIANT", "ADOPTING", "EXEMPT", "NOT_APPLICABLE", "UNKNOWN", "STALE"];
const FAKE_EVIDENCE_HOST = "evidence.e2e.test";
const DAY_MILLIS = 24 * 60 * 60 * 1000;

/** The UTC day (`YYYY-MM-DD`) `days` from now: negative is the past. */
const utcDay = (days) => new Date(Date.now() + days * DAY_MILLIS).toISOString().slice(0, 10);

/**
 * A MANUAL rule's four records, worst first as 6.7 sorts them (status severity, then identifier), derived from the fixture's one row (its
 * team, mode and shape are kept; entities and results are the fake's). Not the fixture's data apart from its own row, and only for e2e.
 */
function manualRows(fixtureRow) {
  const base = { ...fixtureRow, waiver: null, freshUntil: null };
  const entity = (id, identifier, title) => ({ ...fixtureRow.entity, id, identifier, title });
  return [
    {
      ...base,
      entity: entity(311, "payments-api", "Payments API"),
      status: "NON_COMPLIANT",
      latest: { verdict: "FAIL", checkedAt: Date.now() - 20 * DAY_MILLIS, evidenceUrl: `https://${FAKE_EVIDENCE_HOST}/reviews/991`, reporter: "Rita Reviewer" },
      dueOn: utcDay(60),
    },
    {
      ...base,
      entity: entity(313, "ledger-batch", "Ledger batch"),
      status: "STALE",
      latest: { verdict: "PASS", checkedAt: Date.now() - 93 * DAY_MILLIS, evidenceUrl: null, reporter: "Sam Auditor" },
      dueOn: utcDay(-3),
    },
    { ...base, entity: entity(314, "notify-worker", "Notify worker"), status: "UNKNOWN", latest: null, dueOn: null },
    fixtureRow,
  ];
}

/**
 * An AUTOMATED rule's four records, worst first as 6.7 sorts them (status severity, then identifier), derived from the fixture's one row
 * (its NON_COMPLIANT result, re-dated to now); the runner is `ci-archunit` throughout. Only for e2e.
 */
function automatedRows(fixtureRow) {
  const base = { ...fixtureRow, waiver: null, dueOn: null, mode: "AUTOMATED" };
  const entity = (id, identifier, title) => ({ ...fixtureRow.entity, id, identifier, title });
  const reporter = "ci-archunit";
  return [
    {
      ...base,
      status: "NON_COMPLIANT",
      latest: { ...fixtureRow.latest, checkedAt: Date.now() - 2 * DAY_MILLIS },
      freshUntil: Date.now() + 5 * DAY_MILLIS,
    },
    {
      ...base,
      entity: entity(313, "ledger-batch", "Ledger batch"),
      status: "STALE",
      latest: { verdict: "PASS", checkedAt: Date.now() - 10 * DAY_MILLIS, evidenceUrl: null, reporter },
      freshUntil: Date.now() - 3 * DAY_MILLIS,
    },
    {
      ...base,
      entity: entity(314, "notify-worker", "Notify worker"),
      status: "UNKNOWN",
      latest: { verdict: "ERROR", checkedAt: Date.now() - DAY_MILLIS, evidenceUrl: null, reporter },
      freshUntil: null,
    },
    {
      ...base,
      entity: entity(315, "search-api", "Search API"),
      status: "COMPLIANT",
      latest: { verdict: "PASS", checkedAt: Date.now() - DAY_MILLIS, evidenceUrl: `https://${FAKE_EVIDENCE_HOST}/runs/992`, reporter },
      freshUntil: Date.now() + 6 * DAY_MILLIS,
    },
  ];
}

/** Worst first, as 6.7 sorts a rule's records: status severity, then identifier. */
const SEVERITY = ["NON_COMPLIANT", "STALE", "UNKNOWN", "ADOPTING", "EXEMPT", "NOT_APPLICABLE", "COMPLIANT"];

/**
 * The row of an asset the held rule overrides: the override's mode with the date that mode carries (a manual row a `dueOn`, an automated one a
 * `freshUntil`), made up from the row's status the way the derived rows are (a stale one is 3 days past, a never-run one has none).
 */
function overridden(row, override) {
  if (override === undefined || override.mode === row.mode) return row;
  // A stale row is 3 days past its date, one never run (UNKNOWN) has none, any other has one ahead.
  const days = { STALE: -3, UNKNOWN: null }[row.status];
  if (override.mode === "MANUAL") {
    const dueOn = days === null ? null : utcDay(days ?? 60);
    return { ...row, mode: "MANUAL", freshUntil: null, dueOn };
  }
  const freshUntil = days === null ? null : Date.now() + (days ?? 5) * DAY_MILLIS;
  return { ...row, mode: "AUTOMATED", dueOn: null, freshUntil };
}

/**
 * The rows of a held ACTIVE rule as Toadie would show them: each takes its asset's override mode, and an asset with a waiver in force (6.5: `until`
 * today or later, the asset matched case-insensitively) is EXEMPT carrying the T-CR-6 `waiver` object, its dates null and its mode and latest result
 * as they were. Re-sorted worst first, Exempt and Not applicable just above Compliant.
 */
function withWaiversAndOverrides(rows, held, ruleKey) {
  const overrides = new Map(held.doc.overrides.map((override) => [assetKey(override.entity), override]));
  const today = utcDay(0);
  const inForce = new Map((waiverSets.get(ruleKey)?.waivers ?? []).filter((waiver) => waiver.until >= today).map((waiver) => [assetKey(waiver.entity), waiver]));
  return rows
    .map((row) => {
      const identity = assetKey(row.entity);
      const derived = overridden(row, overrides.get(identity));
      const waiver = inForce.get(identity);
      if (waiver === undefined) return derived;
      const { waiverId, until, reason, approvedBy, url } = waiver;
      return { ...derived, status: "EXEMPT", freshUntil: null, dueOn: null, waiver: { waiverId, until, reason, approvedBy, url } };
    })
    .sort((a, b) => SEVERITY.indexOf(a.status) - SEVERITY.indexOf(b.status) || a.entity.identifier.localeCompare(b.entity.identifier, "en"));
}

function records(res, ruleKey, params) {
  const held = heldRule(res, ruleKey);
  if (held === undefined) return;
  const status = params.get("status");
  const page = Number(params.get("page") ?? 1);
  const pageSize = Number(params.get("pageSize") ?? 50);
  if ((status !== null && !STATUSES.includes(status)) || !isInt(page, 1, Number.MAX_SAFE_INTEGER) || !isInt(pageSize, 1, 100)) {
    return problem(res, 400, "The records query is invalid");
  }
  const manual = held.doc.enforcement.mode === "MANUAL";
  const answer = fixture(manual ? "records-page-manual.json" : "records-page.json");
  // A rule no longer ACTIVE has closed its records, as its summary's zero counts say.
  const derived = manual ? manualRows(answer.items[0]) : automatedRows(answer.items[0]);
  const open = held.doc.status === "ACTIVE" ? withWaiversAndOverrides(derived, held, ruleKey) : [];
  const team = params.get("team");
  const matching = open.filter((item) => (status === null || item.status === status) && (team === null || item.entity.team === team));
  // Real paging: `total` counts every match, `items` is the requested page of them.
  const items = matching.slice((page - 1) * pageSize, page * pageSize);
  return send(res, 200, { ...answer, items, total: matching.length, page, pageSize });
}

async function route(req, res) {
  const url = new URL(req.url ?? "/", "http://fake-toadie");
  if (url.pathname === "/health") return send(res, 200, { status: "ok" });
  if (!url.pathname.startsWith(`${CONTRACT}/`)) return problem(res, 404, "Not found");
  if (!authorized(req)) return problem(res, 401, "Unauthorized");
  const path = url.pathname.slice(CONTRACT.length);
  const rule = /^\/rules\/([^/]+)(\/summary|\/records|\/waivers)?$/.exec(path);
  if (path === "/scope/preview" && req.method === "POST") return preview(req, res);
  if (rule !== null && rule[2] === undefined && req.method === "PUT") return putRule(req, res, rule[1]);
  if (rule !== null && rule[2] === "/waivers" && req.method === "PUT") return putWaivers(req, res, rule[1]);
  if (rule !== null && rule[2] === "/summary" && req.method === "GET") return summary(res, rule[1]);
  if (rule !== null && rule[2] === "/records" && req.method === "GET") return records(res, rule[1], url.searchParams);
  // `GET /rules/{key}` (the stored document) is not served: the app never reads it back.
  return problem(res, path === "/scope/preview" || rule !== null ? 405 : 404, "Not found");
}

const server = createServer((req, res) => {
  // One line a request: method, the path with no query string (a scope query never travels in a path) and the status.
  res.on("finish", () => console.log(`${req.method} ${(req.url ?? "").split("?")[0]} ${res.statusCode}`));
  route(req, res).catch(() => problem(res, 500, "Internal error"));
});
// A slow or stalled client never holds a connection for long.
server.requestTimeout = 15_000;
server.headersTimeout = 10_000;
server.listen(port, host, () => console.log(`fake-toadie listening on ${host}:${port}`));

for (const signal of ["SIGTERM", "SIGINT"]) process.on(signal, () => server.close(() => process.exit(0)));
