import type { TFunction } from "i18next";
import type { NotificationItem } from "../api/notifications";
import { isDiscussionKind } from "./adrDiscussion";
import { isAdrRole, isAdrStatus } from "./adrStatus";

// The bell renders the server's structured notices in the viewer's language (`adr-model.md` "Notifications"): the type picks the sentence, the
// notice's ids and `detail` fill it. The role, status and entry-kind WORDS are the ADR pages' own (`adrs.role.*`, `adrs.status.*`,
// `adrs.discussion.kind.*`), never copied here. A value this build does not know shows as the server sent it (the contract: a client treats an
// unknown value as plain text), and a missing one as a dash.

const DASH = "—";

function roleWord(detail: string | null, t: TFunction): string {
  return isAdrRole(detail) ? t(`adrs.role.${detail}`) : (detail ?? DASH);
}

function statusWord(detail: string | null, t: TFunction): string {
  return isAdrStatus(detail) ? t(`adrs.status.${detail}`) : (detail ?? DASH);
}

function kindWord(detail: string | null, t: TFunction): string {
  return isDiscussionKind(detail) ? t(`adrs.discussion.kind.${detail}`) : (detail ?? DASH);
}

/**
 * The two counts of a weekly report's `detail` (`"<nonCompliant>,<stale>"`), parsed as strictly as the server's email does: exactly two groups of
 * one to nine ASCII digits. Anything else (a later release's detail, damage) is null and the sentence goes without numbers.
 */
const REPORT_COUNTS = /^(\d{1,9}),(\d{1,9})$/;

function reportCounts(detail: string | null): { nonCompliant: number; overdue: number } | null {
  const match = detail === null ? null : REPORT_COUNTS.exec(detail);
  return match ? { nonCompliant: Number(match[1]), overdue: Number(match[2]) } : null;
}

/**
 * A waiver outcome's `detail` (`APPROVED,<day>`, `REJECTED`, `REVOKED`, `EXPIRED,<day>`, `EXTENDED,<day>`), parsed as strictly as the server's email
 * does: the state word alone for a rejection and a revocation, the state and an ISO day for an approval, an expiry and an extension. Anything
 * else (a later release's detail, damage) is null and the sentence says only that the request was decided.
 */
const WAIVER_OUTCOME = /^(?:(REJECTED|REVOKED)|(APPROVED|EXPIRED|EXTENDED),(\d{4}-\d{2}-\d{2}))$/;

type WaiverSentence = "WAIVER_APPROVED" | "WAIVER_REJECTED" | "WAIVER_REVOKED" | "WAIVER_LAPSED" | "WAIVER_EXTENDED" | "WAIVER_DECIDED_PLAIN";

const DAY_SENTENCE = { APPROVED: "WAIVER_APPROVED", EXPIRED: "WAIVER_LAPSED", EXTENDED: "WAIVER_EXTENDED" } as const;

function waiverSentence(detail: string | null): { key: WaiverSentence; day?: string } {
  const match = detail === null ? null : WAIVER_OUTCOME.exec(detail);
  if (!match) return { key: "WAIVER_DECIDED_PLAIN" };
  if (match[1]) return { key: match[1] === "REJECTED" ? "WAIVER_REJECTED" : "WAIVER_REVOKED" };
  return { key: DAY_SENTENCE[match[2] as keyof typeof DAY_SENTENCE], day: match[3] };
}

/**
 * A waiver expiry reminder's `detail` (its last exempt day, `YYYY-MM-DD`), parsed as strictly as the server's email does: an anchored ASCII day
 * and nothing else. Anything else (a later release's detail, damage) is null and the sentence goes without the day.
 */
const WAIVER_DAY = /^\d{4}-\d{2}-\d{2}$/;

/** One sentence per notice, text only (`escapeValue` is off in i18n because React escapes). An unknown type shows its raw name. */
export function describeNotification(n: NotificationItem, t: TFunction): string {
  const params = { actor: n.actorName ?? t("notifications.system"), key: n.adrKey, other: n.otherAdrKey ?? DASH, date: n.detail ?? DASH };
  switch (n.type) {
    case "ROLE_ASSIGNED":
    case "ROLE_REMOVED":
      return t(`notifications.event.${n.type}`, { ...params, role: roleWord(n.detail, t) });
    case "STATUS_CHANGED":
      // An in-review ADR returned to draft is "sent back" (the server's own detail word), not a plain move to the draft status.
      return n.detail === "SENT_BACK"
        ? t("notifications.event.STATUS_SENT_BACK", params)
        : t("notifications.event.STATUS_CHANGED", { ...params, status: statusWord(n.detail, t) });
    case "DISCUSSION_POSTED":
      return t("notifications.event.DISCUSSION_POSTED", { ...params, kind: kindWord(n.detail, t) });
    case "DISCUSSION_SETTLED":
      // An answered QUESTION is its own sentence; an issue or escalation (and whatever a newer server adds) was resolved.
      return n.detail === "QUESTION"
        ? t("notifications.event.DISCUSSION_ANSWERED", params)
        : t("notifications.event.DISCUSSION_RESOLVED", { ...params, kind: kindWord(n.detail, t) });
    case "ADR_EXPIRED":
    case "ADR_SUPERSEDED":
    case "SUCCESSOR_LINKED":
    case "SUCCESSOR_UNLINKED":
    case "SUCCESSOR_ACCEPTED":
    case "EXPIRY_REMINDER":
      return t(`notifications.event.${n.type}`, params);
    case "PREDECESSOR_ENDED":
      // The notice is about the successor (`key`); `other` is the predecessor that ended and the detail its new status.
      return t("notifications.event.PREDECESSOR_ENDED", { ...params, status: statusWord(n.detail, t) });
    case "EXPIRY_CHANGED":
      // The server's detail is the new date; absent means the date was removed (its own sentence).
      return n.detail === null
        ? t("notifications.event.EXPIRY_REMOVED", params)
        : t("notifications.event.EXPIRY_CHANGED", params);
    case "CONFORMANCE_REPORT": {
      const counts = reportCounts(n.detail);
      return counts ? t("notifications.event.CONFORMANCE_REPORT", { ...params, ...counts }) : t("notifications.event.CONFORMANCE_REPORT_PLAIN", params);
    }
    case "WAIVER_REQUESTED":
      return t("notifications.event.WAIVER_REQUESTED", params);
    case "WAIVER_DECIDED": {
      const { key, day } = waiverSentence(n.detail);
      return t(`notifications.event.${key}`, { ...params, date: day });
    }
    case "WAIVER_EXPIRY_REMINDER":
      return n.detail !== null && WAIVER_DAY.test(n.detail)
        ? t("notifications.event.WAIVER_ENDS", { ...params, date: n.detail })
        : t("notifications.event.WAIVER_ENDS_PLAIN", params);
    default:
      return n.type;
  }
}
