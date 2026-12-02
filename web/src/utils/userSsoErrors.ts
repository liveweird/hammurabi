import type { TFunction } from "i18next";
import { ApiError } from "../api/http";
import { saveErrorMessage } from "./saveError";

// The three typed 409s of `PUT /users/{id}/sso` (`ProblemTypes.kt`); the answer is told apart by the problem type, never the detail text.
const SSO_DISABLED = "urn:hammurabi:problem:sso-disabled";
const SSO_INELIGIBLE = "urn:hammurabi:problem:sso-ineligible";
const SSO_IDENTITY_CONFLICT = "urn:hammurabi:problem:sso-identity-conflict";

/** One sentence per refusal of an identity assignment: each typed 409 has its own, the rest the usual status vocabulary. */
export function ssoAssignmentErrorMessage(err: unknown, t: TFunction): string {
  if (err instanceof ApiError && err.status === 409) {
    if (err.type === SSO_DISABLED) return t("users.ssoErrorDisabled");
    if (err.type === SSO_INELIGIBLE) return t("users.ssoErrorIneligible");
    if (err.type === SSO_IDENTITY_CONFLICT) return t("users.ssoErrorConflict");
  }
  return saveErrorMessage(err, t, {
    invalid: "users.ssoSubjectInvalid",
    notFound: "users.userGone",
    failedStatus: "users.ssoAssignmentFailedStatus",
    failed: "users.ssoAssignmentFailedNetwork",
  });
}

/** The removal's failures: a 404 means it was already gone (the panel refreshes), the rest the status vocabulary. */
export function ssoRemovalErrorMessage(err: unknown, t: TFunction): string {
  return saveErrorMessage(err, t, {
    notFound: "users.ssoRemovalGone",
    failedStatus: "users.ssoRemovalFailedStatus",
    failed: "users.ssoRemovalFailedNetwork",
  });
}

/** The cached read a typed 409 proves stale: the account's eligibility (`["user", id]`) after `sso-ineligible`, the options after `sso-disabled`. */
export function staleQueryKeyAfter(err: unknown, userId: number): readonly unknown[] | null {
  if (!(err instanceof ApiError) || err.status !== 409) return null;
  if (err.type === SSO_INELIGIBLE) return ["user", userId];
  if (err.type === SSO_DISABLED) return ["loginOptions"];
  return null;
}
