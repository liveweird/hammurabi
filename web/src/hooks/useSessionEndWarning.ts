import { useSyncExternalStore } from "react";
import { getSessionExpiresAt } from "../api/session";
import { subscribe as subscribeAuth } from "../auth";

/** How long before the end of an Okta-started session the notice appears. */
export const SESSION_WARNING_LEAD_MS = 5 * 60_000;
/**
 * The longest single timer: a limit of up to 30 days would overflow `setTimeout` (a 32-bit millisecond delay), and a laptop that sleeps
 * stalls a long timer; waking up, a short one fires within a minute. `visibilitychange` re-checks at once on a tab coming back.
 */
const MAX_WAIT_MS = 60_000;

/** Now within the warning window of a known end? Module level on purpose: a component body must not read the clock. */
function withinWarning(): boolean {
  const end = getSessionExpiresAt();
  return end !== null && Date.now() >= end - SESSION_WARNING_LEAD_MS;
}

function subscribe(onChange: () => void): () => void {
  let timer: ReturnType<typeof setTimeout> | undefined;
  const arm = () => {
    clearTimeout(timer);
    timer = undefined;
    const end = getSessionExpiresAt();
    if (end === null) return;
    const wait = end - SESSION_WARNING_LEAD_MS - Date.now();
    if (wait <= 0) return; // due: the snapshot is already true, nothing more to wait for until the end changes
    timer = setTimeout(fire, Math.min(wait, MAX_WAIT_MS));
  };
  // Every trigger (the timer, an auth change, the tab coming back) re-reads the snapshot, then re-arms against the end now stored.
  const fire = () => {
    onChange();
    arm();
  };
  const unsubscribeAuth = subscribeAuth(fire);
  document.addEventListener("visibilitychange", fire);
  arm();
  return () => {
    clearTimeout(timer);
    unsubscribeAuth();
    document.removeEventListener("visibilitychange", fire);
  };
}

/**
 * True once the clock is within [SESSION_WARNING_LEAD_MS] of the stored end of an Okta-started session (never for a password
 * session). Informational only: the server alone ends a session, the client's clock never does.
 */
export function useSessionEndWarning(): boolean {
  return useSyncExternalStore(subscribe, withinWarning, () => false);
}
