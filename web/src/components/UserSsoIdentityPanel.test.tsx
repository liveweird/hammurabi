import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { QueryClient } from "@tanstack/react-query";
import { notifications } from "@mantine/notifications";
import { act, fireEvent, renderWithProviders, screen, waitFor, within } from "../test/render";
import { jsonResponse } from "../test/http";
import UserSsoIdentityPanel from "./UserSsoIdentityPanel";

const IDENTITY = { issuer: "https://example.okta.com", subject: "00u-abc", inactiveReasons: [] as string[] };
const inactive = (...inactiveReasons: string[]) => ({ ...IDENTITY, inactiveReasons });

type Server = { sso: { label: string } | null; identity: typeof IDENTITY | null; put?: () => Response | Error; del?: () => Response };

/** A tiny stand-in for the three endpoints the panel uses; the identity follows the writes like the real server's. */
function stubServer(server: Server) {
  const mock = vi.fn((url: string, init?: RequestInit) => {
    const method = init?.method ?? "GET";
    if (url === "/api/v1/login/options") return Promise.resolve(jsonResponse(200, { sso: server.sso }));
    if (url === "/api/v1/users/7/sso" && method === "GET") return Promise.resolve(jsonResponse(200, { identity: server.identity }));
    if (url === "/api/v1/users/7/sso" && method === "PUT") {
      const answer = server.put?.() ?? new Response(null, { status: 204 });
      if (answer instanceof Error) return Promise.reject(answer);
      if (answer.ok) server.identity = { ...IDENTITY, subject: (JSON.parse(String(init?.body)) as { subject: string }).subject };
      return Promise.resolve(answer);
    }
    if (url === "/api/v1/users/7/sso" && method === "DELETE") {
      const answer = server.del?.() ?? new Response(null, { status: 204 });
      if (answer.ok) server.identity = null;
      return Promise.resolve(answer);
    }
    return Promise.resolve(jsonResponse(404, {}));
  });
  vi.stubGlobal("fetch", mock);
  return mock;
}

const writes = (mock: ReturnType<typeof vi.fn>, method: string) =>
  mock.mock.calls.filter(([, init]) => (init as RequestInit | undefined)?.method === method);

function renderPanel(props: { administrator?: boolean; emailMfaEnabled?: boolean; self?: boolean; unsavedChanges?: boolean } = {}) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  renderWithProviders(
    <UserSsoIdentityPanel
      userId={7}
      administrator={props.administrator ?? false}
      emailMfaEnabled={props.emailMfaEnabled ?? false}
      self={props.self ?? false}
      unsavedChanges={props.unsavedChanges ?? false}
    />,
    { queryClient },
  );
  /** Both reads answered and the panel re-rendered, so an absence assertion sees the final state. */
  const settled = async () => {
    await waitFor(() => {
      expect(queryClient.getQueryState(["loginOptions"])?.status).not.toBe("pending");
      expect(queryClient.getQueryState(["userSsoIdentity", 7])?.status).not.toBe("pending");
    });
    await act(async () => { await new Promise((resolve) => setTimeout(resolve, 0)); });
  };
  return { settled, queryClient };
}

