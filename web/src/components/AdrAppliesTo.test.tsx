import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { adrFixture } from "../test/adrFixtures";
import { isRecordsRequest, recordsAnswer } from "../test/conformanceFixtures";
import { noContent, stubFetch } from "../test/fetchStub";
import { jsonResponse } from "../test/http";
import { renderWithProviders, screen, waitFor, within } from "../test/render";
import AdrAppliesTo from "./AdrAppliesTo";

const ENFORCED = {
  scopeQuery: "FROM service\nWHERE tier = 'gold'",
  enforcement: { mode: "AUTOMATED" as const, automated: { checkId: "tls.min", freshnessDays: 30 }, complyBy: "2027-03-31" },
  overrides: [{ entity: { blueprint: "service", identifier: "legacy-billing" }, mode: "MANUAL" as const, manual: { cadenceDays: 30, instructions: "Look" } }],
};
const SUMMARY = {
  key: "ADR-0001",
  pushed: true,
  summary: { revision: 3, scopeHealth: null, lastReconciledAt: null, total: 4, byStatus: { COMPLIANT: 4, NON_COMPLIANT: 0, ADOPTING: 0, EXEMPT: 0, UNKNOWN: 0, STALE: 0 }, byTeam: [], undetermined: 0 },
};

describe("AdrAppliesTo", () => {
  beforeEach(() => localStorage.setItem("hammurabi.auth.token", "fake-token"));
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("the read-only view shows the scope in a monospace block, the mode with its parameters, complyBy and the overrides", async () => {
    stubFetch((r) => (r.url.endsWith("/conformance") ? jsonResponse(200, SUMMARY) : null));
    renderWithProviders(<AdrAppliesTo adr={adrFixture({ status: "ACTIVE", conformanceEnabled: true, canEditEnforcement: false, ...ENFORCED })} />);
    expect(screen.getByTestId("scope-query")).toHaveTextContent("FROM service WHERE tier = 'gold'");
    expect(screen.getByTestId("scope-query").tagName).toBe("PRE");
    expect(screen.getByText("Automated check")).toBeInTheDocument();
    expect(screen.getByText("tls.min")).toBeInTheDocument();
    expect(screen.getByText("2027-03-31")).toBeInTheDocument();
    const overrides = screen.getByRole("table", { name: "Per-asset overrides" });
    expect(within(overrides).getByText("legacy-billing")).toBeInTheDocument();
    expect(within(overrides).getByText("Manual check")).toBeInTheDocument();
    // Its parameters too, the instructions as plain text.
    expect(within(overrides).getByText("30")).toBeInTheDocument();
    expect(within(overrides).getByText("Look")).toBeInTheDocument();
    // Read-only for someone the server does not allow.
    expect(screen.queryByRole("button", { name: "Edit" })).not.toBeInTheDocument();
    expect(await screen.findByRole("table", { name: "Assets by conformance status" })).toBeInTheDocument();
  });

  test("a manual check's instructions are plain text, not Markdown or HTML", () => {
    stubFetch(() => jsonResponse(200, SUMMARY));
    renderWithProviders(
      <AdrAppliesTo
        adr={adrFixture({
          status: "SOLUTION_DRAFT",
          conformanceEnabled: true,
          scopeQuery: "FROM s",
          enforcement: { mode: "MANUAL", manual: { cadenceDays: 90, instructions: "Open the **dashboard** <b>x</b>\nthen sign" }, complyBy: null },
        })}
      />,
    );
    expect(screen.getByText(/Open the \*\*dashboard\*\* <b>x<\/b>/)).toBeInTheDocument();
    expect(document.querySelector("b, strong")).toBeNull();
    expect(screen.getByText("No date")).toBeInTheDocument();
  });

  test("the panel gets the modes of the rule and its overrides: one mode keeps its sentence, both get the combined one", async () => {
    stubFetch((r) => (isRecordsRequest(r.url) ? recordsAnswer([]) : jsonResponse(200, SUMMARY)));
    const MANUAL_ONLY = "Stale: the review is overdue";
    const BOTH = "Stale: an automated check's newest result is older than its freshness window, or a manual review is overdue";
    const manual = adrFixture({ status: "ACTIVE", conformanceEnabled: true, scopeQuery: "FROM s", enforcement: { mode: "MANUAL", manual: { cadenceDays: 90, instructions: "Look" }, complyBy: null } });
    const first = renderWithProviders(<AdrAppliesTo adr={manual} />);
    expect(await screen.findByText(MANUAL_ONLY)).toBeInTheDocument();
    first.unmount();
    // An automated rule with a manual override: both modes are in use.
    const second = renderWithProviders(<AdrAppliesTo adr={adrFixture({ status: "ACTIVE", conformanceEnabled: true, canEditEnforcement: false, ...ENFORCED })} />);
    expect(await screen.findByText(BOTH)).toBeInTheDocument();
    expect(screen.queryByText(MANUAL_ONLY)).not.toBeInTheDocument();
    second.unmount();
    // A manual rule whose only override is automated: the same.
    const flipped = adrFixture({
      status: "ACTIVE",
      conformanceEnabled: true,
      scopeQuery: "FROM s",
      enforcement: manual.enforcement,
      overrides: [{ entity: { blueprint: "service", identifier: "modern" }, mode: "AUTOMATED", automated: { checkId: "tls", freshnessDays: 7 } }],
    });
    renderWithProviders(<AdrAppliesTo adr={flipped} />);
    expect(await screen.findByText(BOTH)).toBeInTheDocument();
  });

  test("an ADR with no scope says it is ordinary and fetches nothing; Edit opens the form for whoever the server allows", async () => {
    const stub = stubFetch(() => jsonResponse(200, SUMMARY));
    const user = userEvent.setup();
    renderWithProviders(<AdrAppliesTo adr={adrFixture({ conformanceEnabled: true })} />);
    expect(screen.getByText("This ADR has no scope. It is an ordinary ADR and nothing is checked.")).toBeInTheDocument();
    expect(stub.requests).toHaveLength(0);
    await user.click(screen.getByRole("button", { name: "Edit" }));
    expect(screen.getByRole("textbox", { name: "Scope query" })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Cancel" }));
    expect(screen.queryByRole("textbox", { name: "Scope query" })).not.toBeInTheDocument();
  });

  test("on a switched-off deployment only the stored scope and Remove scope show, nothing is fetched, and the removal is one PUT with a null scope", async () => {
    const stub = stubFetch((r) => (r.method === "PUT" ? noContent() : jsonResponse(200, SUMMARY)));
    const user = userEvent.setup();
    renderWithProviders(<AdrAppliesTo adr={adrFixture({ status: "SOLUTION_DRAFT", revision: 8, conformanceEnabled: false, ...ENFORCED })} />);
    expect(screen.getByText(/not switched on in this deployment/)).toBeInTheDocument();
    expect(screen.getByTestId("scope-query")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Edit" })).not.toBeInTheDocument();
    expect(screen.queryByRole("heading", { name: "Conformance" })).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Remove scope" }));
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Remove scope" }));
    await waitFor(() => expect(stub.find("PUT", "/api/v1/adrs/1/enforcement")).toBeDefined());
    const put = stub.find("PUT", "/api/v1/adrs/1/enforcement");
    expect(put?.headers.get("X-Expected-Revision")).toBe("8");
    expect(put?.body).toEqual({ scopeQuery: null, enforcement: ENFORCED.enforcement, overrides: ENFORCED.overrides });
    expect(stub.requests.filter((r) => r.method === "GET")).toHaveLength(0);
  });

  test("a decision in force on a switched-off deployment cannot lose its scope: the sentence replaces the button", () => {
    stubFetch(() => null);
    renderWithProviders(<AdrAppliesTo adr={adrFixture({ status: "ACTIVE", conformanceEnabled: false, ...ENFORCED })} />);
    expect(screen.queryByRole("button", { name: "Remove scope" })).not.toBeInTheDocument();
    expect(screen.getByText(/keeps its scope. Withdraw or supersede/)).toBeInTheDocument();
  });

  test("a failed removal reads in words and keeps the scope", async () => {
    stubFetch((r) => (r.method === "PUT" ? jsonResponse(409, { type: "urn:hammurabi:problem:revision-conflict", status: 409 }) : null));
    const user = userEvent.setup();
    renderWithProviders(<AdrAppliesTo adr={adrFixture({ status: "IN_REVIEW", conformanceEnabled: false, ...ENFORCED })} />);
    await user.click(screen.getByRole("button", { name: "Remove scope" }));
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Remove scope" }));
    expect(await screen.findByText(/Someone else changed this ADR/)).toBeInTheDocument();
    expect(screen.getByTestId("scope-query")).toBeInTheDocument();
  });

  test("stored overrides without a scope are shown read-only, not hidden behind the no-scope sentence", () => {
    stubFetch(() => null);
    renderWithProviders(<AdrAppliesTo adr={adrFixture({ conformanceEnabled: true, canEditEnforcement: false, overrides: ENFORCED.overrides })} />);
    expect(screen.queryByText(/has no scope/)).not.toBeInTheDocument();
    expect(within(screen.getByRole("table", { name: "Per-asset overrides" })).getByText("legacy-billing")).toBeInTheDocument();
  });
});
