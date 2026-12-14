import { useTranslation } from "react-i18next";
import { Alert, Button, Group, Text } from "@mantine/core";
import { useQueryClient } from "@tanstack/react-query";
import type { TFunction } from "i18next";
import { adrConflict, adrWriteError, toadieUnavailableDetail, type AdrConflict, type AdrWriteKind } from "../utils/adrErrors";
import { invalidateConformanceSummary } from "../utils/conformance";
import FormErrorAlert from "./FormErrorAlert";

/**
 * The notice's title: "moved on" is right for a stale page and for a waiver that was decided meanwhile (`waiver-settled`); a waiver request
 * or approval the window or a rival refuses (`waiver-closed`, `waiver-duplicate`, `waiver-request-limit`) has not "moved on", it cannot be done now.
 */
function conflictTitle(conflict: AdrConflict, t: TFunction): string {
  if (conflict === "waiverSettled") return t("conformance.waivers.error.conflictTitle");
  const blocked = conflict === "waiverClosed" || conflict === "waiverDuplicate" || conflict === "waiverRequestLimit";
  return blocked ? t("conformance.waivers.error.blockedTitle") : t("adrs.error.conflictTitle");
}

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
  const conflict = adrConflict(error, kind);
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
  const defaultTitle = conflict === "successorNotAccepted" ? t("adrs.error.successorNotAcceptedTitle") : conflictTitle(conflict, t);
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
