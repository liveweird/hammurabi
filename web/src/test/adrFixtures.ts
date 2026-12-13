import type { DiscussionEntry, DiscussionPage } from "../api/adrDiscussion";
import type { AdrEventResponse, AdrLogItem, AdrMyWork, AdrOverview, AdrPage, AdrResponse } from "../api/adrs";

/** An ADR as `GET /adrs/{id}` serves it (a Driver's view of a fresh problem), with `overrides` laid over it. */
export function adrFixture(overrides: Partial<AdrResponse> = {}): AdrResponse {
  return {
    id: 1,
    number: 1,
    key: "ADR-0001",
    name: "Use PostgreSQL",
    problem: "We need a database.",
    context: "",
    decision: "",
    alternatives: "",
    consequences: "",
    status: "PROBLEM_RAISED",
    expiresOn: null,
    revision: 3,
    createdAt: Date.UTC(2026, 10, 1, 9, 30),
    createdById: 5,
    updatedAt: Date.UTC(2026, 10, 2, 10, 15),
    statusChangedAt: Date.UTC(2026, 10, 1, 9, 30),
    participants: [{ userId: 5, name: "Dana Driver", role: "DRIVER" }],
    tags: [],
    supersedes: null,
    supersedesAccepted: false,
    supersededBy: null,
    supersededByAccepted: false,
    allowedTransitions: ["SOLUTION_DRAFT", "IN_REVIEW", "CANCELLED"],
    canEditContent: true,
    canEditExpiry: true,
    canManageParticipants: true,
    canChangeApprover: true,
    canEditTags: true,
    canEditSuccessor: true,
    canDetachSuccessor: false,
    canAcceptSuccessor: false,
    canComment: true,
    canRaiseIssue: false,
    openIssueCount: 0,
    unansweredQuestionCount: 0,
    scopeQuery: null,
    enforcement: null,
    overrides: [],
    canEditEnforcement: true,
    conformanceEnabled: false,
    canRequestWaiver: false,
    ...overrides,
  };
}

/** One row of the ADR list as `GET /adrs` serves it (an ADR in review with its Driver and Approver and a tag), `overrides` laid over it. */
export function adrRowFixture(overrides: Partial<AdrPage["items"][number]> = {}): AdrPage["items"][number] {
  return {
    id: 1,
    number: 1,
    key: "ADR-0001",
    name: "Use PostgreSQL",
    status: "IN_REVIEW",
    expiresOn: null,
    revision: 3,
    createdAt: Date.UTC(2026, 10, 1),
    updatedAt: Date.UTC(2026, 10, 3, 12),
    statusChangedAt: Date.UTC(2026, 10, 2),
    driver: { userId: 5, name: "Dana Driver", role: "DRIVER" },
    approver: { userId: 6, name: "Alex Approver", role: "APPROVER" },
    tags: [{ name: "data", retired: false }],
    openIssueCount: 0,
    ...overrides,
  };
}

export function adrPageFixture(items: AdrPage["items"] = []): AdrPage {
  return { items, page: 1, pageSize: 20, total: items.length };
}

export function eventFixture(overrides: Partial<AdrEventResponse> = {}): AdrEventResponse {
  return { id: 1, actorId: 5, actorName: "Dana Driver", actorDeleted: false, type: "CREATED", params: {}, createdAt: Date.UTC(2026, 10, 1, 9, 30), ...overrides };
}

/** A discussion entry as `GET /adrs/{id}/discussion` serves it (a live open question by Cora, no verdicts), with `overrides` laid over it. */
export function entryFixture(overrides: Partial<DiscussionEntry> = {}): DiscussionEntry {
  return {
    id: 11,
    adrId: 1,
    revision: 1,
    kind: "QUESTION",
    state: "OPEN",
    body: "Why not MySQL?",
    deleted: false,
    authorId: 7,
    authorName: "Cora Contributor",
    authorDeleted: false,
    createdAt: Date.UTC(2026, 10, 3, 9, 5),
    editedAt: null,
    resolution: null,
    stateChangedById: null,
    stateChangedByName: null,
    stateChangedByDeleted: false,
    stateChangedAt: null,
    canEdit: false,
    canDelete: false,
    canChangeState: false,
    ...overrides,
  };
}

