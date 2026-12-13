import { useState } from "react";
import { useTranslation } from "react-i18next";
import { Badge, Button, Divider, Group, Stack, Text, TextInput } from "@mantine/core";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { deleteUserSsoIdentity, setUserSsoIdentity, type UserSsoIdentityResponse } from "../api/users";
import { useLoginOptions, useUserSsoIdentity } from "../hooks/useSsoQueries";
import ConfirmActionModal from "./ConfirmActionModal";
import FormErrorAlert from "./FormErrorAlert";
import LoadingBlock from "./LoadingBlock";
import { ssoAssignmentErrorMessage, ssoRemovalErrorMessage, staleQueryKeyAfter } from "../utils/userSsoErrors";
import { showSuccessToast } from "../utils/toast";

// The server's rule (`validateSsoSubject`): 1 to 255 visible ASCII characters, no space, no control character; the subject is
// compared byte for byte there, so the only normalisation here is trimming what an admin pasted around it.
const SUBJECT_PATTERN = /^[!-~]{1,255}$/;
// Typing room only, so a padded paste is not cut short before the trim; the 255 is enforced on the trimmed value.
const MAX_TYPED_LENGTH = 1024;
type Identity = NonNullable<UserSsoIdentityResponse["identity"]>;

/**
 * The stored identity and the SERVER's verdict on it: `inactiveReasons` is the only input, eligibility is never re-derived here
 * (the server's rule is the one sign-in itself applies). Remove is available in every state.
 */
function AssignedIdentity({ identity, onRemove }: { identity: Identity; onRemove: () => void }) {
  const { t } = useTranslation();
  const reasonSentences = new Map<string, string>([
    ["SSO_DISABLED", t("users.ssoInactive.SSO_DISABLED")],
    ["ISSUER_MISMATCH", t("users.ssoInactive.ISSUER_MISMATCH")],
    ["ADMIN", t("users.ssoInactive.ADMIN")],
    ["EMAIL_MFA", t("users.ssoInactive.EMAIL_MFA")],
  ]);
  const inactive = identity.inactiveReasons.length > 0;
  return (
    <Stack gap="sm">
      <Group gap="xs">
        <Badge color={inactive ? "gray" : "teal"} variant="light">
          {inactive ? t("users.ssoStateInactive") : t("users.ssoStateActive")}
        </Badge>
      </Group>
      <div>
        <Text size="xs" c="dimmed">{t("users.ssoIssuer")}</Text>
        <Text size="sm" style={{ overflowWrap: "anywhere" }}>{identity.issuer}</Text>
      </div>
      <div>
        <Text size="xs" c="dimmed">{t("users.ssoSubject")}</Text>
        <Text size="sm" ff="monospace" style={{ overflowWrap: "anywhere" }}>{identity.subject}</Text>
      </div>
      {inactive && (
        <Stack gap={4}>
          {identity.inactiveReasons.map((reason) => (
            <Text key={reason} size="sm">{reasonSentences.get(reason) ?? t("users.ssoInactive.other")}</Text>
          ))}
          <Text size="sm" c="dimmed">{t("users.ssoInactiveKept")}</Text>
        </Stack>
      )}
      <Group justify="flex-start">
        <Button type="button" color="red" variant="light" onClick={onRemove}>
          {t("users.ssoRemove")}
        </Button>
      </Group>
    </Stack>
  );
}

function AssignForm({ userId, providerLabel, blocked }: { userId: number; providerLabel: string; blocked: boolean }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [subject, setSubject] = useState("");
  const [error, setError] = useState<string | null>(null);
  const trimmed = subject.trim();
  const valid = SUBJECT_PATTERN.test(trimmed);
  const assignment = useMutation({
    mutationFn: (value: string) => setUserSsoIdentity(userId, value),
    onSuccess: async () => {
      setSubject("");
      await queryClient.invalidateQueries({ queryKey: ["userSsoIdentity", userId] });
      showSuccessToast(t("users.toast.ssoAssigned"));
    },
    onError: (err) => {
      setError(ssoAssignmentErrorMessage(err, t));
      // A typed 409 says what the page believed is stale (the account's eligibility, or whether sign-in is on): refresh it.
      const stale = staleQueryKeyAfter(err, userId);
      if (stale) void queryClient.invalidateQueries({ queryKey: stale });
    },
  });
  return (
    <form
      onSubmit={(event) => {
        event.preventDefault();
        if (!valid || blocked) return;
        setError(null);
        assignment.mutate(trimmed);
      }}
      noValidate
    >
      <Stack gap="sm">
        <TextInput
          label={t("users.ssoSubject")}
          description={t("users.ssoSubjectHint", { provider: providerLabel })}
          value={subject}
          onChange={(event) => setSubject(event.currentTarget.value)}
          maxLength={MAX_TYPED_LENGTH}
          error={trimmed.length > 0 && !valid ? t("users.ssoSubjectInvalid") : undefined}
          spellCheck={false}
          autoComplete="off"
        />
        {error && <FormErrorAlert>{error}</FormErrorAlert>}
        {blocked && <Text size="sm" c="dimmed">{t("users.ssoSaveFirst")}</Text>}
        <Group justify="flex-start">
          <Button type="submit" loading={assignment.isPending} disabled={!valid || blocked}>
            {t("users.ssoAssign")}
          </Button>
        </Group>
      </Stack>
    </form>
  );
}

