import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { stubFetch, type StubRequest } from "../test/fetchStub";
import { automatedRecordFixture, isRecordsRequest, recordsAnswer, SUMMARY, summaryAnswer as answer } from "../test/conformanceFixtures";
import { jsonResponse } from "../test/http";
import { renderWithProviders, screen, waitFor, within } from "../test/render";
import { usePinnedBrowserTimeZone } from "../test/timeZone";
import AdrConformancePanel from "./AdrConformancePanel";

/** The records ride under the summary: an empty page answers them here, and the tests below count the SUMMARY calls only. */
const stubConformance = (handler: (request: StubRequest) => Response | null) =>
  stubFetch((request) => (isRecordsRequest(request.url) ? recordsAnswer([]) : handler(request)));
const summaryCalls = (stub: { requests: StubRequest[] }) => stub.requests.filter((request) => !isRecordsRequest(request.url));
const problemBody = (status: number, type: string, detail: string) => jsonResponse(status, { type, title: "x", status, detail });

describe("AdrConformancePanel", () => {
  usePinnedBrowserTimeZone("UTC");
  beforeEach(() => localStorage.setItem("hammurabi.auth.token", "fake-token"));
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    localStorage.clear();
  });

  test.each([
    ["only a manual mode", ["MANUAL"] as const, "Stale: the review is overdue"],
    ["only an automated mode", ["AUTOMATED"] as const, "Stale: the newest result is older than the freshness window"],
    ["both modes", ["AUTOMATED", "MANUAL"] as const, "Stale: an automated check's newest result is older than its freshness window, or a manual review is overdue"],
    ["no mode", [] as const, null],
  ])("the Stale legend for %s", async (_name, modes, sentence) => {
    stubConformance(() => answer());
    renderWithProviders(<AdrConformancePanel adrId={1} status="ACTIVE" hasScope modes={modes} />);
    await screen.findByRole("table", { name: "Assets by conformance status" });
    const legends = screen.queryAllByText(/^Stale: /).map((node) => node.textContent);
    expect(legends).toEqual(sentence === null ? [] : [sentence]);
  });

  test("the Not applicable legend shows only when the rule has assets in that status", async () => {
    stubConformance(() => answer());
    const { unmount } = renderWithProviders(<AdrConformancePanel adrId={1} status="ACTIVE" hasScope />);
    await screen.findByRole("table", { name: "Assets by conformance status" });
    expect(screen.queryByText(/^Not applicable: /)).not.toBeInTheDocument();
    unmount();
    stubConformance(() => answer({ ...SUMMARY, byStatus: { ...SUMMARY.byStatus, NOT_APPLICABLE: 2 } }));
    renderWithProviders(<AdrConformancePanel adrId={1} status="ACTIVE" hasScope />);
    const counts = await screen.findByRole("table", { name: "Assets by conformance status" });
    expect(within(counts).getByText("Not applicable").closest("tr")).toHaveTextContent("2");
    expect(screen.getByText("Not applicable: the automated check found that it does not apply to the asset")).toBeInTheDocument();
  });

  test("the legend defaults to none", async () => {
    stubConformance(() => answer());
    renderWithProviders(<AdrConformancePanel adrId={1} status="ACTIVE" hasScope />);
    await screen.findByRole("table", { name: "Assets by conformance status" });
    expect(screen.queryByText(/^Stale: /)).not.toBeInTheDocument();
  });

  test("Refresh is always there: with a summary, it asks for the summary again and the records follow", async () => {
    const stub = stubConformance(() => answer());
    const user = userEvent.setup();
    renderWithProviders(<AdrConformancePanel adrId={1} status="ACTIVE" hasScope />);
    await screen.findByRole("table", { name: "Assets by conformance status" });
    expect(screen.getAllByRole("button", { name: "Refresh" })).toHaveLength(1);
    await user.click(screen.getByRole("button", { name: "Refresh" }));
    await waitFor(() => expect(summaryCalls(stub)).toHaveLength(2));
    expect(await screen.findByRole("table", { name: "Assets by conformance status" })).toBeInTheDocument();
  });

  test("Refresh is there while the summary is loading and when it failed, and rests (still focusable) while a page of records is on its way", async () => {
    const stub = stubFetch((request) => {
      if (isRecordsRequest(request.url)) return new Promise(() => undefined) as never;
      return answer();
    });
    const user = userEvent.setup();
    renderWithProviders(<AdrConformancePanel adrId={1} status="ACTIVE" hasScope />);
    const refresh = screen.getByRole("button", { name: "Refresh" });
    await waitFor(() => expect(refresh).toHaveAttribute("aria-disabled", "true"));
    expect(refresh).not.toBeDisabled();
    await user.click(refresh);
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(summaryCalls(stub)).toHaveLength(1);
  });

  test("the summary's failure keeps Refresh beside Retry", async () => {
    stubConformance(() => jsonResponse(503, { type: "urn:hammurabi:problem:toadie-unavailable", title: "x", status: 503, detail: "down" }));
    renderWithProviders(<AdrConformancePanel adrId={1} status="ACTIVE" hasScope />);
    expect(await screen.findByRole("button", { name: "Retry" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Refresh" })).toBeInTheDocument();
  });

  test("fetches nothing and draws nothing for an ADR without a scope", async () => {
    const stub = stubConformance(() => answer());
    renderWithProviders(<AdrConformancePanel adrId={1} status="IN_REVIEW" hasScope={false} />);
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(summaryCalls(stub)).toHaveLength(0);
    expect(screen.queryByRole("heading", { name: "Conformance" })).not.toBeInTheDocument();
  });

  test("draws the counts of all seven statuses and the per-team breakdown, with the time of the last check", async () => {
    stubConformance(() => answer());
    renderWithProviders(<AdrConformancePanel adrId={1} status="IN_REVIEW" hasScope />);
    const counts = await screen.findByRole("table", { name: "Assets by conformance status" });
    const row = (name: string) => within(counts).getByText(name).closest("tr") as HTMLElement;
    expect(row("Non-compliant")).toHaveTextContent("9");
    expect(row("Compliant")).toHaveTextContent("112");
    expect(row("Adopting")).toHaveTextContent("0");
    expect(row("Not applicable")).toHaveTextContent("0");
    expect(within(counts).getAllByRole("row")).toHaveLength(8);
    expect(screen.getByText("Last checked 2026-11-29 09:15. Toadie holds revision 7 of this rule.")).toBeInTheDocument();
    const teams = screen.getByRole("table", { name: "Conformance by team" });
    expect(within(teams).getByText("payments")).toBeInTheDocument();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
  });

  test("the rule's page in Toadie is one link, only when the server sent an address that passes the gate", async () => {
    stubConformance(() => answer(SUMMARY, true, "https://toadie.example.com/ontology/conformance/ADR-0001"));
    const { unmount } = renderWithProviders(<AdrConformancePanel adrId={1} status="ACTIVE" hasScope />);
    const link = await screen.findByRole("link", { name: /Open this rule in Toadie/ });
    expect(link).toHaveAttribute("href", "https://toadie.example.com/ontology/conformance/ADR-0001");
    expect(link).toHaveAttribute("target", "_blank");
    expect(link).toHaveAttribute("rel", "noopener noreferrer");
    expect(screen.getAllByRole("link")).toHaveLength(1);
    unmount();
    for (const ruleUrl of [null, "", "javascript:alert(1)", "https://u@toadie.example.com/x", "https:foo"]) {
      stubConformance(() => answer(SUMMARY, true, ruleUrl));
      const view = renderWithProviders(<AdrConformancePanel adrId={1} status="ACTIVE" hasScope />);
      await screen.findByRole("table", { name: "Assets by conformance status" });
      expect(screen.queryByRole("link"), String(ruleUrl)).not.toBeInTheDocument();
      view.unmount();
    }
  });

  test("a rule not sent yet says so", async () => {
    stubConformance(() => answer(null, false));
    renderWithProviders(<AdrConformancePanel adrId={1} status="IN_REVIEW" hasScope />);
    expect(await screen.findByText(/Not sent to the conformance service yet/)).toBeInTheDocument();
    expect(screen.queryByRole("table")).not.toBeInTheDocument();
  });

  test("an unavailable Toadie shows the server's own sentence and Retry asks again; the key-rejected and rule-lost sentences read the same way", async () => {
    let calls = 0;
    const stub = stubConformance(() => {
      calls += 1;
      return calls === 1
        ? problemBody(503, "urn:hammurabi:problem:toadie-unavailable", "The conformance service no longer holds this rule; it will be sent again")
        : answer();
    });
    const user = userEvent.setup();
    renderWithProviders(<AdrConformancePanel adrId={1} status="IN_REVIEW" hasScope />);
    expect(await screen.findByText("Toadie cannot be used right now.")).toBeInTheDocument();
    expect(screen.getByText("The conformance service no longer holds this rule; it will be sent again")).toBeInTheDocument();
    // No automatic retry.
    await new Promise((resolve) => setTimeout(resolve, 100));
    expect(summaryCalls(stub)).toHaveLength(1);
    await user.click(screen.getByRole("button", { name: "Retry" }));
    expect(await screen.findByRole("table", { name: "Assets by conformance status" })).toBeInTheDocument();
    expect(summaryCalls(stub)).toHaveLength(2);
  });

  test("a busy Toadie has its own message and a Retry, a plain 429 does not claim to be Toadie's", async () => {
    stubConformance(() => problemBody(429, "urn:hammurabi:problem:toadie-busy", "busy"));
    const { unmount } = renderWithProviders(<AdrConformancePanel adrId={1} status="IN_REVIEW" hasScope />);
    expect(await screen.findByText("Toadie is busy, try again in a minute.")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Retry" })).toBeInTheDocument();
    unmount();
    stubConformance(() => jsonResponse(429, { type: "about:blank", title: "x", status: 429 }));
    renderWithProviders(<AdrConformancePanel adrId={1} status="IN_REVIEW" hasScope />);
    expect(await screen.findByText(/Too many requests/i)).toBeInTheDocument();
    expect(screen.queryByText(/Toadie is busy/)).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Retry" })).not.toBeInTheDocument();
  });

  test("a health problem and an unknown one are shown, the latter as a clamped token in text", async () => {
    stubConformance(() => answer({ ...SUMMARY, scopeHealth: "SCOPE_INVALID" }));
    const { unmount } = renderWithProviders(<AdrConformancePanel adrId={1} status="IN_REVIEW" hasScope />);
    expect(await screen.findByText("The scope query no longer validates; the previous membership is kept.")).toBeInTheDocument();
    unmount();
    stubConformance(() => answer({ ...SUMMARY, scopeHealth: `<b>${"Z".repeat(100)}</b>` }));
    renderWithProviders(<AdrConformancePanel adrId={1} status="IN_REVIEW" hasScope />);
    expect(await screen.findByText(`Reported problem: <b>${"Z".repeat(61)}…`)).toBeInTheDocument();
    expect(document.querySelector("b")).toBeNull();
  });

  test("open strings and absurd numbers: an unknown status is neutral, counts are clamped, names are text, waiver-like extras are never drawn", async () => {
    stubConformance(() =>
      answer({
        ...SUMMARY,
        total: -1,
        undetermined: 1e15,
        byStatus: { ...SUMMARY.byStatus, COMPLIANT: 1e12 },
        byTeam: [{ team: "<script>alert(1)</script>", total: 5, byStatus: { MYSTERY: 3, COMPLIANT: 2 }, waiver: { reason: "SECRET-WAIVER" } }],
        waiver: { reason: "SECRET-WAIVER" },
      }),
    );
    renderWithProviders(<AdrConformancePanel adrId={1} status="IN_REVIEW" hasScope />);
    const teams = await screen.findByRole("table", { name: "Conformance by team" });
    expect(within(teams).getByText("<script>alert(1)</script>")).toBeInTheDocument();
    expect(within(teams).getByText("Other statuses")).toBeInTheDocument();
    expect(screen.getAllByText("999999999+").length).toBeGreaterThanOrEqual(2);
    expect(document.querySelector("script")).toBeNull();
    expect(screen.queryByText(/SECRET-WAIVER/)).not.toBeInTheDocument();
  });

  test("its own error boundary keeps a surprise in Toadie's answer from taking the page down", async () => {
    vi.spyOn(console, "error").mockImplementation(() => undefined);
    // byTeam arrives as a string: the table cannot be drawn.
    stubConformance(() => answer({ ...SUMMARY, byTeam: "nope" }));
    renderWithProviders(
      <div>
        <p>the page</p>
        <AdrConformancePanel adrId={1} status="IN_REVIEW" hasScope />
      </div>,
    );
    expect(await screen.findByText("The conformance panel could not be drawn.")).toBeInTheDocument();
    expect(screen.getByText("the page")).toBeInTheDocument();
  });

  test("after a summary it could not draw, Refresh draws the next good one", async () => {
    vi.spyOn(console, "error").mockImplementation(() => undefined);
    let good = false;
    stubConformance(() => answer(good ? SUMMARY : { ...SUMMARY, byTeam: "nope" }));
    renderWithProviders(<AdrConformancePanel adrId={1} status="IN_REVIEW" hasScope />);
    expect(await screen.findByText("The conformance panel could not be drawn.")).toBeInTheDocument();
    good = true;
    await userEvent.click(screen.getByRole("button", { name: "Refresh" }));
    expect(await screen.findByRole("table", { name: "Assets by conformance status" })).toBeInTheDocument();
    expect(screen.queryByText("The conformance panel could not be drawn.")).not.toBeInTheDocument();
  });

  test("a summary stays fresh: no refetch when the window regains focus", async () => {
    const stub = stubConformance(() => answer());
    renderWithProviders(<AdrConformancePanel adrId={1} status="IN_REVIEW" hasScope />);
    await screen.findByRole("table", { name: "Assets by conformance status" });
    window.dispatchEvent(new Event("focus"));
    document.dispatchEvent(new Event("visibilitychange"));
    await waitFor(() => expect(summaryCalls(stub)).toHaveLength(1));
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(summaryCalls(stub)).toHaveLength(1);
  });

  test("a team's statuses are the known ones plus one Other sum, however many keys Toadie sends", async () => {
    stubConformance(() =>
      answer({
        ...SUMMARY,
        byTeam: [{ team: "payments", total: 100, byStatus: { COMPLIANT: 5, ...Object.fromEntries(Array.from({ length: 500 }, (_, i) => [`S${i}`, 1])) } }],
      }),
    );
    renderWithProviders(<AdrConformancePanel adrId={1} status="IN_REVIEW" hasScope />);
    const teams = await screen.findByRole("table", { name: "Conformance by team" });
    expect(within(teams).getAllByText("Other statuses")).toHaveLength(1);
    expect(within(teams).getByText("500")).toBeInTheDocument();
  });

  test("a time outside what a Date holds does not crash the panel: it reads as not checked", async () => {
    stubConformance(() => answer({ ...SUMMARY, lastReconciledAt: 9e18 }));
    renderWithProviders(<AdrConformancePanel adrId={1} status="IN_REVIEW" hasScope />);
    expect(await screen.findByText(/Not checked yet/)).toBeInTheDocument();
    expect(screen.queryByText("The conformance panel could not be drawn.")).not.toBeInTheDocument();
  });

  test("a rule not sent yet offers Refresh; for a decision in force it says the rule is being sent, and Refresh picks up the arrival", async () => {
    let arrived = false;
    const stub = stubConformance(() => (arrived ? answer() : answer(null, false)));
    const user = userEvent.setup();
    renderWithProviders(<AdrConformancePanel adrId={1} status="ACTIVE" hasScope />);
    expect(await screen.findByText(/Being sent to the conformance service/)).toBeInTheDocument();
    expect(screen.queryByText(/once this ADR is in force|is sent once/)).not.toBeInTheDocument();
    arrived = true;
    await user.click(screen.getByRole("button", { name: "Refresh" }));
    expect(await screen.findByRole("table", { name: "Assets by conformance status" })).toBeInTheDocument();
    expect(summaryCalls(stub)).toHaveLength(2);
  });

  test("before activation the same state says when the rule is sent", async () => {
    stubConformance(() => answer(null, false));
    renderWithProviders(<AdrConformancePanel adrId={1} status="IN_REVIEW" hasScope />);
    expect(await screen.findByText(/sent once this ADR is in force with a scope/)).toBeInTheDocument();
  });

  test("the review column of an automated rule: a fresh result, an out-of-date one and an errored check, each by its status", async () => {
    const entity = (id: number, identifier: string) => ({ id, blueprint: "service", identifier, title: null, team: "payments" });
    const checkedAt = Date.UTC(2026, 10, 20, 9, 15);
    stubFetch((request) =>
      isRecordsRequest(request.url)
        ? recordsAnswer([
            automatedRecordFixture({ entity: entity(1, "old"), status: "STALE", latest: { verdict: "PASS", checkedAt, reporter: "ci-archunit", evidenceUrl: null }, freshUntil: Date.UTC(2026, 10, 27, 9, 15) }),
            automatedRecordFixture({ entity: entity(2, "broken"), status: "UNKNOWN", latest: { verdict: "ERROR", checkedAt, reporter: "ci-archunit", evidenceUrl: null }, freshUntil: null }),
            automatedRecordFixture({ entity: entity(3, "fine"), status: "COMPLIANT", freshUntil: Date.UTC(2026, 11, 4, 9, 15) }),
          ])
        : answer(),
    );
    renderWithProviders(<AdrConformancePanel adrId={1} status="ACTIVE" hasScope modes={["AUTOMATED"]} />);
    const table = await screen.findByRole("table", { name: "Assets in scope with their review" });
    const rowOf = (text: string) => within(table).getByText(text).closest("tr") as HTMLElement;
    expect(rowOf("old")).toHaveTextContent("Passedby ci-archunit, 2026-11-20 09:15Result out of date since 2026-11-27 09:15");
    expect(rowOf("broken")).toHaveTextContent("Check errorby ci-archunit, 2026-11-20 09:15");
    expect(rowOf("broken")).not.toHaveTextContent(/Fresh until|out of date/);
    expect(rowOf("fine")).toHaveTextContent("Fresh until 2026-12-04 09:15");
  });
});
