// A fake Toadie for the e2e stack (`docker-compose.yaml`, profile `e2e`): the `conformance/v1` calls Hammurabi makes (scope preview, rule push,
// rule summary, rule records), answered from the contract fixtures (`server/src/test/resources/conformance-contract/v1/`, mounted read-only,
// never edited). Node's built-in `http` only: no dependency. The real joint journey runs against the real Toadie, later.
//
// What it is NOT: a Toadie. It reconciles nothing and invents no data; the counts are the fixtures'. What it DOES keep is the pushed rule per key
// (last-writer-wins on `revision`, in memory), because the panel's "Toadie holds revision N" and the 404-until-pushed rule are what the specs see.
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
import { createHash, timingSafeEqual } from "node:crypto";
import { readFileSync } from "node:fs";
import { createServer } from "node:http";
import { fileURLToPath } from "node:url";

const CONTRACT = "/integration/conformance/v1";
const MAX_BODY_BYTES = 1024 * 1024;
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
  const match = typeof value === "string" ? DAY.exec(value) : null;
  if (match === null) return "enforcement complyBy is not a date";
  const [year, month, day] = [Number(match[1]), Number(match[2]), Number(match[3])];
  const date = new Date(Date.UTC(year, month - 1, day));
  return date.getUTCFullYear() === year && date.getUTCMonth() === month - 1 && date.getUTCDate() === day ? null : "enforcement complyBy is not a date";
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

/** The request body as text, at most MAX_BODY_BYTES; `null` after answering 413 (the connection is dropped, nothing more is read). */
function readBody(req, res) {
  return new Promise((resolve) => {
    const chunks = [];
    let size = 0;
    req.on("data", (chunk) => {
      size += chunk.length;
      if (size > MAX_BODY_BYTES) {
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

/** The parsed JSON body, or `undefined` after answering 400 (not JSON) or 415. */
async function jsonBody(req, res) {
  if (!(req.headers["content-type"] ?? "").startsWith("application/json")) return void problem(res, 415, "Unsupported media type");
  const text = await readBody(req, res);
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

const STATUSES = ["COMPLIANT", "NON_COMPLIANT", "ADOPTING", "EXEMPT", "UNKNOWN", "STALE"];

function records(res, ruleKey, params) {
  const held = heldRule(res, ruleKey);
  if (held === undefined) return;
  const status = params.get("status");
  const page = Number(params.get("page") ?? 1);
  const pageSize = Number(params.get("pageSize") ?? 50);
  if ((status !== null && !STATUSES.includes(status)) || !isInt(page, 1, Number.MAX_SAFE_INTEGER) || !isInt(pageSize, 1, 100)) {
    return problem(res, 400, "The records query is invalid");
  }
  const answer = fixture(held.doc.enforcement.mode === "MANUAL" ? "records-page-manual.json" : "records-page.json");
  // A rule no longer ACTIVE has closed its records, as its summary's zero counts say.
  const open = held.doc.status === "ACTIVE" ? answer.items : [];
  const items = status === null ? open : open.filter((item) => item.status === status);
  return send(res, 200, { ...answer, items, total: items.length, page, pageSize });
}

async function route(req, res) {
  const url = new URL(req.url ?? "/", "http://fake-toadie");
  if (url.pathname === "/health") return send(res, 200, { status: "ok" });
  if (!url.pathname.startsWith(`${CONTRACT}/`)) return problem(res, 404, "Not found");
  if (!authorized(req)) return problem(res, 401, "Unauthorized");
  const path = url.pathname.slice(CONTRACT.length);
  const rule = /^\/rules\/([^/]+)(\/summary|\/records)?$/.exec(path);
  if (path === "/scope/preview" && req.method === "POST") return preview(req, res);
  if (rule !== null && rule[2] === undefined && req.method === "PUT") return putRule(req, res, rule[1]);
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
