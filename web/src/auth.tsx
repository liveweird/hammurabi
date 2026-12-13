/* eslint-disable react-refresh/only-export-components */
// -- the auth store helpers (signIn/signOut/useAuthed) live beside the route guards on purpose; a mixed file opts out of fast-refresh, which is fine for this rarely-edited module
import { useSyncExternalStore, type ReactElement } from "react";
import { Navigate, Outlet, useLocation } from "react-router-dom";
import {
  getSessionExpiresAt,
  getToken,
  isAdmin,
  isSessionEndReached,
  parseSessionEnd,
  ROLES_KEY,
  SESSION_EXPIRES_AT_KEY,
  TOKEN_KEY,
} from "./api/session";
import { myWorkPath } from "./utils/navigation";

const listeners = new Set<() => void>();

/**
 * The end of an Okta-started session this tab last knew, kept by the subscription. Another tab's sign-out is recognised on the TOKEN
 * key's removal (the one write only a sign-out makes: a refresh or sign-in replaces it, and `storeSession` also removes the end key of
 * a session without one), so the end that vanished first (`clearSession` removes it BEFORE the token) is read from here, not from the
 * removal event of the end key itself.
 */
let lastKnownEnd: number | null = null;

function trackSessionEnd(e: StorageEvent): void {
  if (e.key === SESSION_EXPIRES_AT_KEY) {
    // Only a value is remembered: a removal says nothing yet (it may be a sign-out, or a refresh that dropped the end).
    const end = parseSessionEnd(e.newValue);
    if (end !== null) lastKnownEnd = end;
  } else if (e.key === TOKEN_KEY && e.newValue === null) {
    // Another tab's sign-out. When the end this tab knew had been reached, word it as the limit: wording only, it ends nothing, and it
    // never replaces a reason already pending. The flag is set BEFORE the listeners run, so a Login mounting for this sign-out reads it.
    const end = lastKnownEnd;
    lastKnownEnd = null;
    if (end !== null && pendingSignedOut() === null && isSessionEndReached(end)) flagSignedOut("sessionLimitReached");
  } else if (e.key === TOKEN_KEY || e.key === null) {
    // A sign-in, a refresh or a cleared storage: the stored end (final by the time the event is handled) is the one to know.
    lastKnownEnd = getSessionExpiresAt();
  }
}

export function subscribe(cb: () => void): () => void {
  if (listeners.size === 0) lastKnownEnd = getSessionExpiresAt();
  const onStorage = (e: StorageEvent) => {
    trackSessionEnd(e);
    if (e.key === TOKEN_KEY || e.key === ROLES_KEY || e.key === SESSION_EXPIRES_AT_KEY || e.key === null) cb();
  };
  window.addEventListener("storage", onStorage);
  listeners.add(cb);
  return () => {
    window.removeEventListener("storage", onStorage);
    listeners.delete(cb);
  };
}

export function notifyAuthChange(): void {
  // This tab's own sign-in, refresh or sign-out raises no storage event here: re-learn the end it left.
  lastKnownEnd = getSessionExpiresAt();
  listeners.forEach((cb) => cb());
}

/**
 * Why the login page opens with a notice: the session ended (sign-out, rejected refresh), an Okta session reached its absolute time
 * limit (a rejected refresh once the stored end had passed), or the user changed their password.
 */
export type SignedOutReason = "sessionEnded" | "sessionLimitReached" | "passwordChanged";

let pendingSignedOutReason: SignedOutReason | null = null;

export function flagSignedOut(reason: SignedOutReason = "sessionEnded"): void {
  pendingSignedOutReason = reason;
}

/** The pending reason without consuming it (the login page reads it during render). */
export function pendingSignedOut(): SignedOutReason | null {
  return pendingSignedOutReason;
}

export function consumeSignedOut(): boolean {
  const v = pendingSignedOutReason !== null;
  pendingSignedOutReason = null;
  return v;
}

function useAuth(): { token: string | null; isAuthenticated: boolean } {
  const token = useSyncExternalStore(subscribe, getToken, () => null);
  return { token, isAuthenticated: token !== null };
}

/** Subscribe to role updates published by silent refresh and other browser tabs. */
export function useAdmin(): boolean {
  return useSyncExternalStore(subscribe, isAdmin, () => false);
}

/** The stored end of an Okta-started session (epoch millis) or null; follows silent refreshes and other tabs. */
export function useSessionExpiresAt(): number | null {
  return useSyncExternalStore(subscribe, getSessionExpiresAt, () => null);
}

export type SignInLocationState = { from?: { pathname?: string; search?: string; hash?: string } } | null;

export function signInDestination(state: SignInLocationState): string {
  const from = state?.from;
  if (!from?.pathname) return myWorkPath;
  const pathname = from.pathname === "/" ? myWorkPath : from.pathname;
  return `${pathname}${from.search ?? ""}${from.hash ?? ""}`;
}

export function RequireAuth(): ReactElement {
  const { isAuthenticated } = useAuth();
  const location = useLocation();
  if (!isAuthenticated) {
    return <Navigate to="/login" state={{ from: location }} replace />;
  }
  return <Outlet />;
}

/**
 * The ADMIN-only route element (wraps the user-management routes in App.tsx): a regular user is sent
 * to My work before the guarded page mounts. The server's `requireAdmin` is the rule; the pages'
 * queries additionally stay `enabled: isAdmin()` so no request fires for a redirected caller.
 */
export function RequireAdmin(): ReactElement {
  if (!useAdmin()) return <Navigate to={myWorkPath} replace />;
  return <Outlet />;
}

export function RedirectIfAuthed({ children }: { children: ReactElement }): ReactElement {
  const { isAuthenticated } = useAuth();
  const location = useLocation();
  if (isAuthenticated) {
    return <Navigate to={signInDestination(location.state as SignInLocationState)} replace />;
  }
  return children;
}
