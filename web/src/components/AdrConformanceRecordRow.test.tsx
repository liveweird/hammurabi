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
});

describe("AdrConformanceRecordRow: the last day of an exempt asset's waiver", () => {
  beforeEach(() => localStorage.setItem("hammurabi.auth.token", "fake-token"));
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  const serve = (records: unknown[]) => stubFetch((r) => (isRecordsRequest(r.url) ? recordsAnswer(records) : summaryAnswer()));
  // What Toadie sends beside `waiverId` and `until` (its `url` among them) is never read: only the two members are.
  const sent = { waiverId: 7, until: "2099-06-30", reason: "migrating", approvedBy: "Zed Approver", url: "https://evil.example/waivers/7" };
  const exempt = (waiver: unknown) => recordFixture({ status: "EXEMPT", waiver: waiver as never, entity: entity(1, "service", "checkout") });

  test("an exempt row reads 'Exempt until' and the day, a link to that waiver's card on this ADR (our route, never Toadie's url)", async () => {
    serve([exempt(sent)]);
    // The caller may NOT request a waiver: the column is there for the last day alone.
    renderWithProviders(panel(false));
    const table = await recordsTable();
    expect(within(table).getByRole("columnheader", { name: "Waiver" })).toBeInTheDocument();
    const link = within(table).getByRole("link", { name: "Exempt until 2099-06-30 checkout service" });
    expect(link).toHaveAttribute("href", "/adrs/1/waivers/7");
    expect(link).not.toHaveAttribute("target");
    // The day is a text node of its own, never part of the translated words.
    expect(within(link).getByText("Exempt until")).toBeInTheDocument();
    expect(within(link).getByText("2099-06-30")).toBeInTheDocument();
    const row = link.closest("tr") as HTMLElement;
    expect(row).not.toHaveTextContent("migrating");
    expect(row).not.toHaveTextContent("Zed Approver");
    expect(row.innerHTML).not.toContain("evil.example");
    expect(within(row).queryByRole("button")).not.toBeInTheDocument();
  });

  test.each([
    ["no waiver object", null],
    ["a day that is not a day", { waiverId: 7, until: "2099-02-30" }],
    ["a day in another shape", { waiverId: 7, until: "30/06/2099" }],
    ["a day of the wrong type", { waiverId: 7, until: 20990630 }],
    ["no day", { waiverId: 7 }],
    ["no id", { until: "2099-06-30" }],
    ["id zero", { waiverId: 0, until: "2099-06-30" }],
    ["a negative id", { waiverId: -3, until: "2099-06-30" }],
    ["an id beyond int32", { waiverId: 2_147_483_648, until: "2099-06-30" }],
    ["a fractional id", { waiverId: 1.5, until: "2099-06-30" }],
    ["an id sent as text", { waiverId: "7", until: "2099-06-30" }],
  ])("%s: nothing is drawn, and with no request action the column is not either", async (_name, waiver) => {
    serve([exempt(waiver)]);
    renderWithProviders(panel(false));
    const table = await recordsTable();
    expect(within(table).queryByRole("link", { name: /Exempt until/ })).not.toBeInTheDocument();
    expect(within(table).queryByRole("columnheader", { name: "Waiver" })).not.toBeInTheDocument();
    expect(within(table).getByText("checkout").closest("tr")).not.toHaveTextContent("Exempt until");
  });

  test("an invalid waiver on an exempt row leaves its cell empty when the column is there for the request action", async () => {
    serve([exempt({ waiverId: 0, until: "2099-06-30" }), recordFixture({ status: "NON_COMPLIANT", entity: entity(2, "service", "billing") })]);
    renderWithProviders(panel(true));
    const table = await recordsTable();
    expect(within(table).getByRole("columnheader", { name: "Waiver" })).toBeInTheDocument();
    const row = within(table).getByText("checkout").closest("tr") as HTMLElement;
    expect(within(row).queryByRole("link", { name: /Exempt until/ })).not.toBeInTheDocument();
    expect(within(row).queryByRole("button")).not.toBeInTheDocument();
    expect(within(table).getByRole("button", { name: "Request waiver billing service" })).toBeInTheDocument();
  });

  test("a waiver object on a row that is not exempt is never drawn", async () => {
    serve([recordFixture({ status: "NON_COMPLIANT", waiver: sent, entity: entity(1, "service", "checkout") })]);
    renderWithProviders(panel(false));
    const table = await recordsTable();
    expect(within(table).queryByRole("link", { name: /Exempt until/ })).not.toBeInTheDocument();
    expect(within(table).queryByRole("columnheader", { name: "Waiver" })).not.toBeInTheDocument();
    expect(table).not.toHaveTextContent("2099-06-30");
  });

  test("one drawable waiver gives the whole table the column (the other rows' cells stay empty), and the request action keeps its rows", async () => {
    serve([exempt(sent), recordFixture({ status: "STALE", entity: entity(2, "service", "billing") })]);
    renderWithProviders(panel(false));
    const table = await recordsTable();
    expect(within(table).getAllByRole("columnheader")).toHaveLength(5);
    const other = within(table).getByText("billing").closest("tr") as HTMLElement;
    expect(within(other).getAllByRole("cell")).toHaveLength(5);
    expect(within(other).queryByRole("link", { name: /Exempt until/ })).not.toBeInTheDocument();
  });
});
