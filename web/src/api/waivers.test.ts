import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { jsonResponse } from "../test/http";
import { decideWaiver, extendWaiver, getWaiver, listWaivers, requestWaiver, withdrawWaiver } from "./waivers";

describe("ADR waivers API wrappers", () => {
  let mockFetch: ReturnType<typeof vi.fn>;

  beforeEach(() => {
    mockFetch = vi.fn();
    vi.stubGlobal("fetch", mockFetch);
    localStorage.setItem("hammurabi.auth.token", "fake-token");
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  const lastCall = () => mockFetch.mock.calls.at(-1) as [string, RequestInit];

  test("the list sends the page, the size and the optional state", async () => {
    mockFetch.mockImplementation(() => Promise.resolve(jsonResponse(200, { items: [], page: 1, pageSize: 10, total: 0 })));
    await listWaivers(4, { page: 2, pageSize: 10, state: "APPROVED" });
    expect(lastCall()[0]).toBe("/api/v1/adrs/4/waivers?page=2&pageSize=10&state=APPROVED");
    await listWaivers(4, { page: 1, pageSize: 10 });
    expect(lastCall()[0]).toBe("/api/v1/adrs/4/waivers?page=1&pageSize=10");
  });

  test("one waiver, a request, a withdrawal and a decision address the collection and the waiver, with no revision header", async () => {
    mockFetch.mockImplementation(() => Promise.resolve(jsonResponse(200, { id: 9 })));
    await getWaiver(4, 9);
    expect(lastCall()[0]).toBe("/api/v1/adrs/4/waivers/9");
    await requestWaiver(4, { entity: { blueprint: "service", identifier: "checkout" }, reason: "Why", requestedUntil: "2099-01-01" });
    expect(lastCall()[0]).toBe("/api/v1/adrs/4/waivers");
    expect(lastCall()[1].method).toBe("POST");
    expect(JSON.parse(lastCall()[1].body as string)).toEqual({ entity: { blueprint: "service", identifier: "checkout" }, reason: "Why", requestedUntil: "2099-01-01" });
    await decideWaiver(4, 9, { state: "APPROVED", until: "2099-01-01", note: "ok" });
    expect(lastCall()[0]).toBe("/api/v1/adrs/4/waivers/9/state");
    expect(lastCall()[1].method).toBe("PUT");
    expect(new Headers(lastCall()[1].headers).has("X-Expected-Revision")).toBe(false);
    expect(JSON.parse(lastCall()[1].body as string)).toEqual({ state: "APPROVED", until: "2099-01-01", note: "ok" });
    mockFetch.mockImplementation(() => Promise.resolve(new Response(null, { status: 204 })));
    await withdrawWaiver(4, 9);
    expect(lastCall()[0]).toBe("/api/v1/adrs/4/waivers/9");
    expect(lastCall()[1].method).toBe("DELETE");
  });

  test("an extension PUTs the new day and the note to the waiver's own until, with no revision header", async () => {
    mockFetch.mockImplementation(() => Promise.resolve(jsonResponse(200, { id: 9 })));
    await extendWaiver(4, 9, { until: "2099-09-30", note: "More time" });
    expect(lastCall()[0]).toBe("/api/v1/adrs/4/waivers/9/until");
    expect(lastCall()[1].method).toBe("PUT");
    expect(new Headers(lastCall()[1].headers).has("X-Expected-Revision")).toBe(false);
    expect(JSON.parse(lastCall()[1].body as string)).toEqual({ until: "2099-09-30", note: "More time" });
    await extendWaiver(4, 9, { until: "2099-10-31" });
    expect(JSON.parse(lastCall()[1].body as string)).toEqual({ until: "2099-10-31" });
  });
});
