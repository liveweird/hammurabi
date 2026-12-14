import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { jsonResponse } from "../test/http";
import {
  ApiError,
  authedFetch,
  buildQuery,
  isTimeoutError,
  jsonRequest,
  shouldRetryQuery,
  safeJson,
  timeoutSignal,
  voidRequest,
} from "./http";
import {
  exchangeSsoCode,
  login,
  loginOptions,
  logout,
  isMfaChallenge,
  SessionChangedError,
  ssoReturnLocation,
  startSsoLogin,
  verifyMfa,
} from "./auth";
import {
  TOKEN_KEY,
  clearSession,
  getRefreshToken,
  getRoles,
  getToken,
  getSessionExpiresAt,
  getUserId,
  isAdmin,
  persistSession,
  sessionLimitReached,
} from "./session";
import { consumeSignedOut, pendingSignedOut } from "../auth";
import { getDisabledFeatures } from "./session";
import i18n from "../i18n";

const SESSION = {
  token: "access-1",
  expiresAt: 1,
  refreshToken: "refresh-1",
  refreshExpiresAt: 2,
  userId: 7,
  roles: ["ADMIN" as const],
  disabledFeatures: [],
  language: "en" as const,
  sessionExpiresAt: null,
};

const deferred = <T,>() => {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((done) => { resolve = done; });
  return { promise, resolve };
};

describe("session", () => {
  test("persistSession applies the stored language to the UI and skips a language-less payload", async () => {
    persistSession({ ...SESSION, language: "pl" });
    await vi.waitFor(() => expect(i18n.resolvedLanguage).toBe("pl"));
    // A mid-deploy older server sends no language — the UI stays untouched.
    persistSession({ ...SESSION, language: undefined as unknown as "en" });
    expect(i18n.resolvedLanguage).toBe("pl");
    await i18n.changeLanguage("en");
  });

  test("persistSession stores the pair, roles, and userId; clearSession removes them", () => {
    persistSession(SESSION);
    expect(getToken()).toBe("access-1");
    expect(getRefreshToken()).toBe("refresh-1");
    expect(getRoles()).toEqual(["ADMIN"]);
    expect(getUserId()).toBe(7);
    expect(isAdmin()).toBe(true);

    clearSession();
    expect(getToken()).toBeNull();
    expect(getRefreshToken()).toBeNull();
    expect(getRoles()).toEqual([]);
    expect(getUserId()).toBeNull();
    expect(isAdmin()).toBe(false);
  });

  test("corrupt stored roles and userId degrade to safe defaults", () => {
    localStorage.setItem("hammurabi.auth.roles", "{not json");
    localStorage.setItem("hammurabi.auth.userId", "NaN-ish");
    expect(getRoles()).toEqual([]);
    expect(getUserId()).toBeNull();
  });

  test("disabled features persist with the session and are read back", () => {
    persistSession({ ...SESSION, disabledFeatures: ["MFA"] });
    expect(getDisabledFeatures()).toEqual(["MFA"]);

    persistSession(SESSION); // empty set = full access
    expect(getDisabledFeatures()).toEqual([]);

    // Corrupt storage degrades to the safe default (everything enabled).
    localStorage.setItem("hammurabi.auth.disabledFeatures", "{not json");
    expect(getDisabledFeatures()).toEqual([]);
  });

  test("stored roles or flags that are valid JSON but not an array degrade to the safe defaults", () => {
    localStorage.setItem("hammurabi.auth.roles", JSON.stringify({ ADMIN: true }));
    localStorage.setItem("hammurabi.auth.disabledFeatures", JSON.stringify("MFA"));
    expect(getRoles()).toEqual([]);
    expect(getDisabledFeatures()).toEqual([]);
  });

  test("the session end is stored for an Okta session, replaced by a refresh, removed when absent and on clear", () => {
    persistSession({ ...SESSION, sessionExpiresAt: 1_900_000_000_000 });
    expect(getSessionExpiresAt()).toBe(1_900_000_000_000);
    persistSession({ ...SESSION, sessionExpiresAt: 1_900_000_100_000 });
    expect(getSessionExpiresAt()).toBe(1_900_000_100_000);
    // A password session (null) and an older server (no key) both remove a stale value.
    persistSession(SESSION);
    expect(getSessionExpiresAt()).toBeNull();
    expect(localStorage.getItem("hammurabi.auth.sessionExpiresAt")).toBeNull();
    persistSession({ ...SESSION, sessionExpiresAt: 1_900_000_000_000 });
    persistSession({ ...SESSION, sessionExpiresAt: undefined as unknown as null });
    expect(getSessionExpiresAt()).toBeNull();
    persistSession({ ...SESSION, sessionExpiresAt: 1_900_000_000_000 });
    clearSession();
    expect(getSessionExpiresAt()).toBeNull();
  });

  test.each(["abc", "-5", "0", "1.5", "1e3", "", "9007199254740993", " 7", "8640000000000001", "9007199254740991"])("a corrupt stored session end (%j) reads as none", (raw) => {
    localStorage.setItem("hammurabi.auth.sessionExpiresAt", raw);
    expect(getSessionExpiresAt()).toBeNull();
    expect(sessionLimitReached()).toBe(false);
  });

  test("the stored end holds up to Date's own maximum and not a millisecond above it", () => {
    localStorage.setItem("hammurabi.auth.sessionExpiresAt", "8640000000000000");
    expect(getSessionExpiresAt()).toBe(8.64e15);
    localStorage.setItem("hammurabi.auth.sessionExpiresAt", "8640000000000001");
    expect(getSessionExpiresAt()).toBeNull();
  });

  test("the limit counts as reached within a minute of the stored end, and never without one", () => {
    expect(sessionLimitReached()).toBe(false);
    localStorage.setItem("hammurabi.auth.sessionExpiresAt", String(Date.now() + 5 * 60_000));
    expect(sessionLimitReached()).toBe(false);
    localStorage.setItem("hammurabi.auth.sessionExpiresAt", String(Date.now() + 30_000));
    expect(sessionLimitReached()).toBe(true);
    localStorage.setItem("hammurabi.auth.sessionExpiresAt", String(Date.now() - 1_000));
    expect(sessionLimitReached()).toBe(true);
  });

  test("unknown role names are filtered out", () => {
    localStorage.setItem("hammurabi.auth.roles", JSON.stringify(["ADMIN", "SUPERUSER"]));
    expect(getRoles()).toEqual(["ADMIN"]);
  });
});