/**
 * The ADMIN's Okta identity panel on the user edit page (1.9.0, `users/SsoIdentity.kt`). Shown only while the deployment has the
 * sign-in on (`GET /login/options`, the login page's own query), or while the account still holds an identity so it can be removed
 * (the DELETE stays open with the sign-in off). An ADMIN or email-MFA account is never linked, so it gets the reason instead of a
 * form; a stored identity shows the server's `inactiveReasons`. Assigning and removing both sign the user out everywhere, and the copy says so.
 */
export default function UserSsoIdentityPanel({
  userId,
  administrator,
  emailMfaEnabled,
  self,
  unsavedChanges,
}: {
  userId: number;
  administrator: boolean;
  emailMfaEnabled: boolean;
  /** The edited account is the signed-in ADMIN: removing the identity signs THEM out. */
  self: boolean;
  /** The user form above has unsaved edits: eligibility is judged on the saved account, so assigning waits. */
  unsavedChanges: boolean;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [confirmingRemoval, setConfirmingRemoval] = useState(false);
  const identityQuery = useUserSsoIdentity(userId);
  const options = useLoginOptions();
  const identity = identityQuery.data?.identity ?? null;
  const providerLabel = options.data?.sso?.label ?? null;
  const removal = useMutation({
    mutationFn: () => deleteUserSsoIdentity(userId),
    onSuccess: async () => {
      setConfirmingRemoval(false);
      await queryClient.invalidateQueries({ queryKey: ["userSsoIdentity", userId] });
      showSuccessToast(t("users.toast.ssoRemoved"));
    },
    // A 404 says it is already gone: show the truth either way.
    onError: () => void queryClient.invalidateQueries({ queryKey: ["userSsoIdentity", userId] }),
  });

  if (identityQuery.isSuccess && options.isSuccess && !identity && !providerLabel) return null;

  const ineligibleReason = administrator ? t("users.ssoIneligibleAdmin") : emailMfaEnabled ? t("users.ssoIneligibleMfa") : null;

  let body;
  if (identityQuery.isLoading) body = <LoadingBlock mih={72} />;
  else if (identityQuery.isError) body = <FormErrorAlert>{t("users.ssoLoadFailed")}</FormErrorAlert>;
  else if (identity) body = <AssignedIdentity identity={identity} onRemove={() => setConfirmingRemoval(true)} />;
  else if (providerLabel && ineligibleReason) body = <Text size="sm" c="dimmed">{ineligibleReason}</Text>;
  else if (providerLabel) body = <AssignForm userId={userId} providerLabel={providerLabel} blocked={unsavedChanges} />;
  else if (options.isLoading) body = <LoadingBlock mih={48} />;
  else body = <Text size="sm" c="dimmed">{t("users.ssoOptionsUnavailable")}</Text>;

  return (
    <Stack gap="md">
      <Divider />
      <Stack gap={4}>
        <Text fw={600}>{t("users.ssoTitle")}</Text>
        <Text size="sm" c="dimmed">{t("users.ssoDescription")}</Text>
      </Stack>
      {body}
      <ConfirmActionModal
        opened={confirmingRemoval}
        onClose={() => {
          setConfirmingRemoval(false);
          removal.reset();
        }}
        title={t("users.ssoRemoveTitle")}
        message={self ? t("users.ssoRemoveBodySelf") : t("users.ssoRemoveBody")}
        cancelLabel={t("common.action.cancel")}
        confirmLabel={t("users.ssoRemove")}
        onConfirm={() => removal.mutate()}
        loading={removal.isPending}
        error={removal.isError ? ssoRemovalErrorMessage(removal.error, t) : null}
      />
    </Stack>
  );
}
