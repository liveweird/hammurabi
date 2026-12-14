import { describe, expect, test } from "vitest";
import { ApiError } from "../api/http";
import i18n from "../i18n";
import { adrConflict, adrWriteError, conformanceLoadError, isToadieBusy, toadieUnavailableDetail } from "./adrErrors";

const t = i18n.t.bind(i18n);
const problem = (status: number, type?: string) => new ApiError(status, type ? { type, status } : { status });

describe("ADR write errors", () => {
  test("the typed 409s are told apart by their problem type", () => {
    expect(adrConflict(problem(409, "urn:hammurabi:problem:discussion-closed"))).toBe("discussionClosed");
    expect(adrConflict(problem(409, "urn:hammurabi:problem:revision-conflict"))).toBe("revision");
    expect(adrConflict(problem(409, "urn:hammurabi:problem:adr-frozen"))).toBe("frozen");
    expect(adrConflict(problem(409, "urn:hammurabi:problem:illegal-transition"))).toBe("illegalTransition");
    expect(adrConflict(problem(409, "urn:hammurabi:problem:successor-not-accepted"))).toBe("successorNotAccepted");
  });

  test("an unaccepted successor and the accept's own refusals have their words", () => {
    expect(adrWriteError(problem(409, "urn:hammurabi:problem:successor-not-accepted"), t, "transition")).toMatch(/has to accept it first/);
    expect(adrWriteError(problem(404), t, "accept")).toMatch(/not pending any more/);
    expect(adrWriteError(problem(403), t, "accept")).toBe("Your role on this ADR does not allow this.");
  });

  test("an untyped 409, another status or a non-API error is not a typed conflict", () => {
    expect(adrConflict(problem(409))).toBeNull();
    expect(adrConflict(problem(409, "about:blank"))).toBeNull();
    expect(adrConflict(problem(400, "urn:hammurabi:problem:adr-frozen"))).toBeNull();
    expect(adrConflict(new Error("x"))).toBeNull();
  });

  test("each typed conflict has its own words", () => {
    expect(adrWriteError(problem(409, "urn:hammurabi:problem:revision-conflict"), t, "save")).toMatch(/Someone else changed this ADR/);
    expect(adrWriteError(problem(409, "urn:hammurabi:problem:adr-frozen"), t, "save")).toMatch(/frozen/);
    expect(adrWriteError(problem(409, "urn:hammurabi:problem:illegal-transition"), t, "transition")).toMatch(/cannot move there/);
  });

  test("the successor link's three typed refusals each have their own sentence, and none is a stale page", () => {
    const type = (name: string) => `urn:hammurabi:problem:${name}`;
    expect(adrWriteError(problem(409, type("successor-cycle")), t, "supersedes")).toMatch(/would close a loop/);
    expect(adrWriteError(problem(409, type("successor-rival")), t, "supersedes")).toMatch(/already has another successor on its way/);
    expect(adrWriteError(problem(409, type("successor-chain-too-deep")), t, "supersedes")).toMatch(/more than 100 replaced decisions/);
    for (const name of ["successor-cycle", "successor-rival", "successor-chain-too-deep", "predecessor-not-in-force"]) {
      expect(adrConflict(problem(409, type(name))), name).toBeNull();
    }
    // Typed 409s answer by their type whatever status the page expected: a 400 with the same type is not one of them.
    expect(adrWriteError(problem(400, type("successor-cycle")), t, "supersedes")).toMatch(/pick another ADR/);
  });

  test("an untyped 409 is a stale page for every write but create and save (the unique-violation backstops), so it offers the reload", () => {
    for (const kind of ["participants", "tags", "waiver", "transition", "supersedes", "accept", "enforcement"] as const) {
      expect(adrConflict(problem(409), kind), kind).toBe("revision");
      expect(adrConflict(problem(409, "about:blank"), kind), kind).toBe("revision");
    }
    for (const kind of ["create", "save"] as const) expect(adrConflict(problem(409), kind), kind).toBeNull();
    expect(adrConflict(problem(409))).toBeNull();
    expect(adrConflict(problem(403), "participants")).toBeNull();
    // A typed refusal is not a stale page whatever the kind.
    expect(adrConflict(problem(409, "urn:hammurabi:problem:successor-cycle"), "supersedes")).toBeNull();
  });

  test("an activation whose predecessor changed is a stale-page conflict of its own - never the name clash it used to read as", () => {
    const changed = problem(409, "urn:hammurabi:problem:predecessor-changed");
    expect(adrConflict(changed)).toBe("predecessorChanged");
    expect(adrWriteError(changed, t, "transition")).toMatch(/The ADR this one replaces changed while you were making the move/);
    expect(adrWriteError(changed, t, "transition")).not.toMatch(/name already exists/);
  });

  test("an accept on a predecessor that is not in force yet is the typed refusal", () => {
    expect(adrWriteError(problem(409, "urn:hammurabi:problem:predecessor-not-in-force"), t, "accept")).toMatch(/not in force yet/);
  });

  test("a discussion write has its own words: the closed window, the vanished entry and what to check", () => {
    expect(adrWriteError(problem(409, "urn:hammurabi:problem:discussion-closed"), t, "discussion")).toMatch(/status no longer takes this/);
    expect(adrWriteError(problem(404), t, "discussion")).toBe("This entry or its ADR no longer exists.");
    expect(adrWriteError(problem(400), t, "discussion")).toMatch(/at most 10,000 characters/);
  });

  test("a plain 409 is a name clash on create and save only; 403 and 404 have their own words", () => {
    expect(adrWriteError(problem(409), t, "create")).toBe("An ADR with this name already exists.");
    expect(adrWriteError(problem(409), t, "save")).toBe("An ADR with this name already exists.");
    // Every other write's conflicts are typed, so an untyped one can only mean the page is stale - never a name clash.
    for (const kind of ["transition", "supersedes", "accept", "waiver", "participants", "tags"] as const) {
      expect(adrWriteError(problem(409), t, kind), kind).toMatch(/Someone else changed this ADR/);
    }
    expect(adrWriteError(problem(403), t, "save")).toBe("Your role on this ADR does not allow this.");
    expect(adrWriteError(problem(404), t, "save")).toBe("This ADR no longer exists.");
  });

  test("a 429 (the adr-write bucket) says to wait, for every kind of write", () => {
    expect(adrWriteError(problem(429), t, "save")).toBe("Too many requests. Wait a minute and try again.");
    expect(adrWriteError(problem(429), t, "discussion")).toBe("Too many requests. Wait a minute and try again.");
  });

  test("a move to review answers Toadie's typed 429 (its own, our cap, the scope-check bucket) as busy, and its typed 503 as nothing changed", () => {
    expect(adrWriteError(problem(429, "urn:hammurabi:problem:toadie-busy"), t, "transition")).toBe("Toadie is busy, try again in a minute.");
    expect(adrWriteError(problem(429, "urn:hammurabi:problem:toadie-busy"), t, "save")).toBe("Toadie is busy, try again in a minute.");
    expect(adrWriteError(problem(503, "urn:hammurabi:problem:toadie-unavailable"), t, "transition")).toBe(
      "Toadie cannot be used right now, nothing was changed.",
    );
  });

  test("the adr-write bucket's plain 429 is never Toadie's, on a move too", () => {
    expect(adrWriteError(problem(429), t, "transition")).toBe("Too many requests. Wait a minute and try again.");
    expect(adrWriteError(problem(429, "about:blank"), t, "transition")).toBe("Too many requests. Wait a minute and try again.");
    expect(isToadieBusy(problem(429, "urn:hammurabi:problem:toadie-busy"))).toBe(true);
    expect(isToadieBusy(problem(429))).toBe(false);
    expect(isToadieBusy(problem(503, "urn:hammurabi:problem:toadie-busy"))).toBe(false);
    expect(isToadieBusy(new Error("x"))).toBe(false);
  });

  test("a 400 says what to check for the write that failed", () => {
    expect(adrWriteError(problem(400), t, "create")).toMatch(/problem is required/);
    expect(adrWriteError(problem(400), t, "save")).toMatch(/expiry date must not be in the past/);
    expect(adrWriteError(problem(400), t, "transition")).toMatch(/entering review or activation needs/);
    expect(adrWriteError(problem(400), t, "participants")).toMatch(/exactly one Driver/);
    expect(adrWriteError(problem(400), t, "tags")).toMatch(/only tags from the registry/);
    expect(adrWriteError(problem(400), t, "supersedes")).toMatch(/pick another ADR/);
  });

  test("anything else is the status or the network, never the server's text", () => {
    expect(adrWriteError(problem(500), t, "save")).toBe("Save failed (500)");
    expect(adrWriteError(new TypeError("Failed to fetch"), t, "save")).toBe("Save failed. Check your connection and try again.");
  });
});

