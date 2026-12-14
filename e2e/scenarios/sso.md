# Okta sign-in

- **Spec**: [tests/sso.spec.ts](../tests/sso.spec.ts)
- **Actors**: the seed administrator, throwaway regular users (each a password account, linked to a provider identity or not), and the
  stub identity provider of the isolated SSO overlay (`e2e/compose.sso.yaml`)
- **Owns** (exclusive server-side state): its throwaway users and their identity links; each is deleted through the API in the teardown.
  The file runs only against the overlay (`E2E_SSO=1`, `e2e/README.md` "Okta sign-in journey"): the default stack has the sign-in off.

## Scenario: an ADMIN links a user on the edit page and the user signs in with the provider button

1. The administrator opens the throwaway user's edit page, types an OIDC subject into the Single sign-on panel and presses Assign
   identity, then signs out.
   - *Expected*: the panel shows the assigned subject.
2. The user follows a deep link (`/teams?source=sso#directory`), is sent to the login page, presses **Sign in with Okta** and, at the
   stub provider, enters their email and the assigned subject and presses Continue.
   - *Expected*: the user lands on the deep link with its query and fragment intact, signed in as that account.
3. The test reads what the browser did on the way.
   - *Expected*: the callback redirected to `/login/sso` with a 43-character code in the fragment; by the time the page posts it for the
     exchange the address bar holds `/login/sso` with no fragment and no code; the code is in neither the final URL nor local or
     session storage.

## Scenario: a user without a linked identity is refused with the not-allowed message

1. A throwaway user with no identity presses **Sign in with Okta** and enters their own email and any subject at the stub.
   - *Expected*: the login page shows the not-allowed message (the account is not linked to the provider identity), the URL is the clean
     `/login` (no fragment), the password form is still there and nobody is signed in.

## Scenario: a linked identity whose verified email differs from the account's is refused

1. A user whose identity is linked signs in at the stub with the right subject but a different email.
   - *Expected*: the same not-allowed message on the clean login page, nobody signed in (the subject alone is not enough).

## Scenario: cancelling at the provider returns to the sign-in page with the cancelled message

1. A visitor presses **Sign in with Okta** and presses Cancel on the stub's form.
   - *Expected*: the login page shows the cancelled message on the clean `/login` URL, the password form is offered, nobody is signed in.

## Scenario: a hand-off code is single use and only the browser that started the attempt can spend it

1. A linked user's attempt is driven by hand (start, the stub's form, the callback, no redirect followed) in one cookie jar, which
   yields the code from the fragment of `/login/sso`.
2. A second browser (no attempt cookie) posts the code to the exchange; the first browser posts a malformed code.
   - *Expected*: 401 for the stranger (a copied code is useless without the attempt cookie), 400 for the malformed one.
3. A copy of the first browser's cookie jar is taken (it still holds the genuine attempt cookie), then the first browser posts the real code.
   - *Expected*: 200 with the session of the linked account (the refusals above burned nothing).
4. The same code is posted again from the copy of the jar, from the first browser and from the stranger.
   - *Expected*: 401 each time. The copy carries a genuine attempt cookie, so only the single-use code store can refuse it: a code that
     could be spent twice would fail here.

## Scenario: unlinking the identity signs the user out of the session it started

1. A linked user signs in with the provider button and is on My work; the administrator removes the identity through the API.
2. The user loads another page.
   - *Expected*: the session is over: the login page is shown. The user signs in again with their password and is let in (the password
     was never touched).

## Scenario: an identity on an account that became an administrator is shown as inactive, refused at sign-in, and works again after demotion

1. A linked user is promoted to administrator through the API, and the seed administrator opens that user's edit page.
   - *Expected*: the Single sign-on panel still shows the stored subject, marked **Inactive**, with the sentence that the account is an
     administrator and the note that the identity is kept; **Remove identity** is available.
2. The user (now an administrator) presses **Sign in with Okta** and enters their own email and the stored subject at the stub.
   - *Expected*: the not-allowed message on the clean `/login` URL; nobody is signed in.
3. The user is demoted through the API and the edit page is opened again.
   - *Expected*: the same identity is marked **Active** (no new assignment) and the provider sign-in now lands on My work.

## Scenario: an Okta session warns five minutes before its limit

1. With the page's clock faked from the first document on, a linked user signs in with the provider button and lands on My work.
   - *Expected*: the browser holds the session's end (`hammurabi.auth.sessionExpiresAt`, in the future) and no notice is shown.
2. The test jumps the clock to four minutes before that end.
   - *Expected*: a notice appears saying the session ends at that time (HH:mm), that a single-sign-on session cannot be extended and
     that unsaved work is lost; it has no sign-in button.
