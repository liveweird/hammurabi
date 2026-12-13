import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor } from "@testing-library/react";
import App from "../App";
import appSource from "../App.tsx?raw";
import { adrFixture, adrPageFixture, adrRowFixture, discussionPageFixture, entryFixture, eventFixture, myWorkFixture, overviewFixture } from "../test/adrFixtures";
import { recordFixture, recordsAnswer, summaryAnswer } from "../test/conformanceFixtures";
import { headingOutline } from "../test/headings";
import { jsonResponse } from "../test/http";
import { renderWithProviders } from "../test/render";
import { approvedWaiverFixture, waiversAnswer } from "../test/waiverFixtures";

// The heading-outline guard for EVERY page the router registers (web/CLAUDE.md "One heading outline
// everywhere"): the PageHeader title is the h2, sections h3, inner blocks h4. Rendered through the
// real <App/> routes under an ADMIN session with an empty-everything API, so it pins the structure
// every page keeps whatever it loads (the per-page tests pin the loaded outlines). The ADR pages (list, detail and each of its tabs,
// My work, the decision log) are checked a second time with CONTENT: a loaded answer from `test/adrFixtures.ts`, so the headings a
// populated page adds (rows, cards, entries) are in the outline too, not only the empty and 404 shapes.

/** Route patterns → a concrete path the page renders at. */
function concretePath(pattern: string): string {
  return pattern.replace(":id", "1").replace(":waiverId", "7");
}

