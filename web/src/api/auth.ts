// Auth flows — login and logout (transport in ./http, session state in ./session).

import { API_BASE, ApiError, refreshPairDetached, safeJson, timeoutSignal } from "./http";
import type { components, paths } from "./schema";
import { clearSession, getSessionSnapshot, isSessionCurrent, persistSession } from "./session";

type LoginBody = paths["/api/v1/login"]["post"]["requestBody"]["content"]["application/json"];
// Tokens, or (MFA-enabled accounts) a second-factor challenge — discriminate via isMfaChallenge.
type LoginOk = paths["/api/v1/login"]["post"]["responses"]["200"]["content"]["application/json"];
type LoginSuccess = components["schemas"]["LoginResponse"];
export type MfaChallenge = components["schemas"]["MfaChallengeResponse"];
export type LoginOptions = components["schemas"]["LoginOptionsResponse"];

/** A pending sign-in lost ownership of browser storage to a newer session boundary. */
export class SessionChangedError extends Error {
  constructor() {
    super("The browser session changed while sign-in was pending");
    this.name = "SessionChangedError";
  }
}

export function isMfaChallenge(data: LoginOk): data is MfaChallenge {
  return "mfaRequired" in data;
}

export async function login(credentials: LoginBody): Promise<LoginOk> {
  const requestSession = getSessionSnapshot();
  const res = await fetch(`${API_BASE}/api/v1/login`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(credentials),
    signal: timeoutSignal(),
  });
  if (!res.ok) throw new ApiError(res.status, await safeJson(res));
  const data = (await res.json()) as LoginOk;
  // An MFA challenge carries no tokens — the session starts only after verifyMfa.
  if (!isMfaChallenge(data) && isSessionCurrent(requestSession)) persistSession(data);
  return data;
}

type MfaVerifyBody =
  paths["/api/v1/login/mfa"]["post"]["requestBody"]["content"]["application/json"];

/**
 * Second login step for MFA-enabled accounts: exchanges the challenge id + emailed 6-digit
 * code for the ordinary token pair (persisted like a login). Throws ApiError on 401
 * (invalid/expired code) or 429 (rate-limited).
 */
export async function verifyMfa(challengeId: string, code: string): Promise<LoginSuccess> {
  const requestSession = getSessionSnapshot();
  const body: MfaVerifyBody = { challengeId, code };
  const res = await fetch(`${API_BASE}/api/v1/login/mfa`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
    signal: timeoutSignal(),
  });
  if (!res.ok) throw new ApiError(res.status, await safeJson(res));
  const data = (await res.json()) as LoginSuccess;
  if (isSessionCurrent(requestSession)) persistSession(data);
  return data;
}

/** What the sign-in page offers beside the password form (`sso` is null while the deployment has Okta off). Public: a plain fetch. */
export async function loginOptions(): Promise<LoginOptions> {
  const res = await fetch(`${API_BASE}/api/v1/login/options`, { signal: timeoutSignal() });
  if (!res.ok) throw new ApiError(res.status, await safeJson(res));
  return (await res.json()) as LoginOptions;
}

/**
 * Redeems the one-time Okta hand-off code for the ordinary token pair. An anonymous credential exchange like login: a plain
 * fetch, NEVER authedFetch, so a 401 (the uniform "invalid or expired code") is an answer and never a refresh-and-retry, and
 * the code is sent exactly once (no automatic retry). The caller persists the session; a stale one throws SessionChangedError.
 */
export async function exchangeSsoCode(code: string): Promise<LoginSuccess> {
  const requestSession = getSessionSnapshot();
  const body: components["schemas"]["SsoExchangeRequest"] = { code };
  const res = await fetch(`${API_BASE}/api/v1/login/sso/exchange`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
    signal: timeoutSignal(),
  });
  if (!isSessionCurrent(requestSession)) throw new SessionChangedError();
  if (!res.ok) {
    const responseBody = await safeJson(res);
    if (!isSessionCurrent(requestSession)) throw new SessionChangedError();
    throw new ApiError(res.status, responseBody);
  }
  const data = (await res.json()) as LoginSuccess;
  if (!isSessionCurrent(requestSession)) throw new SessionChangedError();
  return data;
}

const SSO_RETURN_KEY = "hammurabi.sso.returnTo";

type ReturnLocation = { pathname?: unknown; search?: unknown; hash?: unknown };

/** The saved return path, split the way the router's `location.state.from` spells it. */
export type SsoReturnLocation = { pathname: string; search: string; hash: string };

/** The ONE same-origin check: an absolute path (never `//host`, never another origin after URL normalisation), as a URL, or null. */
function sameOriginPath(raw: string): URL | null {
  if (!raw.startsWith("/") || raw.startsWith("//")) return null;
  try {
    const parsed = new URL(raw, window.location.origin);
    return parsed.origin === window.location.origin && !parsed.pathname.startsWith("//") ? parsed : null;
  } catch {
    return null;
  }
}

