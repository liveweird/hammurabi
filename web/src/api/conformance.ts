// Conformance API (`/api/v1/adrs/...`, 1.4.0) — what Toadie says of a scope and of an ADR's rule, proxied by the server with its own
// integration key (`adr-model.md` "Applies to and enforcement"). Three reads for any signed-in user; none writes. The server answers
// `503` `urn:hammurabi:problem:toadie-unavailable` when there is no answer and `429` `urn:hammurabi:problem:toadie-busy` when Toadie's
// shared limit is the cause (`utils/adrErrors.ts` tells them apart). Thin wrappers: transport in ./http, types from ./schema.
// Every fetcher takes an optional `AbortSignal` (a debounced preview cancels the call it supersedes); the transport's own 30 s deadline
// stays attached, whatever the caller passes.

import { buildQuery, jsonRequest, timeoutSignal } from "./http";
import type { components } from "./schema";

type ScopePreviewRequest = components["schemas"]["ScopePreviewRequest"];
type ScopePreview = components["schemas"]["ScopePreviewResponse"];
type AdrConformance = components["schemas"]["AdrConformance"];
type ConformanceRecordPage = components["schemas"]["ConformanceRecordPage"];
type ConformanceStatus = components["schemas"]["ConformanceStatus"];

interface RecordsQuery {
  page: number;
  pageSize: number;
  /** ONE of the seven statuses; omitted = all (an empty string is a 400, never "all"). */
  status?: ConformanceStatus;
  /** One line, 1 to 200 characters; omitted = every team. */
  team?: string;
}

/** The caller's signal together with the transport's deadline; none given leaves the transport's default untouched. */
function withDeadline(signal?: AbortSignal): RequestInit {
  if (!signal) return {};
  const deadline = timeoutSignal();
  return { signal: deadline && typeof AbortSignal.any === "function" ? AbortSignal.any([signal, deadline]) : signal };
}

/**
 * Toadie's preview of a scope query: counts, a sample and the diagnostics (a refused query is still a 200). `sampleSize` is 0 to 20
 * (the server's default is 20). Each call spends the caller's 20-a-minute scope-check budget and takes their one in-flight place, so a
 * caller debounces and cancels the call it supersedes.
 */
export async function previewAdrScope(body: ScopePreviewRequest, signal?: AbortSignal): Promise<ScopePreview> {
  return jsonRequest<ScopePreview>("/api/v1/adrs/scope/preview", { method: "POST", body: JSON.stringify(body), ...withDeadline(signal) });
}

/** How far the assets an ADR governs comply with it; `pushed: false` (and a null `summary`) until Toadie holds the ADR's rule. */
export async function getAdrConformance(id: number, signal?: AbortSignal): Promise<AdrConformance> {
  return jsonRequest<AdrConformance>(`/api/v1/adrs/${id}/conformance`, withDeadline(signal));
}

/** One page of the records, worst first (Toadie's order; there is no `sort`). A rule never pushed is an empty page. */
export async function listAdrConformanceRecords(id: number, query: RecordsQuery, signal?: AbortSignal): Promise<ConformanceRecordPage> {
  return jsonRequest<ConformanceRecordPage>(`/api/v1/adrs/${id}/conformance/records?${buildQuery({ ...query })}`, withDeadline(signal));
}
