import type { ParseKeys } from "i18next";
import type { AdrEnforcementMode, AdrEnforcementRequest, AdrOverride, AdrResponse } from "../api/adrs";
import { MAX_SCOPE_QUERY_LENGTH } from "./conformance";
import { isValidEntityBlueprint, isValidEntityIdentifier } from "./entityGrammar";
import { isValidIsoDate } from "./isoDate";
import { hasForbiddenReasonCharacter } from "./adrStatus";

// The "Applies to" form (`AdrEnforcementEditor`): its values, the rules the server enforces (mirrored so most refusals never leave the
// browser; the server judges every write) and the request it builds. Bounds: `adr-model.md` "Applies to and enforcement".

const MAX_INSTRUCTIONS_LENGTH = 4000;
/** The server's bounds on the per-asset overrides: at most 200, the instructions of all of them together at most 20,000 characters. */
const MAX_OVERRIDES = 200;
const MAX_OVERRIDE_INSTRUCTIONS_TOTAL = 20_000;
/** The three limits the copy names, handed to every `t()` that words one (the locale strings interpolate them as `{{instructions, number}}` and the like). */
export const ENFORCEMENT_LIMITS = { instructions: MAX_INSTRUCTIONS_LENGTH, overrides: MAX_OVERRIDES, overrideInstructionsTotal: MAX_OVERRIDE_INSTRUCTIONS_TOTAL };
const MAX_REASON_LENGTH = 500;
const CHECK_ID = /^[a-z0-9][a-z0-9._-]{0,63}$/;

/** The parameters of a check, whichever mode uses them: the rule's own and each override's. */
export interface ModeFieldValues {
  checkId: string;
  /** The number fields hold what the user typed, a number or the empty string. */
  freshnessDays: number | "";
  cadenceDays: number | "";
  instructions: string;
}

export type ModeField = keyof ModeFieldValues;

/** One per-asset override as the form holds it: the asset (names trimmed and in Toadie's grammar), the mode and that mode's fields. */
export interface OverrideFormValue extends ModeFieldValues {
  blueprint: string;
  identifier: string;
  mode: AdrEnforcementMode;
}

export interface EnforcementFormValues extends ModeFieldValues {
  scopeQuery: string;
  /** Empty = no enforcement document yet (only a pre-active ADR may keep it so). */
  mode: AdrEnforcementMode | "";
  complyBy: string;
  /** The amendment reason an `ACTIVE` ADR needs; never sent before. */
  reason: string;
  overrides: OverrideFormValue[];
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
    overrides: adr.overrides.map((o) => ({
      blueprint: o.entity.blueprint,
      identifier: o.entity.identifier,
      mode: o.mode,
      checkId: o.automated?.checkId ?? "",
      freshnessDays: o.automated?.freshnessDays ?? "",
      cadenceDays: o.manual?.cadenceDays ?? "",
      instructions: o.manual?.instructions ?? "",
    })),
  };
}

/**
 * Typed instructions as the server stores them (`sanitizeMultiLine`): CRLF and a lone CR become LF, leading blank lines and all trailing
 * whitespace go, the first content line's own indentation stays (an indented code block must survive). Only for LENGTHS and the blank check:
 * the request carries the instructions exactly as typed or stored, so saving an ADR for another reason never rewrites them.
 */
export function sanitizedInstructions(raw: string): string {
  const text = raw.replace(/\r\n?/g, "\n");
  const firstContent = text.search(/\S/);
  if (firstContent < 0) return "";
  return text.slice(text.lastIndexOf("\n", firstContent) + 1).trimEnd();
}

const inRange = (value: number | "", min: number, max: number) => typeof value === "number" && Number.isInteger(value) && value >= min && value <= max;

/** Why a check's fields cannot be saved yet: the rule's own and each override's, one rule set. */
function modeProblems(mode: AdrEnforcementMode, values: ModeFieldValues): Partial<Record<ModeField, ParseKeys>> {
  const problems: Partial<Record<ModeField, ParseKeys>> = {};
  if (mode === "AUTOMATED") {
    if (!CHECK_ID.test(values.checkId)) problems.checkId = "conformance.enforcement.checkIdInvalid";
    if (!inRange(values.freshnessDays, 1, 365)) problems.freshnessDays = "conformance.enforcement.freshnessInvalid";
  } else {
    if (!inRange(values.cadenceDays, 7, 730)) problems.cadenceDays = "conformance.enforcement.cadenceInvalid";
    const instructions = sanitizedInstructions(values.instructions);
    if (instructions === "" || instructions.length > MAX_INSTRUCTIONS_LENGTH) problems.instructions = "conformance.enforcement.instructionsInvalid";
  }
  return problems;
}

/** The ONE key of an asset (names joined by NUL, which the grammar excludes, folded to lower case): duplicates, row keys. */
export const entityKey = (o: { blueprint: string; identifier: string }) => `${o.blueprint}\u0000${o.identifier}`.toLowerCase();

/** The characters of the overrides' manual instructions, as the server sums them (after `sanitizeMultiLine`, see `sanitizedInstructions`). */
export const overrideInstructionsTotal = (overrides: OverrideFormValue[]) =>
  overrides.reduce((sum, o) => sum + (o.mode === "MANUAL" ? sanitizedInstructions(o.instructions).length : 0), 0);

/** One override's own fields, as the server judges them (empty = nothing the browser can see wrong). */
export const overrideProblems = (override: OverrideFormValue) => modeProblems(override.mode, override);

