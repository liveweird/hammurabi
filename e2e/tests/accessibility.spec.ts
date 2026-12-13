// Axe accessibility smoke: WCAG 2.0/2.1 A+AA scans over the login screen, the authenticated list
// and form pages, the detail pages of one API-seeded fixture team and ADR (light and dark), and the overlays and states a page
// sweep never reaches (the registry modals, the notification drawer, the open filter panel, the lens editor, the status transition
// modal, the participants editor, the Discussion, Lifecycle and Applies to tabs, the waivers and the request dialog) — where focus traps,
// aria-modal and labels actually live, and the app shell at a phone width (the burger); the page sets run in the light scheme and again
// in the dark one. Owns: the fixture team, ADR (with two discussion entries) and Contributor user, and, for the Applies to states, a
// Driver, an Approver and an asset owner with one activated ADR and a waiver request (unique `e2e-axe-*` names), created and deleted via the API.
import type { APIRequestContext, Locator, Page } from "@playwright/test";
import { activateFor, appliesToTab, type Cast, type Person, raiseAdrFor, refreshUntil, scopeQuery } from "./conformance-helpers";
import { apiAs, apiAsAdmin, axeViolations, createUserViaApi, deleteViaApi, expect, expectScheme, login, openFilters, type Scheme, test, uniqueText } from "./helpers";

// No waivers: the theme's text/dimmed/ink tokens are AA-tested in web/src/theme.test.ts, so
// the color-contrast rule runs for real here (Lettuce's posture, not Toadie's waiver). Fix a
// finding at the token level — never by patching single elements.
async function scan(page: Page, include?: string): Promise<void> {
  // Keep the assert readable on failure: one line per violation with the offending nodes.
  expect(await axeViolations(page, include)).toEqual([]);
}

// Overlays are scanned scoped to the dialog: the page behind them is inert, and the dialog is
// where a missing label, a broken focus trap or a contrast slip would hide from the page sweep.
// `toBeVisible` passes mid-transition; axe measures contrast against the fade-in's partial
// opacity, so the scan waits for the dialog to settle at full opacity.
async function settledDialog(page: Page): Promise<Locator> {
  const dialog = page.getByRole("dialog");
  await expect(dialog).toBeVisible();
  await expect(dialog).toHaveCSS("opacity", "1");
  return dialog;
}

test("login screen has no WCAG A/AA violations", async ({ page }) => {
  await page.goto("/login");
  await expect(page.getByRole("button", { name: "Sign in", exact: true })).toBeVisible();
  await scan(page);
});

// One test per page keeps the report line-per-page.
const AUTHED_PAGES: { path: string; heading: string }[] = [
  { path: "/my-work", heading: "My work" },
  { path: "/decision-log", heading: "Decision log" },
  { path: "/adrs", heading: "ADRs" },
  { path: "/adrs/new", heading: "Raise an ADR" },
  { path: "/teams", heading: "Teams" },
  { path: "/tags", heading: "Tags" },
  { path: "/users", heading: "Users" },
  { path: "/users/new", heading: "New user" },
  { path: "/feature-flags", heading: "Feature flags" },
  { path: "/change-password", heading: "Change password" },
  { path: "/notification-preferences", heading: "Notification preferences" },
  { path: "/changelog", heading: "Changelog" },
];

// The light pass keeps its original titles; the dark pass (Playwright's `colorScheme: "dark"`, which
// the app's `auto` default follows) repeats the set under a suffix, so a finding names its scheme.
function registerAuthedPageScans(scheme: Scheme): void {
  const suffix = scheme === "dark" ? " in the dark scheme" : "";
  for (const { path, heading } of AUTHED_PAGES) {
    test(`${path} has no WCAG A/AA violations${suffix}`, async ({ page }) => {
      await login(page);
      await page.goto(path);
      // The page title is the first heading.
      await expect(page.getByRole("heading", { name: heading }).first()).toBeVisible();
      // The Markdown field is a lazy chunk: scan the page WITH the visual editor (its toolbar and editable region), not its loading state.
      if (path === "/adrs/new") await expect(page.getByRole("textbox", { name: /^Problem/ })).toBeVisible();
      if (path === "/my-work") await expect(page.getByRole("heading", { name: "Needs your action" })).toBeVisible();
      await expectScheme(page, scheme);
      await scan(page);
    });
  }
}
registerAuthedPageScans("light");
test.describe("dark scheme", () => {
  test.use({ colorScheme: "dark" });
  registerAuthedPageScans("dark");
  test("login screen has no WCAG A/AA violations in the dark scheme", async ({ page }) => {
    await page.goto("/login");
    await expect(page.getByRole("button", { name: "Sign in", exact: true })).toBeVisible();
    await expectScheme(page, "dark");
    await scan(page);
  });
});

