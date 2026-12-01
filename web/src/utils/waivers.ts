import type { MantineColor } from "@mantine/core";
import type { ParseKeys } from "i18next";
import { ApiError } from "../api/http";
import type { WaiverCreateRequest, WaiverState } from "../api/waivers";
import { hasForbiddenReasonCharacter } from "./adrStatus";
import { isValidEntityBlueprint, isValidEntityIdentifier } from "./entityGrammar";
import { addDays, epochMillisToIsoDate, isValidIsoDate } from "./isoDate";

// The waiver forms' vocabulary (`adr-model.md` "Waivers"): the server's bounds mirrored so the browser refuses what the server would answer
// 400 to (the server judges every write), the state colours, and the reading of a 400 that got through.

/** The server's bounds (`MAX_WAIVER_REASON_LENGTH`, `MAX_WAIVER_NOTE_LENGTH`, `MAX_WAIVER_TITLE_LENGTH`), UTF-16 units as Kotlin counts them. */
export const WAIVER_LIMITS = { reason: 2000, note: 2000, title: 200 } as const;

/** A page of waivers: small enough for a tab that also holds the conformance panel. */
export const WAIVERS_PAGE_SIZE = 10;

export const WAIVER_STATES: readonly WaiverState[] = ["REQUESTED", "APPROVED", "REJECTED", "REVOKED", "EXPIRED"];

/** The app-wide vocabulary: grape = waiting (a request), teal = success (granted), orange = warning (taken back), gray = neutral (final). */
export const WAIVER_STATE_COLOR: Record<WaiverState, MantineColor> = {
  REQUESTED: "grape",
  APPROVED: "teal",
  REJECTED: "gray",
  REVOKED: "orange",
  EXPIRED: "gray",
};

/** The last page a list of [total] waivers has (an empty list is page 1). */
export const lastWaiverPage = (total: number) => Math.max(1, Math.ceil(total / WAIVERS_PAGE_SIZE));

/** Today as the server counts it: the UTC calendar day. Only the browser's mirror of the server's bound; every verdict is the server's. */
export const utcToday = (now = Date.now()) => epochMillisToIsoDate(now);

// Control characters (ISO controls: C0, DEL, C1, so a line break too) and the hidden direction characters of `isHiddenFormatting`.
const HIDDEN = "\\u2028\\u2029\\u202A-\\u202E\\u2066-\\u2069";
const FORBIDDEN_IN_TITLE = new RegExp(`[\\p{Cc}${HIDDEN}]`, "u");
// A reason leaves the deployment (Toadie stores it): the three bidirectional MARKS are refused on top.
const FORBIDDEN_IN_REASON = new RegExp(`[\\p{Cc}${HIDDEN}\\u061C\\u200E\\u200F]`, "u");

export type WaiverField = "blueprint" | "identifier" | "entityTitle" | "reason" | "requestedUntil" | "until" | "note";

export type WaiverRequestValues = { blueprint: string; identifier: string; entityTitle: string; reason: string; requestedUntil: string };

type Problems = Partial<Record<WaiverField, ParseKeys>>;

function reasonProblem(reason: string): ParseKeys | undefined {
  const trimmed = reason.trim();
  if (trimmed === "") return "conformance.waivers.problem.reasonRequired";
  if (FORBIDDEN_IN_REASON.test(trimmed)) return "conformance.waivers.problem.reasonInvalid";
  return trimmed.length > WAIVER_LIMITS.reason ? "conformance.waivers.problem.reasonTooLong" : undefined;
}

function dayProblem(day: string, today: string): ParseKeys | undefined {
  if (!isValidIsoDate(day)) return "conformance.waivers.problem.dayInvalid";
  return day < today ? "conformance.waivers.problem.dayPast" : undefined;
}

/** Why a request cannot be sent yet, per field (empty = nothing the browser can see wrong). The entity follows `entityGrammar`. */
export function waiverRequestProblems(values: WaiverRequestValues, today: string): Problems {
  const problems: Problems = {};
  if (!isValidEntityBlueprint(values.blueprint.trim())) problems.blueprint = "conformance.overrides.blueprintInvalid";
  if (!isValidEntityIdentifier(values.identifier.trim())) problems.identifier = "conformance.overrides.identifierInvalid";
  const title = values.entityTitle.trim();
  if (FORBIDDEN_IN_TITLE.test(title) || title.length > WAIVER_LIMITS.title) problems.entityTitle = "conformance.waivers.problem.title";
  const reason = reasonProblem(values.reason);
  if (reason) problems.reason = reason;
  const day = dayProblem(values.requestedUntil, today);
  if (day) problems.requestedUntil = day;
  return problems;
}

/** The request body: every text trimmed as the server trims it, a blank title left out. */
export function waiverRequestBody(values: WaiverRequestValues): WaiverCreateRequest {
  const title = values.entityTitle.trim();
  return {
    entity: { blueprint: values.blueprint.trim(), identifier: values.identifier.trim() },
    ...(title === "" ? {} : { entityTitle: title }),
    reason: values.reason.trim(),
    requestedUntil: values.requestedUntil,
  };
}

/** A title Toadie showed for an asset, as a label to send with the request: "" when it is not one the server would take (it is optional anyway). */
export function usableEntityTitle(raw: string | null | undefined): string {
  const title = (raw ?? "").trim();
  return title.length > WAIVER_LIMITS.title || FORBIDDEN_IN_TITLE.test(title) ? "" : title;
}