describe("ApiError and helpers", () => {
  test("detail and instance surface RFC 7807 fields when present", () => {
    const err = new ApiError(409, { title: "Conflict", status: 409, detail: "Duplicate", instance: "/x" });
    expect(err.status).toBe(409);
    expect(err.detail).toBe("Duplicate");
    expect(err.instance).toBe("/x");
    expect(new ApiError(500, null).detail).toBeUndefined();
  });

  test("type surfaces the RFC 7807 type URI when present", () => {
    expect(new ApiError(409, { type: "urn:hammurabi:problem:x", status: 409 }).type).toBe("urn:hammurabi:problem:x");
    expect(new ApiError(409, { type: 7 }).type).toBeUndefined();
    expect(new ApiError(500, null).type).toBeUndefined();
  });

  test("shouldRetryQuery never retries a 4xx and caps transient retries at two", () => {
    expect(shouldRetryQuery(0, new ApiError(403, null))).toBe(false);
    expect(shouldRetryQuery(0, new ApiError(500, null))).toBe(true);
    expect(shouldRetryQuery(1, new Error("network"))).toBe(true);
    expect(shouldRetryQuery(2, new Error("network"))).toBe(false);
  });

  test("safeJson returns null for a non-JSON body", async () => {
    expect(await safeJson(new Response("<html>", { status: 502 }))).toBeNull();
    expect(await safeJson(jsonResponse(400, { a: 1 }))).toEqual({ a: 1 });
  });

  test("buildQuery skips absent values but keeps false and 0", () => {
    expect(buildQuery({ a: "x", b: null, c: undefined, d: "", e: false, f: 0 })).toBe("a=x&e=false&f=0");
  });

  test("buildQuery repeats the key per non-empty array entry and drops an empty array", () => {
    expect(buildQuery({ k: ["a", "", "b"], none: [] })).toBe("k=a&k=b");
  });

  test("isTimeoutError matches only the transport deadline rejection", () => {
    expect(isTimeoutError(new DOMException("t", "TimeoutError"))).toBe(true);
    expect(isTimeoutError(new Error("t"))).toBe(false);
  });

  test("timeoutSignal is an AbortSignal where supported", () => {
    const signal = timeoutSignal();
    if (typeof AbortSignal.timeout === "function") expect(signal).toBeInstanceOf(AbortSignal);
    else expect(signal).toBeUndefined();
  });
});

