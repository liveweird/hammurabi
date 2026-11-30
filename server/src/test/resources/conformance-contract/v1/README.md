# `conformance/v1` contract fixtures

These fixtures are the JSON examples of the Toadie conformance contract (`ADR-CONFORMANCE-DESIGN.md` section 6, sections 6.3–6.9). Each one is
copied **verbatim**: the code block, dedented, with one trailing newline. Toadie keeps the same files under the same names.
`rule-deleted.json` is `rule.json` with `"revision": 8`, `"status": "WITHDRAWN"` and `"deleted": true` after `status` (change request H-CR-1).
`waivers-response.json` is the 6.5 answer `{ key, revision, applied }` (H-CR-3) and `records-page-exempt.json` is the 6.7 page around one
`EXEMPT` row, whose `waiver` carries the 6.5 waiver without its entity (T-CR-6).

- **Do not edit a fixture to make a test pass.** Changing one changes the contract. Write a change request to the user, who
  coordinates both repositories. The design file and both repositories' fixtures then change together.
- The Hammurabi client must produce the request fixtures and parse the response fixtures. They are checked against an in-process
  fake Toadie that answers from these files.
- The design file is not committed. Read it at `/Users/sebastian/Sources/hammurabi/ADR-CONFORMANCE-DESIGN.md`.
