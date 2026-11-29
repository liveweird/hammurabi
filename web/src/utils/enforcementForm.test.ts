import { describe, expect, test } from "vitest";
import { adrFixture } from "../test/adrFixtures";
import { enforcementFormValues, enforcementProblems, toEnforcementRequest, type EnforcementFormValues } from "./enforcementForm";

const AUTOMATED = { mode: "AUTOMATED" as const, automated: { checkId: "tls.min", freshnessDays: 30 }, complyBy: "2027-03-01" };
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
    });
    expect(enforcementFormValues(adrFixture()).mode).toBe("");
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

  test("the request carries the chosen mode only, the overrides as the page holds them and the reason only for an ACTIVE ADR", () => {
    const override = { entity: { blueprint: "service", identifier: "legacy" }, mode: "MANUAL" as const, manual: { cadenceDays: 30, instructions: "Look" } };
    const draft = adrFixture({ overrides: [override] });
    expect(toEnforcementRequest(blank({ scopeQuery: "  FROM s \n", mode: "AUTOMATED", checkId: "tls", freshnessDays: 30, complyBy: "", reason: "ignored" }), draft)).toEqual({
      scopeQuery: "FROM s",
      overrides: [override],
      enforcement: { mode: "AUTOMATED", automated: { checkId: "tls", freshnessDays: 30 }, complyBy: null },
    });
    expect(toEnforcementRequest(blank({ mode: "MANUAL", cadenceDays: 90, instructions: " Look ", complyBy: "2027-01-31" }), draft)).toEqual({
      scopeQuery: null,
      overrides: [override],
      enforcement: { mode: "MANUAL", manual: { cadenceDays: 90, instructions: "Look" }, complyBy: "2027-01-31" },
    });
    expect(toEnforcementRequest(blank(), draft)).toEqual({ scopeQuery: null, overrides: [override], enforcement: null });
    const active = adrFixture({ status: "ACTIVE" });
    expect(toEnforcementRequest(blank({ scopeQuery: "FROM s", mode: "AUTOMATED", checkId: "a", freshnessDays: 1, reason: " Fix " }), active).reason).toBe("Fix");
  });
});
