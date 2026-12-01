import type { TFunction } from "i18next";
import { DAY_MS } from "./isoDate";

export function wholeDays(from: number, to: number): number {
  return Math.max(0, Math.floor((to - from) / DAY_MS));
}

/** How long before the server's snapshot (`generatedAt`) an event happened, in My work's words ("Just now", "3 hours ago"). */
export function relativeTime(at: number, generatedAt: number, t: TFunction): string {
  const minutes = Math.max(0, Math.floor((generatedAt - at) / 60_000));
  if (minutes < 1) return String(t("myWork.relative.now"));
  if (minutes < 60) return String(t("myWork.relative.minutes", { count: minutes }));
  const hours = Math.floor(minutes / 60);
  if (hours < 24) return String(t("myWork.relative.hours", { count: hours }));
  return String(t("myWork.relative.days", { count: Math.floor(hours / 24) }));
}
