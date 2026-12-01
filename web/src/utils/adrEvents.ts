import type { TFunction } from "i18next";
import type { AdrEventResponse } from "../api/adrs";
import { isAdrRole, isAdrStatus } from "./adrStatus";
import { ADR_TEXT_FIELDS } from "./adrForm";

// The history renders the server's structured events in the viewer's language (`adr-model.md` "History"): the event type picks the title,
// its string params fill the sentence and the changed-field lines. No rendered text is stored, so a Polish reader gets Polish for old events too.

const DASH = "—";

/** A status name from an event param in the viewer's language (an unknown value shows as recorded). */
function statusName(value: string | undefined, t: TFunction): string {
  return isAdrStatus(value) ? t(`adrs.status.${value}`) : (value ?? DASH);
}

function roleName(value: string | undefined, t: TFunction): string {
  return isAdrRole(value) ? t(`adrs.role.${value}`) : (value ?? DASH);
}

/** The asset a waiver event names, identity first: the identifier, then its blueprint in brackets (a missing one is a dash). */
function waiverAsset(p: AdrEventResponse["params"]): string {
  return p.identifier === undefined ? DASH : `${p.identifier} (${p.blueprint ?? DASH})`;
}

/** The one sentence an event leads with. */
export function describeAdrEvent(event: AdrEventResponse, t: TFunction): string {
  const p = event.params;
  switch (event.type) {
    case "CREATED":
      return t("adrs.history.event.CREATED");
    case "UPDATED":
      return t("adrs.history.event.UPDATED");
    case "TRANSITIONED":
      // The two moves 0.7.0 added read as their own sentence; every other move (and an unknown pair) is the generic from/to.
      if (p.from === "IN_REVIEW" && p.to === "SOLUTION_DRAFT") return t("adrs.history.event.SENT_BACK");
      if (p.from === "ACTIVE" && p.to === "WITHDRAWN") return t("adrs.history.event.DECISION_WITHDRAWN");
      return t("adrs.history.event.TRANSITIONED", { from: statusName(p.from, t), to: statusName(p.to, t) });
    case "PARTICIPANT_ADDED":
      return t("adrs.history.event.PARTICIPANT_ADDED", { name: p.name ?? DASH, role: roleName(p.role, t) });
    case "PARTICIPANT_REMOVED":
      return t("adrs.history.event.PARTICIPANT_REMOVED", { name: p.name ?? DASH, role: roleName(p.role, t) });
    case "PARTICIPANT_CHANGED":
      return t("adrs.history.event.PARTICIPANT_CHANGED", { name: p.name ?? DASH, from: roleName(p.from, t), to: roleName(p.to, t) });
    case "EXPIRED":
      return t("adrs.history.event.EXPIRED", { expiresOn: p.expiresOn ?? DASH });
    case "SUPERSEDED":
      return t("adrs.history.event.SUPERSEDED", { key: p.key ?? DASH });
    case "TAGS_CHANGED":
      return t("adrs.history.event.TAGS_CHANGED");
    case "SUCCESSOR_UNLINKED":
      // Written on the predecessor too when its owner detached the pending successor: that one names the successor, not a predecessor.
      return t(p.successorId === undefined ? "adrs.history.event.SUCCESSOR_UNLINKED" : "adrs.history.event.SUCCESSOR_DETACHED", { key: p.key ?? DASH });
    case "SUCCESSOR_LINKED":
    case "SUCCESSOR_ACTIVATED":
      return t(`adrs.history.event.${event.type}`, { key: p.key ?? DASH });
    case "SUCCESSOR_ACCEPTED":
      // Written on both ends: the successor's names the predecessor it will replace, the predecessor's (`successorId`) names the successor.
      return t(p.successorId === undefined ? "adrs.history.event.SUCCESSOR_ACCEPTED" : "adrs.history.event.SUCCESSOR_ACCEPTED_FOR", { key: p.key ?? DASH });
    case "PREDECESSOR_ENDED":
      // Written on the successor when the ADR it was set to replace was cancelled, withdrawn or expired (`status` is the new one).
      return t("adrs.history.event.PREDECESSOR_ENDED", { key: p.key ?? DASH, status: statusName(p.status, t) });
    case "ENFORCEMENT_CHANGED":
    case "SCOPE_AMENDED":
      // "Applies to" (1.4.0): the sentence names the fact, the lines under it (`enforcementLines`) what changed and, for an amendment, why.
      return t(`adrs.history.event.${event.type}`);
    case "WAIVER_REQUESTED":
    case "WAIVER_REJECTED":
    case "WAIVER_REVOKED":
      // Waivers (1.7.0): the asset only; the reason and the decision's note are read through the waiver, never carried by the event.
      return t(`adrs.history.event.${event.type}`, { entity: waiverAsset(p) });
    case "WAIVER_APPROVED":
    case "WAIVER_EXTENDED":
    case "WAIVER_EXPIRED":
      return t(`adrs.history.event.${event.type}`, { entity: waiverAsset(p), until: p.until ?? DASH });
    case "COMMENTED":
    case "QUESTION_ASKED":
    case "QUESTION_ANSWERED":
    case "QUESTION_REOPENED":
    case "ISSUE_RAISED":
    case "ESCALATED":
      return t(`adrs.history.event.${event.type}`);
    case "ISSUE_RESOLVED":
      return t(p.kind === "ESCALATION" ? "adrs.history.event.ESCALATION_RESOLVED" : "adrs.history.event.ISSUE_RESOLVED");
    case "ISSUE_REOPENED":
      return t(p.kind === "ESCALATION" ? "adrs.history.event.ESCALATION_REOPENED" : "adrs.history.event.ISSUE_REOPENED");
  }
}

