import { type APIRequestContext, type APIResponse, request as playwrightRequest, type Page } from "@playwright/test";
import { randomUUID } from "node:crypto";
import { BASE_URL } from "../playwright.config";
import {
  accountMenu,
  apiAsAdmin,
  axeViolations,
  createUserViaApi,
  deleteViaApi,
  expect,
  expectScheme,
  login,
  loginViaForm,
  type Scheme,
  signOut,
  test,
} from "./helpers";

// The optional Okta sign-in (1.9.0), against the stub identity provider of the isolated SSO overlay (`e2e/compose.sso.yaml`,
// `e2e/README.md` "Okta sign-in journey"). The default stack has the sign-in off, so `playwright.config.ts` leaves this file out
// unless E2E_SSO=1. Owns: its throwaway users (created through the admin API, deleted in the teardown) and their identity links.
// The axe scans at the end (login page with the provider button, the ADMIN's Single sign-on panel Active and Inactive, light and dark)
// follow `accessibility.spec.ts`: the same tag set (`axeViolations`), no rule waived, a finding is fixed at the token level.

const PROVIDER_HEADING = "Stub identity provider";
const CALLBACK_PATH = "/api/v1/login/sso/callback";
const EXCHANGE_PATH = "/api/v1/login/sso/exchange";
const cleanup: string[] = [];

test.afterEach(async () => {
  await deleteViaApi(cleanup.splice(0));
});

/** A throwaway regular account with a password, registered for the teardown; `subject` links its (unique) provider identity through the API. */
async function seedUser(admin: APIRequestContext, linked: boolean) {
  const user = await createUserViaApi(admin, "e2e-sso");
  cleanup.push(`/api/v1/users/${user.id}`);
  const subject = `e2e-okta-${randomUUID()}`;
  if (linked) {
    const assigned = await admin.put(`/api/v1/users/${user.id}/sso`, { data: { subject } });
    expect(assigned.status(), await assigned.text()).toBe(204);
  }
  return { ...user, subject };
}

/** Press the provider button on the login page and fill the stub's form; `action` is the button it presses. */
async function useProvider(page: Page, email: string, subject: string, action: "Continue" | "Cancel", authenticatedSecondsAgo = 0) {
  await page.getByRole("button", { name: "Sign in with Okta" }).click();
  await expect(page.getByRole("heading", { name: PROVIDER_HEADING })).toBeVisible();
  await page.getByRole("textbox", { name: "Email" }).fill(email);
  await page.getByRole("textbox", { name: "Subject" }).fill(subject);
  await page.getByRole("spinbutton", { name: "Authenticated (seconds ago)" }).fill(String(authenticatedSecondsAgo));
  await page.getByRole("button", { name: action }).click();
}

/** The sign-in alert of the login page, by a fragment of its sentence. */
function loginAlert(page: Page, text: RegExp) {
  return page.getByRole("alert").filter({ hasText: text });
}

/**
 * One Okta attempt driven by hand, as a browser's cookie jar would: the start, the stub's form submitted for `email`/`subject`, the
 * callback, each answer read WITHOUT following the redirect. Returns the jar (the attempt cookie lives in it) and the hand-off code the
 * callback put in the fragment of `/login/sso`.
 */
async function handoffFor(email: string, subject: string): Promise<{ jar: APIRequestContext; code: string }> {
  const jar = await playwrightRequest.newContext({ baseURL: BASE_URL });
  const where = async (response: APIResponse) => {
    expect(response.status(), await response.text()).toBe(302);
    return new URL(response.headers().location ?? "", BASE_URL);
  };
  const authorize = await where(await jar.get("/api/v1/login/sso/start", { maxRedirects: 0 }));
  authorize.pathname = "/authorize/complete";
  authorize.searchParams.set("email", email);
  authorize.searchParams.set("subject", subject);
  authorize.searchParams.set("action", "continue");
  const callback = await where(await jar.get(authorize.toString(), { maxRedirects: 0 }));
  expect(callback.pathname).toBe(CALLBACK_PATH);
  const landing = await where(await jar.get(callback.toString(), { maxRedirects: 0 }));
  expect(landing.pathname).toBe("/login/sso");
  const code = new URLSearchParams(landing.hash.slice(1)).get("code");
  expect(code, "the callback hands the browser a one-time code in the fragment").toMatch(/^[A-Za-z0-9_-]{43}$/);
  return { jar, code: code as string };
}