3. The user closes the notice.
   - *Expected*: it is gone.

## Scenario: a provider answer whose authentication is older than the session limit is refused

1. A linked user presses **Sign in with Okta**; at the stub they enter their own email and subject and set "Authenticated (seconds
   ago)" to 50,000, older than the 12-hour limit plus its leeway. (Every journey also proves the app sent `max_age`: the stub refuses an
   authorization request without a positive one.)
   - *Expected*: the login page shows the failed message on the clean `/login` URL, nobody is signed in.
2. The same user tries again with a fresh authentication (0 seconds).
   - *Expected*: they land on My work, signed in: only the age was the problem.

## Scenario: password sign-in still works while the provider button is offered

1. The login page of the SSO stack offers **Sign in with Okta** next to the password form; a linked user signs in with their password.
   - *Expected*: they are signed in.
2. The user signs out and the seed administrator (never linkable) signs in with the password.
   - *Expected*: the provider button is still offered on the login page and the administrator is signed in.

## Scenario: the login page with the Okta button has no WCAG A/AA violations

1. A visitor opens `/login` on the SSO stack, where **Sign in with Okta** sits beside the password form (light scheme).
   - *Expected*: both buttons are visible, the page renders in the light scheme, and an axe scan (WCAG 2.0/2.1 A and AA, `color-contrast`
     included, no rule waived: the same tags as `accessibility.spec.ts`) finds no violation.

## Scenario: the Single sign-on panel of a linked user, Active, has no WCAG A/AA violations

1. The administrator opens the edit page of a throwaway account whose identity is linked (light scheme).
   - *Expected*: the Single sign-on panel shows the subject, the **Active** badge and **Remove identity**; the page renders in the light scheme and
     an axe scan of it (the panel has no landmark of its own, so the whole page) finds no violation.

## Scenario: the Single sign-on panel of a linked administrator, Inactive, has no WCAG A/AA violations

1. The administrator opens the edit page of a throwaway account whose identity is linked (the account was made an administrator first) (light scheme).
   - *Expected*: the Single sign-on panel shows the subject, the **Inactive** badge, the sentence "This account is an administrator." and **Remove identity**; the page renders in the light scheme and
     an axe scan of it (the panel has no landmark of its own, so the whole page) finds no violation.

## Scenario: the login page with the Okta button has no WCAG A/AA violations in the dark scheme

1. A visitor opens `/login` on the SSO stack, where **Sign in with Okta** sits beside the password form (dark scheme).
   - *Expected*: both buttons are visible, the page renders in the dark scheme, and an axe scan (WCAG 2.0/2.1 A and AA, `color-contrast`
     included, no rule waived: the same tags as `accessibility.spec.ts`) finds no violation.

## Scenario: the Single sign-on panel of a linked user, Active, has no WCAG A/AA violations in the dark scheme

1. The administrator opens the edit page of a throwaway account whose identity is linked (dark scheme).
   - *Expected*: the Single sign-on panel shows the subject, the **Active** badge and **Remove identity**; the page renders in the dark scheme and
     an axe scan of it (the panel has no landmark of its own, so the whole page) finds no violation.

## Scenario: the Single sign-on panel of a linked administrator, Inactive, has no WCAG A/AA violations in the dark scheme

1. The administrator opens the edit page of a throwaway account whose identity is linked (the account was made an administrator first) (dark scheme).
   - *Expected*: the Single sign-on panel shows the subject, the **Inactive** badge, the sentence "This account is an administrator." and **Remove identity**; the page renders in the dark scheme and
     an axe scan of it (the panel has no landmark of its own, so the whole page) finds no violation.

## Not covered here (and why)

- **The provider's own pages** (a real Okta tenant, its MFA, its session): the stub trusts what is typed; the protocol's edges (state,
  nonce, PKCE, ID-token claims, discovery, the throttles) are the server suite's (`SsoProtocolTest` and its siblings).
- **The absolute session lifetime** (`ssoAt`, `SSO_SESSION_MAX_HOURS`, 1.9.4): the SERVER ending a session after 12 hours is not driveable by a browser journey (a faked page clock does not move the server's); the claim, the cap on both tokens, the refusal past it, `sessionExpiresAt` are `SsoSessionLifetimeTest`'s and `SsoProtocolTest`'s, the boot bound `NumericConfigBoundsTest`'s. The warning five minutes before the end IS a journey (above); the real `401` at the cap and the sign-in notice that follows it (`auth.sessionLimitReached`, picked only after a definitive refresh rejection) are unit-level (`api.test.ts`, `Login.test.tsx`).
- **Production mode** (`https`, the `__Host-` cookie): the overlay is a development stack by design.
