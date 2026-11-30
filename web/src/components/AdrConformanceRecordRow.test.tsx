import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { isRecordsRequest, recordFixture, recordsAnswer, summaryAnswer } from "../test/conformanceFixtures";
import { stubFetch } from "../test/fetchStub";
import { renderWithProviders, screen, waitFor, within } from "../test/render";
import AdrConformancePanel from "./AdrConformancePanel";

const entity = (id: number, blueprint: string, identifier: string) => ({ id, blueprint, identifier, title: id === 1 ? "Checkout service" : null, team: "payments" });
const panel = (canRequestWaiver: boolean) => <AdrConformancePanel adrId={1} status="ACTIVE" hasScope modes={["MANUAL"]} canRequestWaiver={canRequestWaiver} />;
const recordsTable = () => screen.findByRole("table", { name: "Assets in scope with their review" });

describe("AdrConformanceRecordRow: the Request waiver action", () => {
  beforeEach(() => localStorage.setItem("hammurabi.auth.token", "fake-token"));
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  const serve = (records: unknown[]) => stubFetch((r) => (isRecordsRequest(r.url) ? recordsAnswer(records) : summaryAnswer()));

  test("there is no action, and no column for it, unless the server's verdict on the ADR says a request may be made", async () => {
    serve([recordFixture()]);
    renderWithProviders(panel(false));
    const table = await recordsTable();
    expect(within(table).queryByRole("button", { name: /Request waiver/ })).not.toBeInTheDocument();
    expect(within(table).queryByRole("columnheader", { name: "Waiver" })).not.toBeInTheDocument();
  });

  test("each row has its own, named by its own words and the asset's identifier and blueprint (so a/b + c and a + b/c differ)", async () => {
    serve([recordFixture({ entity: entity(1, "a/b", "c") }), recordFixture({ entity: entity(2, "a", "b/c") })]);
    renderWithProviders(panel(true));
    const table = await recordsTable();
    expect(within(table).getByRole("columnheader", { name: "Waiver" })).toBeInTheDocument();
    expect(within(table).getByRole("button", { name: "Request waiver c a/b" })).toBeInTheDocument();
    expect(within(table).getByRole("button", { name: "Request waiver b/c a" })).toBeInTheDocument();
  });

  test("an exempt asset has no request action (its waiver exists), while the others keep theirs", async () => {
    serve([recordFixture({ status: "EXEMPT", entity: entity(1, "service", "checkout") }), recordFixture({ status: "NON_COMPLIANT", entity: entity(2, "service", "billing") })]);
    renderWithProviders(panel(true));
    const table = await recordsTable();
    expect(within(table).queryByRole("button", { name: "Request waiver checkout service" })).not.toBeInTheDocument();
    expect(within(table).getByRole("button", { name: "Request waiver billing service" })).toBeInTheDocument();
  });

  test("a linked asset is named the same way", async () => {
    serve([recordFixture({ entity: entity(1, "service", "checkout"), entityUrl: "https://toadie.example/entities/1" })]);
    renderWithProviders(panel(true));
    const table = await recordsTable();
    expect(within(table).getByRole("button", { name: "Request waiver checkout service" })).toBeInTheDocument();
  });

  test("it opens the request for THAT asset, identity first and its title dimmed", async () => {
    serve([recordFixture({ entity: entity(1, "service", "checkout") }), recordFixture({ entity: entity(2, "service", "billing") })]);
    const user = userEvent.setup();
    renderWithProviders(panel(true));
    const table = await recordsTable();
    await user.click(within(table).getByRole("button", { name: "Request waiver checkout service" }));
    const dialog = await screen.findByRole("dialog", { name: "Request a waiver" });
    expect(within(dialog).getByText("checkout")).toBeInTheDocument();
    expect(within(dialog).getByText("Checkout service")).toBeInTheDocument();
    expect(within(dialog).queryByText("billing")).not.toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
  });

  test("an exempt row is told by its status badge alone: Toadie's waiver object is never drawn", async () => {
    serve([recordFixture({ status: "EXEMPT", waiver: { waiverId: 7, until: "2099-06-30" }, entity: entity(1, "service", "checkout") })]);
    renderWithProviders(panel(true));
    const table = await recordsTable();
    const row = within(table).getByText("checkout").closest("tr") as HTMLElement;
    expect(row).toHaveTextContent("Exempt");
    expect(row).not.toHaveTextContent("2099-06-30");
    expect(row).not.toHaveTextContent("7");
  });
});
