import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { useState } from "react";
import userEvent from "@testing-library/user-event";
import { stubFetch } from "../test/fetchStub";
import { jsonResponse } from "../test/http";
import { act, renderWithProviders, screen, waitFor, within } from "../test/render";
import { usePinnedBrowserTimeZone } from "../test/timeZone";
import AdrScopePreview from "./AdrScopePreview";

const PREVIEW = {
  diagnostics: [],
  total: 150,
  byBlueprint: [{ blueprint: "service", count: 140 }],
  byTeam: [
    { team: "payments", count: 12 },
    { team: null, count: 3 },
  ],
  undetermined: 9,
  sample: [{ id: 311, blueprint: "service", identifier: "payments-api", title: "Payments API", team: "payments" }],
  evaluatedAt: Date.UTC(2026, 10, 29, 12, 0),
};

const problemBody = (status: number, type: string, detail = "d") => jsonResponse(status, { type, title: "x", status, detail });

describe("AdrScopePreview", () => {
  usePinnedBrowserTimeZone("UTC");
  beforeEach(() => {
    localStorage.setItem("hammurabi.auth.token", "fake-token");
    vi.useFakeTimers({ shouldAdvanceTime: true });
  });
  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("asks nothing for an empty or blank query", async () => {
    const stub = stubFetch(() => jsonResponse(200, PREVIEW));
    renderWithProviders(<AdrScopePreview query="   " baseline="" />);
    expect(screen.getByText("Type a scope query to see what it matches.")).toBeInTheDocument();
    await act(() => vi.advanceTimersByTimeAsync(5000));
    expect(stub.requests).toHaveLength(0);
  });

  test("waits for typing to stop: one call per settled query, after the debounce, and none for the one it superseded", async () => {
    const stub = stubFetch(() => jsonResponse(200, PREVIEW));
    const { rerender } = renderWithProviders(<AdrScopePreview query="FROM a" baseline="" />);
    await waitFor(() => expect(stub.count("POST", "/api/v1/adrs/scope/preview")).toBe(1));
    rerender(<AdrScopePreview query="FROM ab" baseline="" />);
    await act(() => vi.advanceTimersByTimeAsync(400));
    rerender(<AdrScopePreview query="FROM abc" baseline="" />);
    await act(() => vi.advanceTimersByTimeAsync(600));
    // 1000 ms since the first change, but only 600 since the last: still nothing.
    expect(stub.count("POST", "/api/v1/adrs/scope/preview")).toBe(1);
    await act(() => vi.advanceTimersByTimeAsync(150));
    await waitFor(() => expect(stub.count("POST", "/api/v1/adrs/scope/preview")).toBe(2));
    expect(stub.requests.map((r) => (r.body as { query: string }).query)).toEqual(["FROM a", "FROM abc"]);
  });

  test("a query over the server's limit is not sent", async () => {
    const stub = stubFetch(() => jsonResponse(200, PREVIEW));
    renderWithProviders(<AdrScopePreview query={"x".repeat(2001)} baseline="" />);
    expect(screen.getByText("The preview is skipped: the query is over the 2,000-character limit.")).toBeInTheDocument();
    await act(() => vi.advanceTimersByTimeAsync(2000));
    expect(stub.requests).toHaveLength(0);
  });

  test("shows the totals, both breakdowns and the sample as text", async () => {
    stubFetch(() => jsonResponse(200, PREVIEW));
    renderWithProviders(<AdrScopePreview query="FROM service" baseline="" />);
    expect(await screen.findByText("150")).toBeInTheDocument();
    expect(screen.getByText("9")).toBeInTheDocument();
    expect(screen.getByText("Evaluated 2026-11-29 12:00")).toBeInTheDocument();
    const byTeam = screen.getByRole("table", { name: "By team" });
    expect(within(byTeam).getByText("payments")).toBeInTheDocument();
    expect(within(byTeam).getByText("No team")).toBeInTheDocument();
    expect(within(screen.getByRole("table", { name: "By blueprint" })).getByText("service")).toBeInTheDocument();
    const sample = screen.getByRole("table", { name: "Sample of the matches" });
    expect(within(sample).getByText("payments-api")).toBeInTheDocument();
    expect(within(sample).getByText("Payments API")).toBeInTheDocument();
  });

  test("diagnostics replace the counts: a known code in words, an unknown one as its clamped token, the position, the message and the suggestion", async () => {
    stubFetch(() =>
      jsonResponse(200, {
        ...PREVIEW,
        total: 0,
        byBlueprint: [],
        byTeam: [],
        sample: [],
        diagnostics: [
          { code: "UNKNOWN_BLUEPRINT", message: "No blueprint <b>servce</b>", line: 1, column: 8, suggestion: "Did you mean service?" },
          { code: `FUTURE_${"X".repeat(100)}`, message: "m".repeat(2000) },
          { code: "SYNTAX_ERROR", line: -3, column: 1.5 },
        ],
      }),
    );
    renderWithProviders(<AdrScopePreview query="FROM servce" baseline="" />);
    expect(await screen.findByText("Unknown blueprint")).toBeInTheDocument();
    expect(screen.getByText("line 1, column 8")).toBeInTheDocument();
    // Toadie's markup is TEXT: the tags are visible characters, not elements.
    expect(screen.getByText("No blueprint <b>servce</b>")).toBeInTheDocument();
    expect(document.querySelector("b")).toBeNull();
    expect(screen.getByText("Suggestion: Did you mean service?")).toBeInTheDocument();
    expect(screen.getByText(`FUTURE_${"X".repeat(57)}…`)).toBeInTheDocument();
    expect(screen.getByText(`${"m".repeat(500)}…`)).toBeInTheDocument();
    expect(screen.getByText("Syntax error")).toBeInTheDocument();
    // An absurd position is not printed.
    expect(screen.getAllByText(/^line \d+, column \d+$/)).toHaveLength(1);
    expect(screen.queryByRole("table", { name: "By team" })).not.toBeInTheDocument();
  });

  test("clamps what it draws: counts, row numbers and long names", async () => {
    stubFetch(() =>
      jsonResponse(200, {
        ...PREVIEW,
        total: 1e15,
        undetermined: -5,
        byBlueprint: Array.from({ length: 150 }, (_, i) => ({ blueprint: `bp${i}`, count: 1 })),
        byTeam: [{ team: "t".repeat(300), count: 1 }],
        sample: [{ id: 1, blueprint: "service", identifier: "i".repeat(300), title: "<img src=x onerror=alert(1)>", team: null }],
      }),
    );
    renderWithProviders(<AdrScopePreview query="FROM service" baseline="" />);
    expect(await screen.findByText("999999999+")).toBeInTheDocument();
    expect(screen.getByText("0")).toBeInTheDocument();
    expect(within(screen.getByRole("table", { name: "By blueprint" })).getAllByRole("row")).toHaveLength(101);
    expect(screen.getByText(`${"t".repeat(100)}…`)).toBeInTheDocument();
    expect(screen.getByText(`${"i".repeat(100)}…`)).toBeInTheDocument();
    expect(screen.getByText("<img src=x onerror=alert(1)>")).toBeInTheDocument();
    expect(document.querySelector("img")).toBeNull();
  });

  test("Toadie being busy and being down are told apart, never retried and the server's reason is shown", async () => {
    const stub = stubFetch(() => problemBody(503, "urn:hammurabi:problem:toadie-unavailable", "The conformance service rejected this deployment's integration key"));
    const { unmount } = renderWithProviders(<AdrScopePreview query="FROM a" baseline="" />);
    expect(await screen.findByText("Toadie cannot be used right now.")).toBeInTheDocument();
    expect(screen.getByText("The conformance service rejected this deployment's integration key")).toBeInTheDocument();
    await act(() => vi.advanceTimersByTimeAsync(10_000));
    expect(stub.requests).toHaveLength(1);
    unmount();
    stubFetch(() => problemBody(429, "urn:hammurabi:problem:toadie-busy"));
    renderWithProviders(<AdrScopePreview query="FROM b" baseline="" />);
    expect(await screen.findByText("Toadie is busy, try again in a minute.")).toBeInTheDocument();
  });

  test("does not ask for the stored scope when the form opens: a hint and a Check scope button, which asks on demand", async () => {
    const stub = stubFetch(() => jsonResponse(200, PREVIEW));
    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
    renderWithProviders(<AdrScopePreview query="FROM service" baseline="FROM service" />);
    await act(() => vi.advanceTimersByTimeAsync(3000));
    expect(stub.requests).toHaveLength(0);
    expect(screen.getByText(/The preview asks Toadie/)).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Check scope" }));
    await waitFor(() => expect(stub.count("POST", "/api/v1/adrs/scope/preview")).toBe(1));
    expect(await screen.findByText("150")).toBeInTheDocument();
  });

  test("previews after the first edit (after the debounce) and keeps following, also back to the stored text", async () => {
    // The 699/+5 pair pins the 700 ms boundary, a 1 ms margin. `shouldAdvanceTime` (the suite's default, for `waitFor`/userEvent) lets
    // the real clock push the fake one on in 20 ms ticks, which on a loaded machine crosses that margin on its own and fires the debounce
    // early. A fully manual clock makes the boundary exact; with it `waitFor` would never poll, so every wait below advances the clock.
    vi.useRealTimers();
    vi.useFakeTimers();
    const stub = stubFetch(() => jsonResponse(200, PREVIEW));
    const { rerender } = renderWithProviders(<AdrScopePreview query="FROM s" baseline="FROM s" />);
    rerender(<AdrScopePreview query="FROM s2" baseline="FROM s" />);
    await act(() => vi.advanceTimersByTimeAsync(699));
    expect(stub.requests).toHaveLength(0);
    await act(() => vi.advanceTimersByTimeAsync(5));
    await act(() => vi.advanceTimersByTimeAsync(50));
    expect(stub.count("POST", "/api/v1/adrs/scope/preview")).toBe(1);
    rerender(<AdrScopePreview query="FROM s" baseline="FROM s" />);
    await act(() => vi.advanceTimersByTimeAsync(800));
    expect(stub.count("POST", "/api/v1/adrs/scope/preview")).toBe(2);
  });

  test("a failed preview has a Retry that asks again", async () => {
    let calls = 0;
    const stub = stubFetch(() => {
      calls += 1;
      return calls === 1 ? problemBody(503, "urn:hammurabi:problem:toadie-unavailable") : jsonResponse(200, PREVIEW);
    });
    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
    renderWithProviders(<AdrScopePreview query="FROM a" baseline="" />);
    await screen.findByText("Toadie cannot be used right now.");
    await user.click(screen.getByRole("button", { name: "Retry" }));
    expect(await screen.findByText("150")).toBeInTheDocument();
    expect(stub.requests).toHaveLength(2);
  });

  test("a time outside what a Date holds does not crash it, and a surprise in the answer stays inside the preview's own boundary", async () => {
    vi.spyOn(console, "error").mockImplementation(() => undefined);
    stubFetch(() => jsonResponse(200, { ...PREVIEW, evaluatedAt: 9e18 }));
    const { unmount } = renderWithProviders(<AdrScopePreview query="FROM a" baseline="" />);
    expect(await screen.findByText("150")).toBeInTheDocument();
    expect(screen.queryByText(/^Evaluated/)).not.toBeInTheDocument();
    unmount();
    stubFetch(() => jsonResponse(200, { ...PREVIEW, byTeam: 5 }));
    renderWithProviders(
      <div>
        <p>the page</p>
        <AdrScopePreview query="FROM b" baseline="" />
      </div>,
    );
    expect(await screen.findByText("The preview could not be drawn.")).toBeInTheDocument();
    expect(screen.getByText("the page")).toBeInTheDocument();
  });

  test("after an answer it could not draw, the next query's preview is drawn again", async () => {
    vi.spyOn(console, "error").mockImplementation(() => undefined);
    stubFetch((request) =>
      jsonResponse(200, (request.body as { query: string }).query === "FROM b" ? { ...PREVIEW, byTeam: 5 } : PREVIEW),
    );
    function Harness() {
      const [query, setQuery] = useState("FROM b");
      return (
        <>
          <button onClick={() => setQuery("FROM c")}>next</button>
          <AdrScopePreview query={query} baseline="" />
        </>
      );
    }
    renderWithProviders(<Harness />);
    expect(await screen.findByText("The preview could not be drawn.")).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "next" }));
    expect(await screen.findByText("150", {}, { timeout: 3000 })).toBeInTheDocument();
    expect(screen.queryByText("The preview could not be drawn.")).not.toBeInTheDocument();
  });

  test("without a pick action the sample has no Add override column", async () => {
    stubFetch(() => jsonResponse(200, PREVIEW));
    renderWithProviders(<AdrScopePreview query="FROM service" baseline="" />);
    await screen.findByText("150");
    expect(screen.queryByRole("button", { name: /Add override/ })).not.toBeInTheDocument();
    expect(screen.queryByRole("columnheader", { name: "Override" })).not.toBeInTheDocument();
  });

  test("with a pick action each sample row offers Add override, named by its own words, the row's identifier and its blueprint, handing over the names as Toadie sent them", async () => {
    const long = "i".repeat(300);
    stubFetch(() =>
      jsonResponse(200, {
        ...PREVIEW,
        sample: [
          { id: 311, blueprint: "service", identifier: "payments-api", title: "Payments API", team: "payments" },
          { id: 312, blueprint: "service", identifier: long, title: null, team: null },
        ],
      }),
    );
    const pick = vi.fn();
    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
    renderWithProviders(<AdrScopePreview query="FROM service" baseline="" onPickSample={pick} />);
    await screen.findByText("150");
    expect(screen.getByRole("columnheader", { name: "Override" })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Add override payments-api service" }));
    expect(pick).toHaveBeenLastCalledWith({ blueprint: "service", identifier: "payments-api" });
    // The cell shows the clamped text; the pick carries the whole name for the grammar to judge.
    const buttons = screen.getAllByRole("button", { name: /^Add override/ });
    expect(buttons).toHaveLength(2);
    await user.click(buttons[1] as HTMLElement);
    expect(pick).toHaveBeenLastCalledWith({ blueprint: "service", identifier: long });
  });

  test("two sample rows with the same identifier and different blueprints get different Add override names", async () => {
    stubFetch(() =>
      jsonResponse(200, {
        ...PREVIEW,
        sample: [
          { id: 1, blueprint: "service", identifier: "api", title: null, team: null },
          { id: 2, blueprint: "library", identifier: "api", title: null, team: null },
        ],
      }),
    );
    const pick = vi.fn();
    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
    renderWithProviders(<AdrScopePreview query="FROM service" baseline="" onPickSample={pick} />);
    await screen.findByText("150");
    await user.click(screen.getByRole("button", { name: "Add override api library" }));
    expect(pick).toHaveBeenLastCalledWith({ blueprint: "library", identifier: "api" });
    await user.click(screen.getByRole("button", { name: "Add override api service" }));
    expect(pick).toHaveBeenLastCalledWith({ blueprint: "service", identifier: "api" });
  });

  test("only a short status is announced to screen readers, not the whole preview", async () => {
    stubFetch(() => jsonResponse(200, PREVIEW));
    renderWithProviders(<AdrScopePreview query="FROM a" baseline="" />);
    await screen.findByText("150");
    const live = screen.getByRole("status");
    expect(live).toHaveTextContent("150 matching assets, 9 could not be judged.");
    expect(document.querySelectorAll("[aria-live]")).toHaveLength(1);
  });
});
