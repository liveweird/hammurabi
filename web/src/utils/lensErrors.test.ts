import { describe, expect, test } from "vitest";
import { ApiError } from "../api/http";
import i18n from "../i18n";
import { lensErrorMessage } from "./lensErrors";

const t = i18n.t.bind(i18n);
const problem = (status: number, type?: string) => new ApiError(status, type ? { type, status } : { status });

describe("lens write errors", () => {
  test("the 51st lens is its own typed 409, apart from a name the caller already uses", () => {
    expect(lensErrorMessage(problem(409, "urn:hammurabi:problem:lens-limit"), t)).toBe("You already keep 50 lenses: delete one before saving another.");
    expect(lensErrorMessage(problem(409), t)).toBe("You already have a lens with this name.");
    expect(lensErrorMessage(problem(409, "about:blank"), t)).toBe("You already have a lens with this name.");
  });

  test("the limit type is read on a 409 only, and the other statuses keep their words", () => {
    expect(lensErrorMessage(problem(400, "urn:hammurabi:problem:lens-limit"), t)).toBe("The lens could not be saved: check the name and the filters.");
    expect(lensErrorMessage(problem(403), t)).toBe("Only the creator can change a shared lens.");
    expect(lensErrorMessage(problem(404), t)).toBe("This lens no longer exists.");
    expect(lensErrorMessage(new TypeError("Failed to fetch"), t)).toBe(t("common.error.saveFailedNetwork"));
  });
});
