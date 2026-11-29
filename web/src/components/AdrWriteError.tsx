import { useTranslation } from "react-i18next";
import { Alert, Button, Group, Text } from "@mantine/core";
import { useQueryClient } from "@tanstack/react-query";
import { adrConflict, adrWriteError, toadieUnavailableDetail, type AdrWriteKind } from "../utils/adrErrors";
import { invalidateConformanceSummary } from "../utils/conformance";
import FormErrorAlert from "./FormErrorAlert";

/**
 * The inline failure of an ADR write. A typed conflict (the document moved on, the content froze, the lifecycle refused the move) means
 * the page shows a stale ADR: it renders as an orange notice with a button that reloads the ADR (and its history) and then calls
 * `onReloaded` so the caller drops the failed attempt. Every other failure is the usual red alert in fixed words.
 */
export default function AdrWriteError({
  error,
  kind,
  title,
  onReloaded,
}: {
  error: unknown;
  kind: AdrWriteKind;
  title?: string;
  onReloaded: () => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const message = adrWriteError(error, t, kind);
  const conflict = adrConflict(error);
  if (conflict === null) {
    // A Toadie that did not answer says why in ONE fixed server sentence (the key was rejected, the rule was lost): its own text node.
    const why = toadieUnavailableDetail(error);
    return (
      <FormErrorAlert title={title}>
        {message}
        {why !== null && (
          <Text size="xs" mt={4}>
            {why}
          </Text>
        )}
      </FormErrorAlert>
    );
  }
  // The one conflict that is not a stale page: the ADR is current, the predecessor's Approver has yet to accept it.
  const defaultTitle = conflict === "successorNotAccepted" ? t("adrs.error.successorNotAcceptedTitle") : t("adrs.error.conflictTitle");
  return (
    <Alert color="orange" variant="light" title={title ?? defaultTitle} role="alert">
      {message}
      <Group mt="xs">
        <Button
          size="compact-sm"
          variant="default"
          onClick={() => {
            // The conformance panel's answer belongs to the ADR the user is reloading: ask again for it too.
            void invalidateConformanceSummary(queryClient);
            void queryClient.invalidateQueries({ queryKey: ["adrs"] }).then(onReloaded);
          }}
        >
          {t("adrs.error.reload")}
        </Button>
      </Group>
    </Alert>
  );
}
