import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor } from "@testing-library/react";
import { Route, Routes, useLocation } from "react-router-dom";
import EditUser from "./EditUser";
import i18n from "../i18n";
import { jsonResponse } from "../test/http";
import { renderWithProviders } from "../test/render";

const TOKEN_KEY = "hammurabi.auth.token";
const ROLES_KEY = "hammurabi.auth.roles";

type FetchMock = ReturnType<typeof vi.fn>;

// MFA in `disabledFeatures` = email MFA off: an account that may use single sign-on.
const STORED_USER = { id: 7, name: "Bob Basic", email: "bob@example.com", roles: [] as string[], disabledFeatures: ["MFA"] };

function PathProbe() {
  const location = useLocation();
  return <div data-testid="probe">{location.pathname}</div>;
}

function renderEdit(route = "/users/7/edit") {
  return renderWithProviders(
    <Routes>
      <Route path="/users/:id/edit" element={<EditUser />} />
      <Route path="/users" element={<PathProbe />} />
      <Route path="/" element={<PathProbe />} />
    </Routes>,
    { route },
  );
}

function mockGetAndPut(mockFetch: FetchMock, putStatus = 204, putBody: unknown = null) {
  mockFetch.mockImplementation((url: string, init?: RequestInit) => {
    const method = init?.method ?? "GET";
    // The SSO panel's own reads: Okta off and no assigned identity, so it stays out of the way of these tests.
    if (method === "GET" && url === "/api/v1/login/options") return Promise.resolve(jsonResponse(200, { sso: null }));
    if (method === "GET" && url === "/api/v1/users/7/sso") return Promise.resolve(jsonResponse(200, { identity: null }));
    if (method === "GET" && url === "/api/v1/users/7") {
      return Promise.resolve(jsonResponse(200, STORED_USER));
    }
    if (method === "PUT" && url === "/api/v1/users/7/language") {
      return Promise.resolve(new Response(null, { status: 204 }));
    }
    if (method === "PUT" && url === "/api/v1/users/7") {
      return Promise.resolve(
        putStatus === 204
          ? new Response(null, { status: 204 })
          : jsonResponse(putStatus, putBody ?? { title: "x", status: putStatus }),
      );
    }
    return Promise.resolve(jsonResponse(404, {}));
  });
}

