// Waivers (1.7.0, needs the `e2e` profile's fake Toadie): an asset owner asks for a waiver from a row of the conformance records, the Approver
// approves it until a day and the requester is told; once the set reaches Toadie (the fake keeps it and shows the asset as EXEMPT, README "The
// fake Toadie") the row reads Exempt. The Approver revokes one and the asset is back to what it was, and a request the Approver rejected is not
// in the set Toadie holds. The server's rules (the move map, the window, the day's bounds, the push and its caps) are the Kotlin suite (`AdrWaiverTest`,
// `AdrWaiverDecisionTest`, `ToadieWaiverPushTest`); this asserts what a person SEES and clicks, and what the fake says came of it.
// Owns: its throwaway users (unique `e2e-*` names) and the ADRs they raise, deleted through the API in afterEach (the ADRs first). The fake Toadie's
// rule and waiver set of each ADR key are that ADR's alone. The four tests share nothing (each builds its own cast in beforeEach and its own ADR
// under its own scope label), so the file runs in parallel mode: its journeys spread over the workers instead of holding one for the sum of them.
import type { APIRequestContext, Locator, Page } from "@playwright/test";
import { activateFor, appliesToTab, openDeliveredAppliesTo, type Person, raiseAdrFor, refreshUntil, scopeQuery } from "./conformance-helpers";
import { apiAs, apiAsAdmin, createUserViaApi, deleteViaApi, expect, login, signOut, test, utcDayFromNow } from "./helpers";

/** The records table of the open Applies to tab, and one asset's row of it (the fake derives four: payments-api, ledger-batch, notify-worker and a compliant one). */
const recordsTable = (tab: Locator) => tab.getByRole("table", { name: "Assets in scope with their review" });
const assetRow = (tab: Locator, identifier: string) => recordsTable(tab).getByRole("row", { name: new RegExp(identifier) });

/** One waiver's card in the Waivers section, named by its asset the way the page names it ("identifier (blueprint)"). */
const waiverCard = (tab: Locator, identifier: string) => tab.getByRole("region", { name: "Waivers", exact: true }).getByRole("article", { name: `${identifier} (service)` });

/** The bell's notice of the signed-in person with `sentence`, clicked: it marks the notice seen and opens the ADR on the section it names. */
async function openNotice(page: Page, sentence: string) {
  await page.getByRole("button", { name: /^Notifications \(\d+ unseen\)$/ }).click();
  await page.getByRole("dialog", { name: "Notifications" }).getByRole("link", { name: new RegExp(sentence) }).first().click();
}

/** A request for the asset `identifier` as `requester`, through the API (the journeys that are not about the request form seed it). */
async function requestViaApi(requester: Person, adrId: number, identifier: string, requestedUntil: string): Promise<void> {
  const { api } = await apiAs(requester.email, requester.password);
  try {
    const sent = await api.post(`/api/v1/adrs/${adrId}/waivers`, {
      data: { entity: { blueprint: "service", identifier }, reason: `e2e: ${identifier} is migrated by the end of the quarter.`, requestedUntil },
    });
    expect(sent.status(), await sent.text()).toBe(201);
  } finally {
    await api.dispose();
  }
}

