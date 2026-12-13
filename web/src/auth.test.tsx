import { afterEach, describe, expect, test, vi } from "vitest";
import { Route, Routes, useLocation } from "react-router-dom";
import { act, renderWithProviders, screen } from "./test/render";
import { authedFetch } from "./api/http";
import { clearSession, getSessionSnapshot, persistRefreshedSession, persistSession } from "./api/session";
import { jsonResponse } from "./test/http";
import {
  RedirectIfAuthed,
  RequireAdmin,
  RequireAuth,
  consumeSignedOut,
  flagSignedOut,
  notifyAuthChange,
  pendingSignedOut,
  subscribe,
  type SignedOutReason,
  useAdmin,
  useSessionExpiresAt,
} from "./auth";

const TOKEN_KEY = "hammurabi.auth.token";

function LocationProbe() {
  const location = useLocation();
  return (
    <div
      data-testid="location"
      data-pathname={location.pathname}
      data-search={location.search}
      data-hash={location.hash}
    />
  );
}

function TestRoutes() {
  return (
    <Routes>
      <Route path="/login" element={<RedirectIfAuthed><div>login page</div></RedirectIfAuthed>} />
      <Route element={<RequireAuth />}>
        <Route path="/my-work" element={<div>work page</div>} />
        <Route path="/secret" element={<div>secret page</div>} />
        <Route path="/contracts/:id/diff" element={<LocationProbe />} />
        <Route element={<RequireAdmin />}>
          <Route path="/admin-only" element={<div>admin page</div>} />
        </Route>
      </Route>
    </Routes>
  );
}

const SESSION = {
  token: "access-before",
  refreshToken: "refresh-before",
  expiresAt: 1,
  refreshExpiresAt: 2,
  userId: 7,
  roles: ["ADMIN" as const],
  disabledFeatures: [],
  language: "en" as const,
  sessionExpiresAt: null,
};

function AdminProbe() {
  return <div>{useAdmin() ? "admin role" : "regular role"}</div>;
}

function EndProbe() {
  return <div>{`end: ${useSessionExpiresAt() ?? "none"}`}</div>;
}

