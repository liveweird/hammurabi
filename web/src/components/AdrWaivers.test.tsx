import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { Route, Routes } from "react-router-dom";
import { adrFixture } from "../test/adrFixtures";
import { problem, stubFetch } from "../test/fetchStub";
import { jsonResponse } from "../test/http";
import { renderWithProviders, screen, waitFor, within } from "../test/render";
import { usePinnedBrowserTimeZone } from "../test/timeZone";
import { approvedWaiverFixture, waiverFixture, waiversAnswer } from "../test/waiverFixtures";
import AdrWaivers from "./AdrWaivers";

const ADR = adrFixture({ status: "ACTIVE", conformanceEnabled: true, scopeQuery: "FROM service", canRequestWaiver: true });
const PAGE = "/api/v1/adrs/1/waivers?";

function routed(adr = ADR, route = "/adrs/1") {
  return renderWithProviders(
    <Routes>
      <Route path="/adrs/:id" element={<AdrWaivers adr={adr} />} />
      <Route path="/adrs/:id/waivers/:waiverId" element={<AdrWaivers adr={adr} />} />
    </Routes>,
    { route },
  );
}

describe("AdrWaivers (the section of the Applies to tab)", () => {
  usePinnedBrowserTimeZone("UTC");
  beforeEach(() => localStorage.setItem("hammurabi.auth.token", "fake-token"));
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    localStorage.clear();
  });

  test("the heading is the #waivers target (id, focusable by script), and the newest waiver comes first as the server sent it", async () => {
    const calls = stubFetch((r) => (r.url.startsWith(PAGE) ? waiversAnswer([waiverFixture({ id: 9, entity: { blueprint: "service", identifier: "newer" } }), approvedWaiverFixture({ id: 7 })]) : null));
    routed();
    const heading = screen.getByRole("heading", { name: "Waivers", level: 4 });
    expect(heading).toHaveAttribute("id", "waivers");
    expect(heading).toHaveAttribute("tabindex", "-1");
    const articles = await screen.findAllByRole("article");
    expect(articles).toHaveLength(2);
    expect(articles[0]).toHaveTextContent("newer (service)");
    expect(articles[1]).toHaveTextContent("checkout (service)");
    expect(calls.requests[0].url).toBe("/api/v1/adrs/1/waivers?page=1&pageSize=10");
  });

  test("the heading is there at once, before the list has answered", () => {
    stubFetch(() => new Promise(() => undefined) as never);
    routed();
    expect(screen.getByRole("heading", { name: "Waivers", level: 4 })).toHaveAttribute("id", "waivers");
  });

  test("the request button follows the server's verdict on the ADR, and without it the section says why", async () => {
    stubFetch(() => waiversAnswer([]));
    const first = routed();
    expect(screen.getByRole("button", { name: "Request a waiver" })).toBeInTheDocument();
    expect(await screen.findByText("No waivers have been requested for this ADR.")).toBeInTheDocument();
    first.unmount();
    routed(adrFixture({ ...ADR, canRequestWaiver: false }));
    expect(screen.queryByRole("button", { name: "Request a waiver" })).not.toBeInTheDocument();
    expect(screen.getByText("Waivers can be requested only while the ADR is in force, has a scope and the conformance service is on.")).toBeInTheDocument();
  });

  test("the typed way in opens the request form with the asset's fields", async () => {
    stubFetch(() => waiversAnswer([]));
    const user = userEvent.setup();
    routed();
    await user.click(screen.getByRole("button", { name: "Request a waiver" }));
    const dialog = await screen.findByRole("dialog", { name: "Request a waiver" });
    expect(within(dialog).getByLabelText(/^Blueprint/)).toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
  });

  test("the state filter asks the server for that state and goes back to the first page; an empty answer says so", async () => {
    const calls = stubFetch((r) => (r.url.includes("state=REVOKED") ? waiversAnswer([]) : r.url.startsWith(PAGE) ? waiversAnswer([waiverFixture()]) : null));
    const user = userEvent.setup();
    routed();
    await screen.findByRole("article");
    await user.click(screen.getByRole("combobox", { name: "State" }));
    await user.click(await screen.findByRole("option", { name: "Revoked" }));
    expect(await screen.findByText("No waivers in this state.")).toBeInTheDocument();
    expect(calls.requests.at(-1)?.url).toBe("/api/v1/adrs/1/waivers?page=1&pageSize=10&state=REVOKED");
    await user.click(screen.getByLabelText("Clear the state filter"));
    expect(await screen.findByRole("article")).toBeInTheDocument();
  });

  test("a long list is paged ten at a time", async () => {
    const calls = stubFetch((r) => {
      if (!r.url.startsWith(PAGE)) return null;
      const page = Number(new URL(r.url, "http://x").searchParams.get("page"));
      return jsonResponse(200, { items: [waiverFixture({ id: page, entity: { blueprint: "service", identifier: `asset-${page}` } })], page, pageSize: 10, total: 25 });
    });
    const user = userEvent.setup();
    routed();
    expect(await screen.findByText("asset-1 (service)")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Next page" }));
    expect(await screen.findByText("asset-2 (service)")).toBeInTheDocument();
    expect(calls.requests.at(-1)?.url).toBe("/api/v1/adrs/1/waivers?page=2&pageSize=10");
  });

  test("a page past the end (waivers withdrawn meanwhile) steps back to the last one", async () => {
    const calls = stubFetch((r) => {
      if (!r.url.startsWith(PAGE)) return null;
      const page = Number(new URL(r.url, "http://x").searchParams.get("page"));
      return jsonResponse(200, page === 1 ? { items: [waiverFixture()], page, pageSize: 10, total: 11 } : { items: [], page, pageSize: 10, total: 1 });
    });
    const user = userEvent.setup();
    routed();
    await screen.findByRole("article");
    await user.click(screen.getByRole("button", { name: "Next page" }));
    await waitFor(() => expect(calls.requests.at(-1)?.url).toBe("/api/v1/adrs/1/waivers?page=1&pageSize=10"));
    expect(await screen.findByRole("article")).toBeInTheDocument();
  });

  test("a failed load is an alert with Retry, which asks again", async () => {
    let fail = true;
    const calls = stubFetch((r) => (r.url.startsWith(PAGE) ? (fail ? problem(500) : waiversAnswer([waiverFixture()])) : null));
    const user = userEvent.setup();
    routed();
    expect(await screen.findByRole("alert")).toHaveTextContent("Load failed (500)");
    fail = false;
    await user.click(screen.getByRole("button", { name: "Retry" }));
    expect(await screen.findByRole("article")).toBeInTheDocument();
    expect(calls.requests.filter((r) => r.url.startsWith(PAGE))).toHaveLength(2);
  });

  test("a verdict button acts on its own card: rejecting one of two sends the PUT for that waiver", async () => {
    const calls = stubFetch((r) => {
      if (r.method === "PUT") return jsonResponse(200, waiverFixture({ id: 9, state: "REJECTED" }));
      return r.url.startsWith(PAGE)
        ? waiversAnswer([
            waiverFixture({ id: 9, entity: { blueprint: "service", identifier: "second" }, canReject: true }),
            waiverFixture({ id: 7, canReject: true }),
          ])
        : null;
    });
    const user = userEvent.setup();
    routed();
    await user.click(await screen.findByRole("button", { name: "Reject second (service)" }));
    await user.click(within(await screen.findByRole("dialog", { name: "Reject the waiver" })).getByRole("button", { name: "Reject" }));
    await waitFor(() => expect(calls.find("PUT", "/api/v1/adrs/1/waivers/9/state")?.body).toEqual({ state: "REJECTED" }));
    expect(calls.count("PUT", "/api/v1/adrs/1/waivers/7")).toBe(0);
  });

  test("after a write the list is asked again", async () => {
    const calls = stubFetch((r) => {
      if (r.method === "DELETE") return new Response(null, { status: 204 });
      return r.url.startsWith(PAGE) ? waiversAnswer([waiverFixture({ canDelete: true })]) : null;
    });
    const user = userEvent.setup();
    routed();
    await user.click(await screen.findByRole("button", { name: "Withdraw request checkout (service)" }));
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Withdraw request" }));
    await waitFor(() => expect(calls.requests.filter((r) => r.url.startsWith(PAGE))).toHaveLength(2));
  });

  describe("on the route a Toadie link points at (/adrs/:id/waivers/:waiverId)", () => {
    test("the named waiver is pinned above the list with its own actions and stays in the list, so the pager's count is the page's", async () => {
      const calls = stubFetch((r) => {
        if (r.url === "/api/v1/adrs/1/waivers/7") return jsonResponse(200, approvedWaiverFixture({ canRevoke: true }));
        return r.url.startsWith(PAGE) ? waiversAnswer([waiverFixture({ id: 9, entity: { blueprint: "service", identifier: "other" } }), approvedWaiverFixture({ canRevoke: true })]) : null;
      });
      routed(ADR, "/adrs/1/waivers/7");
      const pinned = await screen.findByRole("region", { name: "The waiver you opened" });
      expect(within(pinned).getByRole("button", { name: "Revoke checkout (service)" })).toBeInTheDocument();
      expect(await screen.findByText("other (service)")).toBeInTheDocument();
      // Dropping it from the list would show one card fewer than the server's page holds (and a blank last page): it is simply shown twice.
      expect(screen.getAllByRole("button", { name: "Revoke checkout (service)" })).toHaveLength(2);
      expect(calls.count("GET", "/api/v1/adrs/1/waivers/7")).toBe(1);
    });

    test("a waiver that no longer exists is a short notice, not an error page, and the list still shows", async () => {
      stubFetch((r) => {
        if (r.url === "/api/v1/adrs/1/waivers/7") return problem(404);
        return r.url.startsWith(PAGE) ? waiversAnswer([waiverFixture({ id: 9 })]) : null;
      });
      routed(ADR, "/adrs/1/waivers/7");
      expect(await screen.findByRole("status")).toHaveTextContent("This waiver no longer exists. It may have been withdrawn.");
      expect(await screen.findByRole("article")).toBeInTheDocument();
      expect(screen.getByRole("heading", { name: "Waivers" })).toBeInTheDocument();
    });

    test("an id above the largest a waiver can have is the same notice and asks for nothing", async () => {
      const calls = stubFetch((r) => (r.url.startsWith(PAGE) ? waiversAnswer([]) : null));
      routed(ADR, "/adrs/1/waivers/9999999999");
      expect(await screen.findByText("This waiver no longer exists. It may have been withdrawn.")).toBeInTheDocument();
      expect(calls.requests.every((r) => r.url.startsWith(PAGE))).toBe(true);
    });

    test("an id that is no number is the same notice and asks for nothing", async () => {
      const calls = stubFetch((r) => (r.url.startsWith(PAGE) ? waiversAnswer([]) : null));
      routed(ADR, "/adrs/1/waivers/abc");
      expect(await screen.findByRole("status")).toHaveTextContent("This waiver no longer exists");
      expect(calls.requests.every((r) => r.url.startsWith(PAGE))).toBe(true);
    });

    test("another failure to read it is an alert", async () => {
      stubFetch((r) => {
        if (r.url === "/api/v1/adrs/1/waivers/7") return problem(500);
        return r.url.startsWith(PAGE) ? waiversAnswer([]) : null;
      });
      routed(ADR, "/adrs/1/waivers/7");
      expect(await screen.findByRole("alert")).toHaveTextContent("Load failed (500)");
    });
  });
});