test.describe("the waivers and overrides of the Applies to tab", () => {
  // Independent tests (see the header): the module-level `let`s below are reassigned by beforeEach in every worker, never read across tests.
  test.describe.configure({ mode: "parallel" });

  let admin: APIRequestContext;
  let driver: Person;
  let approver: Person;
  let requester: Person;
  let cleanup: string[];

  test.beforeEach(async () => {
    ({ api: admin } = await apiAsAdmin());
    driver = await createUserViaApi(admin, "E2E Driver");
    approver = await createUserViaApi(admin, "E2E Approver");
    // The asset's owner: no role on the ADR (anyone signed in may ask; an ordinary user may not approve their own request, and this one decides nothing).
    requester = await createUserViaApi(admin, "E2E Requester");
    cleanup = [`/api/v1/users/${requester.id}`, `/api/v1/users/${approver.id}`, `/api/v1/users/${driver.id}`];
  });

  test.afterEach(async () => {
    await admin.dispose();
    await deleteViaApi(cleanup);
  });

  const cast = () => ({ driver, approver, cleanup });
  const raiseAdr = (scope: string) => raiseAdrFor(cast(), scope);
  const activateViaApi = (id: number) => activateFor(cast(), id);

  test("an asset owner requests a waiver from the records, the Approver approves it until a date, and the asset reads Exempt once the waiver reaches Toadie", async ({ page }) => {
    // The rule is delivered on a tick of the delivery loop (2 s on this stack, up to 15 s elsewhere), the waiver set on a later one, and each wait is a bounded poll.
    test.setTimeout(240_000);
    const adr = await raiseAdrFor(cast(), scopeQuery("e2e-waiver"));
    await activateFor(cast(), adr.id);
    const requestedUntil = utcDayFromNow(20);
    const grantedUntil = utcDayFromNow(10);

    // The requester asks from the row of the asset: it is given, and only the reason and the day are theirs to write.
    let tab = await openDeliveredAppliesTo(page, requester, adr.id);
    const owned = assetRow(tab, "payments-api");
    await expect(owned).toContainText("Non-compliant");
    await owned.getByRole("button", { name: /^Request waiver payments-api/ }).click();
    const request = page.getByRole("dialog", { name: "Request a waiver" });
    await request.getByRole("textbox", { name: /^Reason/ }).fill("e2e: payments-api moves to the new queue by the end of the quarter.");
    await request.getByLabel(/^Needed until/).fill(requestedUntil);
    await request.getByRole("button", { name: "Send request" }).click();
    await expect(page.getByText("Waiver requested", { exact: true })).toBeVisible();
    await expect(request).toBeHidden();

    // The card says it waits, and the requester may only take it back: the decision is not theirs.
    const asked = waiverCard(tab, "payments-api");
    await expect(asked).toContainText("Requested");
    await expect(asked).toContainText("e2e: payments-api moves to the new queue by the end of the quarter.");
    await expect(asked.getByRole("button", { name: /^Withdraw request/ })).toBeVisible();
    await expect(asked.getByRole("button", { name: /^Approve/ })).toHaveCount(0);
    await signOut(page);

    // The Approver is told in the bell, and the notice opens the ADR's waivers; back on My work the request waits for them: the row opens that
    // waiver's card, pinned above the list; they approve from there until an earlier day than the requested one.
    await login(page, approver.email, approver.password);
    await openNotice(page, `${adr.key}: a waiver was requested`);
    await expect(page).toHaveURL(new RegExp(`/adrs/${adr.id}#waivers$`));
    await expect(waiverCard(appliesToTab(page), "payments-api")).toContainText("Requested");
    await page.getByRole("link", { name: "My work" }).click();
    await expect(page).toHaveURL(/\/my-work$/);
    const queue = page.getByRole("region", { name: "Needs your action" }).getByRole("list", { name: "Waiver requests waiting for your decision" });
    const queued = queue.getByRole("listitem").filter({ hasText: adr.key });
    await expect(queued).toHaveCount(1);
    await expect(queued).toContainText("payments-api (service)");
    await expect(queued).toContainText(`Requested by ${requester.name}`);
    await expect(queued).toContainText(`until ${requestedUntil}`);
    await expect(queued).not.toContainText("Can only be rejected");
    // The row leads with the asset's title (the records row sent it along), and names the identifier and blueprint under it.
    await queued.getByRole("link", { name: "Payments API" }).click();
    await expect(page).toHaveURL(new RegExp(`/adrs/${adr.id}/waivers/\\d+$`));
    const pinned = page.getByRole("region", { name: "The waiver you opened" }).getByRole("article", { name: "payments-api (service)" });
    await expect(pinned).toContainText("Requested");
    await pinned.getByRole("button", { name: "Approve payments-api (service)" }).click();
    const decision = page.getByRole("dialog", { name: "Approve the waiver" });
    await decision.getByLabel(/^Exempt until/).fill(grantedUntil);
    await decision.getByRole("textbox", { name: "Note" }).fill("e2e: until the migration window closes.");
    await decision.getByRole("button", { name: "Approve", exact: true }).click();
    await expect(page.getByText("Waiver approved", { exact: true })).toBeVisible();
    await expect(pinned).toContainText("Approved");
    await expect(pinned).toContainText(`Last exempt day: ${grantedUntil}`);
    await signOut(page);

    // The requester is told in the bell with the day granted, and the notice opens the waivers.
    await login(page, requester.email, requester.password);
    await openNotice(page, `${adr.key}: your waiver was approved until ${grantedUntil}`);
    await expect(page).toHaveURL(new RegExp(`/adrs/${adr.id}#waivers$`));
    await expect(page.getByRole("tab", { name: "Applies to", selected: true })).toBeVisible();
    tab = appliesToTab(page);

    // The set is pushed on a tick of the delivery loop: Refresh until Toadie reads the asset as exempt (its status, its place above the compliant one).
    await refreshUntil(tab, () => expect(assetRow(tab, "payments-api")).toContainText("Exempt", { timeout: 2_000 }));
    const table = recordsTable(tab);
    await expect(table.getByRole("row")).toHaveCount(5);
    await expect(table.getByRole("row").nth(3)).toContainText("payments-api");
    await expect(table.getByRole("row").nth(4)).toContainText("search-api");
    const exempt = assetRow(tab, "payments-api");
    await expect(exempt).toContainText("Failed");
    await expect(exempt).not.toContainText(/Fresh until|Review due/);
    // An exempt asset has its waiver already: nothing to ask for.
    await expect(exempt.getByRole("button", { name: /^Request waiver/ })).toHaveCount(0);
    await expect(assetRow(tab, "ledger-batch").getByRole("button", { name: /^Request waiver/ })).toBeVisible();
    // Its last day is on the row, the day the Approver granted (not the day asked for), and the link carries the asset's own names.
    const lastDay = exempt.getByRole("link", { name: new RegExp(`^Exempt until ${grantedUntil} payments-api`) });
    await expect(lastDay).toHaveText(`Exempt until ${grantedUntil}`);
    await expect(assetRow(tab, "ledger-batch").getByRole("link", { name: /^Exempt until/ })).toHaveCount(0);

    // The filter asks Toadie for just the exempt ones.
    await tab.getByRole("combobox", { name: "Status" }).click();
    await page.getByRole("option", { name: "Exempt", exact: true }).click();
    await expect(table.getByRole("row")).toHaveCount(2);
    await expect(table.getByRole("row").nth(1)).toContainText("payments-api");

    // The link opens that waiver's card, pinned above the list on this ADR's page.
    await lastDay.click();
    await expect(page).toHaveURL(new RegExp(`/adrs/${adr.id}/waivers/\\d+$`));
    const opened = page.getByRole("region", { name: "The waiver you opened" }).getByRole("article", { name: "payments-api (service)" });
    await expect(opened).toContainText("Approved");
    await expect(opened).toContainText(`Last exempt day: ${grantedUntil}`);
  });

  test("the Approver revokes a waiver and the asset is no longer exempt, and a rejected request is not in the set Toadie holds", async ({ page }) => {
    // Two pushes of the waiver set (the approval, the revocation) after the rule's, each on a tick of the delivery loop (2 s on this stack).
    test.setTimeout(240_000);
    const adr = await raiseAdrFor(cast(), scopeQuery("e2e-revoke"));
    await activateFor(cast(), adr.id);
    const requestedUntil = utcDayFromNow(20);
    await requestViaApi(requester, adr.id, "payments-api", requestedUntil);
    await requestViaApi(requester, adr.id, "ledger-batch", requestedUntil);

    const tab = await openDeliveredAppliesTo(page, approver, adr.id);
    await expect(waiverCard(tab, "payments-api")).toContainText("Requested");
    await expect(waiverCard(tab, "ledger-batch")).toContainText("Requested");

    // One request is rejected with a note. Nothing about it is owed to Toadie.
    await waiverCard(tab, "ledger-batch").getByRole("button", { name: "Reject ledger-batch (service)" }).click();
    const reject = page.getByRole("dialog", { name: "Reject the waiver" });
    await reject.getByRole("textbox", { name: "Note" }).fill("e2e: ledger-batch is not ready.");
    await reject.getByRole("button", { name: "Reject", exact: true }).click();
    await expect(page.getByText("Waiver rejected", { exact: true })).toBeVisible();
    await expect(waiverCard(tab, "ledger-batch")).toContainText("Rejected");
    await expect(waiverCard(tab, "ledger-batch")).toContainText("e2e: ledger-batch is not ready.");

    // The other is approved up to the requested day (the dialog's default). The set Toadie then holds is built AFTER the rejection, so the
    // asset's row going Exempt shows the push happened, and the rejected asset must still read what it was.
    await waiverCard(tab, "payments-api").getByRole("button", { name: "Approve payments-api (service)" }).click();
    const approve = page.getByRole("dialog", { name: "Approve the waiver" });
    await expect(approve.getByLabel(/^Exempt until/)).toHaveValue(requestedUntil);
    await approve.getByRole("button", { name: "Approve", exact: true }).click();
    await expect(page.getByText("Waiver approved", { exact: true })).toBeVisible();
    await refreshUntil(tab, () => expect(assetRow(tab, "payments-api")).toContainText("Exempt", { timeout: 2_000 }));
    await expect(assetRow(tab, "ledger-batch")).toContainText("Stale");
    await expect(assetRow(tab, "ledger-batch")).not.toContainText("Exempt");

    // Revoking takes the exemption back: the asset reads what Toadie derives for it again (the closing set is empty), and the rejected one never was exempt.
    await waiverCard(tab, "payments-api").getByRole("button", { name: "Revoke payments-api (service)" }).click();
    const revoke = page.getByRole("dialog", { name: "Revoke the waiver" });
    await revoke.getByRole("textbox", { name: "Note" }).fill("e2e: the migration was called off.");
    await revoke.getByRole("button", { name: "Revoke", exact: true }).click();
    await expect(page.getByText("Waiver revoked", { exact: true })).toBeVisible();
    await expect(waiverCard(tab, "payments-api")).toContainText("Revoked");
    await refreshUntil(tab, () => expect(assetRow(tab, "payments-api")).toContainText("Non-compliant", { timeout: 2_000 }));
    await expect(assetRow(tab, "payments-api")).not.toContainText("Exempt");
    await expect(assetRow(tab, "ledger-batch")).toContainText("Stale");
    await expect(assetRow(tab, "ledger-batch")).not.toContainText("Exempt");
    await expect(recordsTable(tab).getByText("Exempt", { exact: true })).toHaveCount(0);
    await signOut(page);

    // The requester was told of both outcomes.
    await login(page, requester.email, requester.password);
    await openNotice(page, `${adr.key}: your waiver was revoked`);
    await expect(page).toHaveURL(new RegExp(`/adrs/${adr.id}#waivers$`));
    await page.getByRole("button", { name: /^Notifications/ }).click();
    await expect(page.getByRole("dialog", { name: "Notifications" }).getByRole("link", { name: new RegExp(`${adr.key}: your waiver request was rejected`) })).toBeVisible();
  });

  test("the Approver extends a waiver in force and the asset stays exempt until the new day", async ({ page }) => {
    // The rule, the approval's set and the extension's set each reach the fake on a tick of the delivery loop (2 s on this stack), and each wait is a bounded poll.
    test.setTimeout(240_000);
    const adr = await raiseAdrFor(cast(), scopeQuery("e2e-extend"));
    await activateFor(cast(), adr.id);
    const firstDay = utcDayFromNow(5);
    const newDay = utcDayFromNow(25);
    await requestViaApi(requester, adr.id, "payments-api", utcDayFromNow(20));

    // The Approver approves it until the first day, and the asset reads Exempt until that day once the set reaches Toadie.
    const tab = await openDeliveredAppliesTo(page, approver, adr.id);
    const card = waiverCard(tab, "payments-api");
    await card.getByRole("button", { name: "Approve payments-api (service)" }).click();
    const approve = page.getByRole("dialog", { name: "Approve the waiver" });
    await approve.getByLabel(/^Exempt until/).fill(firstDay);
    await approve.getByRole("textbox", { name: "Note" }).fill("e2e: until the first window closes.");
    await approve.getByRole("button", { name: "Approve", exact: true }).click();
    await expect(page.getByText("Waiver approved", { exact: true })).toBeVisible();
    await refreshUntil(tab, () => expect(assetRow(tab, "payments-api")).toContainText(`Exempt until ${firstDay}`, { timeout: 2_000 }));

    // Only an approval in force offers Extend: the Approver sets a later last day and a note of their own.
    await expect(card).toContainText(`Last exempt day: ${firstDay}`);
    await expect(card).not.toContainText("Extended by");
    await card.getByRole("button", { name: "Extend payments-api (service)" }).click();
    const extend = page.getByRole("dialog", { name: "Extend the waiver" });
    await extend.getByLabel(/^New last exempt day/).fill(newDay);
    await extend.getByRole("textbox", { name: "Note" }).fill("e2e: the migration window moved.");
    await extend.getByRole("button", { name: "Extend", exact: true }).click();
    await expect(page.getByText("Waiver extended", { exact: true })).toBeVisible();
    await expect(extend).toBeHidden();

    // One card keeps the whole story: the new last day, who extended it and when, and the extension's note apart from the approval's.
    await expect(card).toContainText("Approved");
    await expect(card).toContainText(`Last exempt day: ${newDay}`);
    await expect(card).not.toContainText(`Last exempt day: ${firstDay}`);
    await expect(card).toContainText(new RegExp(`Extended by ${approver.name} on `));
    await expect(card).toContainText(`Extension note by ${approver.name}`);
    await expect(card).toContainText("e2e: the migration window moved.");
    await expect(card).toContainText("e2e: until the first window closes.");

    // The extended set reaches Toadie: the row names the new day, and the asset was exempt all along.
    await refreshUntil(tab, () => expect(assetRow(tab, "payments-api")).toContainText(`Exempt until ${newDay}`, { timeout: 2_000 }));
    await expect(assetRow(tab, "payments-api")).not.toContainText(`Exempt until ${firstDay}`);

    // The ADR's History tells it.
    await expect(page.getByRole("region", { name: "History" }).getByText(`Waiver for payments-api (service) extended until ${newDay}`)).toBeVisible();
    await signOut(page);

    // The requester is told in the bell with the new day, and the notice opens the waivers.
    await login(page, requester.email, requester.password);
    await openNotice(page, `${adr.key}: your waiver was extended until ${newDay}`);
    await expect(page).toHaveURL(new RegExp(`/adrs/${adr.id}#waivers$`));
    await expect(page.getByRole("tab", { name: "Applies to", selected: true })).toBeVisible();
    await expect(waiverCard(appliesToTab(page), "payments-api")).toContainText(`Last exempt day: ${newDay}`);
  });

  test("the Approver gives one asset a manual review under an automated rule, and the panel explains stale for both kinds", async ({ page }) => {
    // The rule is delivered on a tick of the delivery loop (2 s on this stack), the amendment owes Toadie the rule again (another tick), and each wait is a bounded poll.
    test.setTimeout(240_000);
    const adr = await raiseAdr(scopeQuery("e2e-override"));
    await activateViaApi(adr.id);
    // Only the Approver may amend a decision in force (with a reason).
    const tab = await openDeliveredAppliesTo(page, approver, adr.id);
    const table = tab.getByRole("table", { name: "Assets in scope with their review" });
    const asset = (name: RegExp) => table.getByRole("row", { name });

    // Before: every asset is checked by the runner, so "stale" is an old result and the legend says only that.
    await expect(tab.getByText("Stale: the newest result is older than the freshness window", { exact: true })).toBeVisible();
    await expect(asset(/ledger-batch/)).toContainText(/Result out of date since/);

    // The amendment: one asset (typed by name) is reviewed by a person, with the cadence and what they check.
    await tab.getByRole("button", { name: "Edit" }).click();
    await tab.getByRole("textbox", { name: "Blueprint" }).fill("service");
    await tab.getByRole("textbox", { name: "Identifier" }).fill("ledger-batch");
    await tab.getByRole("button", { name: "Add override", exact: true }).click();
    const override = tab.getByRole("group", { name: "ledger-batch (service)" });
    await expect(override).toBeVisible();
    await override.getByRole("textbox", { name: /A person checks every/ }).fill("30");
    await override.getByRole("textbox", { name: "What the person checks" }).fill("Read the ledger runbook and attest that it is current.");
    await tab.getByRole("textbox", { name: /^Reason/ }).fill("e2e: the ledger batch cannot run the automated check.");
    await tab.getByRole("button", { name: "Save", exact: true }).click();
    await expect(page.getByText("Applies to saved")).toBeVisible();
    // The view lists the override with its mode.
    const overrides = tab.getByRole("table", { name: "Per-asset overrides" });
    await expect(overrides.getByRole("row", { name: /ledger-batch/ })).toContainText("Manual check");

    // Once the amended rule reaches Toadie the asset reads as a manual review that is overdue, the others stay automated results, and the
    // legend names both kinds of "stale".
    await refreshUntil(tab, () => expect(asset(/ledger-batch/)).toContainText(/Review overdue by [34] days/, { timeout: 2_000 }));
    await expect(asset(/ledger-batch/)).toContainText("Stale");
    await expect(asset(/ledger-batch/)).not.toContainText(/Result out of date|Fresh until/);
    await expect(asset(/payments-api/)).toContainText(/Fresh until \d{4}-\d{2}-\d{2} \d{2}:\d{2}/);
    await expect(asset(/payments-api/)).not.toContainText(/Review due|overdue/);
    await expect(tab.getByText("Stale: an automated check's newest result is older than its freshness window, or a manual review is overdue", { exact: true })).toBeVisible();
    await expect(tab.getByText("Stale: the newest result is older than the freshness window", { exact: true })).toHaveCount(0);
  });
});
