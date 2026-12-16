import type { Locator, Page } from "@playwright/test";
import { accountMenu, axeViolations, expect, expectScheme, login, test } from "./helpers";

const REFRESH_PATH = "/api/v1/refresh";

async function settledDialog(page: Page, name?: string | RegExp): Promise<Locator> {
  const dialog = name === undefined ? page.getByRole("dialog") : page.getByRole("dialog", { name });
  await expect(dialog).toBeVisible();
  await expect(dialog).toHaveCSS("opacity", "1");
  return dialog;
}

async function openTutorialLibrary(page: Page): Promise<Locator> {
  await accountMenu(page).click();
  await page.getByRole("menuitem", { name: "Tutorials", exact: true }).click();
  return settledDialog(page, "Tutorials");
}

async function expectTutorialStep(page: Page, current: number, total: number): Promise<Locator> {
  const step = await settledDialog(page);
  await expect(step).toHaveAccessibleName(/\S/);
  await expect(step.getByText(`Step ${current} of ${total}`, { exact: true })).toBeVisible();
  return step;
}

async function tutorialTotal(page: Page): Promise<number> {
  const progress = page.getByRole("dialog").getByText(/^Step 1 of \d+$/);
  await expect(progress).toBeVisible();
  const match = (await progress.textContent())?.match(/of (\d+)$/);
  expect(match).not.toBeNull();
  return Number(match![1]);
}

async function finishTutorial(page: Page, expectedTotal?: number): Promise<void> {
  const total = expectedTotal ?? await tutorialTotal(page);
  for (let current = 1; current < total; current += 1) {
    const step = await expectTutorialStep(page, current, total);
    await step.getByRole("button", { name: "Next", exact: true }).click();
  }
  const last = await expectTutorialStep(page, total, total);
  await last.getByRole("button", { name: "Done", exact: true }).click();
  await expect(page.getByRole("dialog")).toHaveCount(0);
}

async function advanceToIllustration(page: Page, total: number, next: string): Promise<Locator> {
  for (let current = 1; current <= total; current += 1) {
    const step = await settledDialog(page);
    const figure = step.getByRole("figure");
    if (await figure.count() > 0) {
      await expect(page.getByTestId("floater")).toHaveCSS("opacity", "1");
      return figure;
    }
    if (current < total) await step.getByRole("button", { name: next, exact: true }).click();
  }
  throw new Error("tutorial has no illustrated step");
}

