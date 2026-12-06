import type { components } from "../api/schema";
import { jsonResponse } from "./http";

type Summary = components["schemas"]["ConformanceSummary"];
type ConformanceRecord = components["schemas"]["ConformanceRecord"];

/** Toadie's summary of a rule over 140 assets; `overrides` laid over it. */
export const SUMMARY: Summary = {
  revision: 7,
  scopeHealth: null,
  lastReconciledAt: Date.UTC(2026, 10, 29, 9, 15),
  total: 140,
  byStatus: { COMPLIANT: 112, NON_COMPLIANT: 9, ADOPTING: 0, EXEMPT: 3, NOT_APPLICABLE: 0, UNKNOWN: 10, STALE: 6 },
  byTeam: [{ team: "payments", total: 12, byStatus: { COMPLIANT: 10, NON_COMPLIANT: 2 } }],
  undetermined: 9,
};

/** `GET /adrs/{id}/conformance`: the answer for a pushed rule (or, with `pushed` false, for one Toadie does not hold yet). */
export const summaryAnswer = (summary: unknown = SUMMARY, pushed = true, ruleUrl: string | null = null) =>
  jsonResponse(200, { key: "ADR-0001", pushed, summary: pushed ? summary : null, ruleUrl });

/** One record of a manual rule, as the proxy serves it (`overrides` laid over it). */
export function recordFixture(overrides: Partial<ConformanceRecord> = {}): ConformanceRecord {
  return {
    entity: { id: 1, blueprint: "service", identifier: "checkout", title: "Checkout service", team: "payments" },
    status: "COMPLIANT",
    mode: "MANUAL",
    enteredAt: Date.UTC(2026, 9, 1),
    latest: { verdict: "PASS", checkedAt: Date.UTC(2026, 10, 20, 9, 15), reporter: "Ann Reviewer", evidenceUrl: null },
    freshUntil: null,
    dueOn: null,
    waiver: null,
    entityUrl: null,
    ...overrides,
  };
}

/** One record of an AUTOMATED rule (no `dueOn`, a `freshUntil` instant): a runner's PASS 1 day ago that stays fresh for 6 more days, `overrides` laid over it. */
export function automatedRecordFixture(overrides: Partial<ConformanceRecord> = {}): ConformanceRecord {
  const DAY = 86_400_000;
  return recordFixture({
    mode: "AUTOMATED",
    latest: { verdict: "PASS", checkedAt: Date.UTC(2026, 10, 28, 9, 15), reporter: "ci-archunit", evidenceUrl: null },
    freshUntil: Date.UTC(2026, 10, 28, 9, 15) + 6 * DAY,
    dueOn: null,
    ...overrides,
  });
}

/** `GET /adrs/{id}/conformance/records`: one page of the envelope. */
export const recordsAnswer = (items: unknown[], extra: { page?: number; pageSize?: number; total?: number } = {}) =>
  jsonResponse(200, { items, page: extra.page ?? 1, pageSize: extra.pageSize ?? 10, total: extra.total ?? items.length });

export const isRecordsRequest = (url: string) => url.includes("/conformance/records");
