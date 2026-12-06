import type { MantineColor } from "@mantine/core";
import type { QueryClient } from "@tanstack/react-query";
import type { ParseKeys, TFunction } from "i18next";
import type { AdrEnforcementMode, AdrResponse } from "../api/adrs";
import type { components } from "../api/schema";
import { browserTimeZone, formatDateTime } from "./formatDate";
import { isValidIsoDate } from "./isoDate";

// What the conformance UI may do with Toadie's data (`adr-model.md` "Applies to and enforcement", the C4 audit): it is another trust domain,
// so every string is rendered as a React text node (never markup, never inside an i18n template), a status, mode, verdict, scope health or
// diagnostic code is an OPEN string looked up in a Map with a neutral fallback, and a count or a length is clamped before it is drawn.

export type ConformanceStatus = components["schemas"]["ConformanceStatus"];

/** The seven statuses the summary always carries, in the order the table lists them (worst first, as Toadie's records are). */
export const CONFORMANCE_STATUSES: readonly ConformanceStatus[] = ["NON_COMPLIANT", "STALE", "UNKNOWN", "ADOPTING", "EXEMPT", "NOT_APPLICABLE", "COMPLIANT"];

/** teal = success, red = blocking, cyan = in progress, orange = warning, gray = neutral (the app-wide colour vocabulary). */
const STATUS_VIEW: ReadonlyMap<string, { color: MantineColor; label: ParseKeys }> = new Map([
  ["COMPLIANT", { color: "teal", label: "conformance.status.COMPLIANT" }],
  ["NON_COMPLIANT", { color: "red", label: "conformance.status.NON_COMPLIANT" }],
  ["ADOPTING", { color: "cyan", label: "conformance.status.ADOPTING" }],
  ["EXEMPT", { color: "gray", label: "conformance.status.EXEMPT" }],
  // The automated check found that it does not apply to the asset (A-CR-1): neutral, like an exempt one, but nobody waived anything.
  ["NOT_APPLICABLE", { color: "gray", label: "conformance.status.NOT_APPLICABLE" }],
  ["UNKNOWN", { color: "gray", label: "conformance.status.UNKNOWN" }],
  ["STALE", { color: "orange", label: "conformance.status.STALE" }],
]);

/** A status token from Toadie: its colour and words when it is one of ours, neutral gray and "Other status" when it is not. */
export function statusView(token: string): { color: MantineColor; label: ParseKeys } {
  return STATUS_VIEW.get(token) ?? { color: "gray", label: "conformance.status.other" };
}

const HEALTH_VIEW: ReadonlyMap<string, { color: MantineColor; label: ParseKeys }> = new Map([
  ["SCOPE_INVALID", { color: "orange", label: "conformance.panel.health.SCOPE_INVALID" }],
  ["SCOPE_EMPTY", { color: "orange", label: "conformance.panel.health.SCOPE_EMPTY" }],
  ["SCOPE_TOO_LARGE", { color: "orange", label: "conformance.panel.health.SCOPE_TOO_LARGE" }],
  ["SCOPE_DROPPED", { color: "gray", label: "conformance.panel.health.SCOPE_DROPPED" }],
  ["SCOPE_EVALUATION_FAILED", { color: "orange", label: "conformance.panel.health.SCOPE_EVALUATION_FAILED" }],
]);

/** Toadie's `scopeHealth` token: known ones have words, any other is shown neutrally as the token itself (`label` null). */
export function healthView(token: string): { color: MantineColor; label: ParseKeys | null } {
  return HEALTH_VIEW.get(token) ?? { color: "gray", label: null };
}

const DIAGNOSTIC_LABEL: ReadonlyMap<string, ParseKeys> = new Map([
  ["UNKNOWN_BLUEPRINT", "conformance.preview.code.UNKNOWN_BLUEPRINT"],
  ["SYNTAX_ERROR", "conformance.preview.code.SYNTAX_ERROR"],
  ["BINDING_LIMIT", "conformance.preview.code.BINDING_LIMIT"],
  ["WORKSPACE_TOO_LARGE", "conformance.preview.code.WORKSPACE_TOO_LARGE"],
  ["DEADLINE_EXCEEDED", "conformance.preview.code.DEADLINE_EXCEEDED"],
  ["UNKNOWN", "conformance.preview.code.UNKNOWN"],
]);

/** The words of a diagnostic code, or null for a code this build does not know (the caller shows the clamped token). */
export function diagnosticLabel(code: string): ParseKeys | null {
  return DIAGNOSTIC_LABEL.get(code) ?? null;
}

/** Counts above this read as `999999999+`: a count is a number of assets, so anything larger is a broken answer, not a figure to print. */
export const MAX_COUNT = 999_999_999;

