import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { Route, Routes } from "react-router-dom";
import { adrFixture, eventFixture } from "../test/adrFixtures";
import { stubFetch } from "../test/fetchStub";
import { jsonResponse } from "../test/http";
import { renderWithProviders, screen, waitFor } from "../test/render";
import AdrDetails from "./AdrDetails";

// The visual editor (Lexical) is not what these tests are about: a plain textarea stands in.
vi.mock("../components/MarkdownRichEditor", () => import("../test/markdownRichEditorStub"));

const PEOPLE = [
  { userId: 5, name: "Dana Driver", role: "DRIVER" as const },
  { userId: 6, name: "Alex Approver", role: "APPROVER" as const },
];

describe("AdrDetails page: Applies to", () => {
  beforeEach(() => {
    localStorage.setItem("hammurabi.auth.token", "fake-token");
    localStorage.setItem("hammurabi.auth.userId", "6");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("an Approver in review sees the scope beside Activate and the link opens the Applies to tab; the history says what changed and why", async () => {
    const adr = adrFixture({
      participants: PEOPLE,
      status: "IN_REVIEW",
      allowedTransitions: ["ACTIVE", "SOLUTION_DRAFT"],
      context: "C",
      decision: "D",
      consequences: "Q",
      conformanceEnabled: true,
      scopeQuery: "FROM service",
      enforcement: { mode: "AUTOMATED", automated: { checkId: "tls", freshnessDays: 30 }, complyBy: null },
    });
    const events = [
      eventFixture({ id: 3, type: "SCOPE_AMENDED", params: { reason: "Blueprint renamed" } }),
      eventFixture({ id: 2, type: "ENFORCEMENT_CHANGED", params: { changed: "scopeQuery,mode", "mode.from": "MANUAL", "mode.to": "AUTOMATED" } }),
    ];
    stubFetch((r) => {
      if (r.url === "/api/v1/adrs/1") return jsonResponse(200, adr);
      if (r.url.startsWith("/api/v1/adrs/1/events")) return jsonResponse(200, { items: events, page: 1, pageSize: 10, total: 2 });
      if (r.url === "/api/v1/adrs/1/conformance") return jsonResponse(200, { key: "ADR-0001", pushed: false, summary: null });
      return null;
    });
    const user = userEvent.setup();
    renderWithProviders(
      <Routes>
        <Route path="/adrs/:id" element={<AdrDetails />} />
      </Routes>,
      { route: "/adrs/1" },
    );
    expect(await screen.findByText("Check what this ADR applies to")).toBeInTheDocument();
    expect(await screen.findByText("Reason: Blueprint renamed")).toBeInTheDocument();
    expect(screen.getByText("Check: Manual check → Automated check")).toBeInTheDocument();
    expect(screen.getByText("Scope query changed")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Open Applies to" }));
    expect(screen.getByRole("tab", { name: "Applies to", selected: true })).toBeInTheDocument();
    expect(await screen.findByText(/Not sent to the conformance service yet/)).toBeInTheDocument();
  });

  test("the #applies-to fragment opens the Applies to tab and focuses its heading", async () => {
    const originalScrollIntoView = HTMLElement.prototype.scrollIntoView;
    const scrollIntoView = vi.fn();
    HTMLElement.prototype.scrollIntoView = scrollIntoView;
    try {
      const adr = adrFixture({ participants: PEOPLE, status: "ACTIVE", conformanceEnabled: true, scopeQuery: "FROM service" });
      stubFetch((r) => {
        if (r.url === "/api/v1/adrs/1") return jsonResponse(200, adr);
        if (r.url.startsWith("/api/v1/adrs/1/events")) return jsonResponse(200, { items: [], page: 1, pageSize: 10, total: 0 });
        if (r.url === "/api/v1/adrs/1/conformance") return jsonResponse(200, { key: "ADR-0001", pushed: false, summary: null });
        return null;
      });
      renderWithProviders(
        <Routes>
          <Route path="/adrs/:id" element={<AdrDetails />} />
        </Routes>,
        { route: "/adrs/1#applies-to" },
      );
      const heading = await screen.findByRole("heading", { name: "Applies to" });
      await waitFor(() => expect(heading).toHaveFocus());
      expect(scrollIntoView).toHaveBeenCalledTimes(1);
      expect(screen.getByRole("tab", { name: "Applies to", selected: true })).toBeInTheDocument();
    } finally {
      if (originalScrollIntoView) HTMLElement.prototype.scrollIntoView = originalScrollIntoView;
      else Reflect.deleteProperty(HTMLElement.prototype, "scrollIntoView");
    }
  });

  test("the #applies-to fragment on an ADR with no Applies to tab shows the document", async () => {
    const adr = adrFixture({ participants: PEOPLE, conformanceEnabled: false, scopeQuery: null });
    stubFetch((r) => {
      if (r.url === "/api/v1/adrs/1") return jsonResponse(200, adr);
      if (r.url.startsWith("/api/v1/adrs/1/events")) return jsonResponse(200, { items: [], page: 1, pageSize: 10, total: 0 });
      return null;
    });
    renderWithProviders(
      <Routes>
        <Route path="/adrs/:id" element={<AdrDetails />} />
      </Routes>,
      { route: "/adrs/1#applies-to" },
    );
    expect(await screen.findByRole("tab", { name: "Document", selected: true })).toBeInTheDocument();
    expect(screen.queryByRole("tab", { name: "Applies to" })).not.toBeInTheDocument();
  });

});