describe("the session end subscription", () => {
  test("useSessionExpiresAt follows the stored end, and a storage event for that key notifies", () => {
    renderWithProviders(<EndProbe />);
    expect(screen.getByText("end: none")).toBeInTheDocument();
    act(() => {
      localStorage.setItem("hammurabi.auth.sessionExpiresAt", "1900000000000");
      window.dispatchEvent(new StorageEvent("storage", { key: "hammurabi.auth.sessionExpiresAt" }));
    });
    expect(screen.getByText("end: 1900000000000")).toBeInTheDocument();
    act(() => {
      localStorage.removeItem("hammurabi.auth.sessionExpiresAt");
      window.dispatchEvent(new StorageEvent("storage", { key: "hammurabi.auth.sessionExpiresAt" }));
    });
    expect(screen.getByText("end: none")).toBeInTheDocument();
  });

  describe("another tab's sign-out at the limit", () => {
    afterEach(() => {
      consumeSignedOut();
      vi.unstubAllGlobals();
      localStorage.clear();
    });
    const END_KEY = "hammurabi.auth.sessionExpiresAt";

    /**
     * Runs what "the other tab" does and replays the storage events a browser would raise for it, in write order, after the writes are
     * all done (the handler reads the final storage). Only writes that change a value raise an event, as in a browser.
     */
    function inOtherTab(action: () => void) {
      const real = localStorage;
      const events: { key: string; oldValue: string | null; newValue: string | null }[] = [];
      const recording = {
        getItem: (key: string) => real.getItem(key),
        setItem: (key: string, value: string) => {
          const oldValue = real.getItem(key);
          real.setItem(key, value);
          if (oldValue !== String(value)) events.push({ key, oldValue, newValue: String(value) });
        },
        removeItem: (key: string) => {
          const oldValue = real.getItem(key);
          real.removeItem(key);
          if (oldValue !== null) events.push({ key, oldValue, newValue: null });
        },
      };
      vi.stubGlobal("localStorage", recording);
      try {
        action();
      } finally {
        vi.stubGlobal("localStorage", real);
      }
      act(() => {
        for (const e of events) window.dispatchEvent(new StorageEvent("storage", e));
      });
    }

    /** This tab's own view: signed in with an end (the end is stored, and the subscription learns it from the mounted probe). */
    function mountSignedIn(end: number | null) {
      persistSession({ ...SESSION, sessionExpiresAt: end });
      renderWithProviders(<EndProbe />);
    }

    test("clearSession's real event order (end first, then the token) flags the limit once the end was reached", () => {
      mountSignedIn(Date.now() - 1_000);
      inOtherTab(() => clearSession());
      expect(pendingSignedOut()).toBe("sessionLimitReached");
    });

    test("the flag is set before the listeners run, so a login mounting for the sign-out finds it", () => {
      mountSignedIn(Date.now() - 1_000);
      let seenWhenNotified: SignedOutReason | null = null;
      const unsubscribe = subscribe(() => {
        seenWhenNotified ??= pendingSignedOut();
      });
      inOtherTab(() => clearSession());
      unsubscribe();
      expect(seenWhenNotified).toBe("sessionLimitReached");
    });

    test("the one-minute tolerance counts; an end still ahead, or a password session, does not", () => {
      mountSignedIn(Date.now() + 30_000);
      inOtherTab(() => clearSession());
      expect(pendingSignedOut()).toBe("sessionLimitReached");
      consumeSignedOut();

      persistSession({ ...SESSION, sessionExpiresAt: Date.now() + 5 * 60_000 });
      notifyAuthChange();
      inOtherTab(() => clearSession());
      expect(pendingSignedOut()).toBeNull();

      persistSession({ ...SESSION, sessionExpiresAt: null });
      notifyAuthChange();
      inOtherTab(() => clearSession());
      expect(pendingSignedOut()).toBeNull();
    });

    test("a token replacement is no sign-out: a refresh that drops the end flags nothing, now or at a later unrelated sign-out", () => {
      mountSignedIn(Date.now() - 1_000);
      inOtherTab(() => {
        expect(persistRefreshedSession({ ...SESSION, token: "access-after", sessionExpiresAt: null }, getSessionSnapshot())).not.toBeNull();
      });
      expect(pendingSignedOut()).toBeNull();
      inOtherTab(() => clearSession());
      expect(pendingSignedOut()).toBeNull();
    });

    test("a sign-in in another tab teaches this tab its end, and the next sign-out is worded by it", () => {
      mountSignedIn(null);
      inOtherTab(() => persistSession({ ...SESSION, token: "access-other", sessionExpiresAt: Date.now() - 1_000 }));
      expect(pendingSignedOut()).toBeNull();
      inOtherTab(() => clearSession());
      expect(pendingSignedOut()).toBe("sessionLimitReached");
    });

    test("an end removed on its own (nobody signed out) flags nothing", () => {
      mountSignedIn(Date.now() - 1_000);
      inOtherTab(() => localStorage.removeItem(END_KEY));
      expect(pendingSignedOut()).toBeNull();
    });

    test("it never replaces a reason already pending, and an unreadable stored end flags nothing", () => {
      mountSignedIn(Date.now() - 1_000);
      flagSignedOut("passwordChanged");
      inOtherTab(() => clearSession());
      expect(pendingSignedOut()).toBe("passwordChanged");
      consumeSignedOut();

      localStorage.setItem(END_KEY, "not-a-number");
      persistSession({ ...SESSION, sessionExpiresAt: null });
      localStorage.setItem(END_KEY, "not-a-number");
      notifyAuthChange();
      inOtherTab(() => clearSession());
      expect(pendingSignedOut()).toBeNull();
    });
  });

  test("a storage event for an unrelated key does not notify", () => {
    renderWithProviders(<EndProbe />);
    act(() => {
      localStorage.setItem("hammurabi.auth.sessionExpiresAt", "1900000000000");
      window.dispatchEvent(new StorageEvent("storage", { key: "something.else" }));
    });
    expect(screen.getByText("end: none")).toBeInTheDocument();
  });
});

