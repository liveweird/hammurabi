// Applies to (1.4.0): a Driver sets the scope and the enforcement of an ADR with Toadie's preview beside the form, the Approver reads the scope
// next to Activate, the rule is delivered to Toadie and its panel fills, and a Toadie that is down or rejects the key is told in words. The
// stack under test runs the e2e profile: a FAKE Toadie (e2e/fake-toadie/server.mjs, README "The fake Toadie") answers from the contract
// fixtures, and a MARKER in the scope text picks the behaviour (no control channel, so these tests stay parallel-safe). The real joint
// journey runs against the real Toadie, not here. The server's rules are the Kotlin suite (`AdrEnforcementTest`, `AdrReviewGateTest`,
// `ToadieSweepTest`, `ConformanceReportsTest`); this asserts what a person SEES and clicks. The MANUAL and AUTOMATED records journeys (1.5.0, 1.6.0 P3) read the fake's four
// derived records and the summary fixture's counts, and need the e2e env's TOADIE_BROWSER_URL, TOADIE_EVIDENCE_HOSTS and the fast
// notification sweep (README "The fake Toadie").
// Owns: its throwaway users (unique `e2e-*` names) and the ADRs they raise, deleted through the API in afterEach (the ADRs first).
import type { APIRequestContext, Page } from "@playwright/test";
import {
  adrRevision,
  apiAs,
  apiAsAdmin,
  completeAdrBody,
  createAdrViaApi,
  createUserViaApi,
  deleteViaApi,
  expect,
  login,
  mailText,
  signOut,
  test,
  transitionViaApi,
  uniqueText,
} from "./helpers";

type Person = Awaited<ReturnType<typeof createUserViaApi>>;

/** The one sentence the server says when Toadie answered 401 or 403 (`AdrScopeCheck.kt`, sync point S1): ours, never Toadie's text. */
const KEY_REJECTED = "The conformance service rejected this deployment's integration key: an administrator has to check the key and its permissions";

/** The origin of Toadie's web app the stack's links point at (`TOADIE_BROWSER_URL` of e2e/fake-toadie/e2e.env): made up, never fetched. */
const TOADIE_BROWSER_URL = "http://toadie.e2e.test:18081";

/** The enforcement a spec asks `raiseAdr` for: a person checks every 90 days, or a runner's check (the default). */
type Enforcement = "AUTOMATED" | "MANUAL";

/** A scope query of this test's own; `marker` is one of the fake's switches (`__DIAG__`, `__DOWN__`, `__DENY__`, `__SLOW_PUSH__`). */
function scopeQuery(label: string, marker = ""): string {
  return `${marker} MATCH (s:service) WHERE s.team = '${label}' RETURN s`.trim();
}

/** The throwaway people of a test and the paths it deletes afterwards (the ADRs it raises are added in front). */
type Cast = { driver: Person; approver: Person; cleanup: string[] };

/** A complete ADR the Driver raised, optionally with a scope and an enforcement, automated unless `mode` says manual (through the API, as a script would). */
async function raiseAdrFor({ driver, approver, cleanup }: Cast, scope?: string, mode: Enforcement = "AUTOMATED"): Promise<{ id: number; key: string; name: string }> {
  const { api } = await apiAs(driver.email, driver.password);
  try {
    const adr = await createAdrViaApi(api, completeAdrBody(approver.id, { name: uniqueText("e2e-adr") }));
    cleanup.unshift(`/api/v1/adrs/${adr.id}`);
    const document = (await (await api.get(`/api/v1/adrs/${adr.id}`)).json()) as { conformanceEnabled: boolean };
    expect(document.conformanceEnabled, "this spec needs the integration ON: start the stack with the e2e profile (e2e/README.md, The fake Toadie)").toBe(true);
    if (scope !== undefined) {
      const saved = await api.put(`/api/v1/adrs/${adr.id}/enforcement`, {
        data: {
          scopeQuery: scope,
          enforcement:
            mode === "MANUAL"
              ? { mode, manual: { cadenceDays: 90, instructions: "Read the runbook and attest that it is current." } }
              : { mode, automated: { checkId: "e2e-archunit", freshnessDays: 7 } },
          overrides: [],
        },
        headers: { "X-Expected-Revision": String(await adrRevision(api, adr.id)) },
      });
      expect(saved.status(), await saved.text()).toBe(204);
    }
    return adr;
  } finally {
    await api.dispose();
  }
}

