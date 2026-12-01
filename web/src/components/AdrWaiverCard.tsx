import { useId, useState } from "react";
import { useTranslation } from "react-i18next";
import { Badge, Button, Group, Paper, Stack, Text } from "@mantine/core";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { withdrawWaiver, type Waiver } from "../api/waivers";
import { browserTimeZone, formatDateTime } from "../utils/formatDate";
import { refreshQueriesAfterMutation } from "../utils/queryRefresh";
import { showSuccessToast } from "../utils/toast";
import classes from "../theme.module.css";
import AdrWaiverDecisionModal, { type WaiverDecision } from "./AdrWaiverDecisionModal";
import AdrWriteError from "./AdrWriteError";
import ConfirmActionModal from "./ConfirmActionModal";
import WaiverStateBadge from "./WaiverStateBadge";

/** A person's name as the history draws it: a soft-deleted account says so. */
function usePersonName() {
  const { t } = useTranslation();
  return (name: string, deleted: boolean) => (deleted ? t("adrs.history.deletedAccount", { name }) : name);
}

/**
 * One waiver: the asset first (identifier and blueprint in one name, the requester's title dimmed under it), its state, the reason, who asked
 * and who decided, the decision note, who last extended it (1.8.0) with that extension's own note beside its author, and ONLY the actions THIS
 * caller's verdicts (`canApprove`, `canReject`, `canRevoke`, `canExtend`, `canDelete`, the server's) allow. Whether an approval is still in force is the server's `inForce`, never the browser's clock. Every action's accessible name
 * is its own words plus the asset's name node (`aria-labelledby`), never an i18n template, since the asset's names are the requester's text.
 */