const ROUTE_PATTERNS = [...appSource.matchAll(/<Route\s+(?:index|path="([^"]+)")/g)]
  .map((m) => m[1] ?? "")
  .filter((p) => p !== "*");

// The tab title each route settles on (WCAG 2.4.2: "{page} · Hammurabi"). The detail routes answer
// 404 here, so they show their load-state title (the area name), not a record's.
const TAB_TITLES: Record<string, string> = {
  "/": "My work · Hammurabi",
  "/my-work": "My work · Hammurabi",
  "/login": "Sign in · Hammurabi",
  "/login/sso": "Signing you in · Hammurabi",
  "/reset-password": "Reset password · Hammurabi",
  "/reset-password/confirm": "Choose a new password · Hammurabi",
  "/decision-log": "Decision log · Hammurabi",
  "/adrs": "ADRs · Hammurabi",
  "/adrs/new": "Raise an ADR · Hammurabi",
  "/adrs/:id": "ADRs · Hammurabi",
  "/adrs/:id/waivers/:waiverId": "ADRs · Hammurabi",
  "/teams": "Teams · Hammurabi",
  "/teams/:id": "Teams · Hammurabi",
  "/tags": "Tags · Hammurabi",
  "/users": "Users · Hammurabi",
  "/users/new": "New user · Hammurabi",
  "/users/:id/edit": "Edit user · Hammurabi",
  "/users/:id/features": "Feature flags · Hammurabi",
  "/feature-flags": "Feature flags · Hammurabi",
  "/change-password": "Change password · Hammurabi",
  "/notification-preferences": "Notification preferences · Hammurabi",
  "/changelog": "Changelog · Hammurabi",
};

/** The route as App.tsx spells it, rooted: the index route is "/". */
function routeKey(pattern: string): string {
  return pattern === "" ? "/" : `/${pattern.replace(/^\//, "")}`;
}

// Pages outside the shell (the auth cards) render signed OUT; the rest need a session.
const SIGNED_OUT = new Set(["/login", "/login/sso", "/reset-password", "/reset-password/confirm"]);

function emptyApi() {
  return vi.fn((input: RequestInfo | URL) => {
    const url = String(input);
    // The login page asks what it may offer beside the password form (Okta off: `sso` is null).
    if (url === "/api/v1/login/options") return Promise.resolve(jsonResponse(200, { sso: null }));
    if (/\/api\/v1\/(users|teams)(\?|$)/.test(url)) {
      return Promise.resolve(jsonResponse(200, { items: [], page: 1, pageSize: 20, total: 0 }));
    }
    return Promise.resolve(jsonResponse(404, { title: "Not found", status: 404 }));
  });
}

/** What an ADMIN's session is served for the ADR pages: one ADR in review with a scope, its events, discussion, conformance and a waiver. */
function loadedApi() {
  const adr = adrFixture({
    status: "IN_REVIEW",
    participants: [
      { userId: 5, name: "Dana Driver", role: "DRIVER" },
      { userId: 6, name: "Alex Approver", role: "APPROVER" },
    ],
    context: "Because.",
    decision: "PostgreSQL.",
    allowedTransitions: ["ACTIVE", "SOLUTION_DRAFT"],
    unansweredQuestionCount: 1,
    openIssueCount: 1,
    conformanceEnabled: true,
    scopeQuery: "FROM service",
    canRequestWaiver: true,
  });
  const event = eventFixture({ params: { key: "ADR-0001", name: "Use PostgreSQL" } });
  return vi.fn((input: RequestInfo | URL) => {
    const url = String(input);
    if (url === "/api/v1/login/options") return Promise.resolve(jsonResponse(200, { sso: null }));
    if (/^\/api\/v1\/adrs(\?|$)/.test(url)) return Promise.resolve(jsonResponse(200, adrPageFixture([adrRowFixture(), adrRowFixture({ id: 2, number: 2, key: "ADR-0002", name: "Pick a queue", status: "ACTIVE", openIssueCount: 2 })])));
    if (url.startsWith("/api/v1/adrs/my-work")) return Promise.resolve(jsonResponse(200, myWorkFixture()));
    if (url === "/api/v1/adrs/overview") return Promise.resolve(jsonResponse(200, overviewFixture()));
    if (url === "/api/v1/adrs/1") return Promise.resolve(jsonResponse(200, adr));
    if (url.startsWith("/api/v1/adrs/1/events")) return Promise.resolve(jsonResponse(200, { items: [event], page: 1, pageSize: 10, total: 1 }));
    if (url.startsWith("/api/v1/adrs/1/discussion")) {
      const issues = url.includes("kind=ISSUE");
      const entries = issues ? [entryFixture({ id: 12, kind: "ISSUE", body: "It does not scale." })] : [entryFixture()];
      return Promise.resolve(jsonResponse(200, discussionPageFixture(entries)));
    }
    if (url === "/api/v1/adrs/1/conformance") return Promise.resolve(summaryAnswer());
    if (url.startsWith("/api/v1/adrs/1/conformance/records")) return Promise.resolve(recordsAnswer([recordFixture()]));
    if (url === "/api/v1/adrs/1/waivers/7") return Promise.resolve(jsonResponse(200, approvedWaiverFixture({ canRevoke: true })));
    if (url.startsWith("/api/v1/adrs/1/waivers")) return Promise.resolve(waiversAnswer([approvedWaiverFixture()]));
    if (url.startsWith("/api/v1/tag-categories")) return Promise.resolve(jsonResponse(200, { items: [{ id: 1, name: "Domain", description: null, tags: ["data"] }] }));
    if (url.startsWith("/api/v1/lenses")) return Promise.resolve(jsonResponse(200, { items: [], page: 1, pageSize: 100, total: 0 }));
    if (/\/api\/v1\/(users|teams)(\?|$)/.test(url)) return Promise.resolve(jsonResponse(200, { items: [], page: 1, pageSize: 20, total: 0 }));
    return Promise.resolve(jsonResponse(404, { title: "Not found", status: 404 }));
  });
}

function signInAsAdmin() {
  localStorage.setItem("hammurabi.auth.token", "fake-token");
  localStorage.setItem("hammurabi.auth.roles", JSON.stringify(["ADMIN"]));
  localStorage.setItem("hammurabi.auth.userId", "1");
}

/** Never skips a level and starts at the page title. */
function expectProperOutline() {
  const outline = headingOutline();
  expect(outline[0][0], JSON.stringify(outline)).toBe(2);
  outline.forEach(([level], i) => {
    if (i > 0) expect(level, `${outline[i][1]} in ${JSON.stringify(outline)}`).toBeLessThanOrEqual(outline[i - 1][0] + 1);
  });
}

/** Settled: a heading exists and nothing is still loading, so late sections are in the outline too. */
async function settled() {
  await waitFor(() => {
    expect(screen.getAllByRole("heading").length).toBeGreaterThan(0);
    expect(document.querySelector('[aria-busy="true"], .mantine-Loader-root')).toBeNull();
  });
}

describe("heading outline of every registered page", () => {
  beforeEach(() => {
    vi.stubGlobal("fetch", emptyApi());
  });
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  test("the route list was read from App.tsx", () => {
    expect(ROUTE_PATTERNS.length).toBeGreaterThanOrEqual(12);
  });

  test("every route has an expected tab title, and none is stale", () => {
    expect(Object.keys(TAB_TITLES).sort()).toEqual(ROUTE_PATTERNS.map(routeKey).sort());
  });

  test.each(ROUTE_PATTERNS.map((p) => [routeKey(p)] as const))(
    "%s starts at h2 and never skips a level",
    async (pattern) => {
      if (!SIGNED_OUT.has(pattern)) signInAsAdmin();
      renderWithProviders(<App />, { route: concretePath(pattern) });
      await settled();
      expect(document.title).toBe(TAB_TITLES[pattern]);
      expectProperOutline();
    },
  );
});

// The ADR pages with content. `marker` is text only the LOADED page shows (so a page stuck in its error shape cannot pass).
const LOADED_PAGES = [
  { route: "/adrs", title: "ADRs · Hammurabi", marker: "Pick a queue" },
  { route: "/my-work", title: "My work · Hammurabi", marker: "Define cache invalidation rules" },
  { route: "/decision-log", title: "Decision log · Hammurabi", marker: "Rotate the keys" },
  { route: "/adrs/1", title: "ADR-0001 · Use PostgreSQL · Hammurabi", marker: "Because." },
  { route: "/adrs/1/waivers/7", title: "ADR-0001 · Use PostgreSQL · Hammurabi", marker: "The waiver you opened" },
] as const;

describe("heading outline of the ADR pages with content", () => {
  beforeEach(() => {
    vi.stubGlobal("fetch", loadedApi());
    signInAsAdmin();
  });
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  test.each(LOADED_PAGES)("$route starts at h2 and never skips a level", async ({ route, title, marker }) => {
    renderWithProviders(<App />, { route });
    await screen.findAllByText(marker, { exact: false });
    await settled();
    expect(document.title).toBe(title);
    expectProperOutline();
  });

  test("each tab of an ADR's main pane keeps the outline, with its entries in", async () => {
    const user = userEvent.setup();
    renderWithProviders(<App />, { route: "/adrs/1" });
    await screen.findByText("Because.");
    const tabs = [
      { tab: /^Discussion/, marker: "Why not MySQL?" },
      { tab: /^Issues/, marker: "It does not scale." },
      { tab: /^Lifecycle$/, marker: undefined },
      { tab: /^Applies to$/, marker: "Waivers" },
    ];
    for (const { tab, marker } of tabs) {
      await user.click(screen.getByRole("tab", { name: tab }));
      if (marker) await screen.findAllByText(marker, { exact: false });
      await settled();
      // Only the open tab's headings are in the outline (the other panels stay mounted but hidden).
      expect(screen.getByRole("tab", { name: tab, selected: true })).toBeInTheDocument();
      expectProperOutline();
    }
  });

  test("an ADR that does not exist keeps the outline in its not-found shape", async () => {
    renderWithProviders(<App />, { route: "/adrs/99" });
    await screen.findByText("This ADR does not exist (or was deleted).");
    expectProperOutline();
  });
});