/** A count as text: a non-number or negative reads 0, a whole number is kept, an absurd one is capped with a plus. */
export function formatCount(value: unknown): string {
  if (typeof value !== "number" || !Number.isFinite(value) || value < 0) return "0";
  const whole = Math.trunc(value);
  return whole > MAX_COUNT ? `${MAX_COUNT}+` : String(whole);
}

/** A whole, non-negative number of rows (a page total) from Toadie's value: anything that is not a finite number is 0. Never clamped, unlike `formatCount`, which draws. */
export function wholeCount(value: unknown): number {
  return typeof value === "number" && Number.isFinite(value) ? Math.max(0, Math.trunc(value)) : 0;
}

/** A small integer position (a line, a column), or null when it is not one: never printed unclamped. */
export function position(value: unknown): number | null {
  return typeof value === "number" && Number.isInteger(value) && value >= 0 && value <= 1_000_000 ? value : null;
}

/** Toadie's text cut to `max` characters (a missing or non-string value is empty), so one huge string cannot take over the page. */
export function clampText(value: unknown, max: number): string {
  if (typeof value !== "string") return "";
  const chars = Array.from(value);
  return chars.length > max ? `${chars.slice(0, max).join("")}…` : value;
}

/** The largest waiver id there can be (the spec's int32): a record naming a bigger one names no waiver of ours. */
export const MAX_WAIVER_ID = 2_147_483_647;

/**
 * The waiver a record carries (`{waiverId, until}`), when both halves are fit to draw: a real `YYYY-MM-DD` day and a whole waiver id in
 * 1..2^31-1 (the day is Toadie's text and the id builds a link of ours). Anything else (absent, a half, a wrong type, an impossible day) is
 * null, and the row then draws nothing about it. Never the object's other members: only these two are read.
 */
export function recordWaiver(waiver: unknown): { waiverId: number; until: string } | null {
  if (typeof waiver !== "object" || waiver === null) return null;
  const { waiverId, until } = waiver as { waiverId?: unknown; until?: unknown };
  if (typeof until !== "string" || !isValidIsoDate(until)) return null;
  if (typeof waiverId !== "number" || !Number.isInteger(waiverId) || waiverId < 1 || waiverId > MAX_WAIVER_ID) return null;
  return { waiverId, until };
}

/** At most this many rows of a Toadie list are drawn (the server already caps them: 50 diagnostics, 100 groups, 20 sample rows). */
export const MAX_DIAGNOSTIC_ROWS = 50;
export const MAX_GROUP_ROWS = 100;
export const MAX_SAMPLE_ROWS = 20;

/** The one scope query the server accepts at most (`adr-model.md`): characters, as the form counts them. */
export const MAX_SCOPE_QUERY_LENGTH = 2000;

/** Whether the Applies to tab exists: the integration is on, or the ADR holds a scope that a switched-off deployment must let its editors remove. */
export function hasAppliesToTab(adr: AdrResponse): boolean {
  return adr.conformanceEnabled || adr.scopeQuery !== null;
}

/** The modes an ADR's rule uses: its own enforcement mode plus the mode of every per-asset override, each once (what its Stale count means). */
export function enforcementModes(adr: Pick<AdrResponse, "enforcement" | "overrides">): AdrEnforcementMode[] {
  return [...new Set<AdrEnforcementMode>([...(adr.enforcement ? [adr.enforcement.mode] : []), ...adr.overrides.map((o) => o.mode)])];
}

/** The one-line legend that says what Stale means for these modes (a manual review overdue, an old automated result, or either), null for none. */
export function staleLegendKey(modes: readonly AdrEnforcementMode[]): ParseKeys | null {
  const manual = modes.includes("MANUAL");
  const automated = modes.includes("AUTOMATED");
  if (manual && automated) return "conformance.panel.staleLegendBoth";
  if (manual) return "conformance.panel.staleLegendManual";
  return automated ? "conformance.panel.staleLegendAutomated" : null;
}

/** The largest epoch-millisecond value a JavaScript `Date` holds; `Intl.DateTimeFormat` throws a RangeError beyond it. */
const MAX_TIME = 8.64e15;

/** A Toadie time (epoch milliseconds) the date formatter can take, or null: a non-number, a non-finite one or one outside `Date`'s range. */
export function safeToadieTime(value: unknown): number | null {
  return typeof value === "number" && Number.isFinite(value) && Math.abs(value) <= MAX_TIME ? value : null;
}

/**
 * A team's per-status counts as the table draws them: the seven statuses we know, in table order and only where the team has assets there,
 * plus ONE sum for every other key Toadie sent (its own enum may grow). Only whole non-negative counts add up; the figures are clamped when drawn.
 */