// The app shell at a phone width (390x844): the desktop rail toggle gives way to the burger — the
// one control that opens the nav drawer — so the shell is scanned with it present, light and dark.
function registerMobileShellScan(scheme: Scheme): void {
  const suffix = scheme === "dark" ? " in the dark scheme" : "";
  test(`the app shell at a mobile width has no WCAG A/AA violations${suffix}`, async ({ page }) => {
    await login(page);
    await page.goto("/my-work");
    await expect(page.getByRole("heading", { name: "Needs your action" })).toBeVisible();
    await expect(page.getByRole("button", { name: "Toggle navigation" })).toBeVisible();
    await expectScheme(page, scheme);
    await scan(page);
  });
}
test.describe("mobile width", () => {
  test.use({ viewport: { width: 390, height: 844 } });
  registerMobileShellScan("light");
  test.describe("dark scheme", () => {
    test.use({ colorScheme: "dark" });
    registerMobileShellScan("dark");
  });
});

test.describe("detail pages and overlays", () => {
  let api: APIRequestContext;
  let adminId: number;
  let teamId: number;
  let teamName: string;
  let adrId: number;
  let adrName: string;
  let recipient: Person;
  // Everything the fixture created, newest first (the ADR before the user it names): the teardown runs whatever step of the setup failed.
  const cleanup: string[] = [];

  test.beforeAll(async () => {
    ({ api, userId: adminId } = await apiAsAdmin());
    teamName = uniqueText("e2e-axe-team");
    const created = await api.post("/api/v1/teams", { data: { name: teamName } });
    expect(created.status(), await created.text()).toBe(201);
    teamId = (await created.json() as { id: number }).id;
    cleanup.unshift(`/api/v1/teams/${teamId}`);
    // An ADR with every section written and an expiry date, so the detail page scans with real content in all four side sections.
    // A Contributor on it: the ADR page reads with a second person in the DACI section, and that person's bell holds a notice for the drawer scan.
    recipient = await createUserViaApi(api, "e2e-axe-recipient");
    cleanup.unshift(`/api/v1/users/${recipient.id}`);
    adrName = uniqueText("e2e-axe-adr");
    const adr = await api.post("/api/v1/adrs", {
      data: {
        name: adrName,
        problem: "Which **queue** do we run?",
        context: "Context.",
        decision: "Decision.",
        alternatives: "Alternatives.",
        consequences: "Consequences.",
        expiresOn: "2099-12-31",
        participants: [{ userId: recipient.id, role: "CONTRIBUTOR" }],
      },
    });
    expect(adr.status(), await adr.text()).toBe(201);
    adrId = (await adr.json() as { id: number }).id;
    cleanup.unshift(`/api/v1/adrs/${adrId}`);
    // Discussion entries, so the Discussion tab scans with a comment and an open question in it rather than its empty state.
    for (const [kind, body] of [["COMMENT", "Has anyone benchmarked this?"], ["QUESTION", "Why not a managed queue?"]]) {
      const posted = await api.post(`/api/v1/adrs/${adrId}/discussion`, { data: { kind, body } });
      expect(posted.status(), await posted.text()).toBe(201);
    }
  });
  test.afterAll(async () => {
    for (const path of cleanup) {
      const response = await api.delete(path);
      expect([204, 404], `${path} -> ${response.status()}`).toContain(response.status());
    }
    await api.dispose();
  });

  const DETAIL_PAGES: { name: string; path: () => string; settled: (page: Page) => Locator }[] = [
    { name: "the team page", path: () => `/teams/${teamId}`, settled: (p) => p.getByRole("heading", { name: teamName }) },
    { name: "the ADR page", path: () => `/adrs/${adrId}`, settled: (p) => p.getByRole("heading", { name: adrName }) },
    { name: "the edit-user page", path: () => `/users/${adminId}/edit`, settled: (p) => p.getByRole("heading", { name: "Edit user" }) },
    { name: "the user-features page", path: () => `/users/${adminId}/features`, settled: (p) => p.getByRole("heading", { name: "Feature flags" }) },
  ];
  // The light pass keeps the original titles; the dark pass repeats the pages under a suffix, so a finding names its scheme.
  function registerDetailPageScans(scheme: Scheme): void {
    const suffix = scheme === "dark" ? " in the dark scheme" : "";
    for (const { name, path, settled } of DETAIL_PAGES) {
      test(`${name} has no WCAG A/AA violations${suffix}`, async ({ page }) => {
        await login(page);
        await page.goto(path());
        await expect(settled(page)).toBeVisible();
        await expectScheme(page, scheme);
        await scan(page);
      });
    }
  }
  registerDetailPageScans("light");
  test.describe("dark scheme", () => {
    test.use({ colorScheme: "dark" });
    registerDetailPageScans("dark");
  });

  test("the reset-password page has no WCAG A/AA violations", async ({ page }) => {
    await page.goto("/reset-password");
    await expect(page.getByRole("heading", { name: "Reset password" })).toBeVisible();
    await scan(page);
    // The emailed link's page (the form state of a well-formed token; nothing is submitted, so nothing is consumed).
    await page.goto(`/reset-password/confirm#token=${"a".repeat(43)}`);
    await expect(page.getByRole("button", { name: "Set new password" })).toBeVisible();
    await scan(page);
  });

  test("the not-found page has no WCAG A/AA violations", async ({ page }) => {
    await login(page);
    await page.goto(`/${uniqueText("nowhere")}`);
    await expect(page.getByRole("heading").first()).toBeVisible();
    await scan(page);
  });

  test("a team editor modal has no WCAG A/AA violations", async ({ page }) => {
    await login(page);
    await page.goto("/teams");
    await page.getByRole("button", { name: "New team" }).click();
    const modal = await settledDialog(page);
    await expect(modal.getByRole("heading", { name: "New team" })).toBeVisible();
    await scan(page, '[role="dialog"]');
  });

  test("the ADR list with its filter panel open has no WCAG A/AA violations", async ({ page }) => {
    await login(page);
    await page.goto("/adrs");
    await expect(page.getByRole("heading", { name: "ADRs" }).first()).toBeVisible();
    await openFilters(page);
    await expect(page.getByRole("textbox", { name: "Name or key" })).toBeVisible();
    await expect(page.getByRole("combobox", { name: "Status" })).toBeVisible();
    await scan(page);
  });

  test("the lens editor dialog has no WCAG A/AA violations", async ({ page }) => {
    await login(page);
    // With the fixture ADR's row on the list: the lens menu is rebuilt when the list lands, which would close a menu opened before.
    await page.goto(`/adrs?q=${adrName}`);
    await expect(page.getByRole("row").filter({ hasText: adrName })).toBeVisible();
    await page.getByRole("button", { name: "Lens actions" }).click();
    await page.getByRole("menuitem", { name: "Save current filters as lens…" }).click();
    const modal = await settledDialog(page);
    await expect(modal.getByRole("textbox", { name: "Name" })).toBeVisible();
    await scan(page, '[role="dialog"]');
  });

  test("a tag category modal has no WCAG A/AA violations", async ({ page }) => {
    await login(page);
    await page.goto("/tags");
    await expect(page.getByRole("heading", { level: 2, name: "Tags" })).toBeVisible();
    await page.getByRole("button", { name: "New category" }).click();
    const modal = await settledDialog(page);
    await expect(modal.getByRole("heading", { name: "New tag category" })).toBeVisible();
    await scan(page, '[role="dialog"]');
  });

  test("a status transition confirmation modal has no WCAG A/AA violations", async ({ page }) => {
    await login(page);
    await page.goto(`/adrs/${adrId}`);
    await expect(page.getByRole("heading", { name: adrName })).toBeVisible();
    await page.getByRole("region", { name: "Status" }).getByRole("button", { name: "Cancel ADR" }).click();
    const modal = await settledDialog(page);
    await expect(modal.getByRole("heading", { name: "Cancel this ADR?" })).toBeVisible();
    await scan(page, '[role="dialog"]');
  });

  test("the participants editor has no WCAG A/AA violations", async ({ page }) => {
    await login(page);
    await page.goto(`/adrs/${adrId}`);
    await expect(page.getByRole("heading", { name: adrName })).toBeVisible();
    await page.getByRole("region", { name: "DACI" }).getByRole("button", { name: "Edit participants", exact: true }).click();
    await expect(page.getByRole("combobox", { name: "Informed" })).toBeVisible();
    await scan(page);
  });

  test("the Discussion tab with entries has no WCAG A/AA violations", async ({ page }) => {
    await login(page);
    await page.goto(`/adrs/${adrId}`);
    await expect(page.getByRole("heading", { name: adrName })).toBeVisible();
    await page.getByRole("tab", { name: /^Discussion/ }).click();
    await expect(page.getByText("Has anyone benchmarked this?")).toBeVisible();
    await expect(page.getByText("Why not a managed queue?")).toBeVisible();
    await scan(page);
  });

  test("the Lifecycle tab has no WCAG A/AA violations", async ({ page }) => {
    await login(page);
    await page.goto(`/adrs/${adrId}`);
    await expect(page.getByRole("heading", { name: adrName })).toBeVisible();
    await page.getByRole("tab", { name: "Lifecycle" }).click();
    await expect(page.getByRole("img", { name: /This ADR is: Problem raised\./ })).toBeVisible();
    await scan(page);
  });

  test("the notification drawer with a notice has no WCAG A/AA violations", async ({ page }) => {
    // The Contributor seat the fixture ADR gave this person is the notice.
    await login(page, recipient.email, recipient.password);
    await page.getByRole("button", { name: /^Notifications \(\d+ unseen\)$/ }).click();
    const drawer = await settledDialog(page);
    await expect(drawer.getByRole("link", { name: /gave you a role on/ })).toBeVisible();
    await scan(page, '[role="dialog"]');
  });
});