test("an ADMIN links a user on the edit page and the user signs in with the provider button", async ({ page }) => {
  const { api } = await apiAsAdmin();
  const seen = { fragment: "", urlAtExchange: "" };
  try {
    const user = await seedUser(api, false);

    await login(page);
    await page.goto(`/users/${user.id}/edit`);
    await page.getByRole("textbox", { name: "OIDC subject" }).fill(user.subject);
    await page.getByRole("button", { name: "Assign identity" }).click();
    await expect(page.getByText(user.subject, { exact: true })).toBeVisible();
    await signOut(page);
    await expect(page.getByRole("button", { name: "Sign in", exact: true })).toBeVisible();

    // The code rides the callback's redirect in the fragment; the page must have taken it out of the address bar BEFORE it posts it.
    page.on("response", (response) => {
      if (new URL(response.url()).pathname === CALLBACK_PATH) seen.fragment = new URL(response.headers().location ?? "", BASE_URL).hash;
    });
    await page.route(`**${EXCHANGE_PATH}`, async (route) => {
      seen.urlAtExchange = page.url();
      await route.continue();
    });

    // A deep link with a query and a fragment: the guard sends the visitor to /login, and the provider flow brings them back to it.
    await page.goto("/teams?source=sso#directory");
    await expect(page.getByRole("button", { name: "Sign in", exact: true })).toBeVisible();
    await useProvider(page, user.email, user.subject, "Continue");

    await expect(page).toHaveURL(/\/teams\?source=sso#directory$/);
    await expect(page.getByRole("heading", { name: "Teams" })).toBeVisible();
    await expect(accountMenu(page)).toBeVisible();
    await expect.poll(() => page.evaluate(() => localStorage.getItem("hammurabi.auth.userId"))).toBe(String(user.id));

    expect(seen.fragment, "the callback redirected with the code in the fragment").toMatch(/^#code=[A-Za-z0-9_-]{43}$/);
    expect(new URL(seen.urlAtExchange).pathname).toBe("/login/sso");
    expect(seen.urlAtExchange, "the code left the address bar before the exchange went out").not.toContain("code=");
    expect(seen.urlAtExchange).not.toContain("#");
    const code = new URLSearchParams(seen.fragment.slice(1)).get("code") ?? "";
    expect(page.url()).not.toContain(code);
    expect(await page.evaluate(() => JSON.stringify([localStorage, sessionStorage]))).not.toContain(code);
  } finally {
    await api.dispose();
  }
});

test("a user without a linked identity is refused with the not-allowed message", async ({ page }) => {
  const { api } = await apiAsAdmin();
  try {
    const user = await seedUser(api, false);
    await page.goto("/login");
    await useProvider(page, user.email, user.subject, "Continue");

    await expect(loginAlert(page, /not linked to your Okta identity/)).toBeVisible();
    await expect(page).toHaveURL(/\/login$/);
    await expect(page.getByRole("button", { name: "Sign in", exact: true })).toBeVisible();
    await expect(accountMenu(page)).toBeHidden();
  } finally {
    await api.dispose();
  }
});

test("a linked identity whose verified email differs from the account's is refused", async ({ page }) => {
  const { api } = await apiAsAdmin();
  try {
    const user = await seedUser(api, true);
    await page.goto("/login");
    await useProvider(page, `other-${user.email}`, user.subject, "Continue");

    await expect(loginAlert(page, /not linked to your Okta identity/)).toBeVisible();
    await expect(page).toHaveURL(/\/login$/);
    await expect(accountMenu(page)).toBeHidden();
  } finally {
    await api.dispose();
  }
});

test("cancelling at the provider returns to the sign-in page with the cancelled message", async ({ page }) => {
  await page.goto("/login");
  await useProvider(page, "nobody@example.test", "e2e-okta-cancel", "Cancel");

  await expect(loginAlert(page, /Sign-in was cancelled/)).toBeVisible();
  await expect(page).toHaveURL(/\/login$/);
  await expect(page.getByRole("button", { name: "Sign in", exact: true })).toBeVisible();
  await expect(accountMenu(page)).toBeHidden();
});

test("a hand-off code is single use and only the browser that started the attempt can spend it", async () => {
  const { api } = await apiAsAdmin();
  const stranger = await playwrightRequest.newContext({ baseURL: BASE_URL });
  try {
    const user = await seedUser(api, true);
    const { jar, code } = await handoffFor(user.email, user.subject);
    try {
      // Another browser (no attempt cookie) holding a copied code is refused, and the refusal burns nothing.
      expect((await stranger.post(EXCHANGE_PATH, { data: { code } })).status()).toBe(401);
      // Anything but the exact 43-character shape never reaches the store.
      expect((await jar.post(EXCHANGE_PATH, { data: { code: "short" } })).status()).toBe(400);

      // A copy of the browser's cookie jar, taken BEFORE the code is spent: it still holds the genuine attempt cookie, which the first
      // exchange clears from `jar`. Only with it can the replay get past the attempt check and reach the code store.
      const replayer = await playwrightRequest.newContext({ baseURL: BASE_URL, storageState: await jar.storageState() });
      try {
        const exchanged = await jar.post(EXCHANGE_PATH, { data: { code } });
        expect(exchanged.status(), await exchanged.text()).toBe(200);
        expect(((await exchanged.json()) as { userId: number }).userId).toBe(user.id);

        // The same code again is refused: from the genuine browser's cookie, only the single-use store can say no; from the stranger, too.
        expect((await replayer.post(EXCHANGE_PATH, { data: { code } })).status()).toBe(401);
        expect((await jar.post(EXCHANGE_PATH, { data: { code } })).status()).toBe(401);
        expect((await stranger.post(EXCHANGE_PATH, { data: { code } })).status()).toBe(401);
      } finally {
        await replayer.dispose();
      }
    } finally {
      await jar.dispose();
    }
  } finally {
    await stranger.dispose();
    await api.dispose();
  }
});

test("unlinking the identity signs the user out of the session it started", async ({ page }) => {
  const { api } = await apiAsAdmin();
  try {
    const user = await seedUser(api, true);
    await page.goto("/login");
    await useProvider(page, user.email, user.subject, "Continue");
    await expect(page).toHaveURL(/\/my-work$/);
    await expect(accountMenu(page)).toBeVisible();

    const unlinked = await api.delete(`/api/v1/users/${user.id}/sso`);
    expect(unlinked.status(), await unlinked.text()).toBe(204);

    // The session ends at the user's next request; their password is untouched.
    await page.goto("/teams");
    await expect(page.getByRole("button", { name: "Sign in", exact: true })).toBeVisible();
    await expect(page).toHaveURL(/\/login/);
    await loginViaForm(page, user.email, user.password);
    await expect(accountMenu(page)).toBeVisible();
  } finally {
    await api.dispose();
  }
});

test("an identity on an account that became an administrator is shown as inactive, refused at sign-in, and works again after demotion", async ({ page }) => {
  const { api } = await apiAsAdmin();
  try {
    const user = await seedUser(api, true);
    const setRoles = async (roles: string[]) => {
      const updated = await api.put(`/api/v1/users/${user.id}`, { data: { name: user.name, email: user.email, roles } });
      expect(updated.status(), await updated.text()).toBe(204);
    };
    const panel = (text: RegExp | string) => page.getByText(text, { exact: typeof text === "string" });

    await setRoles(["ADMIN"]);
    await login(page);
    await page.goto(`/users/${user.id}/edit`);
    // The identity is kept and shown, as Inactive with its reason; Remove stays available.
    await expect(page.getByText(user.subject, { exact: true })).toBeVisible();
    await expect(panel("Inactive")).toBeVisible();
    await expect(panel(/This account is an administrator\. Administrators sign in with their password\./)).toBeVisible();
    await expect(panel(/The identity is kept: it works again/)).toBeVisible();
    await expect(page.getByRole("button", { name: "Remove identity" })).toBeVisible();
    await signOut(page);

    // The provider sign-in of an administrator is refused with the not-allowed message.
    await page.goto("/login");
    await useProvider(page, user.email, user.subject, "Continue");
    await expect(loginAlert(page, /not linked to your Okta identity/)).toBeVisible();
    await expect(page).toHaveURL(/\/login$/);
    await expect(accountMenu(page)).toBeHidden();

    // Demotion: the same identity is Active again, with no new assignment, and signs in.
    await setRoles([]);
    await login(page);
    await page.goto(`/users/${user.id}/edit`);
    await expect(panel("Active")).toBeVisible();
    await expect(panel("Inactive")).toBeHidden();
    await signOut(page);
    await page.goto("/login");
    await useProvider(page, user.email, user.subject, "Continue");
    await expect(page).toHaveURL(/\/my-work$/);
    await expect(accountMenu(page)).toBeVisible();
  } finally {
    await api.dispose();
  }
});

test("an Okta session warns five minutes before its limit", async ({ page }) => {
  const { api } = await apiAsAdmin();
  try {
    const user = await seedUser(api, true);
    // The page's clock is fake from the first document on (time still flows): the limit is hours away, so the test jumps to it.
    await page.clock.install();
    await page.goto("/login");
    await useProvider(page, user.email, user.subject, "Continue");
    await expect(page).toHaveURL(/\/my-work$/);
    await expect(accountMenu(page)).toBeVisible();

    // The exchange stored when the session ends (the sign-in plus the stack's limit); a fresh session is far from it.
    const end = Number(await page.evaluate(() => localStorage.getItem("hammurabi.auth.sessionExpiresAt")));
    expect(end).toBeGreaterThan(Date.now());
    const notice = page.getByRole("group").filter({ hasText: /Your session ends at/ });
    await expect(notice).toBeHidden();

    // Four minutes before the end: the notice names the end time and offers no way to extend the session.
    const now = await page.evaluate(() => Date.now());
    await page.clock.fastForward(end - now - 4 * 60_000);
    await expect(notice).toBeVisible();
    await expect(notice).toContainText(/Your session ends at \d\d:\d\d/);
    await expect(notice).toContainText("cannot be extended");
    await expect(notice.getByRole("button", { name: "Sign in" })).toHaveCount(0);

    await notice.getByRole("button", { name: "Close" }).click();
    await expect(notice).toBeHidden();
  } finally {
    await api.dispose();
  }
});

test("a provider answer whose authentication is older than the session limit is refused", async ({ page }) => {
  const { api } = await apiAsAdmin();
  try {
    const user = await seedUser(api, true);
    await page.goto("/login");
    // The stub authenticated the person 50,000 seconds ago: older than the 12-hour limit (43,200 s) and its 60 s leeway, as a
    // provider that ignored `max_age` and answered from a stale browser session would.
    await useProvider(page, user.email, user.subject, "Continue", 50_000);

    await expect(loginAlert(page, /Single sign-on failed/)).toBeVisible();
    await expect(page).toHaveURL(/\/login$/);
    await expect(accountMenu(page)).toBeHidden();

    // The same account with a fresh authentication still signs in: only the age was the problem.
    await useProvider(page, user.email, user.subject, "Continue", 0);
    await expect(page).toHaveURL(/\/my-work$/);
    await expect(accountMenu(page)).toBeVisible();
  } finally {
    await api.dispose();
  }
});

test("password sign-in still works while the provider button is offered", async ({ page }) => {
  const { api } = await apiAsAdmin();
  try {
    const user = await seedUser(api, true);
    await page.goto("/login");
    await expect(page.getByRole("button", { name: "Sign in with Okta" })).toBeVisible();
    // A linked account keeps its password; the seeded ADMIN (never linkable) signs in with it too.
    await loginViaForm(page, user.email, user.password);
    await expect(accountMenu(page)).toBeVisible();
    await signOut(page);
    await expect(page.getByRole("button", { name: "Sign in with Okta" })).toBeVisible();
    await loginViaForm(page);
    await expect(accountMenu(page)).toBeVisible();
  } finally {
    await api.dispose();
  }
});

/** The login page of the SSO stack, with the provider button on it, scanned in `scheme`. */
async function scanLoginPage(page: Page, scheme: Scheme) {
  await page.goto("/login");
  await expect(page.getByRole("button", { name: "Sign in", exact: true })).toBeVisible();
  await expect(page.getByRole("button", { name: "Sign in with Okta" })).toBeVisible();
  await expectScheme(page, scheme);
  expect(await axeViolations(page)).toEqual([]);
}

/**
 * The edit page of a linked account as an ADMIN, scanned in `scheme` once the panel shows `state`: Active for a regular account, Inactive
 * (with its reason sentence) for one that became an administrator. The whole page is scanned: the panel has no landmark of its own.
 */
async function scanSsoPanel(page: Page, scheme: Scheme, state: "Active" | "Inactive") {
  const { api } = await apiAsAdmin();
  try {
    const user = await seedUser(api, true);
    if (state === "Inactive") {
      const updated = await api.put(`/api/v1/users/${user.id}`, { data: { name: user.name, email: user.email, roles: ["ADMIN"] } });
      expect(updated.status(), await updated.text()).toBe(204);
    }
    await login(page);
    await page.goto(`/users/${user.id}/edit`);
    await expect(page.getByRole("heading", { name: "Edit user" })).toBeVisible();
    await expect(page.getByText("Single sign-on", { exact: true })).toBeVisible();
    await expect(page.getByText(user.subject, { exact: true })).toBeVisible();
    await expect(page.getByText(state, { exact: true })).toBeVisible();
    if (state === "Inactive") await expect(page.getByText(/This account is an administrator\./)).toBeVisible();
    await expect(page.getByRole("button", { name: "Remove identity" })).toBeVisible();
    await expectScheme(page, scheme);
    expect(await axeViolations(page)).toEqual([]);
  } finally {
    await api.dispose();
  }
}

test("the login page with the Okta button has no WCAG A/AA violations", async ({ page }) => {
  await scanLoginPage(page, "light");
});

test("the Single sign-on panel of a linked user, Active, has no WCAG A/AA violations", async ({ page }) => {
  await scanSsoPanel(page, "light", "Active");
});

test("the Single sign-on panel of a linked administrator, Inactive, has no WCAG A/AA violations", async ({ page }) => {
  await scanSsoPanel(page, "light", "Inactive");
});

test.describe("dark scheme", () => {
  test.use({ colorScheme: "dark" });

  test("the login page with the Okta button has no WCAG A/AA violations in the dark scheme", async ({ page }) => {
    await scanLoginPage(page, "dark");
  });

  test("the Single sign-on panel of a linked user, Active, has no WCAG A/AA violations in the dark scheme", async ({ page }) => {
    await scanSsoPanel(page, "dark", "Active");
  });

  test("the Single sign-on panel of a linked administrator, Inactive, has no WCAG A/AA violations in the dark scheme", async ({ page }) => {
    await scanSsoPanel(page, "dark", "Inactive");
  });
});
