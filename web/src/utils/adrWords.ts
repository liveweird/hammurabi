import type { TFunction } from "i18next";
import { isDiscussionKind } from "./adrDiscussion";
import { isAdrRole, isAdrStatus } from "./adrStatus";

// The status, role and entry-kind WORDS the structured texts read through (the history's events in `adrEvents.ts`, the bell's notices in
// `notificationText.ts`): the ADR pages' own `adrs.status.*`, `adrs.role.*` and `adrs.discussion.kind.*`, never copied. A value this build does
// not know shows as the server sent it (the contract: a client treats an unknown value as plain text), and a missing one as a dash.

export const DASH = "—";

export function statusWord(value: string | null | undefined, t: TFunction): string {
  return isAdrStatus(value) ? t(`adrs.status.${value}`) : (value ?? DASH);
}

export function roleWord(value: string | null | undefined, t: TFunction): string {
  return isAdrRole(value) ? t(`adrs.role.${value}`) : (value ?? DASH);
}

export function kindWord(value: string | null | undefined, t: TFunction): string {
  return isDiscussionKind(value) ? t(`adrs.discussion.kind.${value}`) : (value ?? DASH);
}