/** One line per changed field of an UPDATED event (the Markdown fields by name only, the short ones with their sides). */
function changedLines(p: AdrEventResponse["params"], t: TFunction): string[] {
  return (p.changed ?? "")
    .split(",")
    .filter((field) => field !== "")
    .map((field) => {
      if (field === "name") return t("adrs.history.line.name", { from: p["name.from"] ?? DASH, to: p["name.to"] ?? DASH });
      if (field === "expiresOn") {
        const from = p["expiresOn.from"];
        const to = p["expiresOn.to"];
        if (from !== undefined && to !== undefined) return t("adrs.history.line.expiryChanged", { from, to });
        return to !== undefined ? t("adrs.history.line.expirySet", { to }) : t("adrs.history.line.expiryCleared", { from: from ?? DASH });
      }
      const known = (ADR_TEXT_FIELDS as readonly string[]).includes(field);
      return t("adrs.history.line.textChanged", { field: known ? t(`adrs.field.${field as (typeof ADR_TEXT_FIELDS)[number]}`) : field });
    });
}

/** The fields of an ENFORCEMENT_CHANGED event that carry their two sides, and the words of each line. */
const ENFORCEMENT_SIDES = {
  checkId: "conformance.history.line.checkId",
  freshnessDays: "conformance.history.line.freshnessDays",
  cadenceDays: "conformance.history.line.cadenceDays",
  complyBy: "conformance.history.line.complyBy",
  overrides: "conformance.history.line.overrides",
} as const;

/** A check mode in the viewer's language (an unknown value shows as recorded, an absent one as unset). */
function modeName(value: string | undefined, t: TFunction): string {
  if (value === "AUTOMATED" || value === "MANUAL") return t(`conformance.mode.${value}`);
  return value ?? t("conformance.history.line.unset");
}

/** One line per changed field of an ENFORCEMENT_CHANGED event: the scope and the instructions by NAME only, the short fields with their sides. */
function enforcementLines(p: AdrEventResponse["params"], t: TFunction): string[] {
  return (p.changed ?? "")
    .split(",")
    .filter((field) => field !== "")
    .map((field) => {
      const from = p[`${field}.from`];
      const to = p[`${field}.to`];
      const unset = t("conformance.history.line.unset");
      if (field === "scopeQuery") return t("conformance.history.line.scopeQuery");
      if (field === "instructions") return t("conformance.history.line.instructions");
      if (field === "mode") return t("conformance.history.line.mode", { from: modeName(from, t), to: modeName(to, t) });
      if (field === "overrides" && from === undefined && to === undefined) return t("conformance.history.line.overridesChanged");
      if (Object.hasOwn(ENFORCEMENT_SIDES, field)) return t(ENFORCEMENT_SIDES[field as keyof typeof ENFORCEMENT_SIDES], { from: from ?? unset, to: to ?? unset });
      return field;
    });
}

/** The tag names a TAGS_CHANGED event added and removed, one line each (a side with none has no line). */
function tagLines(p: AdrEventResponse["params"], t: TFunction): string[] {
  return [
    ...(p.added ? [t("adrs.history.line.tagsAdded", { tags: p.added.split(",").join(", ") })] : []),
    ...(p.removed ? [t("adrs.history.line.tagsRemoved", { tags: p.removed.split(",").join(", ") })] : []),
  ];
}

/** The dimmed detail lines under an event's sentence: the new ADR's key and name, an edit's changed fields, a tag change's names, the other ADR's name for a link, or the reason of a move. */
export function adrEventLines(event: AdrEventResponse, t: TFunction): string[] {
  const p = event.params;
  switch (event.type) {
    case "CREATED":
      return [t("adrs.history.line.created", { key: p.key ?? DASH, name: p.name ?? DASH })];
    case "SUPERSEDED":
    case "SUCCESSOR_LINKED":
    case "SUCCESSOR_UNLINKED":
    case "SUCCESSOR_ACTIVATED":
    case "SUCCESSOR_ACCEPTED":
    case "PREDECESSOR_ENDED":
      return [t("adrs.history.line.adrName", { name: p.name ?? DASH })];
    case "UPDATED":
      return changedLines(p, t);
    case "TAGS_CHANGED":
      return tagLines(p, t);
    case "ENFORCEMENT_CHANGED":
      return enforcementLines(p, t);
    case "TRANSITIONED":
    case "SCOPE_AMENDED":
      return p.reason ? [t("adrs.history.line.reason", { reason: p.reason })] : [];
    default:
      return [];
  }
}

/** Who did it: the recorded name (with a note for a since-deleted account), or "the system" for the sweep. */
export function adrEventActor(event: AdrEventResponse, t: TFunction): string {
  if (event.actorId === null || event.actorName === null) return t("adrs.history.system");
  return event.actorDeleted ? t("adrs.history.deletedAccount", { name: event.actorName }) : event.actorName;
}
