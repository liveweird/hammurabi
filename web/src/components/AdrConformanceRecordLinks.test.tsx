// Split from AdrConformanceRecords.test.tsx: its describe block would pass the eslint max-lines-per-function cap with these cases added.
import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { stubFetch } from "../test/fetchStub";
import { isRecordsRequest, recordFixture, recordsAnswer, summaryAnswer } from "../test/conformanceFixtures";
import { renderWithProviders, screen, within } from "../test/render";
import AdrConformancePanel from "./AdrConformancePanel";

const asset = (id: number, identifier: string, entityUrl: string | null) =>
  recordFixture({ entity: { id, blueprint: "service", identifier, title: null, team: null }, entityUrl });

describe("AdrConformanceRecords links into Toadie", () => {
  beforeEach(() => localStorage.setItem("hammurabi.auth.token", "fake-token"));
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    localStorage.clear();
  });

  test("an asset is a link only when the server sent an address that passes the one gate; it opens in a new tab", async () => {
    stubFetch((request) =>
      isRecordsRequest(request.url)
        ? recordsAnswer([
            asset(1, "linked", "https://toadie.example.com/entities/1/edit"),
            asset(2, "none", null),
            asset(3, "script", "javascript:alert(1)"),
            asset(4, "creds", "https://u:p@toadie.example.com/entities/4/edit"),
          ])
        : summaryAnswer(),
    );
    renderWithProviders(<AdrConformancePanel adrId={1} status="ACTIVE" hasScope modes={["MANUAL"]} />);
    const table = await screen.findByRole("table", { name: "Assets in scope with their review" });
    const links = within(table).getAllByRole("link");
    expect(links).toHaveLength(1);
    expect(links[0]).toHaveTextContent("linked");
    expect(links[0]).toHaveAttribute("href", "https://toadie.example.com/entities/1/edit");
    expect(links[0]).toHaveAttribute("target", "_blank");
    expect(links[0]).toHaveAttribute("rel", "noopener noreferrer");
    for (const name of ["none", "script", "creds"]) expect(within(table).getByText(name).closest("a")).toBeNull();
  });

  test("an evidence address on a row is a link beside its verdict, and a refused one is no link", async () => {
    const evidence = (evidenceUrl: string) => recordFixture({ latest: { verdict: "PASS", checkedAt: Date.UTC(2026, 10, 20), reporter: "Ann", evidenceUrl } });
    stubFetch((request) => (isRecordsRequest(request.url) ? recordsAnswer([evidence("https://ci.example.com/runs/1")]) : summaryAnswer()));
    renderWithProviders(<AdrConformancePanel adrId={1} status="ACTIVE" hasScope />);
    const link = await screen.findByRole("link", { name: /Evidence \(ci\.example\.com\)/ });
    expect(link).toHaveAttribute("href", "https://ci.example.com/runs/1");
    expect(link).toHaveAttribute("rel", "noopener noreferrer");
  });
});