describe("the enforcement write and the conformance reads", () => {
  const busy = "urn:hammurabi:problem:toadie-busy";
  const unavailable = "urn:hammurabi:problem:toadie-unavailable";

  test("each refusal of the enforcement PUT has its words", () => {
    expect(adrWriteError(problem(400), t, "enforcement")).toMatch(/preview lists them/);
    expect(adrWriteError(problem(403), t, "enforcement")).toBe("Your role on this ADR does not allow this.");
    expect(adrWriteError(problem(404), t, "enforcement")).toBe("This ADR no longer exists.");
    expect(adrWriteError(problem(409, "urn:hammurabi:problem:revision-conflict"), t, "enforcement")).toMatch(/Someone else changed this ADR/);
    expect(adrWriteError(problem(409, "urn:hammurabi:problem:adr-frozen"), t, "enforcement")).toMatch(/frozen/);
    expect(adrWriteError(problem(409), t, "enforcement")).toMatch(/Someone else changed this ADR/);
    expect(adrWriteError(problem(503, unavailable), t, "enforcement")).toBe("Toadie cannot be used right now, nothing was changed.");
    expect(adrWriteError(problem(429, busy), t, "enforcement")).toBe("Toadie is busy, try again in a minute.");
    expect(adrWriteError(problem(429), t, "enforcement")).not.toMatch(/Toadie/);
  });

  test("the server's fixed sentence for an unavailable Toadie is read from the typed 503 only", () => {
    expect(toadieUnavailableDetail(new ApiError(503, { type: unavailable, detail: "Toadie rejected the key" }))).toBe("Toadie rejected the key");
    expect(toadieUnavailableDetail(new ApiError(503, { type: unavailable }))).toBeNull();
    expect(toadieUnavailableDetail(new ApiError(503, { detail: "x" }))).toBeNull();
    expect(toadieUnavailableDetail(new ApiError(429, { type: busy, detail: "x" }))).toBeNull();
    expect(toadieUnavailableDetail(new Error("x"))).toBeNull();
  });

  test("the four typed waiver conflicts have their own words, and every other status of a waiver write is told too", () => {
    const type = (name: string) => `urn:hammurabi:problem:${name}`;
    expect(adrConflict(problem(409, type("waiver-closed")))).toBe("waiverClosed");
    expect(adrConflict(problem(409, type("waiver-duplicate")))).toBe("waiverDuplicate");
    expect(adrConflict(problem(409, type("waiver-request-limit")))).toBe("waiverRequestLimit");
    expect(adrConflict(problem(409, type("waiver-settled")))).toBe("waiverSettled");
    expect(adrWriteError(problem(409, type("waiver-closed")), t, "waiver")).toMatch(/not in force, has no scope/);
    expect(adrWriteError(problem(409, type("waiver-duplicate")), t, "waiver")).toMatch(/already has a waiver request pending/);
    // The request's own cap is told in its own words, never as the in-force cap ("revoke one first") a plain 409 reads as.
    const limit = adrWriteError(problem(409, type("waiver-request-limit")), t, "waiver");
    expect(limit).toMatch(/already have 20 waiver requests pending/);
    expect(limit).not.toMatch(/1,000|Revoke/);
    expect(adrWriteError(problem(409, type("waiver-settled")), t, "waiver")).toMatch(/Someone already decided, withdrew or ended this waiver/);
    // The two caps of an approval are typed too, each in its own words, and neither is a stale page.
    expect(adrWriteError(problem(409, type("waiver-in-force-limit")), t, "waiver")).toMatch(/already has 1,000 waivers in force/);
    expect(adrWriteError(problem(409, type("waiver-set-too-large")), t, "waiver")).toMatch(/outgrow what Toadie accepts/);
    expect(adrConflict(problem(409, type("waiver-in-force-limit")))).toBeNull();
    expect(adrConflict(problem(409, type("waiver-set-too-large")))).toBeNull();
    expect(adrWriteError(problem(400), t, "waiver")).toMatch(/The server refused this/);
    expect(adrWriteError(problem(404), t, "waiver")).toBe("This ADR or waiver no longer exists.");
    expect(adrWriteError(problem(403), t, "waiver")).toBe("Your role on this ADR does not allow this.");
    expect(adrWriteError(problem(429), t, "waiver")).toBe(t("common.error.tooManyRequests"));
  });

  test("a failed read says whose wait or silence it is, and falls back to the usual load sentence", () => {
    expect(conformanceLoadError(problem(429, busy), t)).toBe("Toadie is busy, try again in a minute.");
    expect(conformanceLoadError(problem(503, unavailable), t)).toBe("Toadie cannot be used right now.");
    expect(conformanceLoadError(problem(429), t)).toBe(t("common.error.tooManyRequests"));
    expect(conformanceLoadError(problem(404), t)).toBe(t("common.error.loadFailedStatus", { status: 404 }));
  });
});
