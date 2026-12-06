# `conformance/v1` contract fixtures

These fixtures are the JSON examples of the Toadie conformance contract (`CONTRACT.md` in this folder, sections 6.3–6.9). Each one is
copied **verbatim**: the code block, dedented, with one trailing newline. Toadie keeps the same files under the same names.
`rule-deleted.json` is `rule.json` with `"revision": 8`, `"status": "WITHDRAWN"` and `"deleted": true` after `status` (change request H-CR-1).
`waivers-response.json` is the 6.5 answer `{ key, revision, applied }` (H-CR-3) and `records-page-exempt.json` is the 6.7 page around one
`EXEMPT` row, whose `waiver` carries the 6.5 waiver without its entity (T-CR-6). `records-page-not-applicable.json` and
`results-request-not-applicable.json` are the A-CR-1 variants of `records-page.json` and `results-request.json` (6.11 says how they differ).

- **Do not edit a fixture to make a test pass.** Changing one changes the contract. Write a change request to the user, who
  coordinates both repositories. `CONTRACT.md` and the fixtures then change together in both repositories, byte-identical.
- The Hammurabi client must produce the request fixtures and parse the response fixtures. They are checked against an in-process
  fake Toadie that answers from these files.
- `CONTRACT.md` is the contract itself; Toadie keeps the same file at the same path.
