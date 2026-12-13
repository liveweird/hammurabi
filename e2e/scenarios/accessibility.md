# Accessibility smoke (axe, WCAG A/AA)

- **Spec**: [tests/accessibility.spec.ts](../tests/accessibility.spec.ts)
- **Actors**: the seed administrator (`admin@hammurabi.local`) for the authenticated pages; an
  anonymous visitor for the login screen
- **Owns** (exclusive server-side state): one fixture team, one fixture ADR (unique `e2e-axe-*` names, with a Contributor
  and two discussion entries) and that Contributor (a throwaway user whose bell holds a notice), created
  through the API before the detail-page block and deleted after it; for the Applies to block a Driver, an Approver
  and an asset owner (throwaway users) with one activated ADR and one waiver request, created before the block and deleted after it; the list/form pages and
  the login screen are read-only

Some titles are template literals (see README.md): one `test()` per page is generated from a list,
so a single scenario section with a placeholder heading stands in for each list; the checker matches
such a section by the fixed words of the template. The other titles are matched verbatim.

## Scenario: login screen has no WCAG A/AA violations

1. An anonymous visitor opens `/login` and waits for the sign-in form.
   - *Expected*: an axe scan (WCAG 2.0/2.1 A+AA, `color-contrast` included) reports zero
     violations.

## Scenario: `<path>` has no WCAG A/AA violations

1. The admin signs in, opens `<path>`, and waits for its heading.
   - *Expected*: an axe scan (same tags) reports zero violations.

The list covers My work, the Decision log, the ADR list and its create form, the Teams list, the Users list and its create form, the ADMIN feature-flags screen,
Change password and the Changelog — see `tests/accessibility.spec.ts`'s `AUTHED_PAGES` list for the current set.

## Scenario: `<name>` has no WCAG A/AA violations

1. The admin signs in and opens one detail page of an API-seeded fixture: the team page, the ADR page, the admin's own edit-user page or
   its user-features page, and waits for that page's heading.
   - *Expected*: an axe scan (same tags) reports zero violations.

## Scenario: `<name>` has no WCAG A/AA violations in the dark scheme

1. The same four detail pages with the dark scheme emulated.
   - *Expected*: `<html>` carries `data-mantine-color-scheme="dark"` and an axe scan (same tags, `color-contrast` included) reports zero violations.

## Scenario: the ADR list with its filter panel open has no WCAG A/AA violations

1. The admin signs in, opens `/adrs`, expands the **Filters** panel and waits for its fields.
   - *Expected*: an axe scan (same tags) of the page with the panel open reports zero violations.

## Scenario: the lens editor dialog has no WCAG A/AA violations

1. The admin signs in, opens the ADR list narrowed to the fixture ADR (so the list has loaded), opens **Lens actions**, chooses
   **Save current filters as lens…** and waits for the dialog to settle at full opacity.
   - *Expected*: an axe scan scoped to the dialog reports zero violations.

## Scenario: a tag category modal has no WCAG A/AA violations

1. The admin signs in, opens `/tags`, clicks **New category** and waits for the dialog to settle.
   - *Expected*: an axe scan scoped to the dialog reports zero violations.

## Scenario: a status transition confirmation modal has no WCAG A/AA violations