/**
 * The days an approval may grant: from today to the earlier of the requested day and the ADR's expiry date (the server's `waiverLastDay`).
 * `max` below `min` cannot happen while the server offers `canApprove`; the form then reports the day as too late.
 */
export function approvalBounds(requestedUntil: string, adrExpiresOn: string | null, today: string): { min: string; max: string } {
  const max = adrExpiresOn !== null && adrExpiresOn < requestedUntil ? adrExpiresOn : requestedUntil;
  return { min: today, max };
}

export function approvalDayProblem(until: string, bounds: { min: string; max: string }): ParseKeys | undefined {
  // No day is left to grant (the requested day or the ADR's expiry date has passed): say so, never an inverted range.
  if (bounds.max < bounds.min) return "conformance.waivers.problem.untilNoRoom";
  if (!isValidIsoDate(until)) return "conformance.waivers.problem.dayInvalid";
  if (until < bounds.min) return "conformance.waivers.problem.dayPast";
  return until > bounds.max ? "conformance.waivers.problem.untilTooLate" : undefined;
}

/** The last day a date can spell (the server's cap on an extension when the ADR has no expiry date). */
const LAST_WAIVER_DAY = "9999-12-31";

/** How far an extension's day is offered by default: one more month (the clamp to the bounds still applies). */
const EXTENSION_DEFAULT_DAYS = 30;

/**
 * The days an extension may name (the server's rule): strictly after the waiver's current last day, up to the ADR's expiry date when it has
 * one, else the last day a date can spell. The requested day is no bound (the Approver may grant more than was asked). The server judges.
 */
export function extensionBounds(currentUntil: string, adrExpiresOn: string | null): { min: string; max: string } {
  // addDays would overflow past 9999-12-31 (no later day exists, and the problem below says so).
  const min = currentUntil >= LAST_WAIVER_DAY ? currentUntil : addDays(currentUntil, 1);
  return { min, max: adrExpiresOn ?? LAST_WAIVER_DAY };
}

/** The day an extension opens on: [EXTENSION_DEFAULT_DAYS] after the current last day, never beyond the latest day allowed. */
export function extensionDefaultDay(currentUntil: string, bounds: { min: string; max: string }): string {
  const proposed = addDays(currentUntil, EXTENSION_DEFAULT_DAYS);
  // A year past 9999 does not spell as `YYYY-MM-DD` (and would sort before `9999`): it is beyond every bound.
  return !isValidIsoDate(proposed) || proposed > bounds.max ? bounds.max : proposed;
}

export function extensionDayProblem(until: string, currentUntil: string, bounds: { min: string; max: string }): ParseKeys | undefined {
  // No later day is left (the ADR's expiry date is not after the current last day, or it is the last day a date has): say so.
  if (bounds.max <= currentUntil) return "conformance.waivers.problem.extendNoRoom";
  if (!isValidIsoDate(until)) return "conformance.waivers.problem.dayInvalid";
  if (until < bounds.min) return "conformance.waivers.problem.extendTooEarly";
  return until > bounds.max ? "conformance.waivers.problem.extendTooLate" : undefined;
}

/**
 * The length the server counts of a note (`sanitizeMultiLine`): line breaks normalised, leading blank lines and trailing whitespace dropped,
 * the first content line's own indentation kept. The note is SENT as typed; the server does the sanitising.
 */
export function noteLength(note: string): number {
  return note.replace(/\r\n?/g, "\n").replace(/^(?:[^\S\n]*\n)+/, "").trimEnd().length;
}

/** The note of a decision: optional multi-line text of at most 2,000 (as the server counts it, `noteLength`). */
export function noteProblem(note: string): ParseKeys | undefined {
  if (hasForbiddenReasonCharacter(note)) return "conformance.waivers.problem.noteInvalid";
  return noteLength(note) > WAIVER_LIMITS.note ? "conformance.waivers.problem.noteTooLong" : undefined;
}

// The server's validators name the field first ("reason must be 1-2000 characters"): enough to say WHICH field a 400 that got past the
// browser's mirror is about. Only the choice of field is read from it; the words beside the field are ours.
const FIELD_OF_DETAIL: readonly (readonly [string, WaiverField])[] = [
  ["entity.blueprint", "blueprint"],
  ["entity.identifier", "identifier"],
  ["entityTitle", "entityTitle"],
  ["reason", "reason"],
  ["requestedUntil", "requestedUntil"],
  ["until", "until"],
  ["note", "note"],
];

/** What stands beside a field the server refused although the browser's mirror let it through: the field's whole rule, in fixed words. */
export const REFUSED_BY_SERVER: Record<WaiverField, ParseKeys> = {
  blueprint: "conformance.overrides.blueprintInvalid",
  identifier: "conformance.overrides.identifierInvalid",
  entityTitle: "conformance.waivers.problem.title",
  reason: "conformance.waivers.problem.reasonInvalid",
  requestedUntil: "conformance.waivers.problem.dayRefused",
  until: "conformance.waivers.problem.untilRefused",
  note: "conformance.waivers.problem.noteInvalid",
};

/** The field a 400 of a waiver write is about, or null (the body as a whole, or a message this build does not recognise). */
export function waiverProblemField(err: unknown): WaiverField | null {
  if (!(err instanceof ApiError) || err.status !== 400) return null;
  const detail = err.detail ?? "";
  return FIELD_OF_DETAIL.find(([prefix]) => detail.startsWith(`${prefix} `))?.[1] ?? null;
}
