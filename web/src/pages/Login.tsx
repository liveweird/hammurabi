import { useEffect, useRef, useState } from "react";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import { Link as RouterLink, useLocation, useNavigate } from "react-router-dom";
import { Alert, Anchor, Button, Center, Divider, PasswordInput, PinInput, Stack, Text, TextInput } from "@mantine/core";
import { isEmail, isNotEmpty, useForm } from "@mantine/form";
import { isMfaChallenge, login, ssoReturnLocation, startSsoLogin, verifyMfa, type MfaChallenge } from "../api/auth";
import { saveErrorMessage } from "../utils/saveError";
import {
  consumeSignedOut,
  notifyAuthChange,
  pendingSignedOut,
  signInDestination,
  type SignedOutReason,
  type SignInLocationState,
} from "../auth";
import { useLoginOptions } from "../hooks/useSsoQueries";
import AuthCard from "../components/AuthCard";
import { MAX_EMAIL_LENGTH } from "../utils/userForm";
import FormErrorAlert from "../components/FormErrorAlert";

// The server's four `sso_error` constants (`/login#sso_error=...`). Any other value is ignored: nothing is shown and the raw text is never rendered.
const SSO_ERRORS = ["cancelled", "expired", "failed", "not_allowed"] as const;
type SsoError = (typeof SSO_ERRORS)[number];

// One notice per reason, exhaustive on purpose: a new SignedOutReason fails to compile here instead of showing the wrong sentence.
const SIGNED_OUT_NOTICE: Record<SignedOutReason, ParseKeys> = {
  sessionEnded: "auth.signedOut",
  sessionLimitReached: "auth.sessionLimitReached",
  passwordChanged: "auth.passwordChangedSignIn",
};

function ssoErrorFromHash(hash: string): SsoError | null {
  const code = new URLSearchParams(hash.slice(1)).get("sso_error");
  return SSO_ERRORS.find((known) => known === code) ?? null;
}

