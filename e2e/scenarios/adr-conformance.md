# Applies to and the conformance integration (a scope, how it is checked, Toadie's preview and panel)

- **Spec**: [tests/adr-conformance.spec.ts](../tests/adr-conformance.spec.ts)
- **Actors**: the seed administrator, only through the API to create and delete the cast; two throwaway regular users — a Driver and an
  Approver (the Driver also seeds the ADRs through the API)
- **Owns** (exclusive server-side state): its two throwaway users per test (unique `E2E Driver-*` / `E2E Approver-*` names) and the ADRs
  (unique `e2e-adr-*` names) they raise, with the scope text and the rule of each — all deleted through the API after each test, the ADRs
  first. The **fake Toadie** the stack runs keeps one rule per ADR key and has no other state; a marker in a test's own scope text picks the
  behaviour, so no test touches another's (`e2e/README.md` "The fake Toadie"). Needs the `e2e` compose profile and its env file; the stack of
  the other specs is the same stack.

## Scenario: a Driver sets the scope and the enforcement, previews what the scope matches, and sees the problem a query has

1. A complete draft ADR is raised through the API. The Driver signs in, opens it and clicks the **Applies to** tab.
   - *Expected*: "This ADR has no scope. It is an ordinary ADR and nothing is checked."
2. They click **Edit** and type a scope query.
   - *Expected*: after a short pause Toadie's preview shows **Matching assets: 140**, **Could not be judged: 9** and a table by blueprint.
3. They change the query to one carrying the `__DIAG__` marker.
   - *Expected*: in place of the counts the preview lists **Problems with the query**: **Unknown blueprint**, "line 1, column 8" and the
     suggestion "Did you mean 'service'?".
