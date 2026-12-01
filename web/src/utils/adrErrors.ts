import type { ParseKeys, TFunction } from "i18next";
import { ApiError } from "../api/http";
import { loadErrorMessage, saveErrorMessage } from "./saveError";

/** The typed 409 problems the ADR writes answer (`ProblemTypes.kt`); every other 409 is `about:blank` (a name clash). */
const REVISION_CONFLICT = "urn:hammurabi:problem:revision-conflict";
const ILLEGAL_TRANSITION = "urn:hammurabi:problem:illegal-transition";
const ADR_FROZEN = "urn:hammurabi:problem:adr-frozen";
const DISCUSSION_CLOSED = "urn:hammurabi:problem:discussion-closed";
const SUCCESSOR_NOT_ACCEPTED = "urn:hammurabi:problem:successor-not-accepted";
const WAIVER_CLOSED = "urn:hammurabi:problem:waiver-closed";
const WAIVER_DUPLICATE = "urn:hammurabi:problem:waiver-duplicate";
const WAIVER_REQUEST_LIMIT = "urn:hammurabi:problem:waiver-request-limit";
const WAIVER_SETTLED = "urn:hammurabi:problem:waiver-settled";
/** The typed 429 of everything the conformance service's shared limit causes; our own `adr-write` bucket's 429 is a plain one. */
const TOADIE_BUSY = "urn:hammurabi:problem:toadie-busy";
/** The typed 503 of every call that got no answer from the conformance service (or a deployment without it). */
const TOADIE_UNAVAILABLE = "urn:hammurabi:problem:toadie-unavailable";

/**
 * What went stale or is still missing under a write: the document moved on, the content froze, the lifecycle map refused the move, the
 * status closed the discussion, the decision a successor replaces has not accepted it yet, or a waiver write met the window (the ADR is not
 * in force, has no scope or the integration is off), a request already pending or in force for the asset, the most pending requests one
 * person may hold on the ADR, or a waiver that moved on.
 */
export type AdrConflict =
  | "revision"
  | "frozen"
  | "illegalTransition"
  | "discussionClosed"
  | "successorNotAccepted"
  | "waiverClosed"
  | "waiverDuplicate"
  | "waiverRequestLimit"
  | "waiverSettled";

const CONFLICT_BY_TYPE: Record<string, AdrConflict> = {
  [REVISION_CONFLICT]: "revision",
  [ILLEGAL_TRANSITION]: "illegalTransition",
  [ADR_FROZEN]: "frozen",
  [DISCUSSION_CLOSED]: "discussionClosed",
  [SUCCESSOR_NOT_ACCEPTED]: "successorNotAccepted",
  [WAIVER_CLOSED]: "waiverClosed",
  [WAIVER_DUPLICATE]: "waiverDuplicate",
  [WAIVER_REQUEST_LIMIT]: "waiverRequestLimit",
  [WAIVER_SETTLED]: "waiverSettled",
};

/** The typed conflict of a failed write, or null (not a 409, or an untyped one such as a name clash). */
export function adrConflict(err: unknown): AdrConflict | null {
  return err instanceof ApiError && err.status === 409 ? (CONFLICT_BY_TYPE[err.type ?? ""] ?? null) : null;
}

/** True for the 429 Toadie's limits cause (its own, our cap on calls to it, a busy slot, the caller's scope-check budget), told apart by the problem type. */
export function isToadieBusy(err: unknown): boolean {
  return err instanceof ApiError && err.status === 429 && err.type === TOADIE_BUSY;
}

/** True for the typed 503 of a call Toadie did not answer (it is down, refused our key, or the integration is off here). */
export function isToadieUnavailable(err: unknown): boolean {
  return err instanceof ApiError && err.status === 503 && err.type === TOADIE_UNAVAILABLE;
}

/**
 * The SERVER's one fixed sentence for why Toadie gave no answer ("the integration key was rejected; an administrator has to check it",
 * "no longer holds this rule; it will be sent again"), or null. It is ours, never Toadie's text, and is drawn as its own text node (English
 * only: the localized line above it says "not reachable", this one says why).
 */
export function toadieUnavailableDetail(err: unknown): string | null {
  return isToadieUnavailable(err) ? ((err as ApiError).detail ?? null) : null;
}

/** Which write failed — each has its own 400 (and 409) meaning. */
export type AdrWriteKind = "create" | "save" | "transition" | "participants" | "tags" | "supersedes" | "detach" | "accept" | "discussion" | "enforcement" | "waiver";

