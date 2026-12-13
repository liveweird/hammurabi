# Waivers and per-asset overrides (the waivers section and the overrides editor of the Applies to tab)

- **Spec**: [tests/adr-waivers.spec.ts](../tests/adr-waivers.spec.ts)
- **Actors**: the seed administrator, only through the API to create and delete the cast; three throwaway regular users: a Driver, an
  Approver, and a Requester (the asset's owner, with no role on the ADR). The Driver seeds the ADRs through the API.
- **Owns** (exclusive server-side state): its three throwaway users per test (unique `E2E Driver-*` / `E2E Approver-*` / `E2E Requester-*`
  names) and the ADRs (unique `e2e-adr-*` names) they raise, with the scope, the rule, the overrides and the waivers of each, all deleted through
  the API after each test, the ADRs first. The **fake Toadie** keeps the rule and the waiver set of each ADR key and nothing else
  (`e2e/README.md` "The fake Toadie"). Needs the `e2e` compose profile and its env file. The four tests share nothing, so the file runs in
  Playwright's `parallel` mode (`e2e/README.md` "Parallel execution"): they may land on different workers, in any order.

## Scenario: an asset owner requests a waiver from the records, the Approver approves it until a date, and the asset reads Exempt once the waiver reaches Toadie

1. An ADR with a scope and an automated check is raised, sent to review and activated through the API. The Requester signs in, opens the ADR's
   **Applies to** tab and presses **Refresh** until the rule is delivered (no fixed wait).
   - *Expected*: **Assets in scope: 140**; the row of `payments-api` reads **Non-compliant**.
2. They press **Request waiver** on that row, write a reason, choose the day "Needed until" (20 days ahead) and press **Send request**.
   - *Expected*: the toast "Waiver requested"; in the **Waivers** section a card for `payments-api (service)` reads **Requested** with the reason,
     offers **Withdraw request** and no **Approve**. They sign out.
3. The Approver signs in, opens the bell's notice, then goes back to **My work**.
   - *Expected*: the notice "ADR-NNNN: a waiver was requested" opens the ADR at `#waivers` with the request Requested. On My work, under **Needs your action** the list "Waiver requests waiting
     for your decision" has one row for this ADR: the title "Payments API" with `payments-api (service)` under it, "Requested by <the Requester>" and the day asked for, with no
     "Can only be rejected" marker. They open the row's link (the title): the address becomes `/adrs/<id>/waivers/<waiver id>` and the page shows "The
     waiver you opened" with the `payments-api (service)` card, **Requested**, above the Waivers list with the same card **Requested**.
4. They press **Approve** on the pinned card, choose "Exempt until" 10 days ahead (earlier than the requested day), write a note and approve.
   - *Expected*: the toast "Waiver approved"; the card reads **Approved** and "Last exempt day: <that day>". They sign out.
5. The Requester signs in and opens the bell.
   - *Expected*: the notice "ADR-NNNN: your waiver was approved until <that day>"; its click opens the ADR at `#waivers` on the **Applies to** tab.
6. They press **Refresh** until the fake Toadie holds the set (the delivery loop's tick; no fixed wait).
   - *Expected*: the row of `payments-api` reads **Exempt** (with its underlying **Failed** result, no freshness line and no **Request waiver**
     button), and the five table rows read in order `ledger-batch`, `notify-worker`, `payments-api`, `search-api` (Exempt sits just above
     Compliant). Its Waiver cell reads **Exempt until <the day the Approver granted>** as a link (the `ledger-batch` row has none).
7. They choose **Exempt** in the Status filter.
   - *Expected*: only the `payments-api` row remains.
8. They press the **Exempt until <day>** link of that row.
   - *Expected*: the address becomes `/adrs/<id>/waivers/<waiver id>` and the page shows "The waiver you opened" with the `payments-api (service)`
     card, **Approved**, "Last exempt day: <that day>".

## Scenario: the Approver revokes a waiver and the asset is no longer exempt, and a rejected request is not in the set Toadie holds

1. An ADR with a scope and an automated check is activated through the API; the Requester asks for waivers for `payments-api` and `ledger-batch`
   (through the API). The Approver signs in, opens **Applies to** and presses **Refresh** until the rule is delivered.
   - *Expected*: two cards, both **Requested**.
2. They **Reject** the `ledger-batch` request with a note.
   - *Expected*: the toast "Waiver rejected"; the card reads **Rejected** with the note.
3. They **Approve** the `payments-api` request with the day offered (the requested one) and **Refresh** until the fake Toadie holds the set.
   - *Expected*: the toast "Waiver approved"; the `payments-api` row reads **Exempt**. The set was built after the rejection, so the push has
     demonstrably happened, and the `ledger-batch` row still reads **Stale**, never Exempt.
4. They **Revoke** the `payments-api` waiver with a note and **Refresh** until the closing set arrives.
   - *Expected*: the toast "Waiver revoked"; the card reads **Revoked**; the `payments-api` row reads **Non-compliant** again, `ledger-batch` is
     still **Stale** and no row of the table reads Exempt. They sign out.
5. The Requester signs in and opens the bell.
   - *Expected*: the notice "ADR-NNNN: your waiver was revoked" opens the ADR at `#waivers`, and the bell also holds "ADR-NNNN: your waiver
     request was rejected".

## Scenario: the Approver extends a waiver in force and the asset stays exempt until the new day

1. An ADR with a scope and an automated check is activated through the API; the Requester asks for a waiver for `payments-api` (through the API,
   20 days ahead). The Approver signs in, opens **Applies to** and presses **Refresh** until the rule is delivered.
   - *Expected*: one card for `payments-api (service)`, **Requested**.
2. They **Approve** it until 5 days ahead with a note, and press **Refresh** until the fake Toadie holds the set.
   - *Expected*: the toast "Waiver approved"; the `payments-api` row reads **Exempt until <that day>**; the card reads "Last exempt day: <that day>"
     and no "Extended by" line.
3. They press **Extend** on the card, choose "New last exempt day" 25 days ahead, write a note and press **Extend**.
   - *Expected*: the toast "Waiver extended" and the dialog closes. The same card still reads **Approved** and now "Last exempt day: <the new
     day>", "Extended by <the Approver> on <date>", "Extension note by <the Approver>" with the extension's note, and the approval's own note
     is still shown (a separate box).
4. They press **Refresh** until the fake Toadie holds the extended set.
   - *Expected*: the `payments-api` row reads **Exempt until <the new day>** (no longer the first day). The ADR's **History** reads "Waiver
     for payments-api (service) extended until <the new day>". They sign out.
5. The Requester signs in and opens the bell.
   - *Expected*: the notice "ADR-NNNN: your waiver was extended until <the new day>"; its click opens the ADR at `#waivers` on the **Applies to** tab,
     where the card reads "Last exempt day: <the new day>".

## Scenario: the Approver gives one asset a manual review under an automated rule, and the panel explains stale for both kinds

1. An ADR with a scope and an automated check (results fresh for 7 days) is activated through the API. The Approver (the only one who may amend
   a decision in force) opens **Applies to** and presses **Refresh** until the rule is delivered.
   - *Expected*: the legend "Stale: the newest result is older than the freshness window" and, for `ledger-batch`, "Result out of date since ...".
2. They press **Edit**, type the blueprint `service` and the identifier `ledger-batch` under the per-asset overrides and press **Add override**.
   - *Expected*: a group "ledger-batch (service)" appears, in the other mode (a manual check).
3. They fill "A person checks every (days)" (30) and "What the person checks", give the reason of the amendment and **Save**.
   - *Expected*: the toast "Applies to saved"; the view's overrides table lists `ledger-batch` with "Manual check".
4. They press **Refresh** until the amended rule reaches the fake Toadie (the delivery loop's tick; no fixed wait).
   - *Expected*: the `ledger-batch` row reads **Stale** with "Review overdue by 3 days" (4 across midnight UTC) and neither "Result out of date"
     nor "Fresh until"; the `payments-api` row still reads "Fresh until ..." and no review text; the legend now reads "Stale: an automated
     check's newest result is older than its freshness window, or a manual review is overdue".

## Not covered here (and why)

- Waiver expiry (a waiver cannot be dated in the past through the API, and the sweep runs hourly): `AdrWaiverExpiryTest` and the joint
  journey against the real Toadie.
- The waiver expiry reminder (a notice to the requester a few days before the waiver's last day) is clock-driven (a day within the
  reminder window, the hourly pass): `WaiverRemindersTest` and the web unit tests (`notificationText`, the bell, the preferences page).
- The bounds of the forms, the typed 409s (`waiver-closed`, `waiver-duplicate`, `waiver-settled`), the caps and the failing push: the web unit
  tests and the server suite (`AdrWaiverTest`, `ToadieWaiverPushTest`).
- The bounds the fake Toadie checks on the pushed set (README "The fake Toadie") are our reading of the contract's 6.5; the real Toadie settles
  them at the joint journey.
