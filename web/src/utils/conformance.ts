import type { MantineColor } from "@mantine/core";
import type { ParseKeys } from "i18next";
import type { AdrResponse } from "../api/adrs";
import type { components } from "../api/schema";

// What the conformance UI may do with Toadie's data (`adr-model.md` "Applies to and enforcement", the C4 audit): it is another trust domain,
// so every string is rendered as a React text node (never markup, never inside an i18n template), a status, mode, verdict, scope health or
// diagnostic code is an OPEN string looked up in a Map with a neutral fallback, and a count or a length is clamped before it is drawn.

export type ConformanceStatus = components["schemas"]["ConformanceStatus"];

/** The six statuses the summary always carries, in the order the table lists them (worst first, as Toadie's records are). */
export const CONFORMANCE_STATUSES: readonly ConformanceStatus[] = ["NON_COMPLIANT", "STALE", "UNKNOWN", "ADOPTING", "EXEMPT", "COMPLIANT"];

/** teal = success, red = blocking, cyan = in progress, orange = warning, gray = neutral (the app-wide colour vocabulary). */
const STATUS_VIEW: ReadonlyMap<string, { color: MantineColor; label: ParseKeys }> = new Map([
  ["COMPLIANT", { color: "teal", label: "conformance.status.COMPLIANT" }],
  ["NON_COMPLIANT", { color: "red", label: "conformance.status.NON_COMPLIANT" }],
  ["ADOPTING", { color: "cyan", label: "conformance.status.ADOPTING" }],
  ["EXEMPT", { color: "gray", label: "conformance.status.EXEMPT" }],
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
const MAX_COUNT = 999_999_999;

/** A count as text: a non-number or negative reads 0, a whole number is kept, an absurd one is capped with a plus. */
export function formatCount(value: unknown): string {
  if (typeof value !== "number" || !Number.isFinite(value) || value < 0) return "0";
  const whole = Math.trunc(value);
  return whole > MAX_COUNT ? `${MAX_COUNT}+` : String(whole);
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

/** The largest epoch-millisecond value a JavaScript `Date` holds; `Intl.DateTimeFormat` throws a RangeError beyond it. */
const MAX_TIME = 8.64e15;

/** A Toadie time (epoch milliseconds) the date formatter can take, or null: a non-number, a non-finite one or one outside `Date`'s range. */
export function safeToadieTime(value: unknown): number | null {
  return typeof value === "number" && Number.isFinite(value) && Math.abs(value) <= MAX_TIME ? value : null;
}

/**
 * A team's per-status counts as the table draws them: the six statuses we know, in table order and only where the team has assets there,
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
