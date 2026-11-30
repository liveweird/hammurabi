import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { adrFixture } from "../test/adrFixtures";
import { noContent, stubFetch } from "../test/fetchStub";
import { jsonResponse } from "../test/http";
import { QueryClient } from "@tanstack/react-query";
import { renderWithProviders, screen, waitFor, within } from "../test/render";
import { showSuccessToast } from "../utils/toast";
import AdrEnforcementEditor from "./AdrEnforcementEditor";

vi.mock("../utils/toast", () => ({ showSuccessToast: vi.fn() }));

const PUT = "/api/v1/adrs/1/enforcement";
const CLEAN_PREVIEW = { diagnostics: [], total: 0, byBlueprint: [], byTeam: [], undetermined: 0, sample: [], evaluatedAt: 1 };

function serve(save: () => Response = noContent) {
  return stubFetch((r) => (r.method === "PUT" ? save() : jsonResponse(200, CLEAN_PREVIEW)));
}

const MANUAL_OVERRIDE = { entity: { blueprint: "service", identifier: "legacy" }, mode: "MANUAL" as const, manual: { cadenceDays: 30, instructions: "Look" } };
const AUTOMATED_OVERRIDE = { entity: { blueprint: "service", identifier: "modern" }, mode: "AUTOMATED" as const, automated: { checkId: "tls", freshnessDays: 7 } };

const problemBody = (status: number, type = "about:blank", detail = "d") => jsonResponse(status, { type, title: "x", status, detail });

