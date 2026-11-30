// The grammar of the two names that point at an asset (`{blueprint, identifier}`), a client mirror of the server's
// `infra/validation/EntityGrammar.kt` (design 6.2, Toadie's entity-write grammar). The browser refuses what the server would answer 400 to;
// the server judges every write. Lengths count UTF-16 code units (`String.length`), so a letter outside the Basic Multilingual Plane counts
// as 2: the regex quantifiers count code points under the `u` flag the Unicode letter class needs, hence the separate length bounds.

const MAX_ENTITY_BLUEPRINT_LENGTH = 100;
const MAX_ENTITY_IDENTIFIER_LENGTH = 200;

// ASCII only.
const BLUEPRINT = /^[A-Za-z0-9@_.:/=-]+$/;
// Any Unicode letter, the ASCII digits 0-9 only, and `@ _ . + : \ / = ' -` (the backslash is ONE literal `\`).
const IDENTIFIER = /^[\p{L}0-9@_.+:\\/='-]+$/u;

export function isValidEntityBlueprint(value: string): boolean {
  return value.length >= 1 && value.length <= MAX_ENTITY_BLUEPRINT_LENGTH && BLUEPRINT.test(value);
}

/** `.` and `..` are refused: they are path segments, never names. */
export function isValidEntityIdentifier(value: string): boolean {
  return value.length >= 1 && value.length <= MAX_ENTITY_IDENTIFIER_LENGTH && value !== "." && value !== ".." && IDENTIFIER.test(value);
}