export function teamStatusParts(byStatus: Record<string, unknown>): { known: { status: ConformanceStatus; count: number }[]; other: number } {
  const count = (value: unknown) => (typeof value === "number" && Number.isFinite(value) && value > 0 ? Math.trunc(value) : 0);
  const known = CONFORMANCE_STATUSES.filter((status) => Object.hasOwn(byStatus, status))
    .map((status) => ({ status, count: count(byStatus[status]) }))
    .filter((part) => part.count > 0);
  const other = Object.entries(byStatus)
    .filter(([status]) => !(CONFORMANCE_STATUSES as readonly string[]).includes(status))
    .reduce((sum, [, value]) => sum + count(value), 0);
  return { known, other };
}

const VERDICT_VIEW: ReadonlyMap<string, { color: MantineColor; label: ParseKeys }> = new Map([
  ["PASS", { color: "teal", label: "conformance.review.verdict.PASS" }],
  ["FAIL", { color: "red", label: "conformance.review.verdict.FAIL" }],
  ["NOT_APPLICABLE", { color: "gray", label: "conformance.review.verdict.NOT_APPLICABLE" }],
  // The check itself failed to run: a warning, not a failed result (the record reads UNKNOWN until a PASS, FAIL or NOT_APPLICABLE arrives).
  ["ERROR", { color: "orange", label: "conformance.review.verdict.ERROR" }],
]);

/** A runner's verdict token: ours get their colour and words, any other is neutral gray and shown as the token itself (`label` null). */
export function verdictView(token: unknown): { color: MantineColor; label: ParseKeys | null } {
  return (typeof token === "string" ? VERDICT_VIEW.get(token) : undefined) ?? { color: "gray", label: null };
}

const DAY_MS = 24 * 60 * 60 * 1000;

/**
 * Whole UTC calendar days from today to a review's `dueOn` (`YYYY-MM-DD`): 0 on the due day itself, negative once it has passed. Both
 * sides are UTC dates, so the answer does not depend on the viewer's time zone. `null` for a value that is not a real date (Toadie's
 * `dueOn` is an open string). Ported from Toadie's `utils/conformance.ts`.
 */
export function daysUntilDue(dueOn: unknown, now = Date.now()): number | null {
  if (typeof dueOn !== "string") return null;
  const match = /^(\d{4})-(\d{2})-(\d{2})$/.exec(dueOn);
  if (!match) return null;
  const [year, month, day] = [Number(match[1]), Number(match[2]), Number(match[3])];
  const due = new Date(Date.UTC(year, month - 1, day));
  if (due.getUTCFullYear() !== year || due.getUTCMonth() !== month - 1 || due.getUTCDate() !== day) return null;
  const today = Math.floor(now / DAY_MS) * DAY_MS;
  return Math.round((due.getTime() - today) / DAY_MS);
}

/**
 * The review-due line of a record, chosen by the STATUS first so the badge and the text never contradict each other: `STALE` is always
 * "overdue" (with the day count once the UTC date shows it), any other status reads "due today" / "due in N days", so a browser clock
 * that runs ahead cannot turn a compliant row overdue. `null` when there is nothing to say (an automated record has no `dueOn`, an
 * exempt one is not reviewed, a `dueOn` that is not a real date). Ported from Toadie's `reviewDue`.
 */
export function reviewDue(status: string, dueOn: unknown, t: TFunction, now = Date.now()): { text: string; overdue: boolean } | null {
  if (dueOn === null || dueOn === undefined || status === "EXEMPT") return null;
  const days = daysUntilDue(dueOn, now);
  if (days === null) return null;
  if (status === "STALE") {
    return { text: days < 0 ? t("conformance.review.overdue", { count: -days }) : t("conformance.review.overdueNoCount"), overdue: true };
  }
  return { text: days <= 0 ? t("conformance.review.dueToday") : t("conformance.review.due", { count: days }), overdue: false };
}

/**
 * The freshness line of an AUTOMATED record, chosen by the STATUS first, as `reviewDue` is, so the badge and the text never contradict
 * each other and the browser clock decides nothing: `STALE` reads "out of date since <when>", any other status "fresh until <when>".
 * `freshUntil` is an INSTANT (epoch milliseconds), drawn as a date and time in the reader's zone. `null` when there is nothing to say:
 * no usable `freshUntil` (a manual record, or an automated one with no decisive result (PASS, FAIL or NOT_APPLICABLE) yet; a STALE one without it cannot occur) or an
 * exempt record.
 */
export function resultFresh(status: string, freshUntil: unknown, t: TFunction): { text: string; stale: boolean } | null {
  const until = safeToadieTime(freshUntil);
  if (until === null || until <= 0 || !Number.isSafeInteger(until) || status === "EXEMPT") return null;
  const when = formatDateTime(until, browserTimeZone());
  return status === "STALE" ? { text: t("conformance.review.outOfDate", { when }), stale: true } : { text: t("conformance.review.freshUntil", { when }), stale: false };
}