test("tutorials explain every navigation section without changing workspace data", async ({ page }) => {
  await login(page);
  const writes: string[] = [];
  page.on("request", (request) => {
    const url = new URL(request.url());
    if (url.pathname.startsWith("/api/v1/") && request.method() !== "GET" && url.pathname !== REFRESH_PATH) {
      writes.push(`${request.method()} ${url.pathname}`);
    }
  });

  // The contextual help, Search and account controls stay ordered and usable at the narrowest
  // supported phone width. The library exposes one guide for every sidebar leaf allowed to an admin.
  await page.setViewportSize({ width: 320, height: 844 });
  const header = page.getByRole("banner");
  const help = header.getByRole("button", { name: "How this page works", exact: true });
  const search = header.getByRole("button", { name: "Search and jump to…", exact: true });
  await expect.poll(async () => {
    const [helpBox, searchBox, accountBox] = await Promise.all([
      help.boundingBox(), search.boundingBox(), accountMenu(page).boundingBox(),
    ]);
    return Boolean(helpBox && searchBox && accountBox &&
      helpBox.x + helpBox.width <= searchBox.x && searchBox.x + searchBox.width <= accountBox.x &&
      accountBox.x + accountBox.width <= 320);
  }).toBe(true);

  let library = await openTutorialLibrary(page);
  const overview = library.getByRole("heading", { name: "Overview", exact: true }).locator("..");
  const administration = library.getByRole("heading", { name: "Administration", exact: true }).locator("..");
  for (const name of ["My work", "Decision log", "ADRs"]) {
    await expect(overview.getByRole("button", { name, exact: true })).toBeVisible();
  }
  for (const name of ["Teams", "Tags", "Users", "Feature flags"]) {
    await expect(administration.getByRole("button", { name, exact: true })).toBeVisible();
  }
  await expect(library.getByRole("button", { name: "Quick app tour", exact: true })).toBeVisible();
  await expect(await axeViolations(page, '[role="dialog"]')).toEqual([]);

  // The same overlay stays accessible under the theme's dark tokens.
  await page.keyboard.press("Escape");
  await page.emulateMedia({ colorScheme: "dark" });
  await expectScheme(page, "dark");
  await openTutorialLibrary(page);
  await expect(await axeViolations(page, '[role="dialog"]')).toEqual([]);
  await page.keyboard.press("Escape");
  await page.emulateMedia({ colorScheme: "light" });
  await expectScheme(page, "light");

  // The overview reveals the mobile navigation for its navigation stop. Pausing preserves that
  // exact step, returns focus, and exposes both resume entry points before completion.
  const quickTourUrl = page.url();
  library = await openTutorialLibrary(page);
  await library.getByRole("button", { name: "Quick app tour", exact: true }).click();
  const quickTotal = await tutorialTotal(page);
  expect(quickTotal).toBeGreaterThanOrEqual(4);
  let quickStep = await expectTutorialStep(page, 1, quickTotal);
  await quickStep.getByRole("button", { name: "Next", exact: true }).click();
  quickStep = await expectTutorialStep(page, 2, quickTotal);
  await expect(page.getByRole("navigation")).toBeVisible();
  await expect.poll(async () => {
    const box = await quickStep.boundingBox();
    return Boolean(box && box.x >= 0 && box.x + box.width <= 320);
  }).toBe(true);
  await quickStep.getByRole("button", { name: "Pause", exact: true }).click();
  await expect(page.getByRole("dialog")).toHaveCount(0);
  await expect(accountMenu(page)).toBeFocused();
  const resumeLauncher = header.getByRole("button", { name: "Resume app tour", exact: true });
  await expect(resumeLauncher).toBeVisible();
  library = await openTutorialLibrary(page);
  await expect(library.getByRole("button", { name: "Resume app tour", exact: true })).toBeVisible();
  await page.keyboard.press("Escape");
  await resumeLauncher.click();
  quickStep = await expectTutorialStep(page, 2, quickTotal);
  await quickStep.getByRole("button", { name: "Back", exact: true }).click();
  await expectTutorialStep(page, 1, quickTotal);
  await finishTutorial(page, quickTotal);
  expect(page.url()).toBe(quickTourUrl);

  // A tutorial chosen from the library navigates to the matching landing page, then begins only
  // after its lazy route has rendered.
  await page.setViewportSize({ width: 1280, height: 800 });
  library = await openTutorialLibrary(page);
  await library.getByRole("button", { name: "Tags", exact: true }).click();
  await expect(page).toHaveURL(/\/tags$/);
  await expect(page.getByRole("heading", { name: "Tags", exact: true })).toBeVisible();
  const tagsTotal = await tutorialTotal(page);
  expect(tagsTotal).toBeGreaterThan(1);
  await finishTutorial(page, tagsTotal);

  // Feature guides cannot pause. Abandon and Escape both discard their place, restore focus, and
  // the next launch always starts again at step one.
  await page.goto("/adrs");
  await expect(page.getByRole("heading", { name: "ADRs", exact: true })).toBeVisible();
  const pageLauncher = header.getByRole("button", { name: "How this page works", exact: true });
  await pageLauncher.click();
  const adrsTotal = await tutorialTotal(page);
  const firstAdrStep = await expectTutorialStep(page, 1, adrsTotal);
  await expect(firstAdrStep.getByRole("button", { name: "Next", exact: true })).toBeFocused();
  await expect(firstAdrStep.getByRole("button", { name: "Pause", exact: true })).toHaveCount(0);
  await firstAdrStep.getByRole("button", { name: "Next", exact: true }).click();
  const secondAdrStep = await expectTutorialStep(page, 2, adrsTotal);
  await secondAdrStep.getByRole("button", { name: "Abandon", exact: true }).click();
  await expect(page.getByRole("dialog")).toHaveCount(0);
  await expect(pageLauncher).toBeFocused();
  await pageLauncher.click();
  await expectTutorialStep(page, 1, adrsTotal);
  await page.keyboard.press("Escape");
  await expect(page.getByRole("dialog")).toHaveCount(0);
  await expect(pageLauncher).toBeFocused();
  await pageLauncher.click();
  await expectTutorialStep(page, 1, adrsTotal);
  const englishFigure = await advanceToIllustration(page, adrsTotal, "Next");
  await expect(englishFigure).toHaveAccessibleName(
    "The ADR lifecycle from problem raised through solution draft and review to an active decision.",
  );
  await expect(await axeViolations(page, '[role="dialog"]')).toEqual([]);
  await page.emulateMedia({ colorScheme: "dark" });
  await expectScheme(page, "dark");
  await expect(await axeViolations(page, '[role="dialog"]')).toEqual([]);
  await page.keyboard.press("Escape");
  await expect(pageLauncher).toBeFocused();

  // The saved browser locale changes the guide controls and the diagram's accessible description,
  // without changing the shared seed administrator's server-side language.
  await page.evaluate(() => localStorage.setItem("hammurabi.lang", "pl"));
  await page.goto("/adrs");
  const polishLauncher = header.getByRole("button", { name: "Jak działa ta strona", exact: true });
  await polishLauncher.click();
  const polishProgress = page.getByRole("dialog").getByText(/^Krok 1 z \d+$/);
  await expect(polishProgress).toBeVisible();
  const polishMatch = (await polishProgress.textContent())?.match(/z (\d+)$/);
  expect(polishMatch).not.toBeNull();
  const polishFigure = await advanceToIllustration(page, Number(polishMatch![1]), "Dalej");
  await expect(polishFigure).toHaveAccessibleName(
    "Cykl życia ADR-u od zgłoszonego problemu, przez szkic rozwiązania i przegląd, do aktywnej decyzji.",
  );
  await expect(polishFigure.getByText("Aktywny", { exact: true })).toBeVisible();
  await page.keyboard.press("Escape");
  await expect(polishLauncher).toBeFocused();

  await page.evaluate(() => localStorage.setItem("hammurabi.lang", "en"));
  await page.emulateMedia({ colorScheme: "light" });

  // Pages outside the sidebar open the library from the same header position.
  await page.goto("/changelog");
  const libraryLauncher = header.getByRole("button", { name: "Tutorials", exact: true });
  await libraryLauncher.click();
  await settledDialog(page, "Tutorials");
  await page.keyboard.press("Escape");
  await expect(libraryLauncher).toBeFocused();

  expect(writes).toEqual([]);
});
