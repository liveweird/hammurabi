// ADR waivers API (`/api/v1/adrs/{id}/waivers`, 1.7.0): any signed-in user requests a waiver for one asset, the ADR's Approver (or an ADMIN)
// approves, rejects or revokes it (and, 1.8.0, moves the last day of one in force later), a request is withdrawn by its requester. Thin wrappers: transport in ./http, types from ./schema. There is
// no revision header: the server's move map is the concurrency guard (a stale decision is the typed 409 `waiver-settled`).

import { buildQuery, jsonRequest, voidRequest } from "./http";
import type { components } from "./schema";

export type Waiver = components["schemas"]["Waiver"];
export type WaiverState = components["schemas"]["WaiverState"];
export type WaiverPage = components["schemas"]["WaiverPage"];
export type WaiverCreateRequest = components["schemas"]["WaiverCreateRequest"];
export type WaiverStateRequest = components["schemas"]["WaiverStateRequest"];
export type WaiverExtendRequest = components["schemas"]["WaiverExtendRequest"];

type WaiverQuery = { page: number; pageSize: number; state?: WaiverState };

const base = (adrId: number) => `/api/v1/adrs/${adrId}/waivers`;

/** One page of an ADR's waivers, newest first (the server's default order). A withdrawn request is gone. */
export async function listWaivers(adrId: number, q: WaiverQuery): Promise<WaiverPage> {
  return jsonRequest<WaiverPage>(`${base(adrId)}?${buildQuery({ page: q.page, pageSize: q.pageSize, state: q.state })}`);
}

/** One waiver; a withdrawn one, or one of another ADR, is a 404. */
export async function getWaiver(adrId: number, waiverId: number): Promise<Waiver> {
  return jsonRequest<Waiver>(`${base(adrId)}/${waiverId}`);
}

/** Asks for a waiver for one asset (201). */
export async function requestWaiver(adrId: number, body: WaiverCreateRequest): Promise<Waiver> {
  return jsonRequest<Waiver>(base(adrId), { method: "POST", body: JSON.stringify(body) });
}

/** Withdraws a request still `REQUESTED` (204); anything else is a 409. */
export async function withdrawWaiver(adrId: number, waiverId: number): Promise<void> {
  await voidRequest(`${base(adrId)}/${waiverId}`, { method: "DELETE" });
}

/** Approves (with `until`), rejects or revokes (idempotent); `note` is optional. */
export async function decideWaiver(adrId: number, waiverId: number, body: WaiverStateRequest): Promise<Waiver> {
  return jsonRequest<Waiver>(`${base(adrId)}/${waiverId}/state`, { method: "PUT", body: JSON.stringify(body) });
}

/** Moves the last exempt day of a waiver in force to a strictly later one (1.8.0); the same day is a no-op 200. `note` is optional. */
export async function extendWaiver(adrId: number, waiverId: number, body: WaiverExtendRequest): Promise<Waiver> {
  return jsonRequest<Waiver>(`${base(adrId)}/${waiverId}/until`, { method: "PUT", body: JSON.stringify(body) });
}