describe("authedFetch", () => {
  beforeEach(() => {
    vi.stubGlobal("fetch", vi.fn());
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  const fetchMock = () => fetch as unknown as ReturnType<typeof vi.fn>;

  test("sends the bearer and returns the response", async () => {
    persistSession(SESSION);
    fetchMock().mockResolvedValueOnce(jsonResponse(200, { ok: true }));

    const res = await authedFetch("/api/v1/thing");

    expect(res.status).toBe(200);
    const [url, init] = fetchMock().mock.calls[0];
    expect(url).toBe("/api/v1/thing");
    expect(new Headers(init.headers).get("Authorization")).toBe("Bearer access-1");
  });

  test("a 401 triggers one silent refresh and a retry with the new token", async () => {
    persistSession(SESSION);
    fetchMock()
      .mockResolvedValueOnce(jsonResponse(401, {}))
      .mockResolvedValueOnce(jsonResponse(200, { ...SESSION, token: "access-2", refreshToken: "refresh-2" }))
      .mockResolvedValueOnce(jsonResponse(200, { ok: true }));

    const res = await authedFetch("/api/v1/thing");

    expect(res.status).toBe(200);
    expect(getToken()).toBe("access-2");
    const retryInit = fetchMock().mock.calls[2][1];
    expect(new Headers(retryInit.headers).get("Authorization")).toBe("Bearer access-2");
  });

  test("a rejected refresh clears the session", async () => {
    persistSession(SESSION);
    fetchMock()
      .mockResolvedValueOnce(jsonResponse(401, {}))
      .mockResolvedValueOnce(jsonResponse(401, {}));

    const res = await authedFetch("/api/v1/thing");

    expect(res.status).toBe(401);
    expect(getToken()).toBeNull();
    expect(getRefreshToken()).toBeNull();
  });

  describe("why a rejected refresh ended the session", () => {
    // The flag is module-level state: start clean whatever an earlier test (in any order) left, and leave nothing behind.
    beforeEach(() => {
      consumeSignedOut();
    });
    afterEach(() => {
      consumeSignedOut();
    });
    const rejectedRefresh = async (end: number | null) => {
      persistSession({ ...SESSION, sessionExpiresAt: end });
      fetchMock().mockResolvedValueOnce(jsonResponse(401, {})).mockResolvedValueOnce(jsonResponse(401, {}));
      await authedFetch("/api/v1/thing");
      expect(getToken()).toBeNull();
      expect(getSessionExpiresAt(), "the stored end goes with the session").toBeNull();
    };

    test("at the stored end it says the limit was reached", async () => {
      await rejectedRefresh(Date.now() - 1_000);
      expect(pendingSignedOut()).toBe("sessionLimitReached");
    });

    test("within the one-minute tolerance before the end it still says the limit was reached", async () => {
      await rejectedRefresh(Date.now() + 30_000);
      expect(pendingSignedOut()).toBe("sessionLimitReached");
    });

    test("an end that is still ahead is an ordinary ended session", async () => {
      await rejectedRefresh(Date.now() + 5 * 60_000);
      expect(pendingSignedOut()).toBe("sessionEnded");
    });

    test("a password session (no end) is an ordinary ended session", async () => {
      await rejectedRefresh(null);
      expect(pendingSignedOut()).toBe("sessionEnded");
    });

    test("an unreachable server keeps the session and flags nothing, even past the end", async () => {
      persistSession({ ...SESSION, sessionExpiresAt: Date.now() - 1_000 });
      fetchMock().mockResolvedValueOnce(jsonResponse(401, {})).mockRejectedValueOnce(new Error("offline"));
      const res = await authedFetch("/api/v1/thing");
      expect(res.status).toBe(401);
      expect(getToken()).toBe("access-1");
      expect(getSessionExpiresAt()).not.toBeNull();
      expect(pendingSignedOut()).toBeNull();
    });
  });

  // Refresh tokens rotate (each works once): tabs sharing one session race on /refresh and the
  // loser is rejected. It must adopt the pair the winner stored, not sign the user out.
  test("a refresh rejected because another tab rotated the pair adopts that pair and retries", async () => {
    persistSession(SESSION);
    fetchMock()
      .mockResolvedValueOnce(jsonResponse(401, {}))
      .mockImplementationOnce(async () => {
        // The other tab's /refresh won and published its pair while ours was in flight.
        localStorage.setItem(TOKEN_KEY, "access-2");
        localStorage.setItem("hammurabi.auth.refreshToken", "refresh-2");
        return jsonResponse(401, {});
      })
      .mockResolvedValueOnce(jsonResponse(200, { ok: true }));

    const res = await authedFetch("/api/v1/thing");

    expect(res.status).toBe(200);
    expect(getToken()).toBe("access-2");
    expect(getRefreshToken()).toBe("refresh-2");
    const [refreshUrl, refreshInit] = fetchMock().mock.calls[1];
    expect(refreshUrl).toBe("/api/v1/refresh");
    expect(JSON.parse(String(refreshInit.body))).toEqual({ refreshToken: "refresh-1" });
    const retryInit = fetchMock().mock.calls[2][1];
    expect(new Headers(retryInit.headers).get("Authorization")).toBe("Bearer access-2");
  });

  test("a pair rotated by another tab while this one waits for the refresh lock is used without a /refresh call", async () => {
    persistSession(SESSION);
    vi.stubGlobal("navigator", {
      ...navigator,
      locks: {
        request: async (_name: string, work: () => Promise<unknown>) => {
          localStorage.setItem(TOKEN_KEY, "access-2");
          localStorage.setItem("hammurabi.auth.refreshToken", "refresh-2");
          return work();
        },
      },
    });
    fetchMock()
      .mockResolvedValueOnce(jsonResponse(401, {}))
      .mockResolvedValueOnce(jsonResponse(200, { ok: true }));

    const res = await authedFetch("/api/v1/thing");

    expect(res.status).toBe(200);
    expect(fetchMock()).toHaveBeenCalledTimes(2); // the request and its retry; the old token is never replayed
    const retryInit = fetchMock().mock.calls[1][1];
    expect(new Headers(retryInit.headers).get("Authorization")).toBe("Bearer access-2");
    expect(getRefreshToken()).toBe("refresh-2");
  });

  test("a refresh whose Web Lock cannot be acquired still runs, unserialised", async () => {
    persistSession(SESSION);
    vi.stubGlobal("navigator", {
      ...navigator,
      locks: { request: () => Promise.reject(new DOMException("denied", "SecurityError")) },
    });
    fetchMock()
      .mockResolvedValueOnce(jsonResponse(401, {}))
      .mockResolvedValueOnce(jsonResponse(200, { ...SESSION, token: "access-2", refreshToken: "refresh-2" }))
      .mockResolvedValueOnce(jsonResponse(200, { ok: true }));

    const res = await authedFetch("/api/v1/thing");

    expect(res.status).toBe(200);
    expect(fetchMock().mock.calls[1][0]).toBe("/api/v1/refresh");
    expect(getToken()).toBe("access-2");
  });

  test("a rejected refresh does not adopt a different login that replaced the session in another tab", async () => {
    persistSession(SESSION);
    fetchMock()
      .mockResolvedValueOnce(jsonResponse(401, {}))
      .mockImplementationOnce(async () => {
        localStorage.setItem(TOKEN_KEY, "access-other");
        localStorage.setItem("hammurabi.auth.refreshToken", "refresh-other");
        localStorage.setItem("hammurabi.auth.sessionIdentity", "another-login");
        return jsonResponse(401, {});
      });

    const res = await authedFetch("/api/v1/thing");

    expect(res.status).toBe(401);
    expect(fetchMock()).toHaveBeenCalledTimes(2);
    expect(getToken()).toBe("access-other"); // the newer login is left alone: neither cleared nor used
  });

  test("a transient refresh failure keeps the session", async () => {
    persistSession(SESSION);
    fetchMock()
      .mockResolvedValueOnce(jsonResponse(401, {}))
      .mockResolvedValueOnce(jsonResponse(503, {}));

    const res = await authedFetch("/api/v1/thing");

    expect(res.status).toBe(401);
    expect(getToken()).toBe("access-1");
    expect(getRefreshToken()).toBe("refresh-1");
  });

  test("jsonRequest parses the body and voidRequest throws ApiError on failure", async () => {
    persistSession(SESSION);
    fetchMock()
      .mockResolvedValueOnce(jsonResponse(200, { hello: "world" }))
      .mockResolvedValueOnce(jsonResponse(404, { title: "Not Found", status: 404, detail: "gone" }));

    await expect(jsonRequest<{ hello: string }>("/api/v1/thing")).resolves.toEqual({ hello: "world" });
    await expect(voidRequest("/api/v1/thing", { method: "PUT", body: "{}" })).rejects.toMatchObject({
      status: 404,
      detail: "gone",
    });
  });
});

describe("auth flows", () => {
  beforeEach(() => {
    vi.stubGlobal("fetch", vi.fn());
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  const fetchMock = () => fetch as unknown as ReturnType<typeof vi.fn>;

  test("login persists the session on 200", async () => {
    fetchMock().mockResolvedValueOnce(jsonResponse(200, SESSION));
    const data = await login({ email: "a@test", password: "pw" });
    expect(isMfaChallenge(data)).toBe(false);
    if (!isMfaChallenge(data)) expect(data.token).toBe("access-1");
    expect(getToken()).toBe("access-1");
    expect(isAdmin()).toBe(true);
  });

  test("a late login response cannot replace a newer session", async () => {
    const loginResponse = deferred<Response>();
    fetchMock().mockReturnValueOnce(loginResponse.promise);
    const pendingLogin = login({ email: "a@test", password: "pw" });
    persistSession({ ...SESSION, token: "access-b", refreshToken: "refresh-b" });

    loginResponse.resolve(jsonResponse(200, SESSION));
    await expect(pendingLogin).resolves.toEqual(SESSION);
    expect(getToken()).toBe("access-b");
    expect(getRefreshToken()).toBe("refresh-b");
  });

  test("an MFA challenge starts no session; verifyMfa persists the pair", async () => {
    fetchMock().mockResolvedValueOnce(
      jsonResponse(200, { mfaRequired: true, challengeId: "ch-1", expiresAt: 99 }),
    );
    const data = await login({ email: "a@test", password: "pw" });
    expect(isMfaChallenge(data)).toBe(true);
    expect(getToken()).toBeNull();

    fetchMock().mockResolvedValueOnce(jsonResponse(200, SESSION));
    const tokens = await verifyMfa("ch-1", "123456");
    expect(tokens.token).toBe("access-1");
    expect(getToken()).toBe("access-1");
    const [url, init] = fetchMock().mock.calls.at(-1)!;
    expect(url).toBe("/api/v1/login/mfa");
    expect(JSON.parse((init as { body: string }).body)).toEqual({ challengeId: "ch-1", code: "123456" });
  });

  test("a late MFA verification response cannot replace a newer session", async () => {
    const verifyResponse = deferred<Response>();
    fetchMock().mockReturnValueOnce(verifyResponse.promise);
    const pendingVerify = verifyMfa("ch-1", "123456");
    persistSession({ ...SESSION, token: "access-b", refreshToken: "refresh-b" });

    verifyResponse.resolve(jsonResponse(200, SESSION));
    await expect(pendingVerify).resolves.toEqual(SESSION);
    expect(getToken()).toBe("access-b");
    expect(getRefreshToken()).toBe("refresh-b");
  });

  test("reads the public login options and exchanges an SSO code without publishing it", async () => {
    fetchMock()
      .mockResolvedValueOnce(jsonResponse(200, { sso: { label: "Okta" } }))
      .mockResolvedValueOnce(jsonResponse(200, SESSION));

    await expect(loginOptions()).resolves.toEqual({ sso: { label: "Okta" } });
    expect(fetchMock().mock.calls[0][0]).toBe("/api/v1/login/options");
    await expect(exchangeSsoCode("handoff-1")).resolves.toEqual(SESSION);
    expect(getToken()).toBeNull();
    const [url, init] = fetchMock().mock.calls.at(-1)!;
    expect(url).toBe("/api/v1/login/sso/exchange");
    expect(init.method).toBe("POST");
    expect(JSON.parse(String(init.body))).toEqual({ code: "handoff-1" });
    expect(init.headers.Authorization).toBeUndefined();
  });

  test("a failed options request is an ApiError", async () => {
    fetchMock().mockResolvedValueOnce(jsonResponse(503, { title: "Unavailable", status: 503 }));
    await expect(loginOptions()).rejects.toBeInstanceOf(ApiError);
  });

  test("a 401 from the SSO exchange is final: no refresh, no retry, even with a live refresh token", async () => {
    persistSession(SESSION);
    fetchMock().mockResolvedValue(jsonResponse(401, { title: "Unauthorized", status: 401 }));
    await expect(exchangeSsoCode("expired")).rejects.toMatchObject({ status: 401 });
    expect(fetchMock()).toHaveBeenCalledTimes(1);
    expect(fetchMock().mock.calls.some(([url]) => String(url).includes("/refresh"))).toBe(false);
    // The failed anonymous exchange never touched the session it was started beside.
    expect(getToken()).toBe("access-1");
  });

  test("an SSO exchange whose response lost its session boundary is rejected", async () => {
    const response = deferred<Response>();
    fetchMock().mockReturnValueOnce(response.promise);
    const pending = exchangeSsoCode("stale");
    persistSession(SESSION);
    response.resolve(jsonResponse(200, SESSION));
    await expect(pending).rejects.toBeInstanceOf(SessionChangedError);
  });

  test("SSO return paths stay same-origin and the start is a top-level navigation", () => {
    const assign = vi.spyOn(window.location, "assign").mockImplementation(() => undefined);
    startSsoLogin({ pathname: "/adrs", search: "?q=mine", hash: "#latest" });
    expect(assign).toHaveBeenCalledWith("/api/v1/login/sso/start");
    expect(fetchMock()).not.toHaveBeenCalled();
    expect(ssoReturnLocation(false)).toEqual({ pathname: "/adrs", search: "?q=mine", hash: "#latest" });
    expect(ssoReturnLocation(true)).toEqual({ pathname: "/adrs", search: "?q=mine", hash: "#latest" });
    expect(ssoReturnLocation(false)).toBeNull();

    startSsoLogin({ pathname: "/.//example.test/escape" });
    expect(ssoReturnLocation(true)).toBeNull();
    startSsoLogin({ pathname: "//example.test/escape" });
    expect(ssoReturnLocation(true)).toBeNull();
    // The URL parser reads a backslash as a slash and drops a tab or a line break, so each of these would become `//example.test/...`.
    startSsoLogin({ pathname: "/\\example.test/escape" });
    expect(ssoReturnLocation(true)).toBeNull();
    startSsoLogin({ pathname: "/\t/example.test/escape" });
    expect(ssoReturnLocation(true)).toBeNull();
    startSsoLogin(null);
    expect(ssoReturnLocation(true)).toBeNull();
    sessionStorage.setItem("hammurabi.sso.returnTo", "https://evil.example/x");
    expect(ssoReturnLocation(true)).toBeNull();
    // The stored value is re-validated on the way out too: a tampered one with a backslash or a tab is dropped.
    for (const raw of ["/\\example.test/escape", "/\t/example.test/escape", "\\\\example.test/escape"]) {
      sessionStorage.setItem("hammurabi.sso.returnTo", raw);
      expect(ssoReturnLocation(true)).toBeNull();
    }
  });

  test("login throws ApiError with the response body on 401", async () => {
    fetchMock().mockResolvedValueOnce(jsonResponse(401, { title: "Unauthorized", status: 401 }));
    await expect(login({ email: "a@test", password: "bad" })).rejects.toBeInstanceOf(ApiError);
    expect(getToken()).toBeNull();
  });

  test("logout revokes server-side and clears the session even when the revoke fails", async () => {
    persistSession(SESSION);
    fetchMock().mockRejectedValueOnce(new Error("offline"));
    await logout();
    expect(getToken()).toBeNull();
    expect(getRefreshToken()).toBeNull();
  });

  test("logout invalidates locally before revocation and its delayed completion cannot clear a new login", async () => {
    const revokeResponse = deferred<Response>();
    persistSession(SESSION);
    fetchMock().mockReturnValueOnce(revokeResponse.promise);

    const pendingLogout = logout();
    expect(getToken()).toBeNull();
    expect(getRefreshToken()).toBeNull();
    const [, init] = fetchMock().mock.calls[0];
    expect(new Headers(init.headers).get("Authorization")).toBe("Bearer access-1");
    expect(JSON.parse(String(init.body))).toEqual({ refreshToken: "refresh-1" });

    persistSession({ ...SESSION, token: "access-b", refreshToken: "refresh-b" });
    revokeResponse.resolve(new Response(null, { status: 204 }));
    await pendingLogout;

    expect(getToken()).toBe("access-b");
    expect(getRefreshToken()).toBe("refresh-b");
  });

  test("logout with an expired access token refreshes and revokes the NEW pair", async () => {
    persistSession(SESSION);
    fetchMock()
      .mockResolvedValueOnce(jsonResponse(401, {}))
      .mockResolvedValueOnce(jsonResponse(200, { ...SESSION, token: "access-2", refreshToken: "refresh-2" }))
      .mockResolvedValueOnce(new Response(null, { status: 204 }));

    await logout();

    expect(fetchMock()).toHaveBeenCalledTimes(3);
    const [refreshUrl, refreshInit] = fetchMock().mock.calls[1];
    expect(refreshUrl).toBe("/api/v1/refresh");
    expect(JSON.parse(String(refreshInit.body))).toEqual({ refreshToken: "refresh-1" });
    const [logoutUrl, retryInit] = fetchMock().mock.calls[2];
    expect(logoutUrl).toBe("/api/v1/logout");
    expect(new Headers(retryInit.headers).get("Authorization")).toBe("Bearer access-2");
    expect(JSON.parse(String(retryInit.body))).toEqual({ refreshToken: "refresh-2" });
    // The renewed pair is used for that one call and discarded: the session stays signed out.
    expect(getToken()).toBeNull();
    expect(getRefreshToken()).toBeNull();
  });

  test("logout still signs out locally when the refresh it needs is rejected or fails", async () => {
    persistSession(SESSION);
    fetchMock().mockResolvedValueOnce(jsonResponse(401, {})).mockResolvedValueOnce(jsonResponse(401, {}));
    await logout();
    expect(fetchMock()).toHaveBeenCalledTimes(2);
    expect(getToken()).toBeNull();
    expect(getRefreshToken()).toBeNull();

    persistSession(SESSION);
    fetchMock().mockResolvedValueOnce(jsonResponse(401, {})).mockRejectedValueOnce(new Error("offline"));
    await expect(logout()).resolves.toBeUndefined();
    expect(getToken()).toBeNull();
  });

  test("logout without a stored token is a no-op fetch-wise", async () => {
    localStorage.setItem(TOKEN_KEY, "");
    clearSession();
    await logout();
    expect(fetchMock()).not.toHaveBeenCalled();
  });
});
