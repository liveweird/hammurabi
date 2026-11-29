import { describe, expect, test } from "vitest";
import { adrFixture } from "../test/adrFixtures";
import { clampText, diagnosticLabel, formatCount, hasAppliesToTab, healthView, position, safeToadieTime, statusView, teamStatusParts } from "./conformance";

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
