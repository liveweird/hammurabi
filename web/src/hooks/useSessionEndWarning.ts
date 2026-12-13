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

/** Where the clock stands against a stored end: nothing to say, the warning window, or past the end (the server ends the session). */
export type SessionEndPhase = "none" | "warning" | "ended";

/** Module level on purpose: a component body must not read the clock. */
function currentPhase(): SessionEndPhase {
  const end = getSessionExpiresAt();
  if (end === null) return "none";
  const now = Date.now();
  // The exact end, no SESSION_END_TOLERANCE_MS: this phase only words an in-page notice ("ended" or the warning), it ends nothing. The
  // one-minute tolerance belongs to the sign-out wording, where a rejected refresh at the limit must be told apart from other causes.
  if (now >= end) return "ended";
  return now >= end - SESSION_WARNING_LEAD_MS ? "warning" : "none";
}

function subscribe(onChange: () => void): () => void {
  let timer: ReturnType<typeof setTimeout> | undefined;
  const arm = () => {
    clearTimeout(timer);
    timer = undefined;
    const end = getSessionExpiresAt();
    if (end === null) return;
    // The next boundary: the start of the warning window, then the end itself; past the end there is nothing left to wait for.
    const now = Date.now();
    const boundary = now < end - SESSION_WARNING_LEAD_MS ? end - SESSION_WARNING_LEAD_MS : end;
    const wait = boundary - now;
    if (wait <= 0) return;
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
 * `"warning"` once the clock is within [SESSION_WARNING_LEAD_MS] of the stored end of an Okta-started session, `"ended"` once it has
 * passed it (an idle tab: the server ends the session at the next request), `"none"` otherwise and always for a password session.
 * Informational only: the server alone ends a session, the client's clock never does.
 */
export function useSessionEndWarning(): SessionEndPhase {
  return useSyncExternalStore(subscribe, currentPhase, () => "none");
}
