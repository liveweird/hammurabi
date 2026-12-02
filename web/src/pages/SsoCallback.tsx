import { useEffect, useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import { Link as RouterLink, useLocation, useNavigate } from "react-router-dom";
import { Anchor, Stack } from "@mantine/core";
import { exchangeSsoCode, SessionChangedError, ssoReturnLocation } from "../api/auth";
import { getToken, persistSession } from "../api/session";
import AuthCard from "../components/AuthCard";
import FormErrorAlert from "../components/FormErrorAlert";
import LoadingBlock from "../components/LoadingBlock";
import { notifyAuthChange, signInDestination } from "../auth";
import { saveErrorMessage } from "../utils/saveError";

/**
 * The page the server's callback redirects to (`/login/sso#code=...`), outside RedirectIfAuthed. It takes the one-time
 * hand-off code from the fragment, REMOVES it from the address bar and the history entry (`history.replaceState`) BEFORE the
 * exchange request goes out, and then exchanges it exactly once (including under StrictMode), with no automatic retry.
 */
export default function SsoCallback() {
  const { t } = useTranslation();
  const location = useLocation();
  const navigate = useNavigate();
  const [code] = useState(() => new URLSearchParams(location.hash.slice(1)).get("code") ?? "");
  const [alreadySignedIn] = useState(() => Boolean(getToken()));
  const [error, setError] = useState<string | null>(null);
  const started = useRef(false);
  const mounted = useRef(false);

  useEffect(() => {
    mounted.current = true;
    if (!started.current) {
      started.current = true;
      // Synchronous, before any request: the code must not stay in history or in a later Referer. The router is told too, so
      // its own location stops carrying the fragment (its replace is not synchronous under a data router).
      window.history.replaceState(window.history.state, "", location.pathname);
      navigate({ pathname: location.pathname }, { replace: true });
      if (alreadySignedIn) {
        ssoReturnLocation(true);
        navigate(signInDestination(null), { replace: true });
      } else if (code) {
        exchangeSsoCode(code).then(
          (session) => {
            if (!mounted.current) return;
            // The same mapping as a password sign-in (`/` is My work).
            const destination = signInDestination({ from: ssoReturnLocation(true) ?? undefined });
            persistSession(session);
            notifyAuthChange();
            // The provider flow already crossed a top-level navigation. A native replace keeps this one-time callback out of
            // history and cannot be undone by SessionBoundary's synchronous identity remount.
            window.location.replace(destination);
          },
          (err: unknown) => {
            if (!mounted.current) return;
            if (err instanceof SessionChangedError) {
              navigate("/login", { replace: true });
              return;
            }
            // 401 is the uniform refusal; a 400 (not a 43-character code) and a 404 (Okta sign-in off) are the same dead link.
            setError(
              saveErrorMessage(err, t, {
                unauthorized: "auth.ssoLinkInvalid",
                invalid: "auth.ssoLinkInvalid",
                notFound: "auth.ssoLinkInvalid",
                tooManyRequests: "auth.ssoExchangeThrottled",
                failedStatus: "auth.loginFailedStatus",
                failed: "auth.ssoCallbackFailed",
              }),
            );
          },
        );
      }
    }
    return () => { mounted.current = false; };
  }, [alreadySignedIn, code, location.pathname, navigate, t]);

  const failure = error ?? (code || alreadySignedIn ? null : t("auth.ssoLinkInvalid"));
  return (
    <AuthCard title={t("auth.ssoCallbackTitle")}>
      {failure ? (
        <Stack>
          <FormErrorAlert>{failure}</FormErrorAlert>
          <Anchor component={RouterLink} to="/login" size="sm" ta="center">
            {t("auth.backToSignIn")}
          </Anchor>
        </Stack>
      ) : (
        <LoadingBlock mih={100} />
      )}
    </AuthCard>
  );
}
