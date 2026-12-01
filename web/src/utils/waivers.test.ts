import { describe, expect, test } from "vitest";
import { ApiError } from "../api/http";
import { approvalBounds, approvalDayProblem, extensionBounds, extensionDayProblem, extensionDefaultDay, lastWaiverPage, noteProblem, usableEntityTitle, utcToday, waiverProblemField, waiverRequestBody, waiverRequestProblems } from "./waivers";

const TODAY = "2026-11-30";
const valid = { blueprint: "service", identifier: "checkout", entityTitle: "", reason: "Migration", requestedUntil: "2026-12-31" };
const problems = (patch: Partial<typeof valid>) => waiverRequestProblems({ ...valid, ...patch }, TODAY);
const bad = (status: number, detail: string) => new ApiError(status, { type: "about:blank", title: "x", status, detail });

describe("waiver request validation (a mirror of the server)", () => {
  test("a good request has no problem; the day may be today", () => {
    expect(problems({})).toEqual({});
    expect(problems({ requestedUntil: TODAY })).toEqual({});
  });

  test("the entity follows the grammar, after trimming", () => {
    expect(problems({ blueprint: " service ", identifier: " a/b " })).toEqual({});
    expect(problems({ blueprint: "" }).blueprint).toBeDefined();
    expect(problems({ blueprint: "s p" }).blueprint).toBeDefined();
    expect(problems({ identifier: "" }).identifier).toBeDefined();
    expect(problems({ identifier: ".." }).identifier).toBeDefined();
    expect(problems({ identifier: "a b" }).identifier).toBeDefined();
  });

  test("the reason is required, one line, 2000 UTF-16 units and free of control, hidden direction and bidirectional mark characters", () => {
    expect(problems({ reason: "   " }).reason).toBe("conformance.waivers.problem.reasonRequired");
    expect(problems({ reason: "a".repeat(2000) })).toEqual({});
    expect(problems({ reason: "a".repeat(2001) }).reason).toBe("conformance.waivers.problem.reasonTooLong");
    // A letter outside the BMP counts as two units, as it does on the server.
    expect(problems({ reason: "\u{1D400}".repeat(1001) }).reason).toBe("conformance.waivers.problem.reasonTooLong");
    // A trailing line break is trimmed away, as the server does; one inside is refused.
    expect(problems({ reason: "one\n" })).toEqual({});
    for (const char of ["\n", "\r", "\t", "\u0000", "\u007f", "\u0085", " ", " ", "‮", "⁦", "؜", "‎", "‏"]) {
      expect(problems({ reason: `a${char}b` }).reason, JSON.stringify(char)).toBe("conformance.waivers.problem.reasonInvalid");
    }
    // The zero-width joiner glues emoji and is allowed.
    expect(problems({ reason: "👩‍💻" })).toEqual({});
  });

  test("the optional title is one line of at most 200, and may carry the bidirectional marks a right-to-left name has", () => {
    expect(problems({ entityTitle: "a".repeat(200) })).toEqual({});
    expect(problems({ entityTitle: "a".repeat(201) }).entityTitle).toBeDefined();
    expect(problems({ entityTitle: "a\nb" }).entityTitle).toBeDefined();
    expect(problems({ entityTitle: "a‮b" }).entityTitle).toBeDefined();
    expect(problems({ entityTitle: "a‎b" })).toEqual({});
  });

  test("the day is a real day, today or later", () => {
    expect(problems({ requestedUntil: "" }).requestedUntil).toBe("conformance.waivers.problem.dayInvalid");
    expect(problems({ requestedUntil: "2026-02-30" }).requestedUntil).toBe("conformance.waivers.problem.dayInvalid");
    expect(problems({ requestedUntil: "30-12-2026" }).requestedUntil).toBe("conformance.waivers.problem.dayInvalid");
    expect(problems({ requestedUntil: "2026-11-29" }).requestedUntil).toBe("conformance.waivers.problem.dayPast");
  });

  test("the body is trimmed and a blank title is left out", () => {
    expect(waiverRequestBody({ ...valid, blueprint: " service ", identifier: " checkout ", reason: " Migration \n", entityTitle: "  " })).toEqual({
      entity: { blueprint: "service", identifier: "checkout" },
      reason: "Migration",
      requestedUntil: "2026-12-31",
    });
    expect(waiverRequestBody({ ...valid, entityTitle: " Checkout " }).entityTitle).toBe("Checkout");
  });

  test("a title Toadie showed is sent only when the server would take it", () => {
    expect(usableEntityTitle(" Checkout ")).toBe("Checkout");
    expect(usableEntityTitle(null)).toBe("");
    expect(usableEntityTitle(undefined)).toBe("");
    expect(usableEntityTitle("a".repeat(201))).toBe("");
    expect(usableEntityTitle("a‮b")).toBe("");
  });
});

describe("the approval day", () => {
  test("the latest day is the earlier of the requested day and the ADR's expiry date", () => {
    expect(approvalBounds("2026-12-31", null, TODAY)).toEqual({ min: TODAY, max: "2026-12-31" });
    expect(approvalBounds("2026-12-31", "2026-12-15", TODAY).max).toBe("2026-12-15");
    expect(approvalBounds("2026-12-10", "2026-12-15", TODAY).max).toBe("2026-12-10");
  });

  test("a day outside the bounds, or not a day, is a problem", () => {
    const bounds = approvalBounds("2026-12-31", null, TODAY);
    expect(approvalDayProblem(TODAY, bounds)).toBeUndefined();
    expect(approvalDayProblem("2026-12-31", bounds)).toBeUndefined();
    expect(approvalDayProblem("2026-11-29", bounds)).toBe("conformance.waivers.problem.dayPast");
    expect(approvalDayProblem("2027-01-01", bounds)).toBe("conformance.waivers.problem.untilTooLate");
    expect(approvalDayProblem("", bounds)).toBe("conformance.waivers.problem.dayInvalid");
  });
});

