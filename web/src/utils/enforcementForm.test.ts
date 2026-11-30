import { describe, expect, test } from "vitest";
import { adrFixture } from "../test/adrFixtures";
import {
  addOverride,
  enforcementFormValues,
  enforcementProblems,
  overrideInstructionsTotal,
  overrideProblems,
  toEnforcementRequest,
  type EnforcementFormValues,
  type OverrideFormValue,
} from "./enforcementForm";

const AUTOMATED = { mode: "AUTOMATED" as const, automated: { checkId: "tls.min", freshnessDays: 30 }, complyBy: "2027-03-01" };
const AUTOMATED_OVERRIDE = { entity: { blueprint: "service", identifier: "modern" }, mode: "AUTOMATED" as const, automated: { checkId: "tls", freshnessDays: 7 } };
const MANUAL_OVERRIDE = { entity: { blueprint: "service", identifier: "legacy" }, mode: "MANUAL" as const, manual: { cadenceDays: 30, instructions: "Look" } };
const blank = (patch: Partial<EnforcementFormValues> = {}): EnforcementFormValues => ({ ...enforcementFormValues(adrFixture()), ...patch });

describe("the Applies to form", () => {
  test("starts from the stored document, with an empty reason", () => {
    const adr = adrFixture({ scopeQuery: "FROM service", enforcement: AUTOMATED });
    expect(enforcementFormValues(adr)).toEqual({
      scopeQuery: "FROM service",
      mode: "AUTOMATED",
      checkId: "tls.min",
      freshnessDays: 30,
      cadenceDays: "",
      instructions: "",
      complyBy: "2027-03-01",
      reason: "",
      overrides: [],
    });
    expect(enforcementFormValues(adrFixture()).mode).toBe("");
  });

  test("each stored override becomes a row holding its own mode's fields and the other mode's empty", () => {
    const adr = adrFixture({ overrides: [AUTOMATED_OVERRIDE, MANUAL_OVERRIDE] });
    expect(enforcementFormValues(adr).overrides).toEqual([
      { blueprint: "service", identifier: "modern", mode: "AUTOMATED", checkId: "tls", freshnessDays: 7, cadenceDays: "", instructions: "" },
      { blueprint: "service", identifier: "legacy", mode: "MANUAL", checkId: "", freshnessDays: "", cadenceDays: 30, instructions: "Look" },
    ]);
  });

  test("an ordinary ADR needs nothing; an automated check needs a name and 1 to 365 days", () => {
    const adr = adrFixture();
    expect(enforcementProblems(blank(), adr)).toEqual({});
    expect(enforcementProblems(blank({ mode: "AUTOMATED", checkId: "Bad Name", freshnessDays: 400 }), adr)).toEqual({
      checkId: "conformance.enforcement.checkIdInvalid",
      freshnessDays: "conformance.enforcement.freshnessInvalid",
    });
    expect(enforcementProblems(blank({ mode: "AUTOMATED", checkId: "a", freshnessDays: 1 }), adr)).toEqual({});
    expect(enforcementProblems(blank({ mode: "AUTOMATED", checkId: "a", freshnessDays: "" }), adr).freshnessDays).toBeDefined();
  });

  test("a manual check needs 7 to 730 days and instructions", () => {
    const adr = adrFixture();
    expect(enforcementProblems(blank({ mode: "MANUAL", cadenceDays: 3, instructions: "  " }), adr)).toEqual({
      cadenceDays: "conformance.enforcement.cadenceInvalid",
      instructions: "conformance.enforcement.instructionsInvalid",
    });
    expect(enforcementProblems(blank({ mode: "MANUAL", cadenceDays: 90, instructions: "x".repeat(4001) }), adr).instructions).toBeDefined();
    expect(enforcementProblems(blank({ mode: "MANUAL", cadenceDays: 90, instructions: "Look" }), adr)).toEqual({});
  });

  test("a scope in review needs its enforcement, a scope too long is refused, and the comply-by day must be real", () => {
    const review = adrFixture({ status: "IN_REVIEW" });
    expect(enforcementProblems(blank({ scopeQuery: "FROM s" }), review).mode).toBe("conformance.enforcement.modeRequired");
    expect(enforcementProblems(blank({ scopeQuery: "FROM s" }), adrFixture()).mode).toBeUndefined();
    expect(enforcementProblems(blank({ scopeQuery: "x".repeat(2001) }), adrFixture()).scopeQuery).toBe("conformance.enforcement.scopeTooLong");
    expect(enforcementProblems(blank({ mode: "AUTOMATED", checkId: "a", freshnessDays: 1, complyBy: "2027-02-30" }), adrFixture()).complyBy).toBeDefined();
  });

  test("a decision in force keeps its scope and needs a one-line reason", () => {
    const active = adrFixture({ status: "ACTIVE", scopeQuery: "FROM s", enforcement: AUTOMATED });
    const ok = { ...enforcementFormValues(active), reason: "Blueprint renamed" };
    expect(enforcementProblems(ok, active)).toEqual({});
    expect(enforcementProblems({ ...ok, scopeQuery: " " }, active).scopeQuery).toBe("conformance.enforcement.scopeRequiredActive");
    expect(enforcementProblems({ ...ok, reason: " " }, active).reason).toBe("conformance.amend.reasonRequired");
    expect(enforcementProblems({ ...ok, reason: "two\nlines" }, active).reason).toBe("conformance.amend.reasonInvalid");
    expect(enforcementProblems({ ...ok, reason: "x".repeat(501) }, active).reason).toBe("conformance.amend.reasonInvalid");
    expect(enforcementProblems({ ...ok, reason: "bad‮char" }, active).reason).toBe("conformance.amend.reasonInvalid");
    // An ACTIVE ADR without a scope may add one (an amendment) and is not asked to keep it.
    const bare = adrFixture({ status: "ACTIVE" });
    expect(enforcementProblems({ ...enforcementFormValues(bare), reason: "r" }, bare).scopeQuery).toBeUndefined();
  });

  test("the request carries the chosen mode only and the reason only for an ACTIVE ADR", () => {
    const draft = adrFixture();
    expect(toEnforcementRequest(blank({ scopeQuery: "  FROM s \n", mode: "AUTOMATED", checkId: "tls", freshnessDays: 30, complyBy: "", reason: "ignored" }), draft)).toEqual({
      scopeQuery: "FROM s",
      overrides: [],
      enforcement: { mode: "AUTOMATED", automated: { checkId: "tls", freshnessDays: 30 }, complyBy: null },
    });
    expect(toEnforcementRequest(blank({ mode: "MANUAL", cadenceDays: 90, instructions: " Look ", complyBy: "2027-01-31" }), draft)).toEqual({
      scopeQuery: null,
      overrides: [],
      enforcement: { mode: "MANUAL", manual: { cadenceDays: 90, instructions: " Look " }, complyBy: "2027-01-31" },
    });
    expect(toEnforcementRequest(blank(), draft)).toEqual({ scopeQuery: null, overrides: [], enforcement: null });
    const active = adrFixture({ status: "ACTIVE" });
    expect(toEnforcementRequest(blank({ scopeQuery: "FROM s", mode: "AUTOMATED", checkId: "a", freshnessDays: 1, reason: " Fix " }), active).reason).toBe("Fix");
  });
});