/** The Driver sends the ADR to review (the gate asks the preview) and the Approver activates it: the rule is owed to Toadie from then on. */
async function activateFor({ driver, approver }: Cast, id: number): Promise<void> {
  const { api: driverApi } = await apiAs(driver.email, driver.password);
  const { api: approverApi } = await apiAs(approver.email, approver.password);
  try {
    await transitionViaApi(driverApi, id, "IN_REVIEW");
    await transitionViaApi(approverApi, id, "ACTIVE");
  } finally {
    await driverApi.dispose();
    await approverApi.dispose();
  }
}

/**
 * The Driver opens the ADR's Applies to tab and presses Refresh until the rule is delivered (the outbox ticks every few seconds; bounded
 * polling, no fixed wait), then reads the tab: the counts are the fake's summary fixture (140 assets).
 */
async function openDeliveredAppliesTo(page: Page, driver: Person, adrId: number) {
  await login(page, driver.email, driver.password);
  await page.goto(`/adrs/${adrId}`);
  await page.getByRole("tab", { name: "Applies to" }).click();
  const tab = page.getByRole("tabpanel", { name: "Applies to" });
  await expect(async () => {
    await tab.getByRole("button", { name: "Refresh" }).click({ timeout: 3_000 });
    await expect(tab.getByText(/Assets in scope:\s*140/)).toBeVisible({ timeout: 2_000 });
  }).toPass({ timeout: 60_000, intervals: [1_000, 2_000] });
  return tab;
}

