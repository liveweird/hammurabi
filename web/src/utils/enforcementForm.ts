import type { ParseKeys } from "i18next";
import type { AdrEnforcementMode, AdrEnforcementRequest, AdrResponse } from "../api/adrs";
import { MAX_SCOPE_QUERY_LENGTH } from "./conformance";
import { isValidIsoDate } from "./isoDate";
import { hasForbiddenReasonCharacter } from "./adrStatus";

// The "Applies to" form (`AdrEnforcementEditor`): its values, the rules the server enforces (mirrored so most refusals never leave the
// browser; the server judges every write) and the request it builds. Bounds: `adr-model.md` "Applies to and enforcement".

export const MAX_INSTRUCTIONS_LENGTH = 4000;
const MAX_REASON_LENGTH = 500;
const CHECK_ID = /^[a-z0-9][a-z0-9._-]{0,63}$/;

export interface EnforcementFormValues {
  scopeQuery: string;
  /** Empty = no enforcement document yet (only a pre-active ADR may keep it so). */
  mode: AdrEnforcementMode | "";
  checkId: string;
  /** The number fields hold what the user typed, a number or the empty string. */
  freshnessDays: number | "";
  cadenceDays: number | "";
  instructions: string;
  complyBy: string;
  /** The amendment reason an `ACTIVE` ADR needs; never sent before. */
  reason: string;
}

export type EnforcementField = keyof EnforcementFormValues;

/** The values the stored document gives (the reason always starts empty). */
export function enforcementFormValues(adr: AdrResponse): EnforcementFormValues {
  const e = adr.enforcement;
  return {
    scopeQuery: adr.scopeQuery ?? "",
    mode: e?.mode ?? "",
    checkId: e?.automated?.checkId ?? "",
    freshnessDays: e?.automated?.freshnessDays ?? "",
    cadenceDays: e?.manual?.cadenceDays ?? "",
    instructions: e?.manual?.instructions ?? "",
    complyBy: e?.complyBy ?? "",
    reason: "",
  };
}

const inRange = (value: number | "", min: number, max: number) => typeof value === "number" && Number.isInteger(value) && value >= min && value <= max;

/** Why the form cannot be saved yet, per field, as i18n keys (empty = nothing the browser can see wrong). */
export function enforcementProblems(values: EnforcementFormValues, adr: AdrResponse): Partial<Record<EnforcementField, ParseKeys>> {
  const problems: Partial<Record<EnforcementField, ParseKeys>> = {};
  const scope = values.scopeQuery.trim();
  const checked = adr.status === "IN_REVIEW" || adr.status === "ACTIVE";
  if (scope.length > MAX_SCOPE_QUERY_LENGTH) problems.scopeQuery = "conformance.enforcement.scopeTooLong";
  // A decision in force never loses its scope: the server answers 400 "withdraw or supersede the ADR instead".
  else if (scope === "" && adr.status === "ACTIVE" && adr.scopeQuery !== null) problems.scopeQuery = "conformance.enforcement.scopeRequiredActive";
  if (values.mode === "" && scope !== "" && checked) problems.mode = "conformance.enforcement.modeRequired";
  if (values.mode === "AUTOMATED") {
    if (!CHECK_ID.test(values.checkId)) problems.checkId = "conformance.enforcement.checkIdInvalid";
    if (!inRange(values.freshnessDays, 1, 365)) problems.freshnessDays = "conformance.enforcement.freshnessInvalid";
  }
  if (values.mode === "MANUAL") {
    if (!inRange(values.cadenceDays, 7, 730)) problems.cadenceDays = "conformance.enforcement.cadenceInvalid";
    const instructions = values.instructions.trim();
    if (instructions === "" || instructions.length > MAX_INSTRUCTIONS_LENGTH) problems.instructions = "conformance.enforcement.instructionsInvalid";
  }
  if (values.mode !== "" && values.complyBy !== "" && !isValidIsoDate(values.complyBy)) problems.complyBy = "conformance.enforcement.complyByInvalid";
  if (adr.status === "ACTIVE") {
    const reason = values.reason.trim();
    if (reason === "") problems.reason = "conformance.amend.reasonRequired";
    else if (Array.from(reason).length > MAX_REASON_LENGTH || /[\r\n]/.test(reason) || hasForbiddenReasonCharacter(reason)) problems.reason = "conformance.amend.reasonInvalid";
  }
  return problems;
}

/** The whole-document PUT body: the overrides echo what the page holds (P1 has no overrides editor), the other mode's fields are left out. */
export function toEnforcementRequest(values: EnforcementFormValues, adr: AdrResponse): AdrEnforcementRequest {
  const scope = values.scopeQuery.trim();
  const base = { scopeQuery: scope === "" ? null : scope, overrides: adr.overrides, ...(adr.status === "ACTIVE" ? { reason: values.reason.trim() } : {}) };
  const complyBy = values.complyBy === "" ? null : values.complyBy;
  if (values.mode === "AUTOMATED") {
    return { ...base, enforcement: { mode: "AUTOMATED", automated: { checkId: values.checkId, freshnessDays: Number(values.freshnessDays) }, complyBy } };
  }
  if (values.mode === "MANUAL") {
    return {
      ...base,
      enforcement: { mode: "MANUAL", manual: { cadenceDays: Number(values.cadenceDays), instructions: values.instructions.trim() }, complyBy },
    };
  }
  return { ...base, enforcement: null };
}
