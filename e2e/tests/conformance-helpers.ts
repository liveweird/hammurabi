// What the Applies to specs share (`adr-conformance.spec.ts`, `adr-waivers.spec.ts`): raising an ADR with a scope through the API, activating it,
// and opening its panel once the fake Toadie holds the rule (e2e/README.md "The fake Toadie"). Plain functions over the suite's own helpers: they
// hold no state, so two spec files using them never share any.
import type { Locator, Page } from "@playwright/test";
import { adrRevision, apiAs, completeAdrBody, createAdrViaApi, type createUserViaApi, expect, login, transitionViaApi, uniqueText } from "./helpers";

export type Person = Awaited<ReturnType<typeof createUserViaApi>>;

/** The enforcement a spec asks `raiseAdrFor` for: a person checks every 90 days, or a runner's check (the default). */
export type Enforcement = "AUTOMATED" | "MANUAL";

/** The throwaway people of a test and the paths it deletes afterwards (the ADRs it raises are added in front). */
export type Cast = { driver: Person; approver: Person; cleanup: string[] };

/** A scope query of this test's own; `marker` is one of the fake's switches (`__DIAG__`, `__DOWN__`, `__DENY__`, `__SLOW_PUSH__`). */
export function scopeQuery(label: string, marker = ""): string {
  return `${marker} MATCH (s:service) WHERE s.team = '${label}' RETURN s`.trim();
}

/** A complete ADR the Driver raised, optionally with a scope and an enforcement, automated unless `mode` says manual (through the API, as a script would). */
export async function raiseAdrFor({ driver, approver, cleanup }: Cast, scope?: string, mode: Enforcement = "AUTOMATED"): Promise<{ id: number; key: string; name: string }> {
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
export async function activateFor({ driver, approver }: Cast, id: number): Promise<void> {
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

/** The panel of an ADR page's Applies to tab, once the tab is open. */
export const appliesToTab = (page: Page): Locator => page.getByRole("tabpanel", { name: "Applies to" });

/**
 * Presses the panel's always-visible Refresh until `expectation` holds (the outbox ticks every few seconds and the server keeps an answer for up to a
 * minute, so a person asks again: bounded polling, never a fixed wait). `expectation` reads the page; each round gives it 2 s.
 */
export async function refreshUntil(tab: Locator, expectation: () => Promise<void>, timeout = 60_000): Promise<void> {
  await expect(async () => {
    await tab.getByRole("button", { name: "Refresh" }).click({ timeout: 3_000 });
    await expectation();
  }).toPass({ timeout, intervals: [1_000, 2_000] });
}

/**
 * `person` opens the ADR's Applies to tab and presses Refresh until the rule is delivered (the outbox ticks every few seconds; bounded
 * polling, no fixed wait), then reads the tab: the counts are the fake's summary fixture (140 assets).
 */
export async function openDeliveredAppliesTo(page: Page, person: Person, adrId: number): Promise<Locator> {
  await login(page, person.email, person.password);
  await page.goto(`/adrs/${adrId}`);
  await page.getByRole("tab", { name: "Applies to" }).click();
  const tab = appliesToTab(page);
  await refreshUntil(tab, () => expect(tab.getByText(/Assets in scope:\s*140/)).toBeVisible({ timeout: 2_000 }));
  return tab;
}
