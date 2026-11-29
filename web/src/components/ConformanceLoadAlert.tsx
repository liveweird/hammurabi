import { useTranslation } from "react-i18next";
import { Button, Stack, Text } from "@mantine/core";
import { conformanceLoadError, isToadieBusy, isToadieUnavailable, toadieUnavailableDetail } from "../utils/adrErrors";
import FormErrorAlert from "./FormErrorAlert";

/**
 * A failed read of Toadie's answer (the summary, a page of records). Toadie's silence and its busyness each get a Retry; the server's one fixed
 * sentence says why (the key, a lost rule) as its own line. Any other failure is the usual load sentence, with no Retry.
 */
export default function ConformanceLoadAlert({ error, fetching, onRetry }: { error: unknown; fetching: boolean; onRetry: () => void }) {
  const { t } = useTranslation();
  const why = toadieUnavailableDetail(error);
  const retryable = isToadieUnavailable(error) || isToadieBusy(error);
  return (
    <FormErrorAlert>
      <Stack gap="xs" align="flex-start">
        <Text size="sm">{conformanceLoadError(error, t)}</Text>
        {why !== null && <Text size="xs">{why}</Text>}
        {retryable && (
          <Button size="compact-sm" variant="default" loading={fetching} onClick={onRetry}>
            {t("conformance.panel.retry")}
          </Button>
        )}
      </Stack>
    </FormErrorAlert>
  );
}
