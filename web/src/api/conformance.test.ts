import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { jsonResponse } from "../test/http";
import { ApiError } from "./http";
import { getAdrConformance, listAdrConformanceRecords, previewAdrScope } from "./conformance";

describe("conformance API wrappers", () => {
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

  test("previewAdrScope POSTs the query, with the sample size only when one is asked for", async () => {
    const preview = { diagnostics: [], total: 1, byBlueprint: [], byTeam: [], undetermined: 0, sample: [], evaluatedAt: 5 };
    mockFetch.mockImplementation(() => Promise.resolve(jsonResponse(200, preview)));
    expect(await previewAdrScope({ query: "MATCH (s) RETURN s" })).toEqual(preview);
    expect(lastCall()[0]).toBe("/api/v1/adrs/scope/preview");
    expect(lastCall()[1].method).toBe("POST");
    expect(JSON.parse(lastCall()[1].body as string)).toEqual({ query: "MATCH (s) RETURN s" });
    await previewAdrScope({ query: "Q", sampleSize: 0 });
    expect(JSON.parse(lastCall()[1].body as string)).toEqual({ query: "Q", sampleSize: 0 });
    // The transport's own deadline stays attached (an explicit `signal: undefined` would remove it).
    expect(lastCall()[1].signal).toBeDefined();
  });

  test("every fetcher takes an AbortSignal: aborting it cancels the call, and the deadline still applies", async () => {
    mockFetch.mockImplementation(() => Promise.resolve(jsonResponse(200, { key: "ADR-0007", pushed: false, summary: null })));
    const controller = new AbortController();
    await getAdrConformance(7, controller.signal);
    await listAdrConformanceRecords(7, { page: 1, pageSize: 20 }, controller.signal);
    await previewAdrScope({ query: "Q" }, controller.signal);
    for (const call of mockFetch.mock.calls as [string, RequestInit][]) {
      const signal = call[1].signal as AbortSignal;
      expect(signal.aborted).toBe(false);
    }
    controller.abort();
    for (const call of mockFetch.mock.calls as [string, RequestInit][]) {
      expect((call[1].signal as AbortSignal).aborted).toBe(true);
    }
  });

  test("getAdrConformance reads the summary of one ADR, never pushed included", async () => {
    mockFetch.mockResolvedValue(jsonResponse(200, { key: "ADR-0007", pushed: false, summary: null }));
    expect(await getAdrConformance(7)).toEqual({ key: "ADR-0007", pushed: false, summary: null });
    expect(lastCall()[0]).toBe("/api/v1/adrs/7/conformance");
  });

  test("listAdrConformanceRecords sends the page and only the filters that are set", async () => {
    mockFetch.mockImplementation(() => Promise.resolve(jsonResponse(200, { items: [], page: 2, pageSize: 50, total: 0 })));
    await listAdrConformanceRecords(7, { page: 2, pageSize: 50, status: "NON_COMPLIANT", team: "pay ments" });
    expect(lastCall()[0]).toBe("/api/v1/adrs/7/conformance/records?page=2&pageSize=50&status=NON_COMPLIANT&team=pay+ments");
    await listAdrConformanceRecords(7, { page: 1, pageSize: 20 });
    expect(lastCall()[0]).toBe("/api/v1/adrs/7/conformance/records?page=1&pageSize=20");
  });

  test("a failure is an ApiError carrying the typed problem", async () => {
    mockFetch.mockResolvedValue(jsonResponse(429, { type: "urn:hammurabi:problem:toadie-busy", status: 429 }));
    const err = await getAdrConformance(7).catch((e: unknown) => e);
    expect(err).toBeInstanceOf(ApiError);
    expect((err as ApiError).status).toBe(429);
    expect((err as ApiError).type).toBe("urn:hammurabi:problem:toadie-busy");
  });
});