export function discussionPageFixture(items: DiscussionEntry[] = [], total = items.length): DiscussionPage {
  return { items, page: 1, pageSize: 20, total };
}

/** The decision log as `GET /adrs/overview` serves it: one tagged ADR in force, one in review that waits for the caller, one expiring. */
export function overviewFixture(overrides: Partial<AdrOverview> = {}): AdrOverview {
  const item = (id: number, name: string, extra: Partial<AdrLogItem> = {}): AdrLogItem => ({
    id,
    number: id,
    key: `ADR-${String(id).padStart(4, "0")}`,
    name,
    expiresOn: null,
    statusChangedAt: Date.UTC(2026, 10, 3, 9),
    ...extra,
  });
  const postgres = item(7, "Use PostgreSQL");
  return {
    generatedAt: Date.UTC(2026, 10, 21, 12),
    counts: [
      { status: "PROBLEM_RAISED", count: 1 },
      { status: "SOLUTION_DRAFT", count: 0 },
      { status: "IN_REVIEW", count: 1 },
      { status: "ACTIVE", count: 2 },
      { status: "CANCELLED", count: 0 },
      { status: "WITHDRAWN", count: 0 },
      { status: "EXPIRED", count: 0 },
      { status: "SUPERSEDED", count: 0 },
    ],
    inForce: {
      total: 2,
      categories: [{ id: 1, name: "Domain", tags: [{ name: "data", total: 3, items: [postgres], more: 2 }] }],
      hiddenTags: 0,
      untagged: { total: 1, items: [item(9, "Pick a queue")], more: 0 },
    },
    recentlyDecided: { total: 2, items: [postgres], more: 1 },
    expiringSoon: { days: 30, total: 1, items: [item(12, "Rotate the keys", { expiresOn: "2026-11-25" })], more: 0 },
    awaitingDecision: {
      total: 1,
      items: [{ ...item(5, "Adopt Kafka", { statusChangedAt: Date.UTC(2026, 10, 1) }), approver: { userId: 5, name: "Alex Approver", role: "APPROVER" }, mine: true }],
      more: 0,
      mineTotal: 1,
    },
    ...overrides,
  };
}

/** The My work board as `GET /adrs/my-work` serves it: one ADR in each of the four sections (an attention row, a watched one, an activity row, a plain role). */
export function myWorkFixture(overrides: Partial<AdrMyWork> = {}): AdrMyWork {
  const generatedAt = Date.UTC(2026, 10, 22, 12);
  const adr = (id: number, role: AdrMyWork["adrs"]["items"][number]["role"], status: AdrMyWork["adrs"]["items"][number]["status"], name: string) => ({
    id,
    key: `ADR-${String(id).padStart(4, "0")}`,
    name,
    role,
    status,
    lastActivityAt: generatedAt - 2 * 3_600_000,
    expiresOn: null,
  });
  return {
    generatedAt,
    actions: { hasMore: false, items: [{ adr: adr(1, "APPROVER", "IN_REVIEW", "Set the audit retention policy"), reason: "REVIEW", since: generatedAt - 8 * 86_400_000, approverName: "Alex" }] },
    watching: { hasMore: false, items: [{ adr: adr(6, "INFORMED", "ACTIVE", "Move previews to shared runners"), reason: "EXPIRING", since: generatedAt, approverName: "Ania" }] },
    activity: {
      hasMore: false,
      items: [
        {
          adr: adr(7, "CONTRIBUTOR", "SOLUTION_DRAFT", "Define cache invalidation rules"),
          event: { id: 17, actorId: 9, actorName: "Tomasz", actorDeleted: false, type: "QUESTION_ASKED", params: { entryId: "4", kind: "QUESTION" }, createdAt: generatedAt - 26 * 3_600_000 },
        },
      ],
    },
    adrs: { hasMore: false, items: [adr(1, "APPROVER", "IN_REVIEW", "Set the audit retention policy"), adr(7, "CONTRIBUTOR", "SOLUTION_DRAFT", "Define cache invalidation rules")] },
    waiverRequests: { hasMore: false, items: [] },
    ...overrides,
  };
}
