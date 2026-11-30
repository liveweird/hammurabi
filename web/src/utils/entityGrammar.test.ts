import { describe, expect, test } from "vitest";
import { isValidEntityBlueprint, isValidEntityIdentifier } from "./entityGrammar";

describe("the blueprint grammar", () => {
  test.each(["service", "Service-1", "a@b_c.d:e/f=g-h", "x"])("%s is a blueprint", (value) => expect(isValidEntityBlueprint(value)).toBe(true));

  test.each(["", "has space", "plus+", "back\\slash", "quote'", "łódź", "fullwidth１", "line\nbreak", "trailing\n"])("%j is not a blueprint", (value) =>
    expect(isValidEntityBlueprint(value)).toBe(false),
  );

  test("at most 100 units", () => {
    expect(isValidEntityBlueprint("a".repeat(100))).toBe(true);
    expect(isValidEntityBlueprint("a".repeat(101))).toBe(false);
  });
});

describe("the identifier grammar", () => {
  test.each(["payments-api", "Łódź-Zażółć", "日本語", "a+b", "it's", "a\\b", "a/b=c:d@e_f.g-h", "v1.2", "0"])("%s is an identifier", (value) =>
    expect(isValidEntityIdentifier(value)).toBe(true),
  );

  test.each(["", "has space", "tab\t", "new\nline", "trailing\n", "a,b", "a;b", "a<b", "a&b", 'a"b', "fullwidth１", "emoji😀", "a%b"])(
    "%j is not an identifier",
    (value) => expect(isValidEntityIdentifier(value)).toBe(false),
  );

  test("`.` and `..` are refused, a longer run of dots is not", () => {
    expect(isValidEntityIdentifier(".")).toBe(false);
    expect(isValidEntityIdentifier("..")).toBe(false);
    expect(isValidEntityIdentifier("...")).toBe(true);
    expect(isValidEntityIdentifier("a.")).toBe(true);
  });

  test("lengths count UTF-16 units: a letter outside the BMP counts as 2", () => {
    const astral = "\u{1D49C}"; // MATHEMATICAL SCRIPT CAPITAL A, a letter outside the BMP
    expect(astral).toHaveLength(2);
    expect(isValidEntityIdentifier(astral)).toBe(true);
    expect(isValidEntityIdentifier(astral.repeat(100))).toBe(true); // 200 units
    expect(isValidEntityIdentifier(`${astral.repeat(100)}a`)).toBe(false); // 201 units, though only 101 code points
    expect(isValidEntityIdentifier("a".repeat(200))).toBe(true);
    expect(isValidEntityIdentifier("a".repeat(201))).toBe(false);
  });

  test("a lone surrogate is no letter", () => {
    expect(isValidEntityIdentifier("\uD835")).toBe(false);
  });
});