describe("AdrEnforcementEditor", () => {
  beforeEach(() => localStorage.setItem("hammurabi.auth.token", "fake-token"));
  afterEach(() => {
    vi.mocked(showSuccessToast).mockClear();
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("one PUT carries the whole document under the revision the form was opened at", async () => {
    const stub = serve();
    const onClose = vi.fn();
    const user = userEvent.setup();
    renderWithProviders(<AdrEnforcementEditor adr={adrFixture({ revision: 6 })} onClose={onClose} />);
    await user.type(screen.getByRole("textbox", { name: "Scope query" }), "FROM service");
    await user.click(screen.getByText("Automated check"));
    await user.type(screen.getByRole("textbox", { name: "Check name" }), "tls.min");
    await user.type(screen.getByRole("textbox", { name: /A result counts as fresh/ }), "30");
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(onClose).toHaveBeenCalled());
    const put = stub.find("PUT", PUT);
    expect(put?.headers.get("X-Expected-Revision")).toBe("6");
    expect(put?.body).toEqual({
      scopeQuery: "FROM service",
      overrides: [],
      enforcement: { mode: "AUTOMATED", automated: { checkId: "tls.min", freshnessDays: 30 }, complyBy: null },
    });
    expect(showSuccessToast).toHaveBeenCalledWith("Applies to saved");
  });

  test("a manual check sends its cadence and instructions as plain text, and the comply-by day", async () => {
    const stub = serve();
    const user = userEvent.setup();
    renderWithProviders(<AdrEnforcementEditor adr={adrFixture()} onClose={() => undefined} />);
    await user.click(screen.getByText("Manual check"));
    await user.type(screen.getByRole("textbox", { name: /A person checks every/ }), "90");
    await user.type(screen.getByRole("textbox", { name: /What the person checks/ }), "Open the **dashboard**");
    await user.type(screen.getByLabelText("Comply by"), "2027-03-31");
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(stub.find("PUT", PUT)).toBeDefined());
    expect(stub.find("PUT", PUT)?.body).toEqual({
      scopeQuery: null,
      overrides: [],
      enforcement: { mode: "MANUAL", manual: { cadenceDays: 90, instructions: "Open the **dashboard**" }, complyBy: "2027-03-31" },
    });
  });

  test("a refetch that advances the revision while the form is open does not turn the save into a lost update; the overrides it opened on are what is sent", async () => {
    const stub = serve();
    const user = userEvent.setup();
    const { rerender } = renderWithProviders(<AdrEnforcementEditor adr={adrFixture({ revision: 6, overrides: [MANUAL_OVERRIDE] })} onClose={() => undefined} />);
    expect(screen.getByRole("group", { name: "legacy (service)" })).toBeInTheDocument();
    rerender(<AdrEnforcementEditor adr={adrFixture({ revision: 9, overrides: [] })} onClose={() => undefined} />);
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(stub.find("PUT", PUT)).toBeDefined());
    expect(stub.find("PUT", PUT)?.headers.get("X-Expected-Revision")).toBe("6");
    expect((stub.find("PUT", PUT)?.body as { overrides: unknown }).overrides).toEqual([MANUAL_OVERRIDE]);
  });

  test("overrides are edited with the rest: one is added by name, one is changed, one is removed, and the PUT carries them", async () => {
    const stub = serve();
    const user = userEvent.setup();
    renderWithProviders(<AdrEnforcementEditor adr={adrFixture({ overrides: [MANUAL_OVERRIDE, AUTOMATED_OVERRIDE] })} onClose={() => undefined} />);
    expect(screen.getByText(/^2 of 200 overrides/)).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Remove modern (service)" }));
    const legacy = screen.getByRole("group", { name: "legacy (service)" });
    await user.clear(within(legacy).getByRole("textbox", { name: /A person checks every/ }));
    await user.type(within(legacy).getByRole("textbox", { name: /A person checks every/ }), "90");
    await user.type(screen.getByRole("textbox", { name: "Blueprint" }), "service");
    await user.type(screen.getByRole("textbox", { name: "Identifier" }), "batch");
    await user.click(screen.getByRole("button", { name: "Add override" }));
    const batch = screen.getByRole("group", { name: "batch (service)" });
    await user.type(within(batch).getByRole("textbox", { name: /A person checks every/ }), "30");
    await user.type(within(batch).getByRole("textbox", { name: /What the person checks/ }), "Open the dashboard");
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(stub.find("PUT", PUT)).toBeDefined());
    expect((stub.find("PUT", PUT)?.body as { overrides: unknown }).overrides).toEqual([
      { ...MANUAL_OVERRIDE, manual: { cadenceDays: 90, instructions: "Look" } },
      { entity: { blueprint: "service", identifier: "batch" }, mode: "MANUAL", manual: { cadenceDays: 30, instructions: "Open the dashboard" } },
    ]);
  });

  test("an override that is not complete holds the save back and says so on the list and on the row; Enter in its fields never saves", async () => {
    const stub = serve();
    const user = userEvent.setup();
    renderWithProviders(<AdrEnforcementEditor adr={adrFixture()} onClose={() => undefined} />);
    await user.type(screen.getByRole("textbox", { name: "Blueprint" }), "service");
    await user.type(screen.getByRole("textbox", { name: "Identifier" }), "batch{Enter}");
    expect(screen.getByRole("group", { name: "batch (service)" })).toBeInTheDocument();
    expect(screen.queryByText("Fix the overrides marked below before saving.")).not.toBeInTheDocument();
    expect(stub.find("PUT", PUT)).toBeUndefined();
    await user.click(screen.getByRole("button", { name: "Save" }));
    expect(await screen.findByText("Fix the overrides marked below before saving.")).toBeInTheDocument();
    expect(within(screen.getByRole("group", { name: "batch (service)" })).getByText("Enter a whole number of days from 7 to 730.")).toBeInTheDocument();
    expect(stub.find("PUT", PUT)).toBeUndefined();
  });

  describe("the scope preview's sample", () => {
    const PREVIEW = {
      ...CLEAN_PREVIEW,
      total: 3,
      sample: [
        { id: 1, blueprint: "service", identifier: "payments-api", title: "Payments API", team: null },
        { id: 2, blueprint: "has space", identifier: "x", title: null, team: null },
        { id: 3, blueprint: "service", identifier: "..", title: null, team: null },
      ],
    };
    test("a row of the sample becomes an override; one already listed (in any case) and names Toadie's grammar refuses are said, not added", async () => {
      stubFetch(() => jsonResponse(200, PREVIEW));
      const user = userEvent.setup();
      const listed = { ...AUTOMATED_OVERRIDE, entity: { blueprint: "Service", identifier: "Payments-API" } };
      renderWithProviders(<AdrEnforcementEditor adr={adrFixture({ overrides: [listed] })} onClose={() => undefined} />);
      await user.type(screen.getByRole("textbox", { name: "Scope query" }), "FROM service");
      await screen.findByRole("table", { name: "Sample of the matches" });
      // The sample's payments-api is listed already, as Service/Payments-API.
      await user.click(screen.getByRole("button", { name: "Add override payments-api service" }));
      expect(screen.getByText("This asset already has an override.")).toBeInTheDocument();
      expect(screen.queryAllByRole("group", { name: /\(service\)$/ })).toHaveLength(0);
      await user.click(screen.getByRole("button", { name: "Add override x has space" }));
      expect(screen.getByText(/The blueprint is 1 to 100 ASCII letters/)).toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: "Add override .. service" }));
      expect(screen.getByText(/The identifier is 1 to 200 letters/)).toBeInTheDocument();
      expect(screen.getAllByRole("group")).toHaveLength(1);
    });

    test("a row that fits is added, and the refusal that was showing goes", async () => {
      const stub = stubFetch((r) => (r.method === "PUT" ? noContent() : jsonResponse(200, PREVIEW)));
      const user = userEvent.setup();
      renderWithProviders(<AdrEnforcementEditor adr={adrFixture()} onClose={() => undefined} />);
      await user.type(screen.getByRole("textbox", { name: "Scope query" }), "FROM service");
      await screen.findByRole("table", { name: "Sample of the matches" });
      await user.click(screen.getByRole("button", { name: "Add override x has space" }));
      expect(screen.getByText(/The blueprint is 1 to 100 ASCII letters/)).toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: "Add override payments-api service" }));
      expect(screen.queryByText(/The blueprint is 1 to 100 ASCII letters/)).not.toBeInTheDocument();
      expect(screen.getByRole("group", { name: "payments-api (service)" })).toBeInTheDocument();
      expect(stub.find("PUT", PUT)).toBeUndefined();
    });

    test("typing an override clears a refusal of the sample too", async () => {
      stubFetch(() => jsonResponse(200, PREVIEW));
      const user = userEvent.setup();
      renderWithProviders(<AdrEnforcementEditor adr={adrFixture()} onClose={() => undefined} />);
      await user.type(screen.getByRole("textbox", { name: "Scope query" }), "FROM service");
      await screen.findByRole("table", { name: "Sample of the matches" });
      await user.click(screen.getByRole("button", { name: "Add override x has space" }));
      expect(screen.getByText(/The blueprint is 1 to 100 ASCII letters/)).toBeInTheDocument();
      await user.type(screen.getByRole("textbox", { name: "Blueprint" }), "service");
      await user.type(screen.getByRole("textbox", { name: "Identifier" }), "typed");
      await user.click(screen.getByRole("button", { name: "Add override" }));
      expect(screen.queryByText(/The blueprint is 1 to 100 ASCII letters/)).not.toBeInTheDocument();
    });
  });

  test("refuses what the server would refuse and says so beside the field: no PUT", async () => {
    const stub = serve();
    const user = userEvent.setup();
    renderWithProviders(<AdrEnforcementEditor adr={adrFixture({ status: "IN_REVIEW" })} onClose={() => undefined} />);
    await user.type(screen.getByRole("textbox", { name: "Scope query" }), "FROM service");
    await user.click(screen.getByRole("button", { name: "Save" }));
    expect(await screen.findByText(/Choose how the scope is checked/)).toBeInTheDocument();
    await user.click(screen.getByText("Automated check"));
    await user.click(screen.getByRole("button", { name: "Save" }));
    expect(await screen.findByText(/Use 1 to 64 lower-case letters/)).toBeInTheDocument();
    expect(screen.getByText("Enter a whole number of days from 1 to 365.")).toBeInTheDocument();
    expect(stub.find("PUT", PUT)).toBeUndefined();
  });

  test("an amendment of a decision in force says so, needs its reason and sends it; its scope cannot be emptied", async () => {
    const active = adrFixture({
      status: "ACTIVE",
      revision: 12,
      scopeQuery: "FROM service",
      enforcement: { mode: "AUTOMATED", automated: { checkId: "tls", freshnessDays: 30 }, complyBy: null },
    });
    const stub = serve();
    const user = userEvent.setup();
    renderWithProviders(<AdrEnforcementEditor adr={active} onClose={() => undefined} />);
    expect(screen.getByText("Amending a decision in force")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Save" }));
    expect(await screen.findByText("Give the reason for the amendment.")).toBeInTheDocument();
    expect(stub.find("PUT", PUT)).toBeUndefined();
    const scope = screen.getByRole("textbox", { name: "Scope query" });
    await user.clear(scope);
    await user.type(screen.getByRole("textbox", { name: /Reason/ }), "Blueprint renamed");
    await user.click(screen.getByRole("button", { name: "Save" }));
    expect(await screen.findByText(/A decision in force keeps its scope: it cannot be emptied/)).toBeInTheDocument();
    expect(stub.find("PUT", PUT)).toBeUndefined();
    await user.type(scope, "FROM service WHERE team = 'a'");
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(stub.find("PUT", PUT)).toBeDefined());
    expect(stub.find("PUT", PUT)?.body).toMatchObject({ scopeQuery: "FROM service WHERE team = 'a'", reason: "Blueprint renamed" });
    expect(stub.find("PUT", PUT)?.headers.get("X-Expected-Revision")).toBe("12");
  });

  test("a pre-active form never asks for or sends a reason", async () => {
    const stub = serve();
    const user = userEvent.setup();
    renderWithProviders(<AdrEnforcementEditor adr={adrFixture()} onClose={() => undefined} />);
    expect(screen.queryByRole("textbox", { name: /Reason/ })).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(stub.find("PUT", PUT)).toBeDefined());
    expect(stub.find("PUT", PUT)?.body).not.toHaveProperty("reason");
  });

  test.each([
    ["the server's 400 (scope with diagnostics, a cleared scope, no reason)", problemBody(400), /preview lists them/],
    ["403", problemBody(403), "Your role on this ADR does not allow this."],
    ["404", problemBody(404), "This ADR no longer exists."],
    ["409 stale revision", problemBody(409, "urn:hammurabi:problem:revision-conflict"), /Someone else changed this ADR/],
    ["409 frozen", problemBody(409, "urn:hammurabi:problem:adr-frozen"), /This ADR is frozen/],
    ["503 toadie-unavailable", problemBody(503, "urn:hammurabi:problem:toadie-unavailable", "The conformance service rejected this deployment's integration key"), "Toadie cannot be used right now, nothing was changed."],
    ["429 toadie-busy", problemBody(429, "urn:hammurabi:problem:toadie-busy"), "Toadie is busy, try again in a minute."],
    ["a plain 429", problemBody(429), "Too many requests. Wait a minute and try again."],
  ])("maps %s to fixed words", async (_name, response, expected) => {
    serve(() => response);
    const user = userEvent.setup();
    renderWithProviders(<AdrEnforcementEditor adr={adrFixture()} onClose={() => undefined} />);
    await user.click(screen.getByRole("button", { name: "Save" }));
    const alert = await screen.findByRole("alert");
    expect(alert).toHaveTextContent(expected);
    expect(showSuccessToast).not.toHaveBeenCalled();
  });

  test("the typed 503 also shows the server's own sentence as text, and a 409 offers the reload", async () => {
    serve(() => problemBody(503, "urn:hammurabi:problem:toadie-unavailable", "The conformance service rejected this deployment's integration key"));
    const user = userEvent.setup();
    const { unmount } = renderWithProviders(<AdrEnforcementEditor adr={adrFixture()} onClose={() => undefined} />);
    await user.click(screen.getByRole("button", { name: "Save" }));
    expect(await screen.findByText("The conformance service rejected this deployment's integration key")).toBeInTheDocument();
    unmount();
    serve(() => problemBody(409, "urn:hammurabi:problem:revision-conflict"));
    renderWithProviders(<AdrEnforcementEditor adr={adrFixture()} onClose={() => undefined} />);
    await user.click(screen.getByRole("button", { name: "Save" }));
    expect(await screen.findByRole("button", { name: "Reload the ADR" })).toBeInTheDocument();
  });

  test("Cancel closes the form without a request", async () => {
    const stub = serve();
    const onClose = vi.fn();
    const user = userEvent.setup();
    renderWithProviders(<AdrEnforcementEditor adr={adrFixture()} onClose={onClose} />);
    await user.click(screen.getByRole("button", { name: "Cancel" }));
    expect(onClose).toHaveBeenCalled();
    expect(stub.find("PUT", PUT)).toBeUndefined();
  });

  test("a saved form refreshes the ADR area and marks the conformance answer stale", async () => {
    serve();
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    queryClient.setQueryData(["adrs", "detail", 1], { id: 1 });
    queryClient.setQueryData(["conformance", 1], { key: "ADR-0001", pushed: false, summary: null });
    queryClient.setQueryData(["conformance", 2], { key: "ADR-0002", pushed: false, summary: null });
    const user = userEvent.setup();
    renderWithProviders(<AdrEnforcementEditor adr={adrFixture()} onClose={() => undefined} />, { queryClient });
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(queryClient.getQueryState(["conformance", 1])?.isInvalidated).toBe(true));
    expect(queryClient.getQueryState(["adrs", "detail", 1])?.isInvalidated).toBe(true);
    // Another ADR's answer is not this write's business.
    expect(queryClient.getQueryState(["conformance", 2])?.isInvalidated).toBe(false);
  });

  test("Cancel on a changed form asks before discarding; keeping it leaves the form, discarding closes it", async () => {
    const onClose = vi.fn();
    serve();
    const user = userEvent.setup();
    renderWithProviders(<AdrEnforcementEditor adr={adrFixture()} onClose={onClose} />);
    await user.type(screen.getByRole("textbox", { name: "Scope query" }), "FROM s");
    await user.click(screen.getByRole("button", { name: "Cancel" }));
    const dialog = await screen.findByRole("dialog");
    expect(within(dialog).getByText("Discard unsaved changes?")).toBeInTheDocument();
    expect(onClose).not.toHaveBeenCalled();
    await user.click(within(dialog).getByRole("button", { name: "Discard changes" }));
    expect(onClose).toHaveBeenCalledTimes(1);
  });

  test("while the save runs the overrides cannot be changed, and the preview's pick is off", async () => {
    const preview = { ...CLEAN_PREVIEW, total: 1, sample: [{ id: 1, blueprint: "service", identifier: "p", title: null, team: null }] };
    // The PUT never answers: the form stays in its saving state.
    vi.stubGlobal(
      "fetch",
      vi.fn((_url: string, init?: RequestInit) => (init?.method === "PUT" ? new Promise<Response>(() => undefined) : Promise.resolve(jsonResponse(200, preview)))),
    );
    const user = userEvent.setup();
    renderWithProviders(<AdrEnforcementEditor adr={adrFixture({ overrides: [MANUAL_OVERRIDE] })} onClose={() => undefined} />);
    await user.type(screen.getByRole("textbox", { name: "Scope query" }), "FROM s");
    await screen.findByRole("table", { name: "Sample of the matches" });
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(screen.getByRole("button", { name: "Remove legacy (service)" })).toBeDisabled());
    expect(screen.getByRole("button", { name: "Add override" })).toBeDisabled();
    expect(screen.queryByRole("button", { name: "Add override p" })).not.toBeInTheDocument();
  });
});