/** Only an exact same-origin path may survive the provider round trip. */
function safeReturnLocation(value: unknown): string | null {
  if (!value || typeof value !== "object") return null;
  const candidate = value as ReturnLocation;
  if (typeof candidate.pathname !== "string") return null;
  const search = typeof candidate.search === "string" && candidate.search.startsWith("?") ? candidate.search : "";
  const hash = typeof candidate.hash === "string" && candidate.hash.startsWith("#") ? candidate.hash : "";
  const parsed = sameOriginPath(`${candidate.pathname}${search}${hash}`);
  return parsed ? `${parsed.pathname}${parsed.search}${parsed.hash}` : null;
}

/**
 * Starts the Okta sign-in by a TOP-LEVEL navigation (the provider redirect must be one; never fetch or XHR). The server's start
 * takes no parameter, so the return path is kept for this tab in sessionStorage and read back by the callback page.
 */
export function startSsoLogin(from?: ReturnLocation | null): void {
  try {
    const safe = safeReturnLocation(from);
    if (safe) sessionStorage.setItem(SSO_RETURN_KEY, safe);
    else sessionStorage.removeItem(SSO_RETURN_KEY);
  } catch {
    // Blocked storage only loses the post-login destination.
  }
  window.location.assign(`${API_BASE}/api/v1/login/sso/start`);
}

/** The saved return path (re-validated on the way out) as a `from` location, or null; `consume` also forgets it. */
export function ssoReturnLocation(consume: boolean): SsoReturnLocation | null {
  try {
    const raw = sessionStorage.getItem(SSO_RETURN_KEY);
    if (consume) sessionStorage.removeItem(SSO_RETURN_KEY);
    const parsed = raw === null ? null : sameOriginPath(raw);
    return parsed ? { pathname: parsed.pathname, search: parsed.search, hash: parsed.hash } : null;
  } catch {
    return null;
  }
}

type PasswordResetBody =
  paths["/api/v1/password-reset"]["post"]["requestBody"]["content"]["application/json"];

/**
 * Self-service password reset REQUEST: emails a single-use link and changes nothing. Always 202 for a well-formed
 * request (no account enumeration); throws ApiError on 429 (one request per minute per address) or 503 (the
 * deployment has no outbound email or no configured reset origin, MAIL_APP_URL).
 */
export async function requestPasswordReset(email: string): Promise<void> {
  const body: PasswordResetBody = { email };
  const res = await fetch(`${API_BASE}/api/v1/password-reset`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
    signal: timeoutSignal(),
  });
  if (!res.ok) throw new ApiError(res.status, await safeJson(res));
}

/**
 * Completes a reset: the emailed single-use token plus the owner's chosen password. A public credential exchange, so
 * a plain fetch - never authedFetch, which would refresh or retry a session. The token goes nowhere else. Throws
 * ApiError on 401 (link invalid, expired or used), 400 (password policy) or 429.
 */
export async function confirmPasswordReset(token: string, password: string): Promise<void> {
  const body: components["schemas"]["PasswordResetConfirmRequest"] = { token, password };
  const res = await fetch(`${API_BASE}/api/v1/password-reset/confirm`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
    signal: timeoutSignal(),
  });
  if (!res.ok) throw new ApiError(res.status, await safeJson(res));
}

export async function logout(): Promise<void> {
  const { token, refreshToken } = getSessionSnapshot();
  // Invalidate the captured session before waiting for the best-effort server revocation. A
  // subsequent login owns a new generation and cannot be erased when this delayed call settles.
  clearSession();
  if (!token) return;
  const sendLogout = (accessToken: string, refreshBody: string | null) =>
    fetch(`${API_BASE}/api/v1/logout`, {
      method: "POST",
      headers: { Authorization: `Bearer ${accessToken}`, "Content-Type": "application/json" },
      // Include the refresh token so an explicit logout revokes it too, not just the access token.
      body: JSON.stringify({ refreshToken: refreshBody }),
      signal: timeoutSignal(),
    });
  try {
    const res = await sendLogout(token, refreshToken);
    // /logout needs a valid access token, and after idle (or a lost refresh response) the stored one has
    // expired: without this the 401 would leave the refresh token alive. Renew the pair - detached from the
    // already-cleared session - and revoke the NEW pair, whose refresh token is the live one.
    if (res.status === 401 && refreshToken) {
      const renewed = await refreshPairDetached(refreshToken);
      if (renewed) await sendLogout(renewed.token, renewed.refreshToken);
    }
  } catch {
    // Best-effort revoke: offline/timeout must not block the LOCAL sign-out — a rejected
    // fetch skipping clearSession would leave the user apparently signed in.
  }
}