4. They put the good query back, choose **Automated check**, name the check and the freshness (7 days) and **Save**.
   - *Expected*: the preview shows the counts again, a toast says "Applies to saved", the view shows the scope text and the check name, and
     the conformance panel says the rule has not been sent yet (a draft's rule is not owed to Toadie).

## Scenario: the Approver reads the scope next to Activate, the rule reaches Toadie, and withdrawing the decision closes it

1. A complete draft ADR with a scope (carrying the `__SLOW_PUSH__` marker, so the rule's delivery is slow enough to see) and an automated
   enforcement is raised through the API. The Driver signs in, opens it and clicks **Send to review**, then signs out.
   - *Expected*: the status reads **In review** (the gate asked the preview and Toadie found no problems).
2. The Approver signs in and opens the ADR.
   - *Expected*: next to the buttons an orange notice "Check what this ADR applies to" shows the WHOLE scope text and "Automated check". In the
     **Applies to** tab the panel says the rule is not sent yet.
3. They click **Activate**.
   - *Expected*: the status reads **Active** and the panel says "Being sent to the conformance service".
4. They press **Refresh** in the panel until the rule is delivered (the delivery loop's tick and the fake's pause: no fixed wait).
   - *Expected*: **Assets in scope: 140**, the seven counts by status (Compliant 112, Non-compliant 9) and "Toadie holds revision N of this rule".
5. They click **Withdraw decision**, give a reason and confirm. They reload the page and open the tab until the closing push has landed.
   - *Expected*: the status reads **Withdrawn**; the panel reads **Assets in scope: 0** and the revision Toadie holds is higher than N.

## Scenario: a Toadie that is down shows the unavailable message with Retry, and keeps the ADR out of review

1. A complete draft ADR with a scope carrying the `__DOWN__` marker and an enforcement is raised through the API. The Driver signs in, opens
   it and clicks **Send to review**.
   - *Expected*: "Toadie cannot be used right now, nothing was changed." and the status is not **In review**.
2. They open the **Applies to** tab, click **Edit** and **Check scope**.
   - *Expected*: "Toadie cannot be used right now." with a **Retry** button.
3. They click **Retry**.
   - *Expected*: the same message and the button again (Toadie is still down).

## Scenario: a Toadie that rejects the integration key says so at the review gate and in the preview

1. A complete draft ADR with a scope carrying the `__DENY__` marker (the fake answers 401) and an enforcement is raised through the API. The
   Driver signs in, opens it and clicks **Send to review**.
   - *Expected*: "Toadie cannot be used right now, nothing was changed." with the server's sentence "The conformance service rejected this
     deployment's integration key: an administrator has to check the key and its permissions"; the status is not **In review**.
2. They open the **Applies to** tab, click **Edit** and **Check scope**.
   - *Expected*: the same sentence under "Toadie cannot be used right now.", with a **Retry** button; no text of Toadie's and no key.

## Scenario: the records of a manual rule say who reviewed what and what is overdue, with the evidence link and the links into Toadie

1. A complete draft ADR with a scope and a **manual** enforcement (a person checks every 90 days) is raised through the API, sent to review
   by the Driver and activated by the Approver (also through the API). The Driver signs in, opens it, clicks the **Applies to** tab and
   presses **Refresh** until the rule is delivered (no fixed wait).
   - *Expected*: **Assets in scope: 140**, the line "Stale: the review is overdue" under the counts, and a link "Open this rule in Toadie"
     to `{TOADIE_BROWSER_URL}/ontology/conformance/{key}`.
2. They read the **Assets in scope with their review** table. The fake Toadie answers four records, worst first.
   - *Expected*: in this order `payments-api` (Non-compliant), `ledger-batch` (Stale), `notify-worker` (Unknown), `ledger-api` (Compliant).
3. They read the Non-compliant row.
   - *Expected*: the verdict **Failed**, "by Rita Reviewer", an **Evidence (evidence.e2e.test)** link to the https address that opens in a new
     tab with `noopener` (its host is on the e2e env's `TOADIE_EVIDENCE_HOSTS`), the asset's name linking to
     `{TOADIE_BROWSER_URL}/entities/311/edit`, and "Review due in N days".
4. They read the Stale, the Unknown and the Compliant rows.
   - *Expected*: Stale: **Passed**, "by Sam Auditor" and "Review overdue by 3 days" (the text follows the status, so the count may read 4
     across midnight UTC); Unknown: no review text and no evidence; Compliant: "by Alex Reviewer".
5. They choose **Stale** in the Status filter.
   - *Expected*: the table keeps only `ledger-batch` (the fake honours the filter and pages for real).

## Scenario: the records of an automated rule say which results are fresh, which are out of date and which check errored

1. A complete draft ADR with a scope and an **automated** enforcement (a check runs, results stay fresh for 7 days) is raised through the API,
   sent to review by the Driver and activated by the Approver (also through the API). The Driver signs in, opens it, clicks the **Applies to**
   tab and presses **Refresh** until the rule is delivered (no fixed wait).
   - *Expected*: **Assets in scope: 140** and the line "Stale: the newest result is older than the freshness window" under the counts (never
     the manual "Stale: the review is overdue").
2. They read the **Assets in scope with their review** table. The fake Toadie answers four records, worst first, every date relative to now.
   - *Expected*: in this order `payments-api` (Non-compliant), `ledger-batch` (Stale), `notify-worker` (Unknown), `search-api` (Compliant).
3. They read the Non-compliant row.
   - *Expected*: the verdict **Failed**, "by ci-archunit" and "Fresh until YYYY-MM-DD HH:mm"; no due or overdue review text.
4. They read the Stale row.
   - *Expected*: **Passed** and "Result out of date since YYYY-MM-DD HH:mm" (the wording follows the status), and no "Fresh until".
5. They read the Unknown row.
   - *Expected*: the **Check error** verdict and "by ci-archunit", with no freshness line and no review text.
6. They read the Compliant row.
   - *Expected*: **Passed**, "Fresh until ..." and an **Evidence** link to the https address on `evidence.e2e.test`.

## Scenario: the Driver of an activated ADR is told in the bell and by email what is non-compliant and overdue, and the notice opens Applies to

1. A complete draft ADR with a scope and a manual enforcement is raised, sent to review and activated through the API (Driver, then
   Approver). The rule reaches the fake Toadie on the delivery loop's tick; the next notification sweep reads its summary (9 non-compliant, 6
   stale: the summary fixture) and makes the weekly report, which is mailed in the next digest.
   - *Expected* (polled in Mailpit, no fixed wait, before anything marks the notice seen): a digest to the Driver containing
     "ADR-NNNN: 9 non-compliant, 6 overdue" and the link `/adrs/{id}#applies-to`.
2. The Driver signs in and opens the bell.
   - *Expected*: the notice "ADR-NNNN: 9 non-compliant, 6 overdue".
3. They click the notice.
   - *Expected*: the URL ends with `/adrs/{id}#applies-to` and the **Applies to** tab is the selected one, its panel shown.

## Not covered here (and why)

- The overrides editor's typed and picked adds, validation and bounds, and the legend of each mode mix: the web unit tests (`AdrOverridesEditor`, `AdrEnforcementEditor`, `AdrConformanceRecords`); the journey that adds an override and reads the combined legend, and the waiver journeys, are `adr-waivers.md`.
- A broken scope in the report (`SCOPE_INVALID`) and the report's zero-count silence, the once-per-period rule, the retry after a failed
  read and the preference switch: the server suite (`ConformanceReportsTest`) and the web unit tests.
- Paging past the first page of records: the web unit tests (the fake pages for real, but four rows fit one page of ten).
- The panel's own unavailable state and the amendment of a decision in force (reason, `SCOPE_AMENDED`): the web unit tests and the server
  suite (`AdrEnforcementTest`); the delivery of the rule is covered above through the panel.
- A real Toadie: the joint journey (sync point S2) runs against it later, by hand.
