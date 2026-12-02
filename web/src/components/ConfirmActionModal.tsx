import type { ReactNode } from "react";
import { Button, Group, Modal, Stack, Text, type MantineColor } from "@mantine/core";
import { useTranslation } from "react-i18next";
import FormErrorAlert from "./FormErrorAlert";

/**
 * The shared confirm-before-acting modal (Lettuce's, ported with the feature-flags bulk
 * actions): a message plus a neutral cancel and a confirm button whose `loading` blocks
 * cancel/close while the action runs. Labels arrive already translated — they differ per
 * flow. An optional `error` (already mapped) shows above the buttons, so a failed action
 * stays in the modal. Row-deletion flows paired with useDeleteConfirm keep using
 * ConfirmDeleteModal.
 */
export default function ConfirmActionModal({
  opened,
  onClose,
  title,
  message,
  cancelLabel,
  confirmLabel,
  onConfirm,
  loading = false,
  confirmColor = "red",
  error = null,
}: {
  opened: boolean;
  onClose: () => void;
  title: string;
  message: ReactNode;
  cancelLabel: string;
  confirmLabel: string;
  onConfirm: () => void;
  loading?: boolean;
  confirmColor?: MantineColor;
  /** An already-mapped failure of the confirmed action, shown inside the modal (never a toast). */
  error?: string | null;
}) {
  const { t } = useTranslation();
  return (
    <Modal closeButtonProps={{ "aria-label": t("common.action.close") }}
      opened={opened}
      onClose={() => {
        if (!loading) onClose();
      }}
      title={title}
      centered
    >
      <Stack gap="md">
        <Text>{message}</Text>
        {error && <FormErrorAlert>{error}</FormErrorAlert>}
        <Group justify="flex-end" gap="sm">
          <Button variant="default" onClick={onClose} disabled={loading}>
            {cancelLabel}
          </Button>
          <Button color={confirmColor} onClick={onConfirm} loading={loading}>
            {confirmLabel}
          </Button>
        </Group>
      </Stack>
    </Modal>
  );
}