// The Applies to states need the stack's fake Toadie (the `e2e` compose profile, e2e/README.md "The fake Toadie"): the tab exists on every ADR
// page only while the integration is on, and a delivered rule gives it records. One activated ADR with a scope, a Driver, an Approver and an
// asset owner who has asked for a waiver; the admin reads them.
test.describe("the Applies to tab and its waivers", () => {
  test.describe.configure({ timeout: 120_000 });
  let admin: APIRequestContext | undefined;
  // The paths to delete, newest first (the ADR, which `raiseAdrFor` puts in front, before the users): the teardown runs whatever step failed.
  const cleanup: string[] = [];
  let adr: { id: number; key: string; name: string };

  test.beforeAll(async () => {
    ({ api: admin } = await apiAsAdmin());
    const driver = await createUserViaApi(admin, "e2e-axe-driver");
    cleanup.unshift(`/api/v1/users/${driver.id}`);
    const approver = await createUserViaApi(admin, "e2e-axe-approver");
    cleanup.unshift(`/api/v1/users/${approver.id}`);
    const requester = await createUserViaApi(admin, "e2e-axe-requester");
    cleanup.unshift(`/api/v1/users/${requester.id}`);
    const cast: Cast = { driver, approver, cleanup };
    adr = await raiseAdrFor(cast, scopeQuery("e2e-axe"));
    await activateFor(cast, adr.id);
    // The asset owner's request, so the waivers section scans with a card in it (the server does not need Toadie to hold the asset yet).
    const { api } = await apiAs(requester.email, requester.password);
    try {
      const sent = await api.post(`/api/v1/adrs/${adr.id}/waivers`, {
        data: { entity: { blueprint: "service", identifier: "payments-api" }, reason: "e2e: payments-api migrates by the end of the quarter.", requestedUntil: "2099-06-30" },
      });
      expect(sent.status(), await sent.text()).toBe(201);
    } finally {
      await api.dispose();
    }
  });
  test.afterAll(async () => {
    await admin?.dispose();
    await deleteViaApi(cleanup);
  });

  /** The admin opens the ADR's Applies to tab and asks again until the fake Toadie holds the rule (the summary's 140 assets are on the page). */
  async function openDelivered(page: Page): Promise<Locator> {
    await login(page);
    await page.goto(`/adrs/${adr.id}`);
    await expect(page.getByRole("heading", { name: adr.name })).toBeVisible();
    await page.getByRole("tab", { name: "Applies to" }).click();
    const tab = appliesToTab(page);
    await refreshUntil(tab, () => expect(tab.getByText(/Assets in scope:\s*140/)).toBeVisible({ timeout: 2_000 }));
    return tab;
  }

  test("the Applies to tab of an ADR whose rule was delivered has no WCAG A/AA violations", async ({ page }) => {
    const tab = await openDelivered(page);
    await expect(tab.getByRole("table", { name: "Assets in scope with their review" })).toBeVisible();
    // The fake derives an automated record whose result went out of date: the line in the warning ink.
    await expect(tab.getByText(/Result out of date since/)).toBeVisible();
    await scan(page);
  });

  test("the waivers section with a request, and the request dialog, have no WCAG A/AA violations", async ({ page }) => {
    const tab = await openDelivered(page);
    // The request seeded above is a card in the section.
    await expect(tab.getByRole("region", { name: "Waivers", exact: true }).getByRole("article", { name: "payments-api (service)" })).toContainText("Requested");
    await scan(page);

    // The request dialog, over the records of the tab.
    await tab.getByRole("button", { name: /^Request waiver ledger-batch/ }).click();
    const modal = await settledDialog(page);
    await expect(modal.getByRole("heading", { name: "Request a waiver" })).toBeVisible();
    await scan(page, '[role="dialog"]');
  });
});