export default function Login() {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const location = useLocation();
  const [error, setError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const [ssoError, setSsoError] = useState<SsoError | null>(() => ssoErrorFromHash(location.hash));
  // Public and constant; a failed load simply leaves password sign-in on its own (no retry loop, no alert).
  const options = useLoginOptions();
  const sso = options.data?.sso ?? null;
  // Read during render without mutating the handoff. React may discard this render (for example
  // when a lazy sibling suspends); consume only after this Login instance actually commits.
  const [signedOut, setSignedOut] = useState(pendingSignedOut);
  useEffect(() => {
    if (signedOut) consumeSignedOut();
  }, [signedOut]);
  // The failure is shown from state. The fragment leaves the address bar, and the failed attempt's saved return path moves out of
  // sessionStorage into the router state as `from`, where a password sign-in and an Okta retry both honour it. Once per fragment:
  // StrictMode runs the effect twice and the second run finds the storage already empty.
  const handledHash = useRef<string | null>(null);
  useEffect(() => {
    if (!new URLSearchParams(location.hash.slice(1)).has("sso_error") || handledHash.current === location.hash) return;
    handledHash.current = location.hash;
    const saved = ssoReturnLocation(true);
    navigate(
      { pathname: location.pathname, search: location.search },
      { replace: true, state: saved ? { from: saved } : location.state },
    );
  }, [location.hash, location.pathname, location.search, location.state, navigate]);
  // Email MFA: non-null switches the card to the code-entry step.
  const [challenge, setChallenge] = useState<MfaChallenge | null>(null);
  const [code, setCode] = useState("");

  const form = useForm({
    initialValues: { email: "", password: "" },
    validate: {
      email: isEmail(t("auth.invalidEmail")),
      password: isNotEmpty(t("auth.passwordRequired")),
    },
  });

  function finishSignIn() {
    notifyAuthChange();
    navigate(signInDestination(location.state as SignInLocationState), { replace: true });
  }

  async function onSubmit(values: { email: string; password: string }) {
    setError(null);
    setSsoError(null);
    setSignedOut(null);
    setSubmitting(true);
    try {
      const data = await login(values);
      if (isMfaChallenge(data)) {
        setChallenge(data);
        setCode("");
        return;
      }
      finishSignIn();
    } catch (err) {
      setError(
        saveErrorMessage(err, t, {
          unauthorized: "auth.invalidCredentials",
          tooManyRequests: "auth.accountLocked",
          unavailable: "auth.mfaUnavailable",
          failedStatus: "auth.loginFailedStatus",
          failed: "auth.loginFailedGeneric",
        }),
      );
    } finally {
      setSubmitting(false);
    }
  }

  async function onVerify(event: React.FormEvent) {
    event.preventDefault();
    if (!challenge) return;
    setError(null);
    setSubmitting(true);
    try {
      await verifyMfa(challenge.challengeId, code);
      finishSignIn();
    } catch (err) {
      setError(
        saveErrorMessage(err, t, {
          unauthorized: "auth.mfaInvalidCode",
          tooManyRequests: "auth.mfaTooManyAttempts",
          failedStatus: "auth.loginFailedStatus",
          failed: "auth.loginFailedGeneric",
        }),
      );
    } finally {
      setSubmitting(false);
    }
  }

  function backToSignIn() {
    setChallenge(null);
    setCode("");
    setError(null);
  }

  if (challenge) {
    return (
      <AuthCard title={t("auth.mfaTitle")}>
        <form onSubmit={onVerify} noValidate>
          <Stack>
            <Text size="sm" c="dimmed">
              {t("auth.mfaExplainer", { email: form.values.email })}
            </Text>
            <Center>
              <PinInput
                length={6}
                type="number"
                oneTimeCode
                autoFocus
                aria-label={t("auth.mfaCodeLabel")}
                value={code}
                onChange={setCode}
              />
            </Center>
            {error && (
              <FormErrorAlert>
                {error}
              </FormErrorAlert>
            )}
            <Button type="submit" loading={submitting} disabled={code.length < 6} fullWidth>
              {t("auth.mfaVerify")}
            </Button>
            <Anchor component="button" type="button" size="sm" ta="center" onClick={backToSignIn}>
              {t("auth.backToSignIn")}
            </Anchor>
          </Stack>
        </form>
      </AuthCard>
    );
  }

  return (
    <AuthCard title={t("auth.signIn")}>
      {ssoError && (
        <FormErrorAlert>
          {t(`auth.ssoError.${ssoError}`, { provider: sso?.label ?? t("auth.ssoProviderFallback") })}
        </FormErrorAlert>
      )}
      {sso && (
        <>
          <Button
            type="button"
            variant="default"
            fullWidth
            onClick={() => startSsoLogin((location.state as SignInLocationState)?.from)}
          >
            {t("auth.ssoSignIn", { label: sso.label })}
          </Button>
          <Divider label={t("auth.ssoOr")} labelPosition="center" />
        </>
      )}
      <form onSubmit={form.onSubmit(onSubmit)} noValidate>
        <Stack>
          <TextInput
            label={t("common.field.email")}
            type="email"
            autoFocus
            autoComplete="email"
            maxLength={MAX_EMAIL_LENGTH}
            {...form.getInputProps("email")}
          />
          <PasswordInput
            label={t("auth.password")}
            autoComplete="current-password"
            {...form.getInputProps("password")}
          />
          {signedOut && !form.isDirty() && !error && (
            // No explicit color: the theme's primary palette, not Mantine's stock blue.
            <Alert variant="light">
              {t(SIGNED_OUT_NOTICE[signedOut])}
            </Alert>
          )}
          {error && (
            <FormErrorAlert>
              {error}
            </FormErrorAlert>
          )}
          <Button type="submit" loading={submitting} fullWidth>
            {t("auth.signIn")}
          </Button>
          <Anchor component={RouterLink} to="/reset-password" size="sm" ta="center">
            {t("auth.forgotPassword")}
          </Anchor>
        </Stack>
      </form>
    </AuthCard>
  );
}
