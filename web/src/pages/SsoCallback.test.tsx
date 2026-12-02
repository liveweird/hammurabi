import { StrictMode } from "react";
import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { Route, Routes, useLocation } from "react-router-dom";
import { clearSession } from "../api/session";
import { jsonResponse } from "../test/http";
import { renderWithProviders, screen, waitFor } from "../test/render";
import SsoCallback from "./SsoCallback";
import SessionBoundary from "../components/SessionBoundary";

const SESSION = {
  token: "access-sso",
  expiresAt: 1,
  refreshToken: "refresh-sso",
  refreshExpiresAt: 2,
  userId: 9,
  roles: [],
  disabledFeatures: [],
  language: "en",
};

const RETURN_KEY = "hammurabi.sso.returnTo";

function LocationProbe() {
  const location = useLocation();
  return <output data-testid="location">{location.pathname + location.search + location.hash}</output>;
}

function renderCallback(hash = "#code=hand-off-1", withSessionBoundary = false) {
  const routes = (
    <Routes>
      <Route path="/login/sso" element={<><SsoCallback /><LocationProbe /></>} />
      <Route path="*" element={<LocationProbe />} />
    </Routes>
  );
  return renderWithProviders(
    <StrictMode>
      {withSessionBoundary ? <SessionBoundary>{routes}</SessionBoundary> : routes}
    </StrictMode>,
    { route: `/login/sso${hash}` },
  );
}

