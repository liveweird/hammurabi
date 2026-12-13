import { useQuery } from "@tanstack/react-query";
import { loginOptions } from "../api/auth";
import { getUserSsoIdentity } from "../api/users";

/** What the sign-in page may offer (`sso` null = Okta off): public and constant, shared by the login page and the ADMIN identity panel. */
export function useLoginOptions(enabled = true) {
  return useQuery({ queryKey: ["loginOptions"], queryFn: loginOptions, retry: false, staleTime: 60_000, enabled });
}

/**
 * The Okta identity an ADMIN assigned to a user, under the key the panel's writes invalidate. `gcTime: 0`: the answer carries the
 * account's `inactiveReasons`, which the role and feature-flag pages change without invalidating this key.
 */
export function useUserSsoIdentity(userId: number, enabled = true) {
  return useQuery({ queryKey: ["userSsoIdentity", userId], queryFn: () => getUserSsoIdentity(userId), retry: false, enabled, gcTime: 0 });
}
