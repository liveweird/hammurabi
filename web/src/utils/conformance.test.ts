import { QueryClient } from "@tanstack/react-query";
import { describe, expect, test } from "vitest";
import i18n from "../i18n";
import { adrFixture } from "../test/adrFixtures";
import {
  clampText,
  daysUntilDue,
  diagnosticLabel,
  formatCount,
  hasAppliesToTab,
  healthView,
  invalidateConformanceSummary,
  position,
  reviewDue,
  safeToadieTime,
  statusView,
  teamFilterOptions,
  teamStatusParts,
  verdictView,
  wholeCount,
} from "./conformance";

describe("Toadie's open strings", () => {
  test("a status is looked up in a Map: ours get their colour, any other is neutral gray", () => {
    expect(statusView("COMPLIANT")).toEqual({ color: "teal", label: "conformance.status.COMPLIANT" });
    expect(statusView("NON_COMPLIANT").color).toBe("red");
    expect(statusView("ADOPTING").color).toBe("cyan");
    expect(statusView("STALE").color).toBe("orange");
    expect(statusView("EXEMPT").color).toBe("gray");
    expect(statusView("SOMETHING_NEW")).toEqual({ color: "gray", label: "conformance.status.other" });
    // Object.prototype members are not statuses either.
    expect(statusView("constructor")).toEqual({ color: "gray", label: "conformance.status.other" });
    expect(statusView("__proto__").label).toBe("conformance.status.other");
  });

  test("a scope health token has words when known, else it is shown as itself", () => {
    expect(healthView("SCOPE_INVALID")).toEqual({ color: "orange", label: "conformance.panel.health.SCOPE_INVALID" });
    expect(healthView("SCOPE_DROPPED").color).toBe("gray");
    expect(healthView("SCOPE_FUTURE")).toEqual({ color: "gray", label: null });
  });

  test("a diagnostic code has words when known", () => {
    expect(diagnosticLabel("SYNTAX_ERROR")).toBe("conformance.preview.code.SYNTAX_ERROR");
    expect(diagnosticLabel("MADE_UP")).toBeNull();
    expect(diagnosticLabel("toString")).toBeNull();
  });
});

describe("clamping", () => {
  test("a count is a whole, non-negative, capped number", () => {
    expect(formatCount(12)).toBe("12");
    expect(formatCount(3.9)).toBe("3");
    expect(formatCount(-4)).toBe("0");
    expect(formatCount(Number.NaN)).toBe("0");
    expect(formatCount(Infinity)).toBe("0");
    expect(formatCount("7")).toBe("0");
    expect(formatCount(undefined)).toBe("0");
    expect(formatCount(1e15)).toBe("999999999+");
  });

  test("a page total is a whole non-negative number, never the capped text of a count", () => {
    expect(wholeCount(25)).toBe(25);
    expect(wholeCount(3.9)).toBe(3);
    expect(wholeCount(1e15)).toBe(1e15);
    for (const value of [-4, Number.NaN, Infinity, "7", undefined, null]) expect(wholeCount(value)).toBe(0);
  });

  test("a position is a small integer or nothing", () => {
    expect(position(3)).toBe(3);
    expect(position(0)).toBe(0);
    expect(position(-1)).toBeNull();
    expect(position(1.5)).toBeNull();
    expect(position(10_000_000)).toBeNull();
    expect(position("3")).toBeNull();
    expect(position(null)).toBeNull();
  });

  test("text is cut by characters, not code units, and anything but a string is empty", () => {
    expect(clampText("short", 10)).toBe("short");
    expect(clampText("abcdef", 3)).toBe("abc…");
    expect(clampText("😀😀😀😀", 2)).toBe("😀😀…");
    expect(clampText(null, 5)).toBe("");
    expect(clampText(42, 5)).toBe("");
  });
});

describe("hasAppliesToTab", () => {
  test("the integration on, or a scope that a switched-off deployment must let its editors remove", () => {
    expect(hasAppliesToTab(adrFixture({ conformanceEnabled: true }))).toBe(true);
    expect(hasAppliesToTab(adrFixture({ conformanceEnabled: false, scopeQuery: "x" }))).toBe(true);
    expect(hasAppliesToTab(adrFixture({ conformanceEnabled: false, scopeQuery: null }))).toBe(false);
  });
});

describe("Toadie times and per-team counts", () => {
  test("a time the date formatter can take, or null", () => {
    expect(safeToadieTime(Date.UTC(2026, 10, 29))).toBe(Date.UTC(2026, 10, 29));
    expect(safeToadieTime(0)).toBe(0);
    expect(safeToadieTime(8.64e15)).toBe(8.64e15);
    expect(safeToadieTime(-8.64e15)).toBe(-8.64e15);
    for (const bad of [9e18, -9e18, 8.64e15 + 1, Number.NaN, Infinity, "1", null, undefined]) expect(safeToadieTime(bad)).toBeNull();
  });

  test("a team's counts are the known statuses in table order plus ONE sum of everything else", () => {
    expect(teamStatusParts({ COMPLIANT: 10, NON_COMPLIANT: 2, STALE: 0, MYSTERY: 3, FUTURE: 4, BROKEN: -5, WORSE: "9" })).toEqual({
      known: [
        { status: "NON_COMPLIANT", count: 2 },
        { status: "COMPLIANT", count: 10 },
      ],
      other: 7,
    });
    expect(teamStatusParts({})).toEqual({ known: [], other: 0 });
    // Object.prototype members are not statuses.
    expect(teamStatusParts({ constructor: 3 })).toEqual({ known: [], other: 3 });
  });
});

