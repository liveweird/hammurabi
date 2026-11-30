import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { QueryClient } from "@tanstack/react-query";
import { isRecordsRequest, recordFixture, recordsAnswer, SUMMARY, summaryAnswer } from "../test/conformanceFixtures";
import { jsonResponse } from "../test/http";
import { renderWithProviders, screen, waitFor, within } from "../test/render";
import { usePinnedBrowserTimeZone } from "../test/timeZone";
import { invalidateConformanceSummary } from "../utils/conformance";
import AdrConformancePanel from "./AdrConformancePanel";

const problemBody = (status: number, type: string, detail: string) => jsonResponse(status, { type, title: "x", status, detail });
const dayFromNow = (days: number) => new Date(Date.now() + days * 86_400_000).toISOString().slice(0, 10);

/** `fetch` with the calls it saw, in order; the handler may hand back a promise to hold an answer back. */
function serve(handler: (url: string) => Response | Promise<Response>) {
  const calls: string[] = [];
  vi.stubGlobal(
    "fetch",
    vi.fn((url: string) => {
      calls.push(url);
      return Promise.resolve(handler(url));
    }),
  );
  return { calls, records: () => calls.filter(isRecordsRequest), summaries: () => calls.filter((url) => !isRecordsRequest(url)) };
}

function deferred() {
  let release: (response: Response) => void = () => undefined;
  const promise = new Promise<Response>((resolve) => {
    release = resolve;
  });
  return { promise, release };
}

const panel = (mode: "MANUAL" | "AUTOMATED" | null = "MANUAL") => <AdrConformancePanel adrId={1} status="ACTIVE" hasScope mode={mode} />;
const recordsTable = () => screen.findByRole("table", { name: "Assets in scope with their review" });
/** A control that rests but keeps the keyboard: `aria-disabled`, never the native `disabled`. */
const expectInert = (control: HTMLElement) => {
  expect(control).toHaveAttribute("aria-disabled", "true");
  expect(control).not.toBeDisabled();
};
const expectLive = (control: HTMLElement) => expect(control).not.toHaveAttribute("aria-disabled");
const rowOf = (table: HTMLElement, text: string) => within(table).getByText(text).closest("tr") as HTMLElement;