1. The admin signs in, opens the fixture ADR, clicks **Cancel ADR** in the Status section and waits for the "Cancel this ADR?" dialog to settle.
   - *Expected*: an axe scan scoped to the dialog reports zero violations (the red confirm button's white label clears 4.5:1).

## Scenario: the participants editor has no WCAG A/AA violations

1. The admin signs in, opens the fixture ADR and clicks **Edit participants** in the DACI section.
   - *Expected*: with the four pickers open in the side panel, an axe scan of the page reports zero violations.

## Scenario: the Discussion tab with entries has no WCAG A/AA violations

1. The admin signs in, opens the fixture ADR and opens the **Discussion** tab, which holds a comment and an open question.
   - *Expected*: both entries show and an axe scan of the page reports zero violations.

## Scenario: the Lifecycle tab has no WCAG A/AA violations

1. The admin signs in, opens the fixture ADR and opens the **Lifecycle** tab.
   - *Expected*: the workflow diagram ("This ADR is: Problem raised.") shows and an axe scan of the page reports zero violations.

## Scenario: the notification drawer with a notice has no WCAG A/AA violations

1. The fixture ADR names a throwaway user Contributor, so that user's bell holds "gave you a role on" notice. They sign in, open the bell and wait for the
   drawer to settle.
   - *Expected*: the notice shows and an axe scan scoped to the drawer reports zero violations.

## Scenario: the reset-password page has no WCAG A/AA violations

1. An anonymous visitor opens `/reset-password` and waits for the "Reset password" heading; the page is scanned. They then open the
   emailed link's page (`/reset-password/confirm` with a well-formed token in the fragment, nothing submitted) and wait for **Set new
   password**; it is scanned too.
   - *Expected*: both scans report zero violations.

## Scenario: the not-found page has no WCAG A/AA violations

1. The admin signs in and opens a path that does not exist, and waits for the page's heading.
   - *Expected*: an axe scan reports zero violations.

## Scenario: a team editor modal has no WCAG A/AA violations

1. The admin signs in, opens `/teams`, clicks **New team** and waits for the dialog to settle at full opacity.
   - *Expected*: an axe scan scoped to the dialog reports zero violations.

## Scenario: `<path>` has no WCAG A/AA violations in the dark scheme

1. The browser context emulates the dark colour scheme (Playwright `colorScheme: "dark"`; the
   app's `auto` default follows it). The admin signs in, opens `<path>` (the same list as above)
   and waits for its heading.
   - *Expected*: `<html>` carries `data-mantine-color-scheme="dark"` — the scan really runs in the
     dark palette — and an axe scan (same tags, `color-contrast` included) reports zero violations.

## Scenario: login screen has no WCAG A/AA violations in the dark scheme

1. An anonymous visitor with the dark scheme emulated opens `/login` and waits for the sign-in form.
   - *Expected*: the dark scheme is on `<html>` and the axe scan reports zero violations.

## Scenario: the app shell at a mobile width has no WCAG A/AA violations

1. The browser viewport is 390x844. The admin signs in, opens `/my-work` and waits for the attention section.
   - *Expected*: the header's burger is visible with the accessible name "Toggle navigation" (it is
     the only control that opens the nav drawer at this width), `<html>` carries the light scheme
     and an axe scan (same tags, `color-contrast` included) reports zero violations.

## Scenario: the app shell at a mobile width has no WCAG A/AA violations in the dark scheme

1. The same at 390x844 with the dark scheme emulated.
   - *Expected*: the burger is visible by name, `<html>` carries the dark scheme and the axe scan
     reports zero violations.

## Scenario: the Applies to tab of an ADR whose rule was delivered has no WCAG A/AA violations

1. Needs the stack's fake Toadie. A throwaway Driver raises an ADR with an Approver and a scope through the API and the Approver activates it. The admin signs in,
   opens the ADR, opens the **Applies to** tab and presses **Refresh** (bounded polling) until the summary reads 140 assets.
   - *Expected*: the records table shows, including a "Result out of date since" line, and an axe scan of the page reports zero violations.

## Scenario: the waivers section with a request, and the request dialog, have no WCAG A/AA violations

1. Before the page opens, a throwaway asset owner asks for a waiver for `payments-api` through the API. The admin opens the delivered ADR's **Applies to** tab as above.
   - *Expected*: the Waivers section holds the request's card ("Requested") and an axe scan of the page reports zero violations.
2. The admin clicks **Request waiver ledger-batch** on a record and waits for the dialog to settle.
   - *Expected*: an axe scan scoped to the dialog reports zero violations.

## Not covered here (and why)

- **Interactive journeys mid-flight** (the one-time password reveal, a confirm mid-transition)
  — those need the journey that produces them; covered by their own journey specs where
  reachable through the ordinary flow.
- **The opened mobile nav drawer** — only the closed shell (header + page) is scanned at the phone
  width; the drawer's slide-in transition makes contrast measurement racy.
- **Modals and drawers in the dark scheme** — the dark pass covers the page sets and the four detail pages above, not the overlays.
- **Colour tokens themselves** — the ratios are pinned in `web/src/theme.test.ts`; axe here
  verifies the rendered pages honour them.
