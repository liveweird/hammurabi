import type { Waiver } from "../api/waivers";
import { jsonResponse } from "./http";

/** A waiver as `GET /adrs/{id}/waivers` serves it: a request by Rita for `checkout` (service), no verdicts for the caller, `overrides` laid over it. */
export function waiverFixture(overrides: Partial<Waiver> = {}): Waiver {
  return {
    id: 7,
    adrId: 1,
    entity: { blueprint: "service", identifier: "checkout" },
    entityTitle: "Checkout service",
    reason: "Migration in flight",
    requestedUntil: "2099-12-31",
    state: "REQUESTED",
    requestedById: 9,
    requestedByName: "Rita Requester",
    requestedByDeleted: false,
    requestedAt: Date.UTC(2026, 10, 20, 9, 30),
    decidedById: null,
    decidedByName: null,
    decidedByDeleted: false,
    decidedAt: null,
    decisionNote: null,
    until: null,
    extendedById: null,
    extendedByName: null,
    extendedByDeleted: false,
    extendedAt: null,
    extensionNote: null,
    inForce: false,
    canDelete: false,
    canApprove: false,
    canReject: false,
    canRevoke: false,
    canExtend: false,
    ...overrides,
  };
}

/** The decided shape: Alex approved it until `until`, in force. */
export const approvedWaiverFixture = (overrides: Partial<Waiver> = {}) =>
  waiverFixture({ state: "APPROVED", decidedById: 6, decidedByName: "Alex Approver", decidedAt: Date.UTC(2026, 10, 21, 8, 0), until: "2099-06-30", inForce: true, ...overrides });

export const waiversAnswer = (items: Waiver[], total = items.length) => jsonResponse(200, { items, page: 1, pageSize: 10, total });