describe("AdrConformanceRecords (under the summary)", () => {
  usePinnedBrowserTimeZone("UTC");
  beforeEach(() => localStorage.setItem("hammurabi.auth.token", "fake-token"));
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    localStorage.clear();
  });

  test("the records are asked for only after the summary has answered, under the documented key and with the first page", async () => {
    const summary = deferred();
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const seen = serve((url) => (isRecordsRequest(url) ? recordsAnswer([recordFixture()]) : summary.promise));
    renderWithProviders(panel(), { queryClient });
    await waitFor(() => expect(seen.summaries()).toHaveLength(1));
    await new Promise((resolve) => setTimeout(resolve, 60));
    expect(seen.records()).toHaveLength(0);
    summary.release(summaryAnswer());
    await recordsTable();
    expect(seen.records()).toEqual(["/api/v1/adrs/1/conformance/records?page=1&pageSize=10"]);
    expect(queryClient.getQueryCache().find({ queryKey: ["conformance", 1, "records", 1, null, null] })).toBeDefined();
  });

  test("a summary that is not pushed, or failed, asks for no records", async () => {
    const seen = serve(() => summaryAnswer(null, false));
    const { unmount } = renderWithProviders(panel());
    await screen.findByText(/Being sent to the conformance service/);
    expect(seen.records()).toHaveLength(0);
    unmount();
    const failing = serve(() => problemBody(503, "urn:hammurabi:problem:toadie-unavailable", "down"));
    renderWithProviders(panel());
    await screen.findByText("Toadie cannot be used right now.");
    expect(failing.records()).toHaveLength(0);
    expect(screen.queryByRole("combobox", { name: "Team" })).not.toBeInTheDocument();
  });

  test("rows keep Toadie's order (worst first, no client sort) and every status wears its badge; an unknown status is neutral", async () => {
    const statuses = ["NON_COMPLIANT", "STALE", "UNKNOWN", "ADOPTING", "EXEMPT", "COMPLIANT", "FROM_THE_FUTURE"];
    serve((url) =>
      isRecordsRequest(url)
        ? recordsAnswer(statuses.map((status, index) => recordFixture({ status: status as never, entity: { id: index + 1, blueprint: "service", identifier: `asset-${index}`, title: null, team: null } })))
        : summaryAnswer(),
    );
    renderWithProviders(panel());
    const table = await recordsTable();
    const rows = within(table).getAllByRole("row").slice(1);
    expect(rows.map((row) => within(row).getAllByRole("cell")[0].textContent)).toEqual(statuses.map((_, index) => expect.stringContaining(`asset-${index}`)));
    const labels = ["Non-compliant", "Stale", "Unknown", "Adopting", "Exempt", "Compliant", "Other status"];
    rows.forEach((row, index) => expect(within(row).getAllByRole("cell")[2]).toHaveTextContent(labels[index]));
    // A record with no team reads as a dash, not as a team.
    expect(within(rows[0]).getAllByRole("cell")[1]).toHaveTextContent("—");
  });

  test("the review column: every verdict, a verdict we do not know, the reporter and the time, and the due or overdue text of the STATUS", async () => {
    const entity = (id: number, identifier: string) => ({ id, blueprint: "service", identifier, title: null, team: "payments" });
    serve((url) =>
      isRecordsRequest(url)
        ? recordsAnswer([
            recordFixture({ entity: entity(1, "late"), status: "STALE", dueOn: dayFromNow(-3), latest: { verdict: "PASS", checkedAt: Date.UTC(2026, 10, 1, 8, 5), reporter: "Ann" } }),
            recordFixture({ entity: entity(2, "failed"), status: "NON_COMPLIANT", dueOn: dayFromNow(5), latest: { verdict: "FAIL", checkedAt: Date.UTC(2026, 10, 2, 8, 5), reporter: "Bob" } }),
            recordFixture({ entity: entity(3, "odd"), status: "UNKNOWN", dueOn: null, latest: { verdict: "MAYBE", checkedAt: Date.UTC(2026, 10, 3, 8, 5), reporter: "Cy" } }),
            recordFixture({ entity: entity(4, "never"), status: "UNKNOWN", dueOn: dayFromNow(1), latest: null }),
            recordFixture({ entity: entity(5, "bare"), status: "UNKNOWN", mode: "AUTOMATED", dueOn: null, latest: null }),
            recordFixture({ entity: entity(6, "fine"), status: "COMPLIANT", dueOn: dayFromNow(-10), latest: { verdict: "PASS", checkedAt: Date.UTC(2026, 10, 4, 8, 5), reporter: "Di" } }),
          ])
        : summaryAnswer(),
    );
    renderWithProviders(panel());
    const table = await recordsTable();
    expect(rowOf(table, "late")).toHaveTextContent("Passedby Ann, 2026-11-01 08:05Review overdue by 3 days");
    expect(rowOf(table, "failed")).toHaveTextContent("Failedby Bob, 2026-11-02 08:05Review due in 5 days");
    expect(rowOf(table, "odd")).toHaveTextContent("MAYBEby Cy, 2026-11-03 08:05");
    expect(rowOf(table, "never")).toHaveTextContent("Not reviewed yetReview due in 1 day");
    expect(rowOf(table, "bare").querySelectorAll("td")[3]).toHaveTextContent("—");
    // A compliant record whose date has gone by on the clock is not "overdue": only the server's STALE says so.
    expect(rowOf(table, "fine")).toHaveTextContent("Review due today");
    expect(rowOf(table, "fine")).not.toHaveTextContent("overdue");
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
  });

  test("Toadie's words are text: names, reporter and team never become markup, and long ones are cut", async () => {
    serve((url) =>
      isRecordsRequest(url)
        ? recordsAnswer([
            recordFixture({
              entity: { id: 1, blueprint: "<i>bp</i>", identifier: "<script>alert(1)</script>", title: "<img src=x onerror=alert(1)>", team: `<b>${"T".repeat(300)}</b>` },
              latest: { verdict: "<u>PASS</u>", checkedAt: Date.UTC(2026, 10, 1), reporter: `<a href="javascript:alert(1)">${"R".repeat(300)}</a>`, evidenceUrl: "javascript:alert(1)" },
              waiver: { reason: "SECRET-WAIVER" },
            }),
          ])
        : summaryAnswer(),
    );
    renderWithProviders(panel());
    const table = await recordsTable();
    expect(within(table).getByText("<script>alert(1)</script>")).toBeInTheDocument();
    expect(within(table).getByText("<i>bp</i>")).toBeInTheDocument();
    expect(within(table).getByText("<img src=x onerror=alert(1)>")).toBeInTheDocument();
    expect(within(table).getByText(`<b>${"T".repeat(97)}…`)).toBeInTheDocument();
    expect(within(table).getByText("<u>PASS</u>")).toBeInTheDocument();
    expect(within(table).getByText(/^<a href="javascript:alert\(1\)">R+…$/)).toBeInTheDocument();
    for (const tag of ["script", "img", "b", "i", "u", "a"]) expect(table.querySelector(tag)).toBeNull();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
    expect(screen.queryByText("javascript:alert(1)")).not.toBeInTheDocument();
    expect(screen.queryByText(/SECRET-WAIVER/)).not.toBeInTheDocument();
  });

  test("the legend that reads Stale is there for a manual rule (an overdue review) and an automated one (an old result), not for an unknown mode", async () => {
    serve((url) => (isRecordsRequest(url) ? recordsAnswer([]) : summaryAnswer()));
    const { unmount } = renderWithProviders(panel("MANUAL"));
    expect(await screen.findByText("Stale: the review is overdue")).toBeInTheDocument();
    unmount();
    const automated = renderWithProviders(panel("AUTOMATED"));
    expect(await screen.findByText("Stale: the newest result is older than the freshness window")).toBeInTheDocument();
    expect(screen.queryByText("Stale: the review is overdue")).not.toBeInTheDocument();
    automated.unmount();
    renderWithProviders(panel(null));
    await screen.findByRole("table", { name: "Assets by conformance status" });
    expect(screen.queryByText("Stale: the review is overdue")).not.toBeInTheDocument();
    expect(screen.queryByText("Stale: the newest result is older than the freshness window")).not.toBeInTheDocument();
  });

  test("the status filter asks for one status from page 1, and clearing it asks for all again", async () => {
    const seen = serve((url) => (isRecordsRequest(url) ? recordsAnswer([recordFixture()], { total: 1 }) : summaryAnswer()));
    const user = userEvent.setup();
    renderWithProviders(panel());
    await recordsTable();
    await user.click(screen.getByRole("combobox", { name: "Status" }));
    expect(screen.getAllByRole("option").map((option) => option.textContent)).toEqual(["Non-compliant", "Stale", "Unknown", "Adopting", "Exempt", "Compliant"]);
    await user.click(screen.getByRole("option", { name: "Stale" }));
    await waitFor(() => expect(seen.records()).toContain("/api/v1/adrs/1/conformance/records?page=1&pageSize=10&status=STALE"));
    await waitFor(() => expectLive(screen.getByRole("combobox", { name: "Status" })));
    await user.click(screen.getByLabelText("Clear the status filter"));
    await waitFor(() => expect(seen.records().filter((url) => url === "/api/v1/adrs/1/conformance/records?page=1&pageSize=10")).toHaveLength(1));
    expect(seen.records()).toHaveLength(2);
  });

  test("the team filter offers only the teams of 1 to 200 characters, each once, and asks for the one picked", async () => {
    const seen = serve((url) =>
      isRecordsRequest(url)
        ? recordsAnswer([recordFixture()])
        : summaryAnswer({
            ...SUMMARY,
            byTeam: [
              { team: "payments", total: 5, byStatus: {} },
              { team: null, total: 1, byStatus: {} },
              { team: "", total: 1, byStatus: {} },
              { team: "payments", total: 1, byStatus: {} },
              { team: "L".repeat(201), total: 1, byStatus: {} },
              { team: "growth", total: 1, byStatus: {} },
            ],
          }),
    );
    const user = userEvent.setup();
    renderWithProviders(panel());
    await recordsTable();
    await user.click(screen.getByRole("combobox", { name: "Team" }));
    expect(screen.getAllByRole("option").map((option) => option.textContent)).toEqual(["payments", "growth"]);
    await user.click(screen.getByRole("option", { name: "growth" }));
    await waitFor(() => expect(seen.records()).toContain("/api/v1/adrs/1/conformance/records?page=1&pageSize=10&team=growth"));
  });

  test("the pager walks the pages, a filter change returns to page 1, and the filters and pager rest while a page is on its way", async () => {
    const second = deferred();
    const seen = serve((url) => {
      if (!isRecordsRequest(url)) return summaryAnswer();
      if (url.includes("page=2")) return second.promise as unknown as Response;
      return recordsAnswer([recordFixture({ entity: { id: 1, blueprint: "service", identifier: "first-page", title: null, team: null } })], { total: 25 });
    });
    const user = userEvent.setup();
    renderWithProviders(panel());
    await recordsTable();
    expect(screen.getByRole("button", { name: "3" })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Next page" }));
    await waitFor(() => expect(seen.records()).toHaveLength(2));
    // One call in flight: nothing can ask for another, and the old page stays (dimmed) until the new one is in.
    expectInert(screen.getByRole("combobox", { name: "Status" }));
    expectInert(screen.getByRole("combobox", { name: "Team" }));
    expectInert(screen.getByRole("button", { name: "Next page" }));
    expectInert(screen.getByRole("button", { name: "3" }));
    expect(screen.getByText("first-page")).toBeInTheDocument();
    second.release(recordsAnswer([recordFixture({ entity: { id: 11, blueprint: "service", identifier: "second-page", title: null, team: null } })], { page: 2, total: 25 }));
    expect(await screen.findByText("second-page")).toBeInTheDocument();
    await waitFor(() => expectLive(screen.getByRole("combobox", { name: "Status" })));
    expectLive(screen.getByRole("button", { name: "Next page" }));
    expect(seen.records()[1]).toBe("/api/v1/adrs/1/conformance/records?page=2&pageSize=10");
    await user.click(screen.getByRole("combobox", { name: "Status" }));
    await user.click(screen.getByRole("option", { name: "Unknown" }));
    await waitFor(() => expect(seen.records()).toContain("/api/v1/adrs/1/conformance/records?page=1&pageSize=10&status=UNKNOWN"));
  });

  test("an empty answer says so, and says it differently under a filter", async () => {
    serve((url) => (isRecordsRequest(url) ? recordsAnswer([]) : summaryAnswer()));
    const user = userEvent.setup();
    renderWithProviders(panel());
    expect(await screen.findByText("No assets are in this rule's scope.")).toBeInTheDocument();
    expect(screen.queryByRole("table", { name: "Assets in scope with their review" })).not.toBeInTheDocument();
    await user.click(screen.getByRole("combobox", { name: "Status" }));
    await user.click(screen.getByRole("option", { name: "Stale" }));
    expect(await screen.findByText("No assets match these filters.")).toBeInTheDocument();
  });

  test("a busy Toadie says so under the summary with a Retry that asks again; the summary stays", async () => {
    let busy = true;
    const seen = serve((url) => {
      if (!isRecordsRequest(url)) return summaryAnswer();
      return busy ? problemBody(429, "urn:hammurabi:problem:toadie-busy", "busy") : recordsAnswer([recordFixture()]);
    });
    const user = userEvent.setup();
    renderWithProviders(panel());
    expect(await screen.findByText("Toadie is busy, try again in a minute.")).toBeInTheDocument();
    expect(screen.getByRole("table", { name: "Assets by conformance status" })).toBeInTheDocument();
    // No automatic retry.
    await new Promise((resolve) => setTimeout(resolve, 80));
    expect(seen.records()).toHaveLength(1);
    busy = false;
    await user.click(screen.getByRole("button", { name: "Retry" }));
    await recordsTable();
    expect(screen.queryByText("Toadie is busy, try again in a minute.")).not.toBeInTheDocument();
    expect(seen.records()).toHaveLength(2);
  });

  test("an unavailable Toadie shows the server's own sentence and a Retry; any other failure has no Retry", async () => {
    serve((url) => (isRecordsRequest(url) ? problemBody(503, "urn:hammurabi:problem:toadie-unavailable", "The integration key was rejected; an administrator has to check it") : summaryAnswer()));
    const { unmount } = renderWithProviders(panel());
    expect(await screen.findByText("Toadie cannot be used right now.")).toBeInTheDocument();
    expect(screen.getByText("The integration key was rejected; an administrator has to check it")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Retry" })).toBeInTheDocument();
    unmount();
    serve((url) => (isRecordsRequest(url) ? jsonResponse(500, { type: "about:blank", title: "x", status: 500 }) : summaryAnswer()));
    renderWithProviders(panel());
    await waitFor(() => expect(screen.queryByRole("button", { name: "Retry" })).not.toBeInTheDocument());
    await screen.findByRole("alert");
    expect(screen.queryByRole("button", { name: "Retry" })).not.toBeInTheDocument();
  });

  test("a page whose answer cannot be drawn takes only the list down, not the summary", async () => {
    vi.spyOn(console, "error").mockImplementation(() => undefined);
    serve((url) => (isRecordsRequest(url) ? jsonResponse(200, { items: "nope", page: 1, pageSize: 10, total: 1 }) : summaryAnswer()));
    renderWithProviders(panel());
    expect(await screen.findByText("The list of assets could not be drawn.")).toBeInTheDocument();
    expect(screen.getByRole("table", { name: "Assets by conformance status" })).toBeInTheDocument();
  });

  test("a summary asked again is asked alone: the records wait for it and do not ask a second time within their ten seconds", async () => {
    const second = deferred();
    let summaryCalls = 0;
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const seen = serve((url) => {
      if (isRecordsRequest(url)) return recordsAnswer([recordFixture()]);
      summaryCalls += 1;
      return summaryCalls === 1 ? summaryAnswer() : second.promise;
    });
    renderWithProviders(panel(), { queryClient });
    await recordsTable();
    // What a transition or a saved enforcement does: the summary only is marked stale.
    void invalidateConformanceSummary(queryClient, 1);
    await waitFor(() => expect(seen.summaries()).toHaveLength(2));
    await new Promise((resolve) => setTimeout(resolve, 60));
    expect(seen.records()).toHaveLength(1);
    expectInert(screen.getByRole("combobox", { name: "Status" }));
    second.release(summaryAnswer());
    await waitFor(() => expectLive(screen.getByRole("combobox", { name: "Status" })));
    expect(seen.records()).toHaveLength(1);
    expect(screen.getByRole("table", { name: "Assets in scope with their review" })).toBeInTheDocument();
  });

  test("while a page is on its way the controls keep the keyboard: focus stays put, and neither a click nor a key changes anything", async () => {
    const second = deferred();
    const seen = serve((url) => {
      if (!isRecordsRequest(url)) return summaryAnswer();
      if (url.includes("page=2")) return second.promise as unknown as Response;
      return recordsAnswer([recordFixture()], { total: 25 });
    });
    const user = userEvent.setup();
    renderWithProviders(panel());
    await recordsTable();
    const next = screen.getByRole("button", { name: "Next page" });
    await user.click(next);
    await waitFor(() => expect(seen.records()).toHaveLength(2));
    expectInert(next);
    expect(next).toHaveFocus();
    await user.keyboard("{Enter}");
    await user.click(screen.getByRole("button", { name: "3" }));
    // The status filter takes focus by keyboard and does not open or change while waiting.
    const status = screen.getByRole("combobox", { name: "Status" });
    status.focus();
    expect(status).toHaveFocus();
    await user.keyboard("{ArrowDown}{Enter}");
    await user.click(status);
    expect(screen.queryByRole("option")).not.toBeInTheDocument();
    expect(status).toHaveFocus();
    expect(seen.records()).toHaveLength(2);
    second.release(recordsAnswer([recordFixture()], { page: 2, total: 25 }));
    await waitFor(() => expectLive(screen.getByRole("button", { name: "Next page" })));
    expect(seen.records()).toHaveLength(2);
  });

  test("a polite live region announces the result: how many assets and which page of how many", async () => {
    serve((url) => {
      if (!isRecordsRequest(url)) return summaryAnswer();
      if (url.includes("page=2")) return recordsAnswer([recordFixture()], { page: 2, total: 25 });
      return url.includes("status=STALE") ? recordsAnswer([recordFixture()], { total: 1 }) : recordsAnswer([recordFixture()], { total: 25 });
    });
    const user = userEvent.setup();
    renderWithProviders(panel());
    await recordsTable();
    const region = await screen.findByText("25 assets, page 1 of 3");
    expect(region).toHaveAttribute("aria-live", "polite");
    expect(region).toHaveAttribute("role", "status");
    await user.click(screen.getByRole("button", { name: "Next page" }));
    expect(await screen.findByText("25 assets, page 2 of 3")).toBeInTheDocument();
    await user.click(screen.getByRole("combobox", { name: "Status" }));
    await user.click(screen.getByRole("option", { name: "Stale" }));
    expect(await screen.findByText("1 asset, page 1 of 1")).toBeInTheDocument();
  });

  test("a page past the end moves to the last page and never says the rule's scope is empty", async () => {
    const last = deferred();
    const seen = serve((url) => {
      if (!isRecordsRequest(url)) return summaryAnswer();
      if (url.includes("page=3")) return recordsAnswer([], { page: 3, total: 15 });
      if (url.includes("page=2")) return last.promise as unknown as Response;
      return recordsAnswer([recordFixture()], { total: 25 });
    });
    const user = userEvent.setup();
    renderWithProviders(panel());
    await recordsTable();
    await user.click(screen.getByRole("button", { name: "3" }));
    await waitFor(() => expect(seen.records()).toContain("/api/v1/adrs/1/conformance/records?page=2&pageSize=10"));
    expect(screen.queryByText("No assets are in this rule's scope.")).not.toBeInTheDocument();
    expect(screen.queryByText("No assets match these filters.")).not.toBeInTheDocument();
    last.release(recordsAnswer([recordFixture({ entity: { id: 9, blueprint: "service", identifier: "the-last-page", title: null, team: null } })], { page: 2, total: 15 }));
    expect(await screen.findByText("the-last-page")).toBeInTheDocument();
    expect(await screen.findByText("15 assets, page 2 of 2")).toBeInTheDocument();
    expect(seen.records()).toHaveLength(3);
    expect(screen.queryByText("No assets are in this rule's scope.")).not.toBeInTheDocument();
  });

  test("a huge total (past the capped count text) still pages by its whole number and announces the cap", async () => {
    serve((url) => (isRecordsRequest(url) ? recordsAnswer([recordFixture()], { total: 2e12 }) : summaryAnswer()));
    renderWithProviders(panel());
    await recordsTable();
    expect(await screen.findByText("999999999 assets, page 1 of 200000000000")).toBeInTheDocument();
  });

  test("Retry does nothing while the summary is being asked again, so it is never a second call in flight", async () => {
    const second = deferred();
    let summaryCalls = 0;
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const seen = serve((url) => {
      if (isRecordsRequest(url)) return problemBody(429, "urn:hammurabi:problem:toadie-busy", "busy");
      summaryCalls += 1;
      return summaryCalls === 1 ? summaryAnswer() : second.promise;
    });
    const user = userEvent.setup();
    renderWithProviders(panel(), { queryClient });
    await screen.findByText("Toadie is busy, try again in a minute.");
    void invalidateConformanceSummary(queryClient, 1);
    await waitFor(() => expect(seen.summaries()).toHaveLength(2));
    const retry = screen.getByRole("button", { name: "Retry" });
    await user.click(retry);
    await user.click(retry);
    await new Promise((resolve) => setTimeout(resolve, 60));
    expect(seen.records()).toHaveLength(1);
    second.release(summaryAnswer());
    await waitFor(() => expect(seen.summaries()).toHaveLength(2));
  });

  test("the records' crash fallback has a Refresh that draws the list again", async () => {
    vi.spyOn(console, "error").mockImplementation(() => undefined);
    let bad = true;
    const seen = serve((url) => {
      if (!isRecordsRequest(url)) return summaryAnswer();
      return bad ? jsonResponse(200, { items: "nope", page: 1, pageSize: 10, total: 1 }) : recordsAnswer([recordFixture()]);
    });
    const user = userEvent.setup();
    renderWithProviders(panel());
    expect(await screen.findByText("The list of assets could not be drawn.")).toBeInTheDocument();
    bad = false;
    await user.click(screen.getByRole("button", { name: "Refresh" }));
    await recordsTable();
    expect(screen.queryByText("The list of assets could not be drawn.")).not.toBeInTheDocument();
    expect(seen.records()).toHaveLength(2);
    expect(screen.getByRole("table", { name: "Assets by conformance status" })).toBeInTheDocument();
  });
});