describe("UserSsoIdentityPanel", () => {
  beforeEach(() => {
    vi.stubGlobal("fetch", vi.fn());
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  test("is hidden while single sign-on is off and the account has no identity", async () => {
    stubServer({ sso: null, identity: null });
    const { settled } = renderPanel();
    await settled();
    expect(screen.queryByText("Single sign-on")).not.toBeInTheDocument();
    expect(screen.queryByLabelText("OIDC subject")).not.toBeInTheDocument();
  });

  test("an identity with no reasons is Active and says nothing more", async () => {
    stubServer({ sso: { label: "Okta" }, identity: IDENTITY });
    renderPanel();
    expect(await screen.findByText("00u-abc")).toBeInTheDocument();
    expect(screen.getByText("Active")).toBeInTheDocument();
    expect(screen.queryByText("Inactive")).not.toBeInTheDocument();
    expect(screen.queryByText(/The identity is kept/)).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Remove identity" })).toBeInTheDocument();
  });

  test.each([
    ["SSO_DISABLED", /Single sign-on is switched off on this deployment\./],
    ["ISSUER_MISMATCH", /saved for a different provider address/],
    ["ADMIN", /This account is an administrator\. Administrators sign in with their password\./],
    ["EMAIL_MFA", /Email MFA is on for this account\. Such accounts sign in with their password\./],
  ])("the reason %s is Inactive with its sentence, the kept note and a Remove button", async (reason, sentence) => {
    stubServer({ sso: { label: "Okta" }, identity: inactive(reason) });
    renderPanel();
    expect(await screen.findByText(sentence)).toBeInTheDocument();
    expect(screen.getByText("Inactive")).toBeInTheDocument();
    expect(screen.queryByText("Active")).not.toBeInTheDocument();
    expect(screen.getByText(/The identity is kept: it works again, without a new assignment/)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Remove identity" })).toBeInTheDocument();
    expect(screen.queryByLabelText("OIDC subject")).not.toBeInTheDocument();
  });

  test("two reasons show two sentences, in the server's order", async () => {
    stubServer({ sso: { label: "Okta" }, identity: inactive("ADMIN", "EMAIL_MFA") });
    renderPanel();
    const admin = await screen.findByText(/This account is an administrator/);
    const mfa = screen.getByText(/Email MFA is on for this account/);
    expect(admin.compareDocumentPosition(mfa) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    expect(screen.getAllByText("Inactive")).toHaveLength(1);
  });

  test("a reason this client does not know gets the generic sentence", async () => {
    stubServer({ sso: { label: "Okta" }, identity: inactive("SOMETHING_NEW") });
    renderPanel();
    expect(await screen.findByText("This identity cannot be used to sign in right now.")).toBeInTheDocument();
    expect(screen.getByText("Inactive")).toBeInTheDocument();
  });

  test("the panel believes the server: an administrator prop with no reasons still shows Active", async () => {
    stubServer({ sso: { label: "Okta" }, identity: IDENTITY });
    renderPanel({ administrator: true, emailMfaEnabled: true });
    expect(await screen.findByText("Active")).toBeInTheDocument();
  });

  test("with single sign-on off, a saved identity is Inactive, visible and removable", async () => {
    stubServer({ sso: null, identity: inactive("SSO_DISABLED") });
    renderPanel();
    expect(await screen.findByText("00u-abc")).toBeInTheDocument();
    expect(screen.getByText("Inactive")).toBeInTheDocument();
    expect(screen.getByText(/switched off on this deployment/)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Remove identity" })).toBeInTheDocument();
    expect(screen.queryByLabelText("OIDC subject")).not.toBeInTheDocument();
  });

  test("with the provider list failing, the identity still shows the server's verdict", async () => {
    vi.stubGlobal("fetch", vi.fn((url: string) =>
      Promise.resolve(url === "/api/v1/login/options" ? jsonResponse(503, { title: "x", status: 503 }) : jsonResponse(200, { identity: inactive("SSO_DISABLED") }))));
    renderPanel();
    expect(await screen.findByText("Inactive")).toBeInTheDocument();
    expect(screen.getByText(/switched off on this deployment/)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Remove identity" })).toBeInTheDocument();
  });

  test("offers the form with the configured label and says assigning signs the user out everywhere", async () => {
    stubServer({ sso: { label: "Acme SSO" }, identity: null });
    renderPanel();
    expect(await screen.findByLabelText("OIDC subject")).toBeInTheDocument();
    expect(screen.getByText("Copy the subject claim from Acme SSO. It is case-sensitive.")).toBeInTheDocument();
    expect(screen.getByText(/signs the user out of every session/)).toBeInTheDocument();
    expect(document.body.textContent).not.toContain("Okta");
  });

  test.each([
    ["an administrator", { administrator: true, emailMfaEnabled: false }, /Administrator accounts cannot use single sign-on/],
    ["an account with email MFA", { administrator: false, emailMfaEnabled: true }, /Accounts that use email MFA cannot use single sign-on/],
  ])("%s gets the reason instead of a form", async (_name, props, reason) => {
    stubServer({ sso: { label: "Okta" }, identity: null });
    renderPanel(props);
    expect(await screen.findByText(reason)).toBeInTheDocument();
    expect(screen.queryByLabelText("OIDC subject")).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Assign identity" })).not.toBeInTheDocument();
  });

  test("trims the subject, sends only {subject} and shows the saved identity", async () => {
    const show = vi.spyOn(notifications, "show").mockImplementation(() => "toast");
    const mock = stubServer({ sso: { label: "Okta" }, identity: null });
    renderPanel();
    const user = userEvent.setup();
    await user.type(await screen.findByLabelText("OIDC subject"), "  00uNew  ");
    await user.click(screen.getByRole("button", { name: "Assign identity" }));
    expect(await screen.findByText("00uNew")).toBeInTheDocument();
    expect(show).toHaveBeenCalledWith(expect.objectContaining({ message: "Single sign-on identity assigned" }));
    const [[url, init]] = writes(mock, "PUT");
    expect(url).toBe("/api/v1/users/7/sso");
    expect(JSON.parse(String((init as RequestInit).body))).toEqual({ subject: "00uNew" });
  });

  test.each([
    ["an empty value", "   "],
    ["an inner space", "00u abc"],
    ["a control character", "00u\u0007abc"],
    ["DEL (0x7f)", "00u\u007fabc"],
    ["a non-ASCII character", "00uéabc"],
    ["over 255 characters", "a".repeat(256)],
  ])("rejects %s client-side, with no request", async (_name, value) => {
    const mock = stubServer({ sso: { label: "Okta" }, identity: null });
    renderPanel();
    const input = await screen.findByLabelText("OIDC subject");
    // Set the value directly: userEvent would type past maxLength and refuse the control character.
    fireEvent.change(input, { target: { value } });
    expect(screen.getByRole("button", { name: "Assign identity" })).toBeDisabled();
    if (value.trim()) expect(screen.getByText("Use 1–255 printable ASCII characters, without spaces.")).toBeInTheDocument();
    fireEvent.submit(input.closest("form")!);
    expect(writes(mock, "PUT")).toHaveLength(0);
  });

  test.each([
    ["exactly 255 characters", "a".repeat(255)],
    ["the first visible character (!)", "!"],
    ["the last visible character (~)", "~"],
    ["a padded paste (trimmed to 255)", `  ${"a".repeat(255)}  `],
  ])("accepts %s", async (_name, value) => {
    const mock = stubServer({ sso: { label: "Okta" }, identity: null });
    renderPanel();
    const input = await screen.findByLabelText("OIDC subject");
    fireEvent.change(input, { target: { value } });
    expect(screen.getByRole("button", { name: "Assign identity" })).toBeEnabled();
    expect(screen.queryByText("Use 1–255 printable ASCII characters, without spaces.")).not.toBeInTheDocument();
    fireEvent.submit(input.closest("form")!);
    await waitFor(() => expect(writes(mock, "PUT")).toHaveLength(1));
    expect(JSON.parse(String((writes(mock, "PUT")[0][1] as RequestInit).body))).toEqual({ subject: value.trim() });
  });

  test("does not cut a long paste short before the trim", async () => {
    stubServer({ sso: { label: "Okta" }, identity: null });
    renderPanel();
    const input = await screen.findByLabelText("OIDC subject");
    expect(Number(input.getAttribute("maxlength"))).toBeGreaterThan(300);
  });

  test("assigning waits while the user form above has unsaved changes", async () => {
    const mock = stubServer({ sso: { label: "Okta" }, identity: null });
    renderPanel({ unsavedChanges: true });
    const input = await screen.findByLabelText("OIDC subject");
    fireEvent.change(input, { target: { value: "00uNew" } });
    expect(screen.getByRole("button", { name: "Assign identity" })).toBeDisabled();
    expect(screen.getByText(/Save or discard the changes to the account above first/)).toBeInTheDocument();
    fireEvent.submit(input.closest("form")!);
    expect(writes(mock, "PUT")).toHaveLength(0);
  });

  test.each([
    ["sso-disabled", /switched off on this deployment, so no identity can be assigned/],
    ["sso-ineligible", /cannot use single sign-on: administrator accounts and accounts with email MFA keep their password/],
    ["sso-identity-conflict", /Another active account already holds this identity/],
  ])("the typed 409 %s has its own message", async (kind, message) => {
    stubServer({
      sso: { label: "Okta" },
      identity: null,
      put: () => jsonResponse(409, { type: `urn:hammurabi:problem:${kind}`, title: "Conflict", status: 409, detail: "ignored detail text" }),
    });
    renderPanel();
    const user = userEvent.setup();
    await user.type(await screen.findByLabelText("OIDC subject"), "00uNew");
    await user.click(screen.getByRole("button", { name: "Assign identity" }));
    const alert = await screen.findByRole("alert");
    expect(alert).toHaveTextContent(message);
    // The three are told apart: exactly one of the sentences shows.
    expect(screen.queryAllByRole("alert")).toHaveLength(1);
    expect(screen.getByLabelText("OIDC subject")).toHaveValue("00uNew");
  });

  test.each([
    ["sso-ineligible", "user"],
    ["sso-disabled", "loginOptions"],
  ])("the typed 409 %s marks the stale read (%s) for a refresh", async (kind, stale) => {
    const mock = stubServer({
      sso: { label: "Okta" },
      identity: null,
      put: () => jsonResponse(409, { type: `urn:hammurabi:problem:${kind}`, title: "Conflict", status: 409 }),
    });
    const { queryClient } = renderPanel();
    queryClient.setQueryData(["user", 7], { id: 7 });
    const user = userEvent.setup();
    await user.type(await screen.findByLabelText("OIDC subject"), "00uNew");
    await user.click(screen.getByRole("button", { name: "Assign identity" }));
    await screen.findByRole("alert");
    if (stale === "user") expect(queryClient.getQueryState(["user", 7])?.isInvalidated).toBe(true);
    else await waitFor(() => expect(mock.mock.calls.filter(([url]) => url === "/api/v1/login/options").length).toBeGreaterThan(1));
  });

  test("a conflict that proves nothing stale invalidates nothing", async () => {
    stubServer({
      sso: { label: "Okta" },
      identity: null,
      put: () => jsonResponse(409, { type: "urn:hammurabi:problem:sso-identity-conflict", title: "Conflict", status: 409 }),
    });
    const { queryClient } = renderPanel();
    queryClient.setQueryData(["user", 7], { id: 7 });
    const user = userEvent.setup();
    await user.type(await screen.findByLabelText("OIDC subject"), "00uNew");
    await user.click(screen.getByRole("button", { name: "Assign identity" }));
    await screen.findByRole("alert");
    expect(queryClient.getQueryState(["user", 7])?.isInvalidated).toBe(false);
  });

  test.each([
    ["an untyped 409", () => jsonResponse(409, { title: "Conflict", status: 409 }), "Assigning the identity failed (409)"],
    ["a 404", () => jsonResponse(404, { title: "nf", status: 404 }), "User no longer exists."],
    ["a 500", () => jsonResponse(500, { title: "x", status: 500 }), "Assigning the identity failed (500)"],
    ["a 400", () => jsonResponse(400, { title: "x", status: 400 }), "Use 1–255 printable ASCII characters, without spaces."],
  ])("%s maps to the status vocabulary", async (_name, put, message) => {
    stubServer({ sso: { label: "Okta" }, identity: null, put });
    renderPanel();
    const user = userEvent.setup();
    await user.type(await screen.findByLabelText("OIDC subject"), "00uNew");
    await user.click(screen.getByRole("button", { name: "Assign identity" }));
    expect(await within(await screen.findByRole("alert")).findByText(message)).toBeInTheDocument();
  });

  test("a network failure says to check the connection", async () => {
    stubServer({ sso: { label: "Okta" }, identity: null, put: () => new Error("offline") });
    renderPanel();
    const user = userEvent.setup();
    await user.type(await screen.findByLabelText("OIDC subject"), "00uNew");
    await user.click(screen.getByRole("button", { name: "Assign identity" }));
    expect(await screen.findByText("Assigning the identity failed. Check your connection and try again.")).toBeInTheDocument();
  });

  test("removal asks first: no DELETE until the modal is confirmed, and cancelling sends nothing", async () => {
    const mock = stubServer({ sso: { label: "Okta" }, identity: IDENTITY });
    renderPanel();
    const user = userEvent.setup();
    await user.click(await screen.findByRole("button", { name: "Remove identity" }));
    const dialog = await screen.findByRole("dialog", { name: "Remove single sign-on identity?" });
    expect(within(dialog).getByText(/signed out of every session/)).toBeInTheDocument();
    expect(writes(mock, "DELETE")).toHaveLength(0);

    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(writes(mock, "DELETE")).toHaveLength(0);
    expect(screen.getByText("00u-abc")).toBeInTheDocument();
  });

  test.each([
    ["Active", []],
    ["Inactive (administrator)", ["ADMIN"]],
    ["Inactive (sign-in off)", ["SSO_DISABLED"]],
  ])("removal is confirmed and sent from the %s state", async (_name, reasons) => {
    const mock = stubServer({ sso: { label: "Okta" }, identity: inactive(...reasons) });
    renderPanel();
    const user = userEvent.setup();
    await user.click(await screen.findByRole("button", { name: "Remove identity" }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Remove identity" }));
    await waitFor(() => expect(writes(mock, "DELETE")).toHaveLength(1));
  });

  test("confirming the removal sends one DELETE and returns to the form", async () => {
    const show = vi.spyOn(notifications, "show").mockImplementation(() => "toast");
    const mock = stubServer({ sso: { label: "Okta" }, identity: IDENTITY });
    renderPanel();
    const user = userEvent.setup();
    await user.click(await screen.findByRole("button", { name: "Remove identity" }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Remove identity" }));
    expect(await screen.findByLabelText("OIDC subject")).toBeInTheDocument();
    expect(show).toHaveBeenCalledWith(expect.objectContaining({ message: "Single sign-on identity removed" }));
    expect(writes(mock, "DELETE")).toHaveLength(1);
    expect(writes(mock, "DELETE")[0][0]).toBe("/api/v1/users/7/sso");
  });

  test("a failed removal stays in the modal with its message", async () => {
    stubServer({ sso: { label: "Okta" }, identity: IDENTITY, del: () => jsonResponse(500, { title: "x", status: 500 }) });
    renderPanel();
    const user = userEvent.setup();
    await user.click(await screen.findByRole("button", { name: "Remove identity" }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Remove identity" }));
    expect(await within(dialog).findByText("Removing the identity failed (500)")).toBeInTheDocument();
  });

  test("a 404 on removal says it is already gone and the panel shows the account without an identity", async () => {
    const server: Server = { sso: { label: "Okta" }, identity: IDENTITY };
    server.del = () => {
      server.identity = null; // someone else removed it first
      return jsonResponse(404, { title: "nf", status: 404 });
    };
    stubServer(server);
    renderPanel();
    const user = userEvent.setup();
    await user.click(await screen.findByRole("button", { name: "Remove identity" }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Remove identity" }));
    expect(await within(dialog).findByText("This account no longer has an identity assigned.")).toBeInTheDocument();
    // The refetch behind the modal: no identity any more, so the assignment form is back.
    expect(await screen.findByLabelText("OIDC subject")).toBeInTheDocument();
    expect(screen.queryByText("00u-abc")).not.toBeInTheDocument();
  });

  test("removing your own identity says YOU are signed out; another user's does not", async () => {
    stubServer({ sso: { label: "Okta" }, identity: IDENTITY });
    const own = renderPanel({ administrator: true, self: true });
    const user = userEvent.setup();
    await user.click(await screen.findByRole("button", { name: "Remove identity" }));
    expect(await screen.findByText(/This is your own account: removing the identity signs you out of every session/)).toBeInTheDocument();
    own.queryClient.clear();
  });

  test("removing another user's identity talks about that user", async () => {
    stubServer({ sso: { label: "Okta" }, identity: IDENTITY });
    renderPanel({ self: false });
    const user = userEvent.setup();
    await user.click(await screen.findByRole("button", { name: "Remove identity" }));
    expect(await screen.findByText(/This user will be signed out of every session/)).toBeInTheDocument();
    expect(screen.queryByText(/your own account/)).not.toBeInTheDocument();
  });

  test("a failed identity load says so", async () => {
    vi.stubGlobal("fetch", vi.fn((url: string) =>
      Promise.resolve(url === "/api/v1/login/options" ? jsonResponse(200, { sso: { label: "Okta" } }) : jsonResponse(500, { title: "x", status: 500 }))));
    renderPanel();
    expect(await screen.findByText("The assigned single sign-on identity could not be loaded.")).toBeInTheDocument();
  });

  test("when the status cannot be loaded and nothing is assigned, it says so instead of a form", async () => {
    vi.stubGlobal("fetch", vi.fn((url: string) =>
      Promise.resolve(url === "/api/v1/login/options" ? jsonResponse(503, { title: "x", status: 503 }) : jsonResponse(200, { identity: null }))));
    renderPanel();
    expect(await screen.findByText("The single sign-on status could not be loaded. Try again later.")).toBeInTheDocument();
    expect(screen.queryByLabelText("OIDC subject")).not.toBeInTheDocument();
  });
});
