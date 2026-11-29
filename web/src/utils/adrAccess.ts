import type { AdrResponse } from "../api/adrs";

/** What entering `IN_REVIEW` (and `ACTIVE`) still lacks — the Markdown fields, the Approver and, for an ADR with a scope, how it is enforced; a hint, the server judges. */
export type ReviewRequirement = "context" | "decision" | "consequences" | "approver" | "enforcement";

export function missingForReview(adr: AdrResponse): ReviewRequirement[] {
  const missing: ReviewRequirement[] = [];
  if (adr.context.trim() === "") missing.push("context");
  if (adr.decision.trim() === "") missing.push("decision");
  if (adr.consequences.trim() === "") missing.push("consequences");
  if (!adr.participants.some((participant) => participant.role === "APPROVER")) missing.push("approver");
  if (adr.scopeQuery !== null && adr.enforcement === null) missing.push("enforcement");
  return missing;
}