describe("SsoCallback", () => {
  let replaceMock: ReturnType<typeof vi.spyOn>;
  beforeEach(() => {
    vi.stubGlobal("fetch", vi.fn());
    replaceMock = vi.spyOn(window.location, "replace").mockImplementation(() => undefined);
  });
  afterEach(() => {
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
    sessionStorage.clear();
    localStorage.clear();
    // Tests that seed the real address bar must not leak it into the next file (`isolate: false`).
    window.history.replaceState(null, "", "/");
  });
  const fetchMock = () => vi.mocked(globalThis.fetch);

  test("exchanges once in StrictMode, scrubs the fragment and restores the saved path", async () => {
    fetchMock().mockResolvedValue(jsonResponse(200, SESSION));
    sessionStorage.setItem(RETURN_KEY, "/adrs/7?sort=-updatedAt#discussion");
    renderCallback();

    await waitFor(() => expect(replaceMock).toHaveBeenCalledWith("/adrs/7?sort=-updatedAt#discussion"));
    expect(fetchMock()).toHaveBeenCalledTimes(1);
    const [url, init] = fetchMock().mock.calls[0];
    expect(url).toBe("/api/v1/login/sso/exchange");
    expect(JSON.parse(String((init as RequestInit).body))).toEqual({ code: "hand-off-1" });
    expect(localStorage.getItem("hammurabi.auth.token")).toBe("access-sso");
    expect(sessionStorage.getItem(RETURN_KEY)).toBeNull();
  });

  test("removes the code from the address bar and history BEFORE the exchange request goes out", async () => {
    window.history.replaceState(null, "", "/login/sso#code=hand-off-1");
    expect(window.location.hash).toBe("#code=hand-off-1");
    const replaceState = vi.spyOn(window.history, "replaceState");
    let atRequest: { hash: string; pathname: string } | null = null;
    fetchMock().mockImplementation(() => {
      // Observed from inside the request: the real URL already has no fragment.
      atRequest ??= { hash: window.location.hash, pathname: window.location.pathname };
      return new Promise(() => undefined);
    });
    renderCallback();
    await waitFor(() => expect(fetchMock()).toHaveBeenCalledTimes(1));

    expect(atRequest).toEqual({ hash: "", pathname: "/login/sso" });
    // No history write ever carries the code, and the scrubbing write happened before the fetch.
    const scrubbed = replaceState.mock.calls.findIndex(([, , url]) => url === "/login/sso");
    expect(scrubbed).toBeGreaterThanOrEqual(0);
    expect(replaceState.mock.calls.some(([, , url]) => String(url).includes("code"))).toBe(false);
    expect(replaceState.mock.invocationCallOrder[scrubbed]).toBeLessThan(fetchMock().mock.invocationCallOrder[0]);
  });

  test("strips the one-time code from the router location while the exchange is pending", async () => {
    fetchMock().mockReturnValue(new Promise(() => undefined));
    renderCallback();
    await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent(/^\/login\/sso$/));
  });

  test("restores the deep link when publishing the session remounts the app boundary", async () => {
    fetchMock().mockResolvedValue(jsonResponse(200, SESSION));
    sessionStorage.setItem(RETURN_KEY, "/adrs?q=e2e-sso");
    renderCallback("#code=hand-off-1", true);

    await waitFor(() => expect(replaceMock).toHaveBeenCalledWith("/adrs?q=e2e-sso"));
    expect(fetchMock()).toHaveBeenCalledTimes(1);
    expect(localStorage.getItem("hammurabi.auth.token")).toBe("access-sso");
  });

  test("lands on My work when no return path was saved", async () => {
    fetchMock().mockResolvedValue(jsonResponse(200, SESSION));
    renderCallback();
    await waitFor(() => expect(replaceMock).toHaveBeenCalledWith("/my-work"));
  });

  test("a saved root path maps to My work like a password sign-in", async () => {
    fetchMock().mockResolvedValue(jsonResponse(200, SESSION));
    sessionStorage.setItem(RETURN_KEY, "/?x=1");
    renderCallback();
    await waitFor(() => expect(replaceMock).toHaveBeenCalledWith("/my-work?x=1"));
  });

  test("rejects an external saved destination", async () => {
    fetchMock().mockResolvedValue(jsonResponse(200, SESSION));
    sessionStorage.setItem(RETURN_KEY, "//evil.example/steal");
    renderCallback();
    await waitFor(() => expect(replaceMock).toHaveBeenCalledWith("/my-work"));
  });

  test("does not replace a newer session boundary", async () => {
    let respond!: (response: Response) => void;
    fetchMock().mockReturnValue(new Promise<Response>((resolve) => { respond = resolve; }));
    renderCallback();
    await waitFor(() => expect(fetchMock()).toHaveBeenCalledTimes(1));
    clearSession();
    respond(jsonResponse(200, SESSION));
    await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent(/^\/login$/));
    expect(localStorage.getItem("hammurabi.auth.token")).toBeNull();
  });

  test("ignores a successful exchange after the callback unmounts", async () => {
    let respond!: (response: Response) => void;
    fetchMock().mockReturnValue(new Promise<Response>((resolve) => { respond = resolve; }));
    const view = renderCallback();
    await waitFor(() => expect(fetchMock()).toHaveBeenCalledTimes(1));
    view.unmount();
    respond(jsonResponse(200, SESSION));
    // fetch, then json, then the handler: let the whole chain settle before asserting an absence.
    await new Promise((resolve) => setTimeout(resolve, 20));
    expect(replaceMock).not.toHaveBeenCalled();
    expect(localStorage.getItem("hammurabi.auth.token")).toBeNull();
  });

  test("does not exchange a callback over an already active session", async () => {
    localStorage.setItem("hammurabi.auth.token", "current-session");
    sessionStorage.setItem(RETURN_KEY, "/adrs/7");
    const replaceState = vi.spyOn(window.history, "replaceState");
    renderCallback();
    await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent(/^\/my-work$/));
    // The code leaves the address bar even when nothing is exchanged.
    expect(replaceState).toHaveBeenCalledWith(window.history.state, "", "/login/sso");
    expect(fetchMock()).not.toHaveBeenCalled();
    expect(localStorage.getItem("hammurabi.auth.token")).toBe("current-session");
    expect(sessionStorage.getItem(RETURN_KEY)).toBeNull();
  });

  test("a 401 is the invalid-link answer: one request, no refresh, no retry, no session change", async () => {
    // A leftover refresh token must never be tried: the exchange is anonymous and a 401 is simply its answer.
    localStorage.setItem("hammurabi.auth.refreshToken", "stale-refresh");
    fetchMock().mockResolvedValue(jsonResponse(401, { title: "Unauthorized", status: 401 }));
    renderCallback();
    expect(await screen.findByText(/sign-in link is no longer valid/i)).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Back to sign in" })).toHaveAttribute("href", "/login");
    await new Promise((resolve) => setTimeout(resolve, 20));
    expect(fetchMock().mock.calls.map(([url]) => url)).toEqual(["/api/v1/login/sso/exchange"]);
    expect(localStorage.getItem("hammurabi.auth.token")).toBeNull();
  });

  test.each([
    [400, /sign-in link is no longer valid/i],
    [404, /sign-in link is no longer valid/i],
    [500, /^Login failed \(500\)$/],
  ])("a %i answer is a plain status or dead-link message, never the connection text", async (status, message) => {
    fetchMock().mockResolvedValue(jsonResponse(status, { title: "x", status }));
    renderCallback();
    expect(await screen.findByText(message)).toBeInTheDocument();
    expect(screen.queryByText(/check your connection/i)).not.toBeInTheDocument();
    expect(fetchMock()).toHaveBeenCalledTimes(1);
  });

  test("reports a throttled exchange without retrying it", async () => {
    fetchMock().mockResolvedValue(jsonResponse(429, { title: "Too Many Requests", status: 429 }));
    renderCallback();
    expect(await screen.findByText("Too many attempts. Try again in a minute.")).toBeInTheDocument();
    expect(fetchMock()).toHaveBeenCalledTimes(1);
  });

  test("reports an exchange network failure without retrying it", async () => {
    fetchMock().mockRejectedValue(new Error("offline"));
    renderCallback();
    expect(await screen.findByText(/sign-in could not be completed/i)).toBeInTheDocument();
    expect(fetchMock()).toHaveBeenCalledTimes(1);
  });

  test.each(["", "#code=", "#other=1"])("a missing code (%s) does not call the exchange", async (hash) => {
    renderCallback(hash);
    expect(await screen.findByText(/sign-in link is no longer valid/i)).toBeInTheDocument();
    expect(fetchMock()).not.toHaveBeenCalled();
  });
});
