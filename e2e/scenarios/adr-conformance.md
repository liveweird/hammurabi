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
   - *Expected*: **Assets in scope: 140**, the six counts by status (Compliant 112, Non-compliant 9) and "Toadie holds revision N of this rule".
5. They click **Withdraw decision**, give a reason and confirm. They reload the page and open the tab until the closing push has landed.
   - *Expected*: the status reads **Withdrawn**; the panel reads **Assets in scope: 0** and the revision Toadie holds is higher than N.

## Scenario: a Toadie that is down shows the unavailable message with Retry, and keeps the ADR out of review

1. A complete draft ADR with a scope carrying the `__DOWN__` marker and an enforcement is raised through the API. The Driver signs in, opens
   it and clicks **Send to review**.
   - *Expected*: "Toadie is not reachable right now, nothing was changed." and the status is not **In review**.
2. They open the **Applies to** tab, click **Edit** and **Check scope**.
   - *Expected*: "Toadie is not answering right now." with a **Retry** button.
3. They click **Retry**.
   - *Expected*: the same message and the button again (Toadie is still down).

## Scenario: a Toadie that rejects the integration key says so at the review gate and in the preview

1. A complete draft ADR with a scope carrying the `__DENY__` marker (the fake answers 401) and an enforcement is raised through the API. The
   Driver signs in, opens it and clicks **Send to review**.
   - *Expected*: "Toadie is not reachable right now, nothing was changed." with the server's sentence "The conformance service rejected this
     deployment's integration key; an administrator has to check the key and its scope"; the status is not **In review**.
2. They open the **Applies to** tab, click **Edit** and **Check scope**.
   - *Expected*: the same sentence under "Toadie is not answering right now.", with a **Retry** button; no text of Toadie's and no key.

## Not covered here (and why)

- The records list, the overrides editor and links into Toadie: not in 1.4.0's SPA.
- The panel's own unavailable state and the amendment of a decision in force (reason, `SCOPE_AMENDED`): the web unit tests and the server
  suite (`AdrEnforcementTest`); the delivery of the rule is covered above through the panel.
- A real Toadie: the joint journey (sync point S2) runs against it later, by hand.
