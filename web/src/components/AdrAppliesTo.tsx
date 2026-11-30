import { useState } from "react";
import { useTranslation } from "react-i18next";
import { Alert, Button, Stack, Text, Title } from "@mantine/core";
import { IconPencil, IconTrash } from "@tabler/icons-react";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { replaceAdrEnforcement, type AdrResponse } from "../api/adrs";
import { ADR_APPLIES_TO_ID } from "../utils/adrLinks";
import { enforcementModes } from "../utils/conformance";
import { refreshQueriesAfterMutation } from "../utils/queryRefresh";
import { showSuccessToast } from "../utils/toast";
import classes from "../theme.module.css";
import AdrConformancePanel from "./AdrConformancePanel";
import AdrEnforcementEditor from "./AdrEnforcementEditor";
import AdrEnforcementView from "./AdrEnforcementView";
import AdrWriteError from "./AdrWriteError";
import ConfirmActionModal from "./ConfirmActionModal";

/**
 * "Remove scope" for an ADR whose deployment no longer runs the conformance service: one PUT with a null scope (the enforcement and the
 * overrides are echoed), under the revision the page showed when the confirmation opened. A decision in force cannot lose its scope
 * (the server answers 400: withdraw or supersede it), so it gets the sentence instead of the button.
 */
function RemoveScope({ adr }: { adr: AdrResponse }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [confirming, setConfirming] = useState<number | null>(null);
  const remove = useMutation({
    mutationFn: (revision: number) => replaceAdrEnforcement(adr.id, revision, { scopeQuery: null, enforcement: adr.enforcement, overrides: adr.overrides }),
    onSuccess: async () => {
      setConfirming(null);
      await refreshQueriesAfterMutation(queryClient, ["adrs"]);
      showSuccessToast(t("conformance.toast.removed"));
    },
    onError: () => setConfirming(null),
  });
  if (adr.status === "ACTIVE") return <Text size="sm" c="dimmed">{t("conformance.appliesTo.removeActive")}</Text>;
  return (
    <Stack gap="xs" align="flex-start">
      <Button size="xs" variant="light" color="red" leftSection={<IconTrash size={14} />} onClick={() => setConfirming(adr.revision)}>
        {t("conformance.appliesTo.removeScope")}
      </Button>
      {remove.isError && <AdrWriteError error={remove.error} kind="enforcement" title={t("conformance.appliesTo.removeFailedTitle")} onReloaded={remove.reset} />}
      <ConfirmActionModal
        opened={confirming !== null}
        onClose={() => setConfirming(null)}
        title={t("conformance.appliesTo.removeTitle")}
        message={t("conformance.appliesTo.removeBody")}
        cancelLabel={t("common.action.cancel")}
        confirmLabel={t("conformance.appliesTo.removeScope")}
        loading={remove.isPending}
        onConfirm={() => confirming !== null && remove.mutate(confirming)}
      />
    </Stack>
  );
}

/**
 * The "Applies to" tab. Integration on: the read-only view for everyone in every status, Edit for whoever `canEditEnforcement` says (the
 * form), and Toadie's conformance panel when the ADR has a scope. Integration off with a stored scope: ONLY that scope and the one Remove
 * action for those who may edit, so an ADR on a switched-off deployment is not stuck; nothing is fetched.
 */
export default function AdrAppliesTo({ adr }: { adr: AdrResponse }) {
  const { t } = useTranslation();
  const [editing, setEditing] = useState(false);
  const enabled = adr.conformanceEnabled;
  return (
    <Stack gap="md">
      <Title order={3} size="h4" id={ADR_APPLIES_TO_ID} tabIndex={-1} className={classes.scrollTarget}>
        {t("conformance.appliesTo.title")}
      </Title>
      {enabled && <Text size="sm" c="dimmed">{t("conformance.appliesTo.intro")}</Text>}
      {!enabled && (
        <Alert color="orange" variant="light">
          {t("conformance.appliesTo.disabledNote")}
        </Alert>
      )}
      {enabled && editing ? (
        <AdrEnforcementEditor adr={adr} onClose={() => setEditing(false)} />
      ) : (
        <>
          {adr.scopeQuery === null && !adr.enforcement && adr.overrides.length === 0 ? <Text size="sm">{t("conformance.appliesTo.noScope")}</Text> : <AdrEnforcementView adr={adr} />}
          {enabled && adr.canEditEnforcement && (
            <Button size="xs" variant="default" style={{ alignSelf: "flex-start" }} leftSection={<IconPencil size={14} />} onClick={() => setEditing(true)}>
              {t("conformance.appliesTo.edit")}
            </Button>
          )}
          {!enabled && adr.canEditEnforcement && <RemoveScope adr={adr} />}
          {enabled && <AdrConformancePanel adrId={adr.id} status={adr.status} hasScope={adr.scopeQuery !== null} modes={enforcementModes(adr)} />}
        </>
      )}
    </Stack>
  );
}
