import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { Route, Routes } from "react-router-dom";
import { renderWithProviders, screen, waitFor } from "../test/render";
import i18n from "../i18n";
import { RedirectIfAuthed, RequireAuth } from "../auth";
import Login from "../pages/Login";
import UserMenu from "./UserMenu";

const ME = { id: 7, name: "Alice Admin", email: "alice@hammurabi.local", roles: ["ADMIN"], disabledFeatures: [], language: "en" };

const deferred = <T,>() => {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((done) => { resolve = done; });
  return { promise, resolve };
};

function stubFetch(handler: (url: string, init?: RequestInit) => Response | undefined) {
  const mockFetch = vi.fn((url: string, init?: RequestInit) =>
    Promise.resolve(handler(url, init) ?? new Response(null, { status: 204 })),
  );
  vi.stubGlobal("fetch", mockFetch);
  return mockFetch;
}

function renderMenu() {
  return renderWithProviders(
    <Routes>
      <Route path="/" element={<UserMenu />} />
      <Route path="/login" element={<p>login page</p>} />
    </Routes>,
  );
}

function renderProtectedMenu() {
  return renderWithProviders(
    <Routes>
      <Route path="/login" element={<RedirectIfAuthed><Login /></RedirectIfAuthed>} />
      <Route element={<RequireAuth />}>
        <Route path="/my-work" element={<p>work page</p>} />
        <Route path="/contracts/:id" element={<UserMenu />} />
      </Route>
    </Routes>,
    { route: "/contracts/7" },
  );
}

