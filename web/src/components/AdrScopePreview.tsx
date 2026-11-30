import { useState } from "react";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { useDebouncedValue } from "@mantine/hooks";
import { Button, Stack, Text, VisuallyHidden } from "@mantine/core";
import { useQuery } from "@tanstack/react-query";
import { previewAdrScope } from "../api/conformance";
import { formatCount, MAX_SCOPE_QUERY_LENGTH } from "../utils/conformance";
import { conformanceLoadError, toadieUnavailableDetail } from "../utils/adrErrors";
import AdrScopePreviewResult from "./AdrScopePreviewResult";
import ErrorBoundary from "./ErrorBoundary";
import FormErrorAlert from "./FormErrorAlert";
import LoadingBlock from "./LoadingBlock";

/**
 * The preview must wait for typing to stop: each call spends the caller's 20-a-minute scope-check budget, which the review gate and the
 * enforcement PUT share, and Toadie's own limit. 700 ms after the last keystroke, never for an empty query, no automatic retries, no
 * refetch on focus or reconnect, and a result stays fresh for a minute.
 */
const PREVIEW_DEBOUNCE_MS = 700;
const PREVIEW_STALE_MS = 60_000;

/** What a screen reader hears when an answer lands (a polite status, not the whole preview): the counts, or how many problems. */
function announcement(data: { diagnostics: unknown[]; total: number; undetermined: number } | undefined, t: TFunction): string {
  if (!data) return "";
  if (Array.isArray(data.diagnostics) && data.diagnostics.length > 0) return t("conformance.preview.announceProblems", { problems: formatCount(data.diagnostics.length) });
  return t("conformance.preview.announce", { total: formatCount(data.total), undetermined: formatCount(data.undetermined) });
}

/**
 * What the scope query being typed matches in Toadie: diagnostics, counts, the two breakdowns and a sample. Display only. It does NOT ask
 * for the stored scope when the form opens: the preview starts after the first edit (or a revert of it), or when the user presses
 * "Check scope" (`baseline` is the query the form opened with).
 */
export default function AdrScopePreview({
  query,
  baseline,
  onPickSample,
}: {
  query: string;
  baseline: string;
  /** When given, each sample row offers "Add override" and calls this with the asset's blueprint and identifier. */
  onPickSample?: (entity: { blueprint: string; identifier: string }) => void;
}) {
  const { t } = useTranslation();
  const typed = query.trim();
  // Sticky: once the user edited the query (or asked), the preview follows it, also back to the stored text.
  const [armed, setArmed] = useState(false);
  if (!armed && typed !== baseline.trim()) setArmed(true);
  const [settled] = useDebouncedValue(typed, PREVIEW_DEBOUNCE_MS);
  const preview = useQuery({
    // Outside the `["adrs"]` prefix: an ADR write refreshes that whole area and must not re-ask Toadie.
    queryKey: ["scopePreview", settled],
    queryFn: ({ signal }) => previewAdrScope({ query: settled }, signal),
    // Only once the debounce has caught up with what is typed: the settled value alone can still be the stored text the form opened with.
    enabled: armed && settled === typed && settled !== "" && settled.length <= MAX_SCOPE_QUERY_LENGTH,
    retry: false,
    staleTime: PREVIEW_STALE_MS,
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
  });

  let body;
  if (typed === "") body = <Text size="sm" c="dimmed">{t("conformance.preview.empty")}</Text>;
  else if (typed.length > MAX_SCOPE_QUERY_LENGTH) body = <Text size="sm" c="dimmed">{t("conformance.preview.tooLong")}</Text>;
  else if (!armed) {
    body = (
      <Stack gap="xs" align="flex-start">
        <Text size="sm" c="dimmed">{t("conformance.preview.checkHint")}</Text>
        <Button size="compact-sm" variant="default" onClick={() => setArmed(true)}>
          {t("conformance.preview.check")}
        </Button>
      </Stack>
    );
  } else if (settled !== typed) body = <LoadingBlock />;
  else if (preview.isError) {
    const why = toadieUnavailableDetail(preview.error);
    body = (
      <FormErrorAlert>
        <Stack gap="xs" align="flex-start">
          <Text size="sm">{conformanceLoadError(preview.error, t)}</Text>
          {why !== null && <Text size="xs">{why}</Text>}
          <Button size="compact-sm" variant="default" loading={preview.isFetching} onClick={() => void preview.refetch()}>
            {t("conformance.preview.retry")}
          </Button>
        </Stack>
      </FormErrorAlert>
    );
  } else if (preview.data) {
    body = (
      // Keyed by the query: a boundary that caught one bad answer starts afresh with the next query instead of staying failed.
      <ErrorBoundary key={settled} fallback={<FormErrorAlert>{t("conformance.preview.crashed")}</FormErrorAlert>}>
        <AdrScopePreviewResult preview={preview.data} onPick={onPickSample} />
      </ErrorBoundary>
    );
  } else body = <LoadingBlock />;

  const answered = armed && settled === typed && !preview.isError ? preview.data : undefined;
  return (
    <Stack gap="xs" aria-busy={preview.isFetching || (armed && settled !== typed)}>
      {body}
      <VisuallyHidden role="status" aria-live="polite">
        {announcement(answered, t)}
      </VisuallyHidden>
    </Stack>
  );
}