describe("route guards", () => {
  // The signed-out banner flag is module-level state (`auth.tsx`): a 401 through `authedFetch` or a direct flag must not outlive its test.
  afterEach(() => {
    consumeSignedOut();
  });

  test("RequireAuth redirects an anonymous visitor to /login", () => {
    renderWithProviders(<TestRoutes />, { route: "/secret" });
    expect(screen.getByText("login page")).toBeInTheDocument();
  });

  test("RequireAuth renders the outlet for an authenticated visitor", () => {
    localStorage.setItem(TOKEN_KEY, "token");
    renderWithProviders(<TestRoutes />, { route: "/secret" });
    expect(screen.getByText("secret page")).toBeInTheDocument();
  });

  test("RedirectIfAuthed bounces an authenticated visitor off /login", () => {
    localStorage.setItem(TOKEN_KEY, "token");
    renderWithProviders(
      <Routes>
        <Route path="/my-work" element={<div>work page</div>} />
        <Route path="/login" element={<RedirectIfAuthed><div>login page</div></RedirectIfAuthed>} />
      </Routes>,
      { route: "/login" },
    );
    expect(screen.getByText("work page")).toBeInTheDocument();
  });

  test("RedirectIfAuthed preserves the saved destination's query string and hash", () => {
    localStorage.setItem(TOKEN_KEY, "token");
    renderWithProviders(
      <Routes>
        <Route path="/login" element={<RedirectIfAuthed><div>login page</div></RedirectIfAuthed>} />
        <Route path="/contracts/:id/diff" element={<LocationProbe />} />
      </Routes>,
      {
        route: "/login",
        state: { from: { pathname: "/contracts/5/diff", search: "?from=10&to=11", hash: "#compatibility" } },
      },
    );
    const destination = screen.getByTestId("location");
    expect(destination).toHaveAttribute("data-pathname", "/contracts/5/diff");
    expect(destination).toHaveAttribute("data-search", "?from=10&to=11");
    expect(destination).toHaveAttribute("data-hash", "#compatibility");
  });

  test("a signed-in visit to /login goes to the saved path or My work", () => {
    persistSession(SESSION);
    const first = renderWithProviders(<TestRoutes />, { route: "/login", state: { from: { pathname: "/secret" } } });
    expect(screen.getByText("secret page")).toBeInTheDocument();
    first.unmount();
    renderWithProviders(<TestRoutes />, { route: "/login", state: { from: {} } });
    expect(screen.getByText("work page")).toBeInTheDocument();
  });

  test("a saved root link goes to My work with its query and fragment", () => {
    persistSession(SESSION);
    renderWithProviders(
      <Routes>
        <Route path="/login" element={<RedirectIfAuthed><div>login page</div></RedirectIfAuthed>} />
        <Route path="/my-work" element={<LocationProbe />} />
      </Routes>,
      { route: "/login", state: { from: { pathname: "/", search: "?participantRole=DRIVER", hash: "#main-content" } } },
    );
    const destination = screen.getByTestId("location");
    expect(destination).toHaveAttribute("data-search", "?participantRole=DRIVER");
    expect(destination).toHaveAttribute("data-hash", "#main-content");
  });

  test("RequireAdmin sends a regular user to My work and renders the outlet for an admin", () => {
    localStorage.setItem(TOKEN_KEY, "token");
    localStorage.setItem("hammurabi.auth.roles", "[]");
    renderWithProviders(<TestRoutes />, { route: "/admin-only" });
    expect(screen.getByText("work page")).toBeInTheDocument();
    localStorage.setItem("hammurabi.auth.roles", JSON.stringify(["ADMIN"]));
    renderWithProviders(<TestRoutes />, { route: "/admin-only" });
    expect(screen.getByText("admin page")).toBeInTheDocument();
  });

  test("silent refresh removes admin access from mounted role consumers", async () => {
    persistSession(SESSION);
    const fetch = vi.fn()
      .mockResolvedValueOnce(new Response(null, { status: 401 }))
      .mockResolvedValueOnce(jsonResponse(200, { ...SESSION, token: "access-after", refreshToken: "refresh-after", roles: [] }))
      .mockResolvedValueOnce(new Response(null, { status: 200 }));
    vi.stubGlobal("fetch", fetch);
    try {
      renderWithProviders(<TestRoutes />, { route: "/admin-only" });
      expect(screen.getByText("admin page")).toBeInTheDocument();
      await act(async () => { await authedFetch("/api/v1/thing"); });
      expect(screen.getByText("work page")).toBeInTheDocument();
    } finally {
      vi.unstubAllGlobals();
    }
  });

  test("role consumers react to promotions written by another tab", () => {
    persistSession({ ...SESSION, roles: [] });
    renderWithProviders(<AdminProbe />);
    expect(screen.getByText("regular role")).toBeInTheDocument();
    act(() => {
      localStorage.setItem("hammurabi.auth.roles", JSON.stringify(["ADMIN"]));
      window.dispatchEvent(new StorageEvent("storage", { key: "hammurabi.auth.roles" }));
    });
    expect(screen.getByText("admin role")).toBeInTheDocument();
  });

  test("role consumers also react to a cleared storage and the token key, and ignore unrelated keys", () => {
    persistSession({ ...SESSION, roles: [] });
    renderWithProviders(<AdminProbe />);
    act(() => {
      localStorage.setItem("hammurabi.auth.roles", JSON.stringify(["ADMIN"]));
      // An unrelated key does not notify: the (stale) snapshot is only re-read for the session keys.
      window.dispatchEvent(new StorageEvent("storage", { key: "hammurabi.something.else" }));
    });
    expect(screen.getByText("regular role")).toBeInTheDocument();
    act(() => {
      window.dispatchEvent(new StorageEvent("storage", { key: "hammurabi.auth.token" }));
    });
    expect(screen.getByText("admin role")).toBeInTheDocument();
    act(() => {
      localStorage.setItem("hammurabi.auth.roles", "[]");
      window.dispatchEvent(new StorageEvent("storage", { key: null }));
    });
    expect(screen.getByText("regular role")).toBeInTheDocument();
  });

  test("the signed-out flag is one-shot", () => {
    flagSignedOut();
    expect(pendingSignedOut()).not.toBeNull();
    expect(pendingSignedOut()).not.toBeNull();
    expect(consumeSignedOut()).toBe(true);
    expect(pendingSignedOut()).toBeNull();
    expect(consumeSignedOut()).toBe(false);
  });

  test("the signed-out flag carries its reason, defaulting to the session ending", () => {
    flagSignedOut();
    expect(pendingSignedOut()).toBe("sessionEnded");
    flagSignedOut("passwordChanged");
    expect(pendingSignedOut()).toBe("passwordChanged");
    flagSignedOut("sessionLimitReached");
    expect(pendingSignedOut()).toBe("sessionLimitReached");
    expect(consumeSignedOut()).toBe(true);
    expect(pendingSignedOut()).toBeNull();
  });
});
