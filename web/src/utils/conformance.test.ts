import { QueryClient } from "@tanstack/react-query";
import { describe, expect, test } from "vitest";
import i18n from "../i18n";
import { adrFixture } from "../test/adrFixtures";
import { usePinnedBrowserTimeZone } from "../test/timeZone";
import {
  clampText,
  daysUntilDue,
  diagnosticLabel,
  enforcementModes,
  formatCount,
  hasAppliesToTab,
  healthView,
  invalidateConformanceSummary,
  position,
  recordWaiver,
  resultFresh,
  reviewDue,
  safeToadieTime,
  staleLegendKey,
  statusView,
  teamFilterOptions,
  teamStatusParts,
  verdictView,
  wholeCount,
  webLink,
  hostLabel,
} from "./conformance";

describe("Toadie's open strings", () => {
  test("a status is looked up in a Map: ours get their colour, any other is neutral gray", () => {
    expect(statusView("COMPLIANT")).toEqual({ color: "teal", label: "conformance.status.COMPLIANT" });
    expect(statusView("NON_COMPLIANT").color).toBe("red");
    expect(statusView("ADOPTING").color).toBe("cyan");
    expect(statusView("STALE").color).toBe("orange");
    expect(statusView("EXEMPT").color).toBe("gray");
    expect(statusView("NOT_APPLICABLE")).toEqual({ color: "gray", label: "conformance.status.NOT_APPLICABLE" });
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

describe("the stale legend follows the modes the rule uses", () => {
  const manual = { entity: { blueprint: "service", identifier: "a" }, mode: "MANUAL" as const, manual: { cadenceDays: 30, instructions: "Look" } };
  const automated = { entity: { blueprint: "service", identifier: "b" }, mode: "AUTOMATED" as const, automated: { checkId: "tls", freshnessDays: 7 } };
  const AUTOMATED_RULE = { mode: "AUTOMATED" as const, automated: { checkId: "tls", freshnessDays: 7 }, complyBy: null };
  const MANUAL_RULE = { mode: "MANUAL" as const, manual: { cadenceDays: 30, instructions: "Look" }, complyBy: null };

  test("the rule's mode and every override's, each once", () => {
    expect(enforcementModes({ enforcement: null, overrides: [] })).toEqual([]);
    expect(enforcementModes({ enforcement: AUTOMATED_RULE, overrides: [] })).toEqual(["AUTOMATED"]);
    expect(enforcementModes({ enforcement: AUTOMATED_RULE, overrides: [manual, manual, automated] })).toEqual(["AUTOMATED", "MANUAL"]);
    expect(enforcementModes({ enforcement: null, overrides: [manual] })).toEqual(["MANUAL"]);
    expect(enforcementModes({ enforcement: MANUAL_RULE, overrides: [manual] })).toEqual(["MANUAL"]);
  });

  test("one mode keeps its own sentence, both get the combined one, none gets nothing", () => {
    expect(staleLegendKey(["MANUAL"])).toBe("conformance.panel.staleLegendManual");
    expect(staleLegendKey(["AUTOMATED"])).toBe("conformance.panel.staleLegendAutomated");
    expect(staleLegendKey(["AUTOMATED", "MANUAL"])).toBe("conformance.panel.staleLegendBoth");
    expect(staleLegendKey(["MANUAL", "AUTOMATED"])).toBe("conformance.panel.staleLegendBoth");
    expect(staleLegendKey([])).toBeNull();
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
  usePinnedBrowserTimeZone("UTC");
  const t = i18n.t.bind(i18n);
  // Noon UTC on 2026-11-29: the due day itself is "today", whatever time it is on it.
  const NOW = Date.UTC(2026, 10, 29, 12, 0);

  test("a verdict is looked up in a Map: PASS teal, FAIL red, any other token neutral gray and shown as itself", () => {
    expect(verdictView("PASS")).toEqual({ color: "teal", label: "conformance.review.verdict.PASS" });
    expect(verdictView("FAIL")).toEqual({ color: "red", label: "conformance.review.verdict.FAIL" });
    expect(verdictView("ERROR")).toEqual({ color: "orange", label: "conformance.review.verdict.ERROR" });
    expect(verdictView("NOT_APPLICABLE")).toEqual({ color: "gray", label: "conformance.review.verdict.NOT_APPLICABLE" });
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

  test("the freshness line follows the STATUS: STALE reads out of date, any other status fresh until, the instant drawn as date and time", () => {
    const at = Date.UTC(2026, 11, 4, 8, 30);
    expect(resultFresh("STALE", at, t)).toEqual({ text: "Result out of date since 2026-12-04 08:30", stale: true });
    for (const status of ["COMPLIANT", "NON_COMPLIANT", "UNKNOWN", "ADOPTING", "SOMETHING_NEW"]) {
      expect(resultFresh(status, at, t)).toEqual({ text: "Fresh until 2026-12-04 08:30", stale: false });
    }
  });

  test("nothing to say about freshness for an exempt record or a freshUntil that is not a usable instant", () => {
    expect(resultFresh("EXEMPT", Date.UTC(2026, 11, 4), t)).toBeNull();
    // A STALE automated record without freshUntil cannot occur; it is not invented.
    for (const bad of [null, undefined, 0, -5, 1.5, NaN, Infinity, 9e18, "2026-12-04", {}]) {
      expect(resultFresh("STALE", bad, t)).toBeNull();
      expect(resultFresh("COMPLIANT", bad, t)).toBeNull();
    }
  });

  test("webLink accepts only a plain http(s) address whose raw text starts with the scheme, and returns it normalised with its host", () => {
    expect(webLink("https://ci.example.com/runs/991")).toEqual({ href: "https://ci.example.com/runs/991", host: "ci.example.com" });
    expect(webLink("http://ci.example.com:8080/a?b=c#d")).toEqual({ href: "http://ci.example.com:8080/a?b=c#d", host: "ci.example.com:8080" });
    expect(webLink("HTTPS://CI.Example.com/Run")).toEqual({ href: "https://ci.example.com/Run", host: "ci.example.com" });
    expect(webLink("https://[2001:db8::1]/run")?.host).toBe("[2001:db8::1]");
  });

  test("webLink agrees with the server on the host: ASCII only, at most 253 characters, no label over 63", () => {
    const label = (n: number) => "a".repeat(n);
    expect(webLink(`https://${label(63)}.example.com/x`)?.host).toBe(`${label(63)}.example.com`);
    const longest = [label(63), label(63), label(63), label(61)].join(".");
    expect(longest).toHaveLength(253);
    expect(webLink(`https://${longest}/x`)?.host).toBe(longest);
    const refused = [
      `https://${label(64)}.example.com/x`,
      `https://${longest}a/x`,
      `https://${[label(63), label(63), label(63), label(62)].join(".")}/x`,
      "https://münchen.example/x",
      "https://xn--mnchen-3ya.example/\u00e9",
      "https://ci.example.com/caf\u00e9",
      "https://ci\u2024example.com/x",
    ];
    for (const raw of refused) {
      expect(webLink(raw), raw).toBeNull();
    }
  });

  test("hostLabel keeps a short host whole and a long one from its END, with a leading ellipsis", () => {
    expect(hostLabel("ci.example.com")).toBe("ci.example.com");
    const sixty = "a".repeat(56) + ".com";
    expect(hostLabel(sixty)).toBe(sixty);
    const long = `${"prefix.".repeat(20)}registrable.example.com`;
    const label = hostLabel(long);
    expect(label.startsWith("…")).toBe(true);
    expect(label.endsWith("registrable.example.com")).toBe(true);
    expect(Array.from(label)).toHaveLength(61);
    expect(label).toBe(`…${long.slice(-60)}`);
    for (const notAString of [null, undefined, 4, {}]) {
      expect(hostLabel(notAString)).toBe("");
    }
  });

  test("webLink refuses every other scheme or shape: script, data, opaque and relative forms, credentials, whitespace, controls, a long address", () => {
    const refused: unknown[] = [
      null, undefined, 42, {}, [], "", " ", "javascript:alert(1)", "JAVASCRIPT:alert(1)", "data:text/html,<b>x</b>", "vbscript:msgbox(1)", "file:///etc/passwd",
      "ftp://ci.example.com/1", "mailto:a@b.c", "https:foo", "https:/foo", "http:example.com", "https:", "https://", "https:///nohost", "//ci.example.com/1",
      "/runs/1", "runs/1", "ci.example.com", " https://ci.example.com/1", "https://ci.example.com/1 ", "\thttps://ci.example.com/1",
      "https://ci.example.com/a b", "https://ci.example.com/\n", "https://ci.example.com/\u0007", "https://ci.example.com/\u2028",
      "https://user@ci.example.com/", "https://user:pw@ci.example.com/", "https://@ci.example.com/", "https://:@ci.example.com/",
      "https://ci.example.com@evil.example/", "https:\\\\ci.example.com", "https://ci.example.com\\@evil.example/",
      "java\nscript:alert(1)", `https://ci.example.com/${"p".repeat(2100)}`,
    ];
    for (const raw of refused) {
      expect(webLink(raw), String(raw)).toBeNull();
    }
    // An @ in the path is not userinfo.
    expect(webLink("https://ci.example.com/x@y")).toEqual({ href: "https://ci.example.com/x@y", host: "ci.example.com" });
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

describe("recordWaiver", () => {
  test("keeps the two members it draws when both are fit, and nothing else of the object", () => {
    expect(recordWaiver({ waiverId: 7, until: "2099-06-30", reason: "x", url: "https://evil.example/" })).toEqual({ waiverId: 7, until: "2099-06-30" });
    expect(recordWaiver({ waiverId: 1, until: "0001-01-01" })).toEqual({ waiverId: 1, until: "0001-01-01" });
    expect(recordWaiver({ waiverId: 2_147_483_647, until: "2099-12-31" })).toEqual({ waiverId: 2_147_483_647, until: "2099-12-31" });
  });

  test("is null for anything else: no object, a half, a wrong type, an impossible day, an id out of range", () => {
    for (const bad of [null, undefined, "7", 7, [], {}, { waiverId: 7 }, { until: "2099-06-30" }, { waiverId: null, until: "2099-06-30" }]) {
      expect(recordWaiver(bad)).toBeNull();
    }
    for (const until of ["2099-02-30", "2099-13-01", "2099-6-30", " 2099-06-30", "2099-06-30\n", "2099-06-30T00:00:00Z", 20990630, null]) {
      expect(recordWaiver({ waiverId: 7, until })).toBeNull();
    }
    for (const waiverId of [0, -1, 1.5, 2_147_483_648, Number.NaN, Number.POSITIVE_INFINITY, "7", null, true]) {
      expect(recordWaiver({ waiverId, until: "2099-06-30" })).toBeNull();
    }
  });
});