test.describe("the Applies to tab and the conformance integration", () => {
  let admin: APIRequestContext;
  let driver: Person;
  let approver: Person;
  let cleanup: string[];

  test.beforeEach(async () => {
    ({ api: admin } = await apiAsAdmin());
    driver = await createUserViaApi(admin, "E2E Driver");
    approver = await createUserViaApi(admin, "E2E Approver");
    cleanup = [`/api/v1/users/${approver.id}`, `/api/v1/users/${driver.id}`];
  });

  test.afterEach(async () => {
    await admin.dispose();
    await deleteViaApi(cleanup);
  });

  const cast = () => ({ driver, approver, cleanup });
  const raiseAdr = (scope?: string, mode: Enforcement = "AUTOMATED") => raiseAdrFor(cast(), scope, mode);
  const activateViaApi = (id: number) => activateFor(cast(), id);

  test("a Driver sets the scope and the enforcement, previews what the scope matches, and sees the problem a query has", async ({ page }) => {
    const adr = await raiseAdr();
    await login(page, driver.email, driver.password);
    await page.goto(`/adrs/${adr.id}`);
    await page.getByRole("tab", { name: "Applies to" }).click();
    const tab = page.getByRole("tabpanel", { name: "Applies to" });
    await expect(tab.getByText("This ADR has no scope. It is an ordinary ADR and nothing is checked.")).toBeVisible();

    // The form: typing a scope asks Toadie (after a pause) what it matches.
    await tab.getByRole("button", { name: "Edit" }).click();
    const scope = scopeQuery(adr.key);
    await tab.getByRole("textbox", { name: "Scope query" }).fill(scope);
    await expect(tab.getByText(/Matching assets:\s*140/)).toBeVisible();
    await expect(tab.getByText(/Could not be judged:\s*9/)).toBeVisible();
    await expect(tab.getByRole("table", { name: "By blueprint" })).toBeVisible();

    // A query Toadie cannot validate is a list of problems with the place and the suggestion, in place of the counts.
    await tab.getByRole("textbox", { name: "Scope query" }).fill(scopeQuery(adr.key, "__DIAG__"));
    await expect(tab.getByText("Problems with the query")).toBeVisible();
    await expect(tab.getByText("Unknown blueprint", { exact: true })).toBeVisible();
    await expect(tab.getByText("line 1, column 8")).toBeVisible();
    await expect(tab.getByText("Did you mean 'service'?")).toBeVisible();
    await expect(tab.getByText(/Matching assets:/)).toHaveCount(0);

    // Back to a good query; choose the check and save: one write, the view shows what was stored.
    await tab.getByRole("textbox", { name: "Scope query" }).fill(scope);
    await expect(tab.getByText(/Matching assets:\s*140/)).toBeVisible();
    await tab.getByText("Automated check", { exact: true }).click();
    await tab.getByRole("textbox", { name: "Check name" }).fill("e2e-archunit");
    await tab.getByRole("textbox", { name: /A result counts as fresh for/ }).fill("7");
    await tab.getByRole("button", { name: "Save", exact: true }).click();
    await expect(page.getByText("Applies to saved")).toBeVisible();
    await expect(tab.getByTestId("scope-query")).toHaveText(scope);
    await expect(tab.getByText("e2e-archunit")).toBeVisible();
    // A draft's rule is not owed to Toadie yet: the panel says so instead of asking.
    await expect(tab.getByText(/Not sent to the conformance service yet/)).toBeVisible();
  });

  test("the Approver reads the scope next to Activate, the rule reaches Toadie, and withdrawing the decision closes it", async ({ page }) => {
    // Two page loads, two sweeps of the delivery loop (15 s ticks, the fake holds a push 4 s) and two polls for them.
    test.setTimeout(180_000);
    const adr = await raiseAdr(scopeQuery("e2e-gate", "__SLOW_PUSH__"));

    // The Driver sends it to review: the gate asks Toadie's preview before the move is allowed.
    await login(page, driver.email, driver.password);
    await page.goto(`/adrs/${adr.id}`);
    const status = page.getByRole("region", { name: "Status" });
    await status.getByRole("button", { name: "Send to review" }).click();
    await expect(status.getByText("In review")).toBeVisible();
    await signOut(page);

    // The Approver sees WHAT activating enforces right beside the button, and the panel says it is not owed yet.
    await login(page, approver.email, approver.password);
    await page.goto(`/adrs/${adr.id}`);
    await expect(status.getByText("Check what this ADR applies to")).toBeVisible();
    await expect(status.getByTestId("gate-scope")).toHaveText(scopeQuery("e2e-gate", "__SLOW_PUSH__"));
    await expect(status.getByText("Automated check")).toBeVisible();
    await page.getByRole("tab", { name: "Applies to" }).click();
    const tab = page.getByRole("tabpanel", { name: "Applies to" });
    await expect(tab.getByText(/Not sent to the conformance service yet/)).toBeVisible();

    // Activating owes the rule to Toadie; until the outbox delivers it, the panel says it is on its way.
    await status.getByRole("button", { name: "Activate" }).click();
    await expect(status.getByText("Active", { exact: true })).toBeVisible();
    await expect(tab.getByText(/Being sent to the conformance service/)).toBeVisible();

    // Delivered (a tick of the sweep, up to 15 s, and the fake's 4 s): Refresh until the counts are there. Bounded, no fixed sleeps.
    const counts = tab.getByText(/Assets in scope:\s*140/);
    await expect(async () => {
      await tab.getByRole("button", { name: "Refresh" }).click({ timeout: 3_000 });
      await expect(counts).toBeVisible({ timeout: 2_000 });
    }).toPass({ timeout: 45_000, intervals: [1_000, 2_000] });
    await expect(tab.getByRole("row", { name: /^Compliant\s*112/ })).toBeVisible();
    await expect(tab.getByRole("row", { name: /^Non-compliant\s*9/ })).toBeVisible();
    const revision = async () => Number(/Toadie holds revision (\d+)/.exec(await tab.getByText(/Toadie holds revision/).innerText())?.[1]);
    const delivered = await revision();
    expect(delivered).toBeGreaterThan(0);

    // Withdrawing the decision closes the rule: the push after it carries the newer revision and Toadie closes every record.
    await status.getByRole("button", { name: "Withdraw decision" }).click();
    const withdraw = page.getByRole("dialog", { name: "Withdraw this decision?" });
    await withdraw.getByRole("textbox", { name: "Reason (optional)" }).fill("e2e: the rule is closed again.");
    await withdraw.getByRole("button", { name: "Withdraw decision" }).click();
    await expect(status.getByText("Withdrawn")).toBeVisible();
    // The answer is shown as fetched and the server keeps it a minute, so a person reloads until the closing push has landed.
    await expect(async () => {
      await page.reload();
      await page.getByRole("tab", { name: "Applies to" }).click();
      await expect(tab.getByText(/Assets in scope:\s*0\b/)).toBeVisible({ timeout: 3_000 });
    }).toPass({ timeout: 60_000, intervals: [2_000] });
    expect(await revision()).toBeGreaterThan(delivered);
  });

  test("a Toadie that is down shows the unavailable message with Retry, and keeps the ADR out of review", async ({ page }) => {
    const adr = await raiseAdr(scopeQuery("e2e-down", "__DOWN__"));
    await login(page, driver.email, driver.password);
    await page.goto(`/adrs/${adr.id}`);

    // The review gate cannot ask Toadie: nothing was changed, and the status says so in words.
    const status = page.getByRole("region", { name: "Status" });
    await status.getByRole("button", { name: "Send to review" }).click();
    await expect(page.getByText("Toadie cannot be used right now, nothing was changed.")).toBeVisible();
    await expect(status.getByText("In review")).toHaveCount(0);

    // The preview of the stored scope says the same with a Retry, which asks again (and is told the same while Toadie is down).
    await page.getByRole("tab", { name: "Applies to" }).click();
    const tab = page.getByRole("tabpanel", { name: "Applies to" });
    await tab.getByRole("button", { name: "Edit" }).click();
    await tab.getByRole("button", { name: "Check scope" }).click();
    await expect(tab.getByText("Toadie cannot be used right now.")).toBeVisible();
    const retry = tab.getByRole("button", { name: "Retry" });
    await expect(retry).toBeVisible();
    await retry.click();
    await expect(tab.getByText("Toadie cannot be used right now.")).toBeVisible();
    await expect(retry).toBeEnabled();
  });

  test("a Toadie that rejects the integration key says so at the review gate and in the preview", async ({ page }) => {
    const adr = await raiseAdr(scopeQuery("e2e-deny", "__DENY__"));
    await login(page, driver.email, driver.password);
    await page.goto(`/adrs/${adr.id}`);

    // The review gate says it too, under its own sentence, and moves nothing.
    const status = page.getByRole("region", { name: "Status" });
    await status.getByRole("button", { name: "Send to review" }).click();
    await expect(status.getByText("Toadie cannot be used right now, nothing was changed.")).toBeVisible();
    await expect(status.getByText(KEY_REJECTED)).toBeVisible();
    await expect(status.getByText("In review")).toHaveCount(0);

    await page.getByRole("tab", { name: "Applies to" }).click();
    const tab = page.getByRole("tabpanel", { name: "Applies to" });
    await tab.getByRole("button", { name: "Edit" }).click();
    await tab.getByRole("button", { name: "Check scope" }).click();

    // The sentence names the cause and who must act, whichever of 401 and 403 Toadie answered; no Toadie text, no key.
    await expect(tab.getByText(KEY_REJECTED)).toBeVisible();
    await expect(tab.getByText("Toadie cannot be used right now.")).toBeVisible();
    await expect(tab.getByRole("button", { name: "Retry" })).toBeVisible();
  });

  test("the records of a manual rule say who reviewed what and what is overdue, with the evidence link and the links into Toadie", async ({ page }) => {
    // The activation owes the rule to Toadie; the outbox delivers it on a tick of up to 15 s, then the panel and its records can answer.
    test.setTimeout(150_000);
    const adr = await raiseAdr(scopeQuery("e2e-manual"), "MANUAL");
    await activateViaApi(adr.id);
    const tab = await openDeliveredAppliesTo(page, driver, adr.id);

    // The panel names a manual rule's "stale" for what it is, and links the rule's page in Toadie from the server's own origin.
    await expect(tab.getByText("Stale: the review is overdue")).toBeVisible();
    await expect(tab.getByRole("link", { name: /Open this rule in Toadie/ })).toHaveAttribute("href", `${TOADIE_BROWSER_URL}/ontology/conformance/${adr.key}`);

    // The fake answers four records, worst first: the order is Toadie's, never a client sort.
    const table = tab.getByRole("table", { name: "Assets in scope with their review" });
    await expect(table.getByRole("row")).toHaveCount(5);
    await expect(table.getByRole("row").nth(1)).toContainText("payments-api");
    await expect(table.getByRole("row").nth(2)).toContainText("ledger-batch");
    await expect(table.getByRole("row").nth(3)).toContainText("notify-worker");
    await expect(table.getByRole("row").nth(4)).toContainText("ledger-api");

    // Non-compliant: the failed review, who made it, and its evidence, a link because its host is on the operator's list.
    const failed = table.getByRole("row", { name: /payments-api/ });
    await expect(failed).toContainText("Non-compliant");
    await expect(failed).toContainText("Failed");
    await expect(failed).toContainText("by Rita Reviewer");
    const evidence = failed.getByRole("link", { name: /Evidence/ });
    await expect(evidence).toHaveAttribute("href", "https://evidence.e2e.test/reviews/991");
    await expect(evidence).toHaveAttribute("target", "_blank");
    await expect(evidence).toHaveAttribute("rel", /noopener/);
    await expect(evidence).toContainText("evidence.e2e.test");
    // The asset's name is the way into Toadie's edit page for it, built by the server from its own origin and the numeric id.
    await expect(failed.getByRole("link", { name: /payments-api/ })).toHaveAttribute("href", `${TOADIE_BROWSER_URL}/entities/311/edit`);
    await expect(failed).toContainText(/Review due in \d+ days/);

    // Stale is overdue: the text follows the status and counts the three days.
    const stale = table.getByRole("row", { name: /ledger-batch/ });
    await expect(stale).toContainText("Stale");
    await expect(stale).toContainText("Passed");
    await expect(stale).toContainText("by Sam Auditor");
    await expect(stale).toContainText(/Review overdue by [34] days/);

    // Never reviewed says so, and has nothing to be overdue; the fixture's own row is the compliant one.
    const unknown = table.getByRole("row", { name: /notify-worker/ });
    await expect(unknown).toContainText("Unknown");
    await expect(unknown).not.toContainText(/overdue|due in|Evidence/);
    const compliant = table.getByRole("row", { name: /ledger-api/ });
    await expect(compliant).toContainText("Compliant");
    await expect(compliant).toContainText("by Alex Reviewer");

    // The status filter asks Toadie for just those records (paging and filters are Toadie's).
    await tab.getByRole("combobox", { name: "Status" }).click();
    await page.getByRole("option", { name: "Stale", exact: true }).click();
    await expect(table.getByRole("row")).toHaveCount(2);
    await expect(table.getByRole("row").nth(1)).toContainText("ledger-batch");
  });

  test("the records of an automated rule say which results are fresh, which are out of date and which check errored", async ({ page }) => {
    // The activation owes the rule to Toadie; the outbox delivers it on a tick of up to 15 s, then the panel and its records can answer.
    test.setTimeout(150_000);
    const adr = await raiseAdr(scopeQuery("e2e-automated"));
    await activateViaApi(adr.id);
    const tab = await openDeliveredAppliesTo(page, driver, adr.id);

    // An automated rule's "stale" is an old result, not an overdue review.
    await expect(tab.getByText("Stale: the newest result is older than the freshness window")).toBeVisible();
    await expect(tab.getByText("Stale: the review is overdue")).toHaveCount(0);

    // The fake answers four records, worst first (Toadie's order, never a client sort).
    const table = tab.getByRole("table", { name: "Assets in scope with their review" });
    await expect(table.getByRole("row")).toHaveCount(5);
    await expect(table.getByRole("row").nth(1)).toContainText("payments-api");
    await expect(table.getByRole("row").nth(2)).toContainText("ledger-batch");
    await expect(table.getByRole("row").nth(3)).toContainText("notify-worker");
    await expect(table.getByRole("row").nth(4)).toContainText("search-api");

    // Non-compliant with a fresh result: the failed run, the runner, and until when it counts. No manual wording.
    const failed = table.getByRole("row", { name: /payments-api/ });
    await expect(failed).toContainText("Non-compliant");
    await expect(failed).toContainText("Failed");
    await expect(failed).toContainText("by ci-archunit");
    await expect(failed).toContainText(/Fresh until \d{4}-\d{2}-\d{2} \d{2}:\d{2}/);
    await expect(failed).not.toContainText(/Review due|overdue/);

    // Stale: the text follows the status, so the result reads out of date since the instant it stopped being fresh.
    const stale = table.getByRole("row", { name: /ledger-batch/ });
    await expect(stale).toContainText("Stale");
    await expect(stale).toContainText("Passed");
    await expect(stale).toContainText(/Result out of date since \d{4}-\d{2}-\d{2} \d{2}:\d{2}/);
    await expect(stale).not.toContainText("Fresh until");

    // Unknown because the only report was an error: the warning verdict and the runner, and no freshness line.
    const errored = table.getByRole("row", { name: /notify-worker/ });
    await expect(errored).toContainText("Unknown");
    await expect(errored).toContainText("Check error");
    await expect(errored).toContainText("by ci-archunit");
    await expect(errored).not.toContainText(/Fresh until|out of date|Review/);

    const compliant = table.getByRole("row", { name: /search-api/ });
    await expect(compliant).toContainText("Compliant");
    await expect(compliant).toContainText("Passed");
    await expect(compliant).toContainText(/Fresh until/);
    await expect(compliant.getByRole("link", { name: /Evidence/ })).toHaveAttribute("href", "https://evidence.e2e.test/runs/992");
  });

  test("the Driver of an activated ADR is told in the bell and by email what is non-compliant and overdue, and the notice opens Applies to", async ({ page }) => {
    // The rule is delivered on a tick of up to 15 s, the report follows on the next notification sweep (10 s here; a busy Toadie slot only ends that pass until the next tick), and the digest on the one after.
    test.setTimeout(200_000);
    const adr = await raiseAdr(scopeQuery("e2e-report"), "MANUAL");
    await activateViaApi(adr.id);
    const sentence = `${adr.key}: 9 non-compliant, 6 overdue`;

    // The mail first: a click on the notice would mark it seen, and a notice that is seen is not mailed. The digest names the ADR by its key.
    let text: string | undefined;
    await expect
      .poll(
        async () => {
          text = await mailText(driver.email, (subject) => subject.startsWith("Hammurabi: "));
          return text?.includes(sentence);
        },
        {
          timeout: 140_000,
          intervals: [2_000],
          message: "no conformance report in Mailpit: start the stack with the e2e env file and NOTIFICATIONS_EMAIL_DELAY_SECONDS=0, ...MIN_INTERVAL_SECONDS=0 and NOTIFICATIONS_SWEEP_INTERVAL_SECONDS=10",
        },
      )
      .toBe(true);
    expect(text).toContain(`/adrs/${adr.id}#applies-to`);

    // The bell says the same, and its link opens the ADR on the Applies to tab.
    await login(page, driver.email, driver.password);
    await page.getByRole("button", { name: /^Notifications \(\d+ unseen\)$/ }).click();
    const drawer = page.getByRole("dialog", { name: "Notifications" });
    // .first(): a sweep after a Monday 00:00 UTC period boundary may already have made a second, identical report.
    const notice = drawer.getByRole("link", { name: new RegExp(sentence) }).first();
    await expect(notice).toBeVisible();
    await notice.click();
    await expect(page).toHaveURL(new RegExp(`/adrs/${adr.id}#applies-to$`));
    await expect(page.getByRole("tab", { name: "Applies to", selected: true })).toBeVisible();
    await expect(page.getByRole("tabpanel", { name: "Applies to" })).toBeVisible();
  });
});