describe("UserMenu", () => {
  beforeEach(() => {
    localStorage.setItem("hammurabi.auth.token", "fake-token");
    localStorage.setItem("hammurabi.auth.userId", "7");
    localStorage.setItem("hammurabi.auth.roles", JSON.stringify(["ADMIN"]));
  });

  afterEach(async () => {
    vi.unstubAllGlobals();
    localStorage.clear();
    document.documentElement.removeAttribute("data-mantine-color-scheme");
    await i18n.changeLanguage("en");
  });

  test("shows the signed-in identity from GET /users/{id} with the admin marker", async () => {
    stubFetch((url) => (url === "/api/v1/users/7" ? Response.json(ME) : undefined));
    const user = userEvent.setup();
    renderMenu();
    await user.click(screen.getByRole("button", { name: /account menu/i }));
    expect(await screen.findByText("alice@hammurabi.local")).toBeInTheDocument();
    expect(screen.getAllByText("Alice Admin").length).toBeGreaterThan(0);
    expect(screen.getByText("Admin")).toBeInTheDocument();
    expect(screen.getByRole("menuitem", { name: "Change password" })).toHaveAttribute("href", "/change-password");
    expect(screen.getByRole("menuitem", { name: "Notification preferences" })).toHaveAttribute("href", "/notification-preferences");
    expect(screen.getByRole("menuitem", { name: /Changelog/ })).toHaveAttribute("href", "/changelog");
  });

  test("a failed identity read is said in the menu, in words, and Sign out still works", async () => {
    stubFetch((url) => (url === "/api/v1/users/7" ? Response.json({ title: "Boom", status: 500 }, { status: 500 }) : undefined));
    const user = userEvent.setup();
    renderMenu();
    await user.click(screen.getByRole("button", { name: /account menu/i }));
    const alert = await screen.findByRole("alert");
    expect(alert).toHaveTextContent("Could not load your account details.");
    expect(alert).toHaveTextContent("Load failed (500)");
    expect(alert).not.toHaveTextContent("Boom");
    expect(screen.getByRole("menuitem", { name: "Sign out" })).toBeInTheDocument();
  });

  test("the what's-new cues (the trigger's dot, the Changelog badge) are the brand accent, never the blocking red", async () => {
    stubFetch((url) => (url === "/api/v1/users/7" ? Response.json(ME) : undefined));
    const user = userEvent.setup();
    const { baseElement } = renderMenu();
    expect(screen.getByTitle("What's new").closest(".mantine-Indicator-root")?.getAttribute("style")).toContain("hammurabi");
    await user.click(screen.getByRole("button", { name: /account menu/i }));
    const badge = (await screen.findByText("New")).closest(".mantine-Badge-root");
    expect(badge?.getAttribute("style")).toContain("hammurabi");
    // Red stays where it means "destructive" (Sign out): no indicator or badge of the menu is red.
    expect(baseElement.querySelectorAll(".mantine-Indicator-root[style*='red'], .mantine-Badge-root[style*='red']")).toHaveLength(0);
  });

  test("a loaded identity shows no such alert", async () => {
    stubFetch((url) => (url === "/api/v1/users/7" ? Response.json(ME) : undefined));
    const user = userEvent.setup();
    renderMenu();
    await user.click(screen.getByRole("button", { name: /account menu/i }));
    await screen.findByText("alice@hammurabi.local");
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("an admin's menu has the Telemetry panel toggle: a check mark and aria-current while it is on, off again on the next pick", async () => {
    stubFetch(() => undefined);
    const user = userEvent.setup();
    renderMenu();
    await user.click(screen.getByRole("button", { name: /account menu/i }));
    expect(await screen.findByRole("menuitem", { name: "Telemetry panel" })).not.toHaveAttribute("aria-current");
    await user.click(screen.getByRole("menuitem", { name: "Telemetry panel" }));
    expect(localStorage.getItem("hammurabi.viewSettings.telemetry.panelOpen")).toBe("true");
    await user.click(screen.getByRole("button", { name: /account menu/i }));
    expect(await screen.findByRole("menuitem", { name: "Telemetry panel" })).toHaveAttribute("aria-current", "true");
    await user.click(screen.getByRole("menuitem", { name: "Telemetry panel" }));
    expect(localStorage.getItem("hammurabi.viewSettings.telemetry.panelOpen")).toBe("false");
  });

  test("a regular user's menu has no Telemetry panel item", async () => {
    localStorage.setItem("hammurabi.auth.roles", JSON.stringify(["USER"]));
    stubFetch(() => undefined);
    const user = userEvent.setup();
    renderMenu();
    await user.click(screen.getByRole("button", { name: /account menu/i }));
    expect(await screen.findByRole("menuitem", { name: "Change password" })).toBeInTheDocument();
    expect(screen.queryByRole("menuitem", { name: "Telemetry panel" })).not.toBeInTheDocument();
  });

  test("lists every language by its native name; a pick switches the UI and saves server-side", async () => {
    const mockFetch = stubFetch((url) => (url === "/api/v1/users/7" ? Response.json(ME) : undefined));
    const user = userEvent.setup();
    renderMenu();
    await user.click(screen.getByRole("button", { name: /account menu/i }));
    expect(await screen.findByRole("menuitem", { name: "English" })).toHaveAttribute("aria-current", "true");
    expect(screen.getByRole("menuitem", { name: "Polski" })).not.toHaveAttribute("aria-current");
    expect(screen.getByRole("radiogroup", { name: "Theme" })).toBeInTheDocument();
    await user.click(screen.getByRole("menuitem", { name: "Polski" }));
    expect(i18n.resolvedLanguage).toBe("pl");
    await waitFor(() => {
      const call = mockFetch.mock.calls.find(([url]) => url === "/api/v1/users/7/language");
      expect(call).toBeDefined();
      expect((call![1] as RequestInit).method).toBe("PUT");
      expect(JSON.parse((call![1] as RequestInit).body as string)).toEqual({ language: "pl" });
    });
  });

  test("without a session userId no identity fetch and no language save happen", async () => {
    localStorage.removeItem("hammurabi.auth.userId");
    const mockFetch = stubFetch(() => undefined);
    const user = userEvent.setup();
    renderMenu();
    await user.click(screen.getByRole("button", { name: /account menu/i }));
    await user.click(await screen.findByRole("menuitem", { name: "Polski" }));
    expect(i18n.resolvedLanguage).toBe("pl");
    expect(mockFetch).not.toHaveBeenCalled();
  });

  test("the theme control switches the colour scheme without closing the menu", async () => {
    stubFetch(() => undefined);
    const user = userEvent.setup();
    renderMenu();
    await user.click(screen.getByRole("button", { name: /account menu/i }));
    await user.click(await screen.findByRole("radio", { name: "Dark" }));
    await waitFor(() =>
      expect(document.documentElement.getAttribute("data-mantine-color-scheme")).toBe("dark"),
    );
    expect(screen.getByRole("menuitem", { name: "Sign out" })).toBeInTheDocument();
  });

  test("Sign out from a protected route starts the next session at home without waiting for revocation", async () => {
    const revokeResponse = deferred<Response>();
    vi.stubGlobal("fetch", vi.fn((url: string, init?: RequestInit) => {
      if (url === "/api/v1/users/7") return Promise.resolve(Response.json(ME));
      if (url === "/api/v1/logout") return revokeResponse.promise;
      if (url === "/api/v1/login/options") return Promise.resolve(Response.json({ sso: null }));
      if (url === "/api/v1/login" && init?.method === "POST") {
        return Promise.resolve(Response.json({
          token: "next-token",
          expiresAt: 1,
          refreshToken: "next-refresh",
          refreshExpiresAt: 2,
          userId: 7,
          roles: ["ADMIN"],
          disabledFeatures: [],
          language: "en",
        }));
      }
      return Promise.resolve(new Response(null, { status: 204 }));
    }));
    const user = userEvent.setup();
    renderProtectedMenu();
    await user.click(screen.getByRole("button", { name: /account menu/i }));
    await user.click(await screen.findByRole("menuitem", { name: "Sign out" }));
    await waitFor(() => expect(localStorage.getItem("hammurabi.auth.token")).toBeNull());
    expect(await screen.findByRole("heading", { name: "Sign in" })).toBeInTheDocument();

    await user.type(screen.getByRole("textbox", { name: "Email" }), "alice@hammurabi.local");
    await user.type(screen.getByLabelText("Password"), "new-password");
    await user.click(screen.getByRole("button", { name: "Sign in" }));

    expect(await screen.findByText("work page")).toBeInTheDocument();
    expect(localStorage.getItem("hammurabi.auth.token")).toBe("next-token");
    revokeResponse.resolve(new Response(null, { status: 204 }));
    await waitFor(() => expect(localStorage.getItem("hammurabi.auth.token")).toBe("next-token"));
  });
});
