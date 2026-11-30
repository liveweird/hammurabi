import { useState } from "react";
import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import type { AdrResponse } from "../api/adrs";
import { adrFixture, discussionPageFixture, entryFixture } from "../test/adrFixtures";
import { headingOutline } from "../test/headings";
import { stubFetch } from "../test/fetchStub";
import { jsonResponse } from "../test/http";
import { renderWithProviders, screen, waitFor } from "../test/render";
import AdrMainPane, { type AdrTab } from "./AdrMainPane";

// The visual editor (Lexical) is not what these tests are about: a plain textarea stands in (MarkdownRichEditor.test.tsx runs the real one).
vi.mock("./MarkdownRichEditor", () => import("../test/markdownRichEditorStub"));

/** The page's side of the contract: it owns the active tab. */
function Harness({ adr, initial = "document" }: { adr: AdrResponse; initial?: AdrTab }) {
  const [tab, setTab] = useState<AdrTab>(initial);
  return (
    <AdrMainPane adr={adr} tab={tab} onTabChange={setTab}>
      <label>
        Draft
        <input aria-label="document draft" />
      </label>
    </AdrMainPane>
  );
}

describe("AdrMainPane", () => {
  beforeEach(() => localStorage.setItem("hammurabi.auth.token", "fake-token"));
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("opens on the document and fetches no discussion until a tab asks for it", () => {
    const stub = stubFetch(() => jsonResponse(200, discussionPageFixture([])));
    renderWithProviders(<Harness adr={adrFixture()} />);
    expect(screen.getByRole("textbox", { name: "document draft" })).toBeInTheDocument();
    expect(screen.getByRole("tab", { name: "Document", selected: true })).toBeInTheDocument();
    expect(stub.requests).toHaveLength(0);
  });

  test("the tabs carry the unanswered questions and the open issues, and open their sections", async () => {
    stubFetch((r) =>
      jsonResponse(200, discussionPageFixture(r.url.includes("kind=ISSUE") ? [entryFixture({ id: 21, kind: "ISSUE", body: "It leaks" })] : [entryFixture()])),
    );
    const user = userEvent.setup();
    renderWithProviders(<Harness adr={adrFixture({ status: "ACTIVE", unansweredQuestionCount: 2, openIssueCount: 3, canComment: false, canRaiseIssue: true })} />);
    await user.click(screen.getByRole("tab", { name: "Discussion unanswered: 2" }));
    expect(await screen.findByText("Why not MySQL?")).toBeInTheDocument();
    // Only the open tab's headings are in the outline: the others are hidden, not gone.
    expect(headingOutline()).toEqual([[3, "Comments and questions"]]);
    await user.click(screen.getByRole("tab", { name: "Issues open: 3" }));
    expect(await screen.findByText("It leaks")).toBeInTheDocument();
    expect(headingOutline()).toEqual([[3, "Issues and escalations"]]);
  });

  test("a tab switch costs nothing: the document draft and the composer draft are still there when you come back", async () => {
    const stub = stubFetch(() => jsonResponse(200, discussionPageFixture([])));
    const user = userEvent.setup();
    renderWithProviders(<Harness adr={adrFixture()} />);
    await user.type(screen.getByRole("textbox", { name: "document draft" }), "half-written context");
    await user.click(screen.getByRole("tab", { name: "Discussion" }));
    await user.type(await screen.findByRole("textbox", { name: /Your comment or question/ }), "a question I have not sent");
    await user.click(screen.getByRole("tab", { name: "Document" }));
    expect(screen.getByRole("textbox", { name: "document draft" })).toHaveValue("half-written context");
    await user.click(screen.getByRole("tab", { name: "Discussion" }));
    expect(await screen.findByRole("textbox", { name: /Your comment or question/ })).toHaveValue("a question I have not sent");
    // Coming back does not refetch the section either: it was never unmounted.
    expect(stub.count("GET", "/api/v1/adrs/1/discussion")).toBe(1);
  });

  test("the Lifecycle tab draws the workflow for this ADR, only once opened, and costs the document tab nothing", async () => {
    stubFetch(() => null);
    const user = userEvent.setup();
    renderWithProviders(<Harness adr={adrFixture({ status: "IN_REVIEW", allowedTransitions: ["ACTIVE", "SOLUTION_DRAFT"] })} />);
    expect(screen.queryByRole("img", { name: /lifecycle/i })).toBeNull();
    await user.type(screen.getByRole("textbox", { name: "document draft" }), "unsaved");
    await user.click(screen.getByRole("tab", { name: "Lifecycle" }));
    expect(screen.getByRole("img", { name: /This ADR is: In review\./ })).toBeInTheDocument();
    expect(headingOutline()).toEqual([
      [3, "Lifecycle"],
      [4, "Moves from In review"],
    ]);
    expect(document.querySelectorAll("g[data-emphasised]")).toHaveLength(2);
    await user.click(screen.getByRole("tab", { name: "Document" }));
    expect(screen.getByRole("textbox", { name: "document draft" })).toHaveValue("unsaved");
  });

  test("with nothing unanswered or open the tabs are bare", () => {
    stubFetch(() => null);
    renderWithProviders(<Harness adr={adrFixture()} />);
    expect(screen.getByRole("tab", { name: "Discussion" })).toBeInTheDocument();
    expect(screen.getByRole("tab", { name: "Issues" })).toBeInTheDocument();
  });

  test("the Applies to tab: there when the integration is on, only for a stored scope when it is off, otherwise absent with no fetch", async () => {
    const stub = stubFetch(() => jsonResponse(200, { key: "ADR-0001", pushed: false, summary: null }));
    const user = userEvent.setup();
    const { unmount } = renderWithProviders(<Harness adr={adrFixture({ conformanceEnabled: true })} />);
    expect(screen.getByRole("tab", { name: "Applies to" })).toBeInTheDocument();
    await user.click(screen.getByRole("tab", { name: "Applies to" }));
    expect(await screen.findByText("This ADR has no scope. It is an ordinary ADR and nothing is checked.")).toBeInTheDocument();
    unmount();
    const off = renderWithProviders(<Harness adr={adrFixture({ conformanceEnabled: false, scopeQuery: "FROM s" })} />);
    expect(screen.getByRole("tab", { name: "Applies to" })).toBeInTheDocument();
    await user.click(screen.getByRole("tab", { name: "Applies to" }));
    expect(screen.getByTestId("scope-query")).toHaveTextContent("FROM s");
    // A stored scope lists its own waivers (a 404 here, as nothing else is stubbed); Toadie is not asked.
    await waitFor(() => expect(stub.requests.length).toBeGreaterThan(0));
    expect(stub.requests.every((r) => r.url.startsWith("/api/v1/adrs/1/waivers?"))).toBe(true);
    off.unmount();
    stub.requests.length = 0;
    renderWithProviders(<Harness adr={adrFixture({ conformanceEnabled: false, scopeQuery: null })} />);
    expect(screen.queryByRole("tab", { name: "Applies to" })).not.toBeInTheDocument();
    expect(stub.requests).toHaveLength(0);
  });

  test("a request for a tab that does not exist shows the document", () => {
    stubFetch(() => null);
    renderWithProviders(<Harness adr={adrFixture({ conformanceEnabled: false })} initial="appliesTo" />);
    expect(screen.getByRole("tab", { name: "Document", selected: true })).toBeInTheDocument();
    expect(screen.getByRole("textbox", { name: "document draft" })).toBeVisible();
  });
});
