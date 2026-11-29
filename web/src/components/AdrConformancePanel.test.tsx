import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { stubFetch } from "../test/fetchStub";
import { jsonResponse } from "../test/http";
import { renderWithProviders, screen, waitFor, within } from "../test/render";
import { usePinnedBrowserTimeZone } from "../test/timeZone";
import AdrConformancePanel from "./AdrConformancePanel";

const SUMMARY = {
  revision: 7,
  scopeHealth: null,
  lastReconciledAt: Date.UTC(2026, 10, 29, 9, 15),
  total: 140,
  byStatus: { COMPLIANT: 112, NON_COMPLIANT: 9, ADOPTING: 0, EXEMPT: 3, UNKNOWN: 10, STALE: 6 },
  byTeam: [{ team: "payments", total: 12, byStatus: { COMPLIANT: 10, NON_COMPLIANT: 2 } }],
  undetermined: 9,
};
const answer = (summary: unknown = SUMMARY, pushed = true) => jsonResponse(200, { key: "ADR-0001", pushed, summary: pushed ? summary : null });
const problemBody = (status: number, type: string, detail: string) => jsonResponse(status, { type, title: "x", status, detail });

describe("AdrConformancePanel", () => {
  usePinnedBrowserTimeZone("UTC");
  beforeEach(() => localStorage.setItem("hammurabi.auth.token", "fake-token"));
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    localStorage.clear();
  });

  test("fetches nothing and draws nothing for an ADR without a scope", async () => {
    const stub = stubFetch(() => answer());
    renderWithProviders(<AdrConformancePanel adrId={1} status="IN_REVIEW" hasScope={false} />);
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(stub.requests).toHaveLength(0);
    expect(screen.queryByRole("heading", { name: "Conformance" })).not.toBeInTheDocument();
  });

  test("draws the counts of all six statuses and the per-team breakdown, with the time of the last check", async () => {
    stubFetch(() => answer());
    renderWithProviders(<AdrConformancePanel adrId={1} status="IN_REVIEW" hasScope />);
    const counts = await screen.findByRole("table", { name: "Assets by conformance status" });
    const row = (name: string) => within(counts).getByText(name).closest("tr") as HTMLElement;
    expect(row("Non-compliant")).toHaveTextContent("9");
    expect(row("Compliant")).toHaveTextContent("112");
    expect(row("Adopting")).toHaveTextContent("0");
    expect(within(counts).getAllByRole("row")).toHaveLength(7);
    expect(screen.getByText("Last checked 2026-11-29 09:15 Toadie holds revision 7 of this rule.")).toBeInTheDocument();
    const teams = screen.getByRole("table", { name: "Conformance by team" });
    expect(within(teams).getByText("payments")).toBeInTheDocument();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
  });

  test("a rule not sent yet says so", async () => {
    stubFetch(() => answer(null, false));
    renderWithProviders(<AdrConformancePanel adrId={1} status="IN_REVIEW" hasScope />);
    expect(await screen.findByText(/Not sent to the conformance service yet/)).toBeInTheDocument();
    expect(screen.queryByRole("table")).not.toBeInTheDocument();
  });

  test("an unavailable Toadie shows the server's own sentence and Retry asks again; the key-rejected and rule-lost sentences read the same way", async () => {
    let calls = 0;
    const stub = stubFetch(() => {
      calls += 1;
      return calls === 1
        ? problemBody(503, "urn:hammurabi:problem:toadie-unavailable", "The conformance service no longer holds this rule; it will be sent again")
        : answer();
    });
    const user = userEvent.setup();
    renderWithProviders(<AdrConformancePanel adrId={1} status="IN_REVIEW" hasScope />);
    expect(await screen.findByText("Toadie is not answering right now.")).toBeInTheDocument();
    expect(screen.getByText("The conformance service no longer holds this rule; it will be sent again")).toBeInTheDocument();
    // No automatic retry.
    await new Promise((resolve) => setTimeout(resolve, 100));
    expect(stub.requests).toHaveLength(1);
    await user.click(screen.getByRole("button", { name: "Retry" }));
    expect(await screen.findByRole("table", { name: "Assets by conformance status" })).toBeInTheDocument();
    expect(stub.requests).toHaveLength(2);
  });

  test("a busy Toadie has its own message and a Retry, a plain 429 does not claim to be Toadie's", async () => {
    stubFetch(() => problemBody(429, "urn:hammurabi:problem:toadie-busy", "busy"));
    const { unmount } = renderWithProviders(<AdrConformancePanel adrId={1} status="IN_REVIEW" hasScope />);
    expect(await screen.findByText("Toadie is busy, try again in a minute.")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Retry" })).toBeInTheDocument();
    unmount();
    stubFetch(() => jsonResponse(429, { type: "about:blank", title: "x", status: 429 }));
    renderWithProviders(<AdrConformancePanel adrId={1} status="IN_REVIEW" hasScope />);
    expect(await screen.findByText(/Too many requests/i)).toBeInTheDocument();
    expect(screen.queryByText(/Toadie is busy/)).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Retry" })).not.toBeInTheDocument();
  });

  test("a health problem and an unknown one are shown, the latter as a clamped token in text", async () => {
    stubFetch(() => answer({ ...SUMMARY, scopeHealth: "SCOPE_INVALID" }));
    const { unmount } = renderWithProviders(<AdrConformancePanel adrId={1} status="IN_REVIEW" hasScope />);
    expect(await screen.findByText("The scope query no longer validates; the previous membership is kept.")).toBeInTheDocument();
    unmount();
    stubFetch(() => answer({ ...SUMMARY, scopeHealth: `<b>${"Z".repeat(100)}</b>` }));
    renderWithProviders(<AdrConformancePanel adrId={1} status="IN_REVIEW" hasScope />);
    expect(await screen.findByText(`Reported problem: <b>${"Z".repeat(61)}…`)).toBeInTheDocument();
    expect(document.querySelector("b")).toBeNull();
  });

  test("open strings and absurd numbers: an unknown status is neutral, counts are clamped, names are text, waiver-like extras are never drawn", async () => {
    stubFetch(() =>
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
    stubFetch(() => answer({ ...SUMMARY, byTeam: "nope" }));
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
    stubFetch(() => answer(good ? SUMMARY : { ...SUMMARY, byTeam: "nope" }));
    renderWithProviders(<AdrConformancePanel adrId={1} status="IN_REVIEW" hasScope />);
    expect(await screen.findByText("The conformance panel could not be drawn.")).toBeInTheDocument();
    good = true;
    await userEvent.click(screen.getByRole("button", { name: "Refresh" }));
    expect(await screen.findByRole("table", { name: "Assets by conformance status" })).toBeInTheDocument();
    expect(screen.queryByText("The conformance panel could not be drawn.")).not.toBeInTheDocument();
  });

  test("a summary stays fresh: no refetch when the window regains focus", async () => {
    const stub = stubFetch(() => answer());
    renderWithProviders(<AdrConformancePanel adrId={1} status="IN_REVIEW" hasScope />);
    await screen.findByRole("table", { name: "Assets by conformance status" });
    window.dispatchEvent(new Event("focus"));
    document.dispatchEvent(new Event("visibilitychange"));
    await waitFor(() => expect(stub.requests).toHaveLength(1));
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(stub.requests).toHaveLength(1);
  });

  test("a team's statuses are the known ones plus one Other sum, however many keys Toadie sends", async () => {
    stubFetch(() =>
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
    stubFetch(() => answer({ ...SUMMARY, lastReconciledAt: 9e18 }));
    renderWithProviders(<AdrConformancePanel adrId={1} status="IN_REVIEW" hasScope />);
    expect(await screen.findByText(/Not checked yet/)).toBeInTheDocument();
    expect(screen.queryByText("The conformance panel could not be drawn.")).not.toBeInTheDocument();
  });

  test("a rule not sent yet offers Refresh; for a decision in force it says the rule is being sent, and Refresh picks up the arrival", async () => {
    let arrived = false;
    const stub = stubFetch(() => (arrived ? answer() : answer(null, false)));
    const user = userEvent.setup();
    renderWithProviders(<AdrConformancePanel adrId={1} status="ACTIVE" hasScope />);
    expect(await screen.findByText(/Being sent to the conformance service/)).toBeInTheDocument();
    expect(screen.queryByText(/once this ADR is in force|is sent once/)).not.toBeInTheDocument();
    arrived = true;
    await user.click(screen.getByRole("button", { name: "Refresh" }));
    expect(await screen.findByRole("table", { name: "Assets by conformance status" })).toBeInTheDocument();
    expect(stub.requests).toHaveLength(2);
  });

  test("before activation the same state says when the rule is sent", async () => {
    stubFetch(() => answer(null, false));
    renderWithProviders(<AdrConformancePanel adrId={1} status="IN_REVIEW" hasScope />);
    expect(await screen.findByText(/sent once this ADR is in force with a scope/)).toBeInTheDocument();
  });
});