describe("the per-asset overrides of the form", () => {
  const withOverrides = (overrides: OverrideFormValue[]) => blank({ overrides });
  const row = (patch: Partial<OverrideFormValue> = {}): OverrideFormValue => ({
    blueprint: "service",
    identifier: "svc",
    mode: "AUTOMATED",
    checkId: "tls",
    freshnessDays: 7,
    cadenceDays: "",
    instructions: "",
    ...patch,
  });
  const manual = (identifier: string, length: number) => row({ identifier, mode: "MANUAL", cadenceDays: 30, instructions: "x".repeat(length) });

  test("a stored override survives a round trip through the form unchanged (the other mode's body stays out)", () => {
    const adr = adrFixture({ overrides: [AUTOMATED_OVERRIDE, MANUAL_OVERRIDE] });
    expect(toEnforcementRequest(enforcementFormValues(adr), adr).overrides).toEqual([AUTOMATED_OVERRIDE, MANUAL_OVERRIDE]);
  });

  test("an override's instructions are sent exactly as typed, its numbers as numbers; the other mode's fields are left out", () => {
    const request = toEnforcementRequest(withOverrides([row({ mode: "MANUAL", cadenceDays: 90, instructions: "  Look  ", checkId: "stale", freshnessDays: 3 })]), adrFixture());
    expect(request.overrides).toEqual([{ entity: { blueprint: "service", identifier: "svc" }, mode: "MANUAL", manual: { cadenceDays: 90, instructions: "  Look  " } }]);
  });

  test("an override has the rule's own per-mode rules", () => {
    expect(overrideProblems(row({ checkId: "Bad", freshnessDays: 400 }))).toEqual({
      checkId: "conformance.enforcement.checkIdInvalid",
      freshnessDays: "conformance.enforcement.freshnessInvalid",
    });
    expect(overrideProblems(row({ mode: "MANUAL", cadenceDays: 3, instructions: " " }))).toEqual({
      cadenceDays: "conformance.enforcement.cadenceInvalid",
      instructions: "conformance.enforcement.instructionsInvalid",
    });
    expect(overrideProblems(row({ mode: "MANUAL", cadenceDays: 7, instructions: "x".repeat(4001) })).instructions).toBeDefined();
    expect(overrideProblems(row())).toEqual({});
    expect(overrideProblems(row({ mode: "MANUAL", cadenceDays: 730, instructions: "x".repeat(4000) }))).toEqual({});
  });

  test("the form is held back by one override that is not complete", () => {
    const adr = adrFixture();
    expect(enforcementProblems(withOverrides([row()]), adr)).toEqual({});
    expect(enforcementProblems(withOverrides([row({ checkId: "" })]), adr).overrides).toBe("conformance.overrides.rowInvalid");
  });

  test("at most 200, each asset once whatever its case, the instructions together at most 20,000", () => {
    const adr = adrFixture();
    const many = (n: number) => Array.from({ length: n }, (_, i) => row({ identifier: `svc-${i}` }));
    expect(enforcementProblems(withOverrides(many(200)), adr).overrides).toBeUndefined();
    expect(enforcementProblems(withOverrides(many(201)), adr).overrides).toBe("conformance.overrides.tooMany");
    expect(enforcementProblems(withOverrides([row({ identifier: "Svc" }), row({ identifier: "sVC" })]), adr).overrides).toBe("conformance.overrides.duplicate");
    expect(enforcementProblems(withOverrides([row({ blueprint: "Service" }), row({ blueprint: "service", identifier: "other" })]), adr).overrides).toBeUndefined();
    const full = [manual("a", 4000), manual("b", 4000), manual("c", 4000), manual("d", 4000), manual("e", 4000)];
    expect(overrideInstructionsTotal(full)).toBe(20_000);
    expect(enforcementProblems(withOverrides(full), adr).overrides).toBeUndefined();
    expect(enforcementProblems(withOverrides([...full, manual("f", 1)]), adr).overrides).toBe("conformance.overrides.instructionsTooLong");
  });

  test("only a manual override's instructions are counted, as the server stores them: no leading blank lines or trailing whitespace, LF only, the first line's indentation kept", () => {
    expect(overrideInstructionsTotal([row({ instructions: "x".repeat(50) }), manual("g", 5)])).toBe(5);
    expect(overrideInstructionsTotal([{ ...manual("h", 0), instructions: "  ab  " }])).toBe(4);
    expect(overrideInstructionsTotal([{ ...manual("i", 0), instructions: "\r\n\n  ab\r\ncd \n\n" }])).toBe(7);
    expect(overrideInstructionsTotal([{ ...manual("j", 0), instructions: " \n\t " }])).toBe(0);
  });

  test("an indented first line round-trips byte for byte: a stored override's, and the rule's own", () => {
    const indented = "    run ./check.sh\n\n  then look\n";
    const stored = { entity: { blueprint: "service", identifier: "legacy" }, mode: "MANUAL" as const, manual: { cadenceDays: 30, instructions: "    run ./check.sh" } };
    const adr = adrFixture({ scopeQuery: "FROM service", enforcement: { mode: "MANUAL", manual: { cadenceDays: 14, instructions: "    run ./check.sh" }, complyBy: null }, overrides: [stored] });
    const request = toEnforcementRequest(enforcementFormValues(adr), adr);
    expect(request.overrides).toEqual([stored]);
    expect(request.enforcement).toEqual({ mode: "MANUAL", manual: { cadenceDays: 14, instructions: "    run ./check.sh" }, complyBy: null });
    // Typed text is sent as typed too (the server sanitises it), while the blank check and the length bound follow the server's form.
    const typed = toEnforcementRequest(blank({ mode: "MANUAL", cadenceDays: 14, instructions: indented, overrides: [row({ mode: "MANUAL", cadenceDays: 30, instructions: indented })] }), adrFixture());
    expect(typed.overrides).toEqual([{ entity: { blueprint: "service", identifier: "svc" }, mode: "MANUAL", manual: { cadenceDays: 30, instructions: indented } }]);
    expect(typed.enforcement).toMatchObject({ manual: { instructions: indented } });
    expect(enforcementProblems(blank({ mode: "MANUAL", cadenceDays: 14, instructions: `${"x".repeat(4000)}\n\n  ` }), adrFixture()).instructions).toBeUndefined();
    expect(enforcementProblems(blank({ mode: "MANUAL", cadenceDays: 14, instructions: `\n\n${"x".repeat(4001)}` }), adrFixture()).instructions).toBeDefined();
  });

  test("adding an asset trims it, starts it in the other mode than the rule's and checks Toadie's grammar", () => {
    expect(addOverride([], { blueprint: " service ", identifier: " Łódź-1 " }, "AUTOMATED")).toEqual({
      overrides: [{ blueprint: "service", identifier: "Łódź-1", mode: "MANUAL", checkId: "", freshnessDays: "", cadenceDays: "", instructions: "" }],
    });
    expect(addOverride([], { blueprint: "s", identifier: "i" }, "")).toMatchObject({ overrides: [{ mode: "MANUAL" }] });
    expect(addOverride([], { blueprint: "s", identifier: "i" }, "MANUAL")).toMatchObject({ overrides: [{ mode: "AUTOMATED" }] });
    expect(addOverride([], { blueprint: "has space", identifier: "ok" }, "")).toEqual({ problems: { blueprint: "conformance.overrides.blueprintInvalid" } });
    expect(addOverride([], { blueprint: "ok", identifier: ".." }, "")).toEqual({ problems: { identifier: "conformance.overrides.identifierInvalid" } });
    expect(addOverride([], { blueprint: "", identifier: " " }, "")).toEqual({
      problems: { blueprint: "conformance.overrides.blueprintInvalid", identifier: "conformance.overrides.identifierInvalid" },
    });
  });

  test("an asset already listed (in any case) and a full list are refused", () => {
    expect(addOverride([row()], { blueprint: "SERVICE", identifier: "SVC" }, "")).toEqual({ problems: { list: "conformance.overrides.alreadyListed" } });
    const full = Array.from({ length: 200 }, (_, i) => row({ identifier: `svc-${i}` }));
    expect(addOverride(full, { blueprint: "service", identifier: "one-more" }, "")).toEqual({ problems: { list: "conformance.overrides.tooMany" } });
    expect(addOverride(full.slice(1), { blueprint: "service", identifier: "one-more" }, "")).toHaveProperty("overrides");
  });
});