/** The records page size: small enough for a narrow tab, and a page is one call to Toadie. */
export const RECORDS_PAGE_SIZE = 10;

/** The longest team name the records filter accepts (the server's bound, in characters). */
const MAX_TEAM_FILTER = 200;

/**
 * The teams the records filter offers, from the summary's own breakdown: only a name of 1 to 200 characters on one line (a longer or
 * multi-line name would be a 400 from our own validation, not an answer), each once, in the summary's order.
 */
export function teamFilterOptions(byTeam: readonly { team: string | null }[]): string[] {
  const names = byTeam
    .slice(0, MAX_GROUP_ROWS)
    .map((entry) => entry.team)
    .filter((team): team is string => typeof team === "string" && Array.from(team).length >= 1 && Array.from(team).length <= MAX_TEAM_FILTER && !/[\p{Cc}\u2028\u2029]/u.test(team));
  return [...new Set(names)];
}

/**
 * Marks the SUMMARY queries (`["conformance", id]`, one ADR's or every ADR's) stale and asks again for the mounted ones, and ONLY those: the
 * records under `["conformance", id, "records", ...]` follow the new summary (the panel remounts them), because the server lets a user
 * have one call to Toadie in flight, and a summary and a page asked together make one of them `toadie-busy`.
 */
export function invalidateConformanceSummary(queryClient: QueryClient, id?: number): Promise<void> {
  return queryClient.invalidateQueries({
    predicate: ({ queryKey }) => queryKey[0] === "conformance" && queryKey.length === 2 && (id === undefined || queryKey[1] === id),
  });
}

/** The longest address any link may have (the origin check allows 2048; the server's evidence bound, 2000, is tighter): longer is not a link. */
const MAX_WEB_LINK = 2048;
/** A DNS name is at most 253 characters of labels of at most 63 (the server's `isDnsName`, which the evidence host passed). */
const MAX_HOST_LENGTH = 253;
const MAX_HOST_LABEL = 63;
/** The tail of a host a label keeps: the registrable part and the TLD sit at the END, where a lookalike prefix cannot hide them. */
const HOST_LABEL_TAIL = 60;
// Exactly two slashes, then the host: browsers repair `https:///host` and `https:/host`, so what is checked would not be what is opened.
const WEB_LINK_START = /^https?:\/\/[^/?#]/i;
// Whitespace, controls and backslashes anywhere: the browser would repair or reinterpret them, so what is checked is not what is opened.
const WEB_LINK_FORBIDDEN = /[\s\p{Cc}\\]/u;
// Anything outside ASCII: an IDN host would be punycoded by `URL` into something the reader never saw, and the server refuses it too.
const NON_ASCII = /\P{ASCII}/u;

declare const webLinkBrand: unique symbol;

/** What [webLink] returns: the only thing `ConformanceLink` accepts, so an unchecked address can never become an `href`. */
export type WebLink = { readonly href: string; readonly host: string; readonly [webLinkBrand]: true };

/**
 * The ONE gate every address that came from Toadie, or from a URL it made us build, passes before it becomes an `href`: it is returned
 * (normalised, with its host for the label) only when the RAW text is ASCII and starts with `http://` or `https://` (no leading space, no
 * `javascript:`, `data:`, `https:foo` or scheme-relative form), holds no whitespace, control character or backslash, has a host of at most
 * 253 characters whose labels are at most 63, and has no credentials (`user@`, even an empty one). Anything else is null: the caller draws
 * the text and no link.
 */
export function webLink(raw: unknown): WebLink | null {
  if (typeof raw !== "string" || raw.length > MAX_WEB_LINK || !WEB_LINK_START.test(raw) || WEB_LINK_FORBIDDEN.test(raw) || NON_ASCII.test(raw)) {
    return null;
  }
  const authority = raw.slice(raw.indexOf("//") + 2).split(/[/?#]/, 1)[0] ?? "";
  if (authority.includes("@")) return null;
  let url: URL;
  try {
    url = new URL(raw);
  } catch {
    return null;
  }
  const hostFits = url.hostname.length <= MAX_HOST_LENGTH && url.hostname.split(".").every((label) => label.length <= MAX_HOST_LABEL);
  if ((url.protocol !== "http:" && url.protocol !== "https:") || url.host === "" || url.username !== "" || url.password !== "" || !hostFits) return null;
  return { href: url.href, host: url.host } as WebLink;
}

/**
 * A host as a label: whole when it fits, else "…" and its LAST characters (never the head, which `clampText` would keep: a long
 * attacker-chosen prefix must not push the real registrable name out of sight). The text is plain, for a cell that wraps.
 */
export function hostLabel(host: unknown): string {
  if (typeof host !== "string") return "";
  const chars = Array.from(host);
  return chars.length > HOST_LABEL_TAIL ? `…${chars.slice(-HOST_LABEL_TAIL).join("")}` : host;
}
