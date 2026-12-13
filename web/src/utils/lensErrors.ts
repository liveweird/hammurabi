import type { TFunction } from "i18next";
import { ApiError } from "../api/http";
import { saveErrorMessage } from "./saveError";

/** The typed 409 of the 51st lens (`ProblemTypes.kt`); a name the caller already uses is a plain `about:blank` 409. */
const LENS_LIMIT = "urn:hammurabi:problem:lens-limit";

/** The fixed words of a failed lens write (409 = the limit of 50 lenses, or a name the caller already uses; 403 = someone else's shared lens). */
export function lensErrorMessage(err: unknown, t: TFunction): string {
  if (err instanceof ApiError && err.status === 409 && err.type === LENS_LIMIT) return t("lenses.error.limit");
  return saveErrorMessage(err, t, {
    forbidden: "lenses.error.forbidden",
    notFound: "lenses.error.gone",
    conflict: "lenses.error.conflict",
    invalid: "lenses.error.invalid",
    failedStatus: "lenses.error.failedStatus",
    failed: "common.error.saveFailedNetwork",
  });
}
