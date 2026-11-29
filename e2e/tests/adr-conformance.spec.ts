// Applies to (1.4.0): a Driver sets the scope and the enforcement of an ADR with Toadie's preview beside the form, the Approver reads the scope
// next to Activate, the rule is delivered to Toadie and its panel fills, and a Toadie that is down or rejects the key is told in words. The
// stack under test runs the e2e profile: a FAKE Toadie (e2e/fake-toadie/server.mjs, README "The fake Toadie") answers from the contract
// fixtures, and a MARKER in the scope text picks the behaviour (no control channel, so these tests stay parallel-safe). The real joint
// journey runs against the real Toadie, not here. The server's rules are the Kotlin suite (`AdrEnforcementTest`, `AdrReviewGateTest`,
// `ToadieSweepTest`); this asserts what a person SEES and clicks.
// Owns: its throwaway users (unique `e2e-*` names) and the ADRs they raise, deleted through the API in afterEach (the ADRs first).
import type { APIRequestContext } from "@playwright/test";
import { adrRevision, apiAs, apiAsAdmin, completeAdrBody, createAdrViaApi, createUserViaApi, deleteViaApi, expect, login, signOut, test, uniqueText } from "./helpers";

type Person = Awaited<ReturnType<typeof createUserViaApi>>;

/** The one sentence the server says when Toadie answered 401 or 403 (`AdrScopeCheck.kt`, sync point S1): ours, never Toadie's text. */
const KEY_REJECTED = "The conformance service rejected this deployment's integration key; an administrator has to check the key and its scope";

/** A scope query of this test's own; `marker` is one of the fake's switches (`__DIAG__`, `__DOWN__`, `__DENY__`, `__SLOW_PUSH__`). */
function scopeQuery(label: string, marker = ""): string {
  return `${marker} MATCH (s:service) WHERE s.team = '${label}' RETURN s`.trim();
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

  /** A complete ADR the Driver raised, optionally with a scope and an automated enforcement (through the API, as a script would). */
  async function raiseAdr(scope?: string): Promise<{ id: number; key: string; name: string }> {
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
            enforcement: { mode: "AUTOMATED", automated: { checkId: "e2e-archunit", freshnessDays: 7 } },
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
    await expect(page.getByText("Toadie is not reachable right now, nothing was changed.")).toBeVisible();
    await expect(status.getByText("In review")).toHaveCount(0);

    // The preview of the stored scope says the same with a Retry, which asks again (and is told the same while Toadie is down).
    await page.getByRole("tab", { name: "Applies to" }).click();
    const tab = page.getByRole("tabpanel", { name: "Applies to" });
    await tab.getByRole("button", { name: "Edit" }).click();
    await tab.getByRole("button", { name: "Check scope" }).click();
    await expect(tab.getByText("Toadie is not answering right now.")).toBeVisible();
    const retry = tab.getByRole("button", { name: "Retry" });
    await expect(retry).toBeVisible();
    await retry.click();
    await expect(tab.getByText("Toadie is not answering right now.")).toBeVisible();
    await expect(retry).toBeEnabled();
  });

  test("a Toadie that rejects the integration key says so at the review gate and in the preview", async ({ page }) => {
    const adr = await raiseAdr(scopeQuery("e2e-deny", "__DENY__"));
    await login(page, driver.email, driver.password);
    await page.goto(`/adrs/${adr.id}`);

    // The review gate says it too, under its own sentence, and moves nothing.
    const status = page.getByRole("region", { name: "Status" });
    await status.getByRole("button", { name: "Send to review" }).click();
    await expect(status.getByText("Toadie is not reachable right now, nothing was changed.")).toBeVisible();
    await expect(status.getByText(KEY_REJECTED)).toBeVisible();
    await expect(status.getByText("In review")).toHaveCount(0);

    await page.getByRole("tab", { name: "Applies to" }).click();
    const tab = page.getByRole("tabpanel", { name: "Applies to" });
    await tab.getByRole("button", { name: "Edit" }).click();
    await tab.getByRole("button", { name: "Check scope" }).click();

    // The sentence names the cause and who must act, whichever of 401 and 403 Toadie answered; no Toadie text, no key.
    await expect(tab.getByText(KEY_REJECTED)).toBeVisible();
    await expect(tab.getByText("Toadie is not answering right now.")).toBeVisible();
    await expect(tab.getByRole("button", { name: "Retry" })).toBeVisible();
  });
});