describe("a record's review", () => {
  const t = i18n.t.bind(i18n);
  // Noon UTC on 2026-11-29: the due day itself is "today", whatever time it is on it.
  const NOW = Date.UTC(2026, 10, 29, 12, 0);

  test("a verdict is looked up in a Map: PASS teal, FAIL red, any other token neutral gray and shown as itself", () => {
    expect(verdictView("PASS")).toEqual({ color: "teal", label: "conformance.review.verdict.PASS" });
    expect(verdictView("FAIL")).toEqual({ color: "red", label: "conformance.review.verdict.FAIL" });
    expect(verdictView("SKIPPED")).toEqual({ color: "gray", label: null });
    expect(verdictView("constructor")).toEqual({ color: "gray", label: null });
    expect(verdictView("__proto__")).toEqual({ color: "gray", label: null });
    expect(verdictView(undefined)).toEqual({ color: "gray", label: null });
    expect(verdictView({ toString: () => "PASS" })).toEqual({ color: "gray", label: null });
  });

  test("days until due count UTC calendar days: 0 on the day, negative after it, and a date that is not real is null", () => {
    expect(daysUntilDue("2026-11-29", NOW)).toBe(0);
    expect(daysUntilDue("2026-11-29", Date.UTC(2026, 10, 29, 0, 0))).toBe(0);
    expect(daysUntilDue("2026-11-29", Date.UTC(2026, 10, 29, 23, 59, 59))).toBe(0);
    expect(daysUntilDue("2026-11-30", NOW)).toBe(1);
    expect(daysUntilDue("2026-11-28", NOW)).toBe(-1);
    expect(daysUntilDue("2026-12-29", NOW)).toBe(30);
    expect(daysUntilDue("2026-11-29", Date.UTC(2026, 10, 30, 0, 0))).toBe(-1);
    for (const bad of ["2026-02-30", "2026-13-01", "29-11-2026", "2026-11-29T00:00:00Z", "", "soon", 20261129, null, undefined]) {
      expect(daysUntilDue(bad, NOW)).toBeNull();
    }
  });

  test("a STALE record is overdue by its STATUS: the count follows the date, and a clock that is behind the date cannot make it fine", () => {
    expect(reviewDue("STALE", "2026-11-26", t, NOW)).toEqual({ text: "Review overdue by 3 days", overdue: true });
    expect(reviewDue("STALE", "2026-11-28", t, NOW)).toEqual({ text: "Review overdue by 1 day", overdue: true });
    // Due today or in the future on this clock, yet the server says STALE: the wording stays "overdue", without a count.
    expect(reviewDue("STALE", "2026-11-29", t, NOW)).toEqual({ text: "Review overdue", overdue: true });
    expect(reviewDue("STALE", "2026-12-25", t, NOW)).toEqual({ text: "Review overdue", overdue: true });
  });

  test("every other status reads due, never overdue, however far behind the clock the date is", () => {
    for (const status of ["COMPLIANT", "NON_COMPLIANT", "UNKNOWN", "ADOPTING", "SOMETHING_NEW"]) {
      expect(reviewDue(status, "2026-12-02", t, NOW)).toEqual({ text: "Review due in 3 days", overdue: false });
      expect(reviewDue(status, "2026-11-30", t, NOW)).toEqual({ text: "Review due in 1 day", overdue: false });
      expect(reviewDue(status, "2026-11-29", t, NOW)).toEqual({ text: "Review due today", overdue: false });
      expect(reviewDue(status, "2026-11-01", t, NOW)).toEqual({ text: "Review due today", overdue: false });
    }
  });

  test("nothing to say for a record without a due date, an exempt one, or a due date that is not a date", () => {
    expect(reviewDue("STALE", null, t, NOW)).toBeNull();
    expect(reviewDue("STALE", undefined, t, NOW)).toBeNull();
    expect(reviewDue("EXEMPT", "2026-11-01", t, NOW)).toBeNull();
    expect(reviewDue("STALE", "yesterday", t, NOW)).toBeNull();
    expect(reviewDue("COMPLIANT", 5, t, NOW)).toBeNull();
  });

  test("the team filter offers each team once, only a name of 1 to 200 characters on one line", () => {
    const options = teamFilterOptions([
      { team: "payments" },
      { team: null },
      { team: "" },
      { team: "payments" },
      { team: "x".repeat(200) },
      { team: "y".repeat(201) },
      { team: "two\nlines" },
      { team: "tab\there" },
      { team: "𝒳".repeat(200) },
      { team: "𝒳".repeat(201) },
    ]);
    expect(options).toEqual(["payments", "x".repeat(200), "𝒳".repeat(200)]);
  });

  test("a summary refresh marks only the summary queries stale, never the records", async () => {
    const queryClient = new QueryClient();
    const keys = [["conformance", 1], ["conformance", 2], ["conformance", 1, "records", 1, null, null], ["adrs", 1], ["scopePreview", "x"]];
    for (const key of keys) queryClient.setQueryData(key, "answer");
    await invalidateConformanceSummary(queryClient, 1);
    const stale = keys.filter((key) => queryClient.getQueryState(key)?.isInvalidated);
    expect(stale).toEqual([["conformance", 1]]);
    await invalidateConformanceSummary(queryClient);
    expect(keys.filter((key) => queryClient.getQueryState(key)?.isInvalidated)).toEqual([["conformance", 1], ["conformance", 2]]);
  });
});