describe("the extension day", () => {
  test("the bounds run from the day after the current last day to the ADR's expiry date, or the last day a date has; the requested day is no bound", () => {
    expect(extensionBounds("2026-12-31", null)).toEqual({ min: "2027-01-01", max: "9999-12-31" });
    expect(extensionBounds("2026-12-31", "2027-06-30")).toEqual({ min: "2027-01-01", max: "2027-06-30" });
    expect(extensionBounds("9999-12-31", null).min).toBe("9999-12-31");
  });

  test("the default is a month past the current last day, clamped to the latest day allowed", () => {
    expect(extensionDefaultDay("2026-12-15", extensionBounds("2026-12-15", null))).toBe("2027-01-14");
    expect(extensionDefaultDay("2026-12-15", extensionBounds("2026-12-15", "2027-01-02"))).toBe("2027-01-02");
    expect(extensionDefaultDay("2026-12-15", extensionBounds("2026-12-15", "2026-12-16"))).toBe("2026-12-16");
    // Past year 9999 the sum does not even spell a date: the latest day stands.
    expect(extensionDefaultDay("9999-12-20", extensionBounds("9999-12-20", null))).toBe("9999-12-31");
    expect(extensionDefaultDay("9999-12-31", extensionBounds("9999-12-31", null))).toBe("9999-12-31");
  });

  test("a day outside the bounds, or not a day, is a problem; with no later day left that is said instead", () => {
    const bounds = extensionBounds("2026-12-15", "2027-01-31");
    expect(extensionDayProblem("2026-12-16", "2026-12-15", bounds)).toBeUndefined();
    expect(extensionDayProblem("2027-01-31", "2026-12-15", bounds)).toBeUndefined();
    expect(extensionDayProblem("2026-12-15", "2026-12-15", bounds)).toBe("conformance.waivers.problem.extendTooEarly");
    expect(extensionDayProblem("2026-01-01", "2026-12-15", bounds)).toBe("conformance.waivers.problem.extendTooEarly");
    expect(extensionDayProblem("2027-02-01", "2026-12-15", bounds)).toBe("conformance.waivers.problem.extendTooLate");
    expect(extensionDayProblem("", "2026-12-15", bounds)).toBe("conformance.waivers.problem.dayInvalid");
    expect(extensionDayProblem("2026-12-20", "2026-12-15", extensionBounds("2026-12-15", "2026-12-15"))).toBe("conformance.waivers.problem.extendNoRoom");
    expect(extensionDayProblem("9999-12-31", "9999-12-31", extensionBounds("9999-12-31", null))).toBe("conformance.waivers.problem.extendNoRoom");
  });
});

describe("the note, the clock and the pager", () => {
  test("a note is optional multi-line text of at most 2000, without control characters", () => {
    expect(noteProblem("")).toBeUndefined();
    expect(noteProblem("two\nlines\twith a tab")).toBeUndefined();
    expect(noteProblem("a".repeat(2000))).toBeUndefined();
    expect(noteProblem("a".repeat(2001))).toBe("conformance.waivers.problem.noteTooLong");
    expect(noteProblem("a\u0000b")).toBe("conformance.waivers.problem.noteInvalid");
    expect(noteProblem("a‮b")).toBe("conformance.waivers.problem.noteInvalid");
  });

  test("today is the UTC day", () => {
    expect(utcToday(Date.UTC(2026, 10, 30, 23, 59))).toBe("2026-11-30");
    expect(utcToday(Date.UTC(2026, 11, 1, 0, 0))).toBe("2026-12-01");
  });

  test("an empty list has one page", () => {
    expect([0, 1, 10, 11, 100].map(lastWaiverPage)).toEqual([1, 1, 1, 2, 10]);
  });
});

describe("the field a 400 is about", () => {
  test("the server's validators name the field first", () => {
    const field = (detail: string) => waiverProblemField(bad(400, detail));
    expect(field("entity.blueprint is not a name Toadie accepts: see the pattern in the API description")).toBe("blueprint");
    expect(field("entity.identifier is not a name Toadie accepts")).toBe("identifier");
    expect(field("entityTitle must be at most 200 characters")).toBe("entityTitle");
    expect(field("reason must be 1-2000 characters")).toBe("reason");
    expect(field("reason must not contain control characters")).toBe("reason");
    expect(field("requestedUntil must not be in the past")).toBe("requestedUntil");
    expect(field("until must not be after the requested day (2026-12-31)")).toBe("until");
    expect(field("note must be at most 2000 characters")).toBe("note");
  });

  test("anything else, another status or another kind of failure names no field", () => {
    expect(waiverProblemField(bad(400, "state must be APPROVED, REJECTED or REVOKED"))).toBeNull();
    expect(waiverProblemField(new ApiError(400, null))).toBeNull();
    expect(waiverProblemField(bad(409, "reason must be x"))).toBeNull();
    expect(waiverProblemField(new Error("reason must be x"))).toBeNull();
  });
});