describe("EditUser page", () => {
  let mockFetch: FetchMock;

  beforeEach(() => {
    mockFetch = vi.fn();
    vi.stubGlobal("fetch", mockFetch);
    localStorage.setItem(TOKEN_KEY, "fake-token");
    localStorage.setItem(ROLES_KEY, JSON.stringify(["ADMIN"]));
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("pre-fills the form, PUTs the edited user with roles, and navigates back", async () => {
    mockGetAndPut(mockFetch);
    const user = userEvent.setup();
    renderEdit();

    const nameInput = (await screen.findByLabelText(/^name( \*)?$/i)) as HTMLInputElement;
    await waitFor(() => expect(nameInput.value).toBe("Bob Basic"));

    await user.clear(nameInput);
    await user.type(nameInput, "Bob Promoted");
    await user.click(screen.getByLabelText("Administrator"));
    await user.click(screen.getByRole("button", { name: /^save$/i }));

    await waitFor(() => expect(screen.getByTestId("probe")).toHaveTextContent("/users"));
    const putCall = mockFetch.mock.calls.find(
      ([url, init]) => (init as RequestInit | undefined)?.method === "PUT" && url === "/api/v1/users/7",
    );
    expect(JSON.parse((putCall![1] as RequestInit).body as string)).toEqual({
      name: "Bob Promoted",
      email: "bob@example.com",
      roles: ["ADMIN"],
    });
    // The language was untouched — no language PUT rides along.
    expect(
      mockFetch.mock.calls.some(([url]) => url === "/api/v1/users/7/language"),
    ).toBe(false);
  });

  test("a changed language is saved via its own endpoint after the main update", async () => {
    mockGetAndPut(mockFetch);
    const user = userEvent.setup();
    renderEdit();

    const nameInput = (await screen.findByLabelText(/^name( \*)?$/i)) as HTMLInputElement;
    await waitFor(() => expect(nameInput.value).toBe("Bob Basic"));

    await user.click(screen.getByLabelText("Language", { selector: "input" }));
    await user.click(await screen.findByRole("option", { name: "Polski" }));
    await user.click(screen.getByRole("button", { name: /^save$/i }));

    await waitFor(() => expect(screen.getByTestId("probe")).toHaveTextContent("/users"));
    const putUrls = mockFetch.mock.calls
      .filter(([, init]) => (init as RequestInit | undefined)?.method === "PUT")
      .map(([url]) => url);
    // Its own endpoint, AFTER the main update (a failed save never half-applies).
    expect(putUrls).toEqual(["/api/v1/users/7", "/api/v1/users/7/language"]);
    const langCall = mockFetch.mock.calls.find(([url]) => url === "/api/v1/users/7/language");
    expect(JSON.parse((langCall![1] as RequestInit).body as string)).toEqual({ language: "pl" });
  });

  test("changing the language of one's own account applies it to the UI at once", async () => {
    localStorage.setItem("hammurabi.auth.userId", "7");
    mockGetAndPut(mockFetch);
    const user = userEvent.setup();
    renderEdit();

    const nameInput = (await screen.findByLabelText(/^name( \*)?$/i)) as HTMLInputElement;
    await waitFor(() => expect(nameInput.value).toBe("Bob Basic"));
    try {
      await user.click(screen.getByLabelText("Language", { selector: "input" }));
      await user.click(await screen.findByRole("option", { name: "Polski" }));
      await user.click(screen.getByRole("button", { name: /^save$/i }));
      await waitFor(() => expect(i18n.resolvedLanguage).toBe("pl"));
    } finally {
      await i18n.changeLanguage("en");
    }
  });

  test("a non-numeric id redirects to the list without fetching the user", () => {
    mockGetAndPut(mockFetch);
    renderEdit("/users/abc/edit");
    expect(screen.getByTestId("probe")).toHaveTextContent("/users");
    expect(mockFetch).not.toHaveBeenCalled();
  });

  test("a last-administrator 409 shows its dedicated message", async () => {
    mockGetAndPut(mockFetch, 409, {
      type: "urn:hammurabi:problem:last-administrator",
      title: "Conflict",
      status: 409,
      detail: "The last administrator cannot be demoted",
    });
    const user = userEvent.setup();
    renderEdit();

    const nameInput = (await screen.findByLabelText(/^name( \*)?$/i)) as HTMLInputElement;
    await waitFor(() => expect(nameInput.value).toBe("Bob Basic"));
    await user.click(screen.getByRole("button", { name: /^save$/i }));

    expect(await screen.findByText(/last administrator cannot be removed/i)).toBeInTheDocument();
    expect(screen.queryByTestId("probe")).not.toBeInTheDocument();
  });

  test("an untyped 409 reads as email-in-use even when its detail names an administrator", async () => {
    mockGetAndPut(mockFetch, 409, { title: "Conflict", status: 409, detail: "An administrator already uses this email" });
    const user = userEvent.setup();
    renderEdit();

    const nameInput = (await screen.findByLabelText(/^name( \*)?$/i)) as HTMLInputElement;
    await waitFor(() => expect(nameInput.value).toBe("Bob Basic"));
    await user.click(screen.getByRole("button", { name: /^save$/i }));

    expect(await screen.findByText(/already used by another account/i)).toBeInTheDocument();
    expect(screen.queryByText(/last administrator cannot be removed/i)).not.toBeInTheDocument();
  });

  test("a plain 409 reads as email-in-use", async () => {
    mockGetAndPut(mockFetch, 409);
    const user = userEvent.setup();
    renderEdit();

    const nameInput = (await screen.findByLabelText(/^name( \*)?$/i)) as HTMLInputElement;
    await waitFor(() => expect(nameInput.value).toBe("Bob Basic"));
    await user.click(screen.getByRole("button", { name: /^save$/i }));

    expect(await screen.findByText(/already used by another account/i)).toBeInTheDocument();
  });

  test.each([
    ["an administrator", { roles: ["ADMIN"], disabledFeatures: ["MFA"] }, /Administrator accounts cannot use single sign-on/],
    ["an account with email MFA on", { roles: [], disabledFeatures: [] }, /Accounts that use email MFA cannot use single sign-on/],
  ])("with Okta on, %s sees why it cannot be linked", async (_name, account, reason) => {
    mockFetch.mockImplementation((url: string) => {
      if (url === "/api/v1/users/7") return Promise.resolve(jsonResponse(200, { ...STORED_USER, ...account }));
      if (url === "/api/v1/login/options") return Promise.resolve(jsonResponse(200, { sso: { label: "Okta" } }));
      if (url === "/api/v1/users/7/sso") return Promise.resolve(jsonResponse(200, { identity: null }));
      return Promise.resolve(jsonResponse(404, {}));
    });
    renderEdit();
    expect(await screen.findByText(reason)).toBeInTheDocument();
    expect(screen.queryByLabelText("OIDC subject")).not.toBeInTheDocument();
  });

  test("with Okta on, an eligible account gets the assignment form under the user form", async () => {
    mockFetch.mockImplementation((url: string) => {
      if (url === "/api/v1/users/7") return Promise.resolve(jsonResponse(200, STORED_USER));
      if (url === "/api/v1/login/options") return Promise.resolve(jsonResponse(200, { sso: { label: "Okta" } }));
      if (url === "/api/v1/users/7/sso") return Promise.resolve(jsonResponse(200, { identity: null }));
      return Promise.resolve(jsonResponse(404, {}));
    });
    renderEdit();
    expect(await screen.findByLabelText("OIDC subject")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /^save$/i })).toBeInTheDocument();
  });

  function mockWithIdentity(identity: { issuer: string; subject: string; inactiveReasons: string[] } | null, user: object = STORED_USER) {
    mockFetch.mockImplementation((url: string) => {
      if (url === "/api/v1/users/7") return Promise.resolve(jsonResponse(200, user));
      if (url === "/api/v1/login/options") return Promise.resolve(jsonResponse(200, { sso: { label: "Okta" } }));
      if (url === "/api/v1/users/7/sso") return Promise.resolve(jsonResponse(200, { identity }));
      return Promise.resolve(jsonResponse(404, {}));
    });
  }

  test("an account that holds an identity gets the save hint naming the provider; one without gets none", async () => {
    mockWithIdentity({ issuer: "https://example.okta.com", subject: "00u-abc", inactiveReasons: [] });
    const view = renderEdit();
    expect(await screen.findByText(/Saving a changed email or role signs the user out\. Their sign-in through Okta stops working/)).toBeInTheDocument();
    view.unmount();
    mockWithIdentity(null);
    renderEdit();
    await screen.findByLabelText("OIDC subject");
    expect(screen.queryByText(/Saving a changed email or role signs the user out/)).not.toBeInTheDocument();
  });

  test("assigning waits while the user form has unsaved changes", async () => {
    mockWithIdentity(null);
    const user = userEvent.setup();
    renderEdit();
    const subject = await screen.findByLabelText("OIDC subject");
    const name = screen.getByLabelText(/^name/i) as HTMLInputElement;
    await waitFor(() => expect(name.value).toBe("Bob Basic"));
    await user.type(subject, "00uNew");
    expect(screen.getByRole("button", { name: "Assign identity" })).toBeEnabled();
    await user.type(name, "x");
    expect(screen.getByRole("button", { name: "Assign identity" })).toBeDisabled();
    expect(screen.getByText(/Save or discard the changes to the account above first/)).toBeInTheDocument();
  });

  test("the signed-in administrator removing their own stale identity is told they are signed out", async () => {
    localStorage.setItem("hammurabi.auth.userId", "7");
    mockWithIdentity({ issuer: "https://example.okta.com", subject: "00u-abc", inactiveReasons: ["ADMIN"] }, { ...STORED_USER, roles: ["ADMIN"] });
    const user = userEvent.setup();
    renderEdit();
    await user.click(await screen.findByRole("button", { name: "Remove identity" }));
    expect(await screen.findByText(/removing the identity signs you out of every session/)).toBeInTheDocument();
  });

  test("404 on load shows the not-found alert with a back link", async () => {
    mockFetch.mockImplementation(() => Promise.resolve(jsonResponse(404, { title: "nf", status: 404 })));
    renderEdit();

    expect(await screen.findByText("User not found.")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: /back to users/i })).toHaveAttribute("href", "/users");
  });

});
