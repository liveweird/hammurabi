import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { Route, Routes } from "react-router-dom";
import { adrFixture } from "../test/adrFixtures";
import { isRecordsRequest, recordsAnswer, summaryAnswer } from "../test/conformanceFixtures";
import { problem, stubFetch } from "../test/fetchStub";
import { jsonResponse } from "../test/http";
import { renderWithProviders, screen, waitFor, within } from "../test/render";
import { approvedWaiverFixture, waiversAnswer } from "../test/waiverFixtures";
import AdrDetails from "./AdrDetails";

// The visual editor (Lexical) is not what these tests are about: a plain textarea stands in.
vi.mock("../components/MarkdownRichEditor", () => import("../test/markdownRichEditorStub"));

const PEOPLE = [
  { userId: 5, name: "Dana Driver", role: "DRIVER" as const },
  { userId: 6, name: "Alex Approver", role: "APPROVER" as const },
];
const ACTIVE = adrFixture({ participants: PEOPLE, status: "ACTIVE", conformanceEnabled: true, scopeQuery: "FROM service", canRequestWaiver: true });

/** The ADR page's own reads, plus the conformance panel's and the waivers'; `extra` answers the rest. */
function serve(adr = ACTIVE, extra: (url: string) => Response | null = () => null) {
  return stubFetch((r) => {
    const own = extra(r.url);
    if (own) return own;
    if (r.url === "/api/v1/adrs/1") return jsonResponse(200, adr);
    if (r.url.startsWith("/api/v1/adrs/1/events")) return jsonResponse(200, { items: [], page: 1, pageSize: 10, total: 0 });
    if (r.url === "/api/v1/adrs/1/conformance") return summaryAnswer();
    if (isRecordsRequest(r.url)) return recordsAnswer([]);
    if (r.url.startsWith("/api/v1/adrs/1/waivers?")) return waiversAnswer([approvedWaiverFixture()]);
    return null;
  });
}

function open(route: string) {
  return renderWithProviders(
    <Routes>
      <Route path="/adrs/:id" element={<AdrDetails />} />
      <Route path="/adrs/:id/waivers/:waiverId" element={<AdrDetails />} />
    </Routes>,
    { route },
  );
}

/** jsdom has no layout: the scroll is a spy. */
function spyOnScroll() {
  const original = HTMLElement.prototype.scrollIntoView;
  const scrollIntoView = vi.fn();
  HTMLElement.prototype.scrollIntoView = scrollIntoView;
  return {
    scrollIntoView,
    restore: () => {
      if (original) HTMLElement.prototype.scrollIntoView = original;
      else Reflect.deleteProperty(HTMLElement.prototype, "scrollIntoView");
    },
  };
}

describe("AdrDetails page: the waivers", () => {
  let scroll: ReturnType<typeof spyOnScroll>;
  beforeEach(() => {
    localStorage.setItem("hammurabi.auth.token", "fake-token");
    localStorage.setItem("hammurabi.auth.userId", "6");
    scroll = spyOnScroll();
  });
  afterEach(() => {
    scroll.restore();
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("the #waivers fragment (the bell's and the email's link) opens the Applies to tab and focuses the Waivers heading", async () => {
    serve();
    open("/adrs/1#waivers");
    const heading = await screen.findByRole("heading", { name: "Waivers" });
    await waitFor(() => expect(heading).toHaveFocus());
    expect(scroll.scrollIntoView).toHaveBeenCalledTimes(1);
    expect(screen.getByRole("tab", { name: "Applies to", selected: true })).toBeInTheDocument();
    expect(await screen.findByRole("article")).toHaveTextContent("checkout (service)");
  });

  test("on an ADR with no Applies to tab, #waivers shows the Document tab without an error and asks for no waivers", async () => {
    const calls = serve(adrFixture({ participants: PEOPLE, conformanceEnabled: false, scopeQuery: null }));
    open("/adrs/1#waivers");
    expect(await screen.findByRole("tab", { name: "Document", selected: true })).toBeInTheDocument();
    expect(screen.queryByRole("tab", { name: "Applies to" })).not.toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(screen.queryByRole("heading", { name: "Waivers" })).not.toBeInTheDocument();
    expect(calls.requests.some((r) => r.url.includes("/waivers"))).toBe(false);
  });

  test("a stored scope on a switched-off deployment still has its waivers: the tab opens on them and no call goes to Toadie", async () => {
    const calls = serve(adrFixture({ participants: PEOPLE, status: "ACTIVE", conformanceEnabled: false, scopeQuery: "FROM service" }));
    open("/adrs/1#waivers");
    expect(await screen.findByRole("tab", { name: "Applies to", selected: true })).toBeInTheDocument();
    const heading = await screen.findByRole("heading", { name: "Waivers" });
    await waitFor(() => expect(heading).toHaveFocus());
    expect(await screen.findByRole("article")).toHaveTextContent("checkout (service)");
    expect(calls.requests.some((r) => r.url.includes("/conformance"))).toBe(false);
    expect(screen.getByText(/is not switched on in this deployment/)).toBeInTheDocument();
    expect(screen.queryByText(/Load failed/)).not.toBeInTheDocument();
  });

  test("the route Toadie's link points at (/adrs/:id/waivers/:waiverId) lands on the waivers and pins that waiver", async () => {
    serve(ACTIVE, (url) => (url === "/api/v1/adrs/1/waivers/7" ? jsonResponse(200, approvedWaiverFixture({ canRevoke: true })) : null));
    open("/adrs/1/waivers/7");
    const heading = await screen.findByRole("heading", { name: "Waivers" });
    await waitFor(() => expect(heading).toHaveFocus());
    expect(screen.getByRole("tab", { name: "Applies to", selected: true })).toBeInTheDocument();
    const pinned = await screen.findByRole("region", { name: "The waiver you opened" });
    expect(within(pinned).getByRole("button", { name: "Revoke checkout (service)" })).toBeInTheDocument();
  });

  test("the route of a waiver that is gone shows the short notice on the waivers, not an error page", async () => {
    serve(ACTIVE, (url) => (url === "/api/v1/adrs/1/waivers/7" ? problem(404) : null));
    open("/adrs/1/waivers/7");
    expect(await screen.findByText("This waiver no longer exists. It may have been withdrawn.")).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "Waivers" })).toBeInTheDocument();
    expect(screen.getByRole("tab", { name: "Applies to", selected: true })).toBeInTheDocument();
    expect(screen.queryByText("This ADR does not exist (or was deleted).")).not.toBeInTheDocument();
  });

  test("the route on an ADR with no Applies to tab shows the document, quietly", async () => {
    serve(adrFixture({ participants: PEOPLE, conformanceEnabled: false, scopeQuery: null }));
    open("/adrs/1/waivers/7");
    expect(await screen.findByRole("tab", { name: "Document", selected: true })).toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("the route of an ADR that is gone is the page's own not-found", async () => {
    stubFetch(() => null);
    open("/adrs/1/waivers/7");
    expect(await screen.findByText("This ADR does not exist (or was deleted).")).toBeInTheDocument();
  });
});