/** Why the overrides as a whole cannot be saved yet, as one i18n key (each row's own problems show on the row). */
function overridesProblem(overrides: OverrideFormValue[]): ParseKeys | undefined {
  if (overrides.length > MAX_OVERRIDES) return "conformance.overrides.tooMany";
  if (new Set(overrides.map(entityKey)).size !== overrides.length) return "conformance.overrides.duplicate";
  if (overrideInstructionsTotal(overrides) > MAX_OVERRIDE_INSTRUCTIONS_TOTAL) return "conformance.overrides.instructionsTooLong";
  if (overrides.some((o) => Object.keys(overrideProblems(o)).length > 0)) return "conformance.overrides.rowInvalid";
  return undefined;
}

/** Why the form cannot be saved yet, per field, as i18n keys (empty = nothing the browser can see wrong). */
export function enforcementProblems(values: EnforcementFormValues, adr: AdrResponse): Partial<Record<EnforcementField, ParseKeys>> {
  const problems: Partial<Record<EnforcementField, ParseKeys>> = {};
  const scope = values.scopeQuery.trim();
  const checked = adr.status === "IN_REVIEW" || adr.status === "ACTIVE";
  if (scope.length > MAX_SCOPE_QUERY_LENGTH) problems.scopeQuery = "conformance.enforcement.scopeTooLong";
  // A decision in force never loses its scope: the server answers 400 "withdraw or supersede the ADR instead".
  else if (scope === "" && adr.status === "ACTIVE" && adr.scopeQuery !== null) problems.scopeQuery = "conformance.enforcement.scopeRequiredActive";
  if (values.mode === "" && scope !== "" && checked) problems.mode = "conformance.enforcement.modeRequired";
  if (values.mode !== "") Object.assign(problems, modeProblems(values.mode, values));
  const overrides = overridesProblem(values.overrides);
  if (overrides) problems.overrides = overrides;
  if (values.mode !== "" && values.complyBy !== "" && !isValidIsoDate(values.complyBy)) problems.complyBy = "conformance.enforcement.complyByInvalid";
  if (adr.status === "ACTIVE") {
    const reason = values.reason.trim();
    if (reason === "") problems.reason = "conformance.amend.reasonRequired";
    else if (Array.from(reason).length > MAX_REASON_LENGTH || /[\r\n]/.test(reason) || hasForbiddenReasonCharacter(reason)) problems.reason = "conformance.amend.reasonInvalid";
  }
  return problems;
}

export interface AddOverrideProblems {
  blueprint?: ParseKeys;
  identifier?: ParseKeys;
  /** The list refuses the asset: it is already there, or the list is full. */
  list?: ParseKeys;
}

/**
 * A new override for the asset typed or picked: both names trimmed and in Toadie's grammar, the asset not in the list yet (case-insensitively)
 * and the list under its limit. It starts in the OTHER mode than the rule's (an override changes one asset's mode), with empty fields to fill.
 */
export function addOverride(
  overrides: OverrideFormValue[],
  entity: { blueprint: string; identifier: string },
  ruleMode: EnforcementFormValues["mode"],
): { overrides: OverrideFormValue[] } | { problems: AddOverrideProblems } {
  const blueprint = entity.blueprint.trim();
  const identifier = entity.identifier.trim();
  const problems: AddOverrideProblems = {};
  if (!isValidEntityBlueprint(blueprint)) problems.blueprint = "conformance.overrides.blueprintInvalid";
  if (!isValidEntityIdentifier(identifier)) problems.identifier = "conformance.overrides.identifierInvalid";
  if (Object.keys(problems).length > 0) return { problems };
  if (overrides.some((o) => entityKey(o) === entityKey({ blueprint, identifier }))) return { problems: { list: "conformance.overrides.alreadyListed" } };
  if (overrides.length >= MAX_OVERRIDES) return { problems: { list: "conformance.overrides.tooMany" } };
  const mode = ruleMode === "MANUAL" ? "AUTOMATED" : "MANUAL";
  return { overrides: [...overrides, { blueprint, identifier, mode, checkId: "", freshnessDays: "", cadenceDays: "", instructions: "" }] };
}

function toOverride(o: OverrideFormValue): AdrOverride {
  const entity = { blueprint: o.blueprint, identifier: o.identifier };
  if (o.mode === "AUTOMATED") return { entity, mode: "AUTOMATED", automated: { checkId: o.checkId, freshnessDays: Number(o.freshnessDays) } };
  return { entity, mode: "MANUAL", manual: { cadenceDays: Number(o.cadenceDays), instructions: o.instructions } };
}

/** The whole-document PUT body: the overrides as the form holds them, the other mode's fields (the rule's and each override's) left out. */
export function toEnforcementRequest(values: EnforcementFormValues, adr: AdrResponse): AdrEnforcementRequest {
  const scope = values.scopeQuery.trim();
  const base = { scopeQuery: scope === "" ? null : scope, overrides: values.overrides.map(toOverride), ...(adr.status === "ACTIVE" ? { reason: values.reason.trim() } : {}) };
  const complyBy = values.complyBy === "" ? null : values.complyBy;
  if (values.mode === "AUTOMATED") {
    return { ...base, enforcement: { mode: "AUTOMATED", automated: { checkId: values.checkId, freshnessDays: Number(values.freshnessDays) }, complyBy } };
  }
  if (values.mode === "MANUAL") {
    return {
      ...base,
      enforcement: { mode: "MANUAL", manual: { cadenceDays: Number(values.cadenceDays), instructions: values.instructions }, complyBy },
    };
  }
  return { ...base, enforcement: null };
}