/** The 400 of each write; a detach has no body and an accept's one field is the page's own, so neither has one to be invalid. */
const INVALID: Record<Exclude<AdrWriteKind, "detach" | "accept">, ParseKeys> = {
  create: "adrs.error.createInvalid",
  save: "adrs.error.saveInvalid",
  transition: "adrs.error.transitionInvalid",
  participants: "adrs.error.participantsInvalid",
  tags: "adrs.error.tagsInvalid",
  supersedes: "adrs.error.supersedesInvalid",
  discussion: "adrs.discussion.error.invalid",
  enforcement: "conformance.error.enforcementInvalid",
  waiver: "conformance.waivers.error.invalid",
};

/** The 404 of each write: the ADR is gone - or, for a detach or an accept, the pending successor is. */
const NOT_FOUND: Record<AdrWriteKind, ParseKeys> = {
  create: "adrs.error.gone",
  save: "adrs.error.gone",
  transition: "adrs.error.gone",
  participants: "adrs.error.gone",
  tags: "adrs.error.gone",
  supersedes: "adrs.error.gone",
  detach: "adrs.error.detachGone",
  accept: "adrs.error.acceptGone",
  discussion: "adrs.discussion.error.gone",
  enforcement: "adrs.error.gone",
  waiver: "conformance.waivers.error.gone",
};

const CONFLICT_KEY: Record<AdrConflict, ParseKeys> = {
  revision: "adrs.error.revisionConflict",
  frozen: "adrs.error.frozen",
  illegalTransition: "adrs.error.illegalTransition",
  discussionClosed: "adrs.discussion.error.closed",
  successorNotAccepted: "adrs.error.successorNotAccepted",
  waiverClosed: "conformance.waivers.error.closed",
  waiverDuplicate: "conformance.waivers.error.duplicate",
  waiverRequestLimit: "conformance.waivers.error.requestLimit",
  waiverSettled: "conformance.waivers.error.settled",
};

/** The untyped 409 of the writes that have their own meaning for it; every other write's is a name clash. */
const UNTYPED_CONFLICT: Partial<Record<AdrWriteKind, ParseKeys>> = {
  supersedes: "adrs.error.supersedesConflict",
  accept: "adrs.error.acceptConflict",
  // Every conflict of the enforcement PUT is typed; an untyped one can only mean the page is stale.
  enforcement: "adrs.error.revisionConflict",
  // The plain 409s of an approval: 1,000 waivers in force, or a set too large for Toadie (revoking one makes room).
  waiver: "conformance.waivers.error.capacity",
};

/** The fixed words of a failed ADR write — never the server's text. */
export function adrWriteError(err: unknown, t: TFunction, kind: AdrWriteKind): string {
  const conflict = adrConflict(err);
  if (conflict) return t(CONFLICT_KEY[conflict]);
  return saveErrorMessage(err, t, {
    // The per-user `adr-write` bucket (120/min) is a plain 429: say what to do, not just the status. Toadie's busyness (the `scope-check`
    // bucket, its own 429, our cap on calls to it) is the typed `toadie-busy` 429 of ANY write that asks it (a move to review, the
    // enforcement PUT): say whose wait it is.
    tooManyRequests: isToadieBusy(err) ? "adrs.error.conformanceBusy" : "common.error.tooManyRequests",
    forbidden: kind === "participants" ? "adrs.error.participantsForbidden" : "adrs.error.forbidden",
    notFound: NOT_FOUND[kind],
    // The untyped 409s: a name clash (create, save), a successor link that closes a cycle / meets a rival successor, or an accept on an
    // ADR that is not in force yet.
    conflict: UNTYPED_CONFLICT[kind] ?? "adrs.error.nameTaken",
    // The typed 503 of a write that needs Toadie's verdict (`urn:hammurabi:problem:toadie-unavailable`): the move to review of an ADR with a scope.
    unavailable: "adrs.error.conformanceUnavailable",
    invalid: kind === "detach" || kind === "accept" ? undefined : INVALID[kind],
    failedStatus: "common.error.saveFailedStatus",
    failed: "common.error.saveFailedNetwork",
  });
}

/**
 * The fixed words of a failed conformance READ (the preview, the summary): Toadie's busyness and its silence each say what to do, every
 * other failure is the usual load sentence. The server's own sentence for an unavailable service is drawn beside it (`toadieUnavailableDetail`).
 */
export function conformanceLoadError(err: unknown, t: TFunction): string {
  if (isToadieBusy(err)) return t("conformance.error.busy");
  if (isToadieUnavailable(err)) return t("conformance.error.unavailable");
  return loadErrorMessage(err, t);
}