export default function AdrWaiverCard({ waiver, adrExpiresOn }: { waiver: Waiver; adrExpiresOn: string | null }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const person = usePersonName();
  const nameId = useId();
  const ids = { approve: useId(), reject: useId(), revoke: useId(), extend: useId(), withdraw: useId() };
  const [deciding, setDeciding] = useState<WaiverDecision | null>(null);
  const [withdrawing, setWithdrawing] = useState(false);
  const withdraw = useMutation({
    mutationFn: () => withdrawWaiver(waiver.adrId, waiver.id),
    onSuccess: async () => {
      setWithdrawing(false);
      await refreshQueriesAfterMutation(queryClient, ["adrs"]);
      showSuccessToast(t("conformance.waivers.toast.withdrawn"));
    },
    onError: () => setWithdrawing(false),
  });
  const zone = browserTimeZone();
  const decided = waiver.state !== "REQUESTED" && waiver.decidedByName !== null && waiver.decidedAt !== null;
  const extended = waiver.extendedByName !== null && waiver.extendedAt !== null;
  // An expired waiver was approved; its last decision is that approval.
  const decidedKey = waiver.state === "REJECTED" || waiver.state === "REVOKED" ? waiver.state : "APPROVED";
  const action = (id: string, label: string, onClick: () => void) => (
    <Button id={id} size="compact-sm" variant="default" aria-labelledby={`${id} ${nameId}`} onClick={onClick}>
      {label}
    </Button>
  );

  return (
    <Paper withBorder p="md" component="article" aria-labelledby={nameId}>
      <Stack gap="xs">
        <Group justify="space-between" align="flex-start" wrap="nowrap">
          <Stack gap={0}>
            <Text id={nameId} size="sm" fw={600} ff="monospace" className={classes.breakAnywhere}>
              {waiver.entity.identifier} ({waiver.entity.blueprint})
            </Text>
            {waiver.entityTitle !== null && waiver.entityTitle !== "" && (
              <Text size="xs" c="dimmed" className={classes.breakAnywhere}>
                {waiver.entityTitle}
              </Text>
            )}
          </Stack>
          <Group gap="xs" wrap="nowrap">
            <WaiverStateBadge state={waiver.state} />
            {waiver.state === "APPROVED" && !waiver.inForce && (
              <Badge color="gray" variant="outline">
                {t("conformance.waivers.notInForce")}
              </Badge>
            )}
          </Group>
        </Group>
        <Text size="sm" className={classes.breakAnywhere}>
          {waiver.reason}
        </Text>
        <Text size="xs" c="dimmed">
          {t("conformance.waivers.requestedLine", { name: person(waiver.requestedByName, waiver.requestedByDeleted), when: formatDateTime(waiver.requestedAt, zone), until: waiver.requestedUntil })}
        </Text>
        {decided && (
          <Text size="xs" c="dimmed">
            {t(`conformance.waivers.decidedLine.${decidedKey}`, { name: person(waiver.decidedByName ?? "", waiver.decidedByDeleted), when: formatDateTime(waiver.decidedAt ?? 0, zone) })}
          </Text>
        )}
        {waiver.until !== null && (
          <Text size="xs" c="dimmed">
            {t(waiver.state === "EXPIRED" ? "conformance.waivers.expiredAfter" : "conformance.waivers.lastDay", { until: waiver.until })}
          </Text>
        )}
        {waiver.state === "APPROVED" && !waiver.inForce && (
          <Text size="xs" c="dimmed">
            {t("conformance.waivers.notInForceNote")}
          </Text>
        )}
        {waiver.decisionNote !== null && waiver.decisionNote !== "" && (
          <Paper withBorder p="xs" bg="var(--mantine-color-default-hover)">
            <Text size="xs" fw={600}>
              {t("conformance.waivers.decide.note")}
            </Text>
            <Text size="sm" style={{ whiteSpace: "pre-wrap" }} className={classes.breakAnywhere}>
              {waiver.decisionNote}
            </Text>
          </Paper>
        )}
        {extended && (
          <Text size="xs" c="dimmed">
            {t("conformance.waivers.extendedLine", { name: person(waiver.extendedByName ?? "", waiver.extendedByDeleted), when: formatDateTime(waiver.extendedAt ?? 0, zone) })}
          </Text>
        )}
        {extended && waiver.extensionNote !== null && waiver.extensionNote !== "" && (
          <Paper withBorder p="xs" bg="var(--mantine-color-default-hover)">
            <Text size="xs" fw={600}>
              {t("conformance.waivers.extensionNote", { name: person(waiver.extendedByName ?? "", waiver.extendedByDeleted) })}
            </Text>
            <Text size="sm" style={{ whiteSpace: "pre-wrap" }} className={classes.breakAnywhere}>
              {waiver.extensionNote}
            </Text>
          </Paper>
        )}
        {(waiver.canApprove || waiver.canReject || waiver.canRevoke || waiver.canExtend || waiver.canDelete) && (
          <Group gap="xs">
            {waiver.canApprove && action(ids.approve, t("conformance.waivers.action.approve"), () => setDeciding("APPROVED"))}
            {waiver.canReject && action(ids.reject, t("conformance.waivers.action.reject"), () => setDeciding("REJECTED"))}
            {waiver.canRevoke && action(ids.revoke, t("conformance.waivers.action.revoke"), () => setDeciding("REVOKED"))}
            {waiver.canExtend && action(ids.extend, t("conformance.waivers.action.extend"), () => setDeciding("EXTENDED"))}
            {waiver.canDelete && action(ids.withdraw, t("conformance.waivers.action.withdraw"), () => setWithdrawing(true))}
          </Group>
        )}
        {withdraw.isError && <AdrWriteError error={withdraw.error} kind="waiver" onReloaded={withdraw.reset} />}
      </Stack>
      {deciding !== null && <AdrWaiverDecisionModal waiver={waiver} decision={deciding} adrExpiresOn={adrExpiresOn} onClose={() => setDeciding(null)} />}
      <ConfirmActionModal
        opened={withdrawing}
        onClose={() => setWithdrawing(false)}
        title={t("conformance.waivers.withdraw.title")}
        message={t("conformance.waivers.withdraw.body")}
        cancelLabel={t("common.action.cancel")}
        confirmLabel={t("conformance.waivers.action.withdraw")}
        loading={withdraw.isPending}
        onConfirm={() => withdraw.mutate()}
      />
    </Paper>
  );
}
