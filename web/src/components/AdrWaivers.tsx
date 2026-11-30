import { useState } from "react";
import { useTranslation } from "react-i18next";
import { useParams } from "react-router-dom";
import { Alert, Button, Group, Select, Stack, Text, Title } from "@mantine/core";
import { IconShieldOff } from "@tabler/icons-react";
import { keepPreviousData, useQuery } from "@tanstack/react-query";
import type { AdrResponse } from "../api/adrs";
import { ApiError } from "../api/http";
import { getWaiver, listWaivers, type WaiverState } from "../api/waivers";
import { ADR_WAIVERS_ID } from "../utils/adrLinks";
import { lastWaiverPage, WAIVER_STATES, WAIVERS_PAGE_SIZE } from "../utils/waivers";
import classes from "../theme.module.css";
import AdrWaiverCard from "./AdrWaiverCard";
import AdrWaiverRequestModal from "./AdrWaiverRequestModal";
import CompactPagination from "./CompactPagination";
import EmptyState from "./EmptyState";
import ErrorAlert from "./ErrorAlert";
import LoadingBlock from "./LoadingBlock";

/** The largest waiver id there can be (the spec's int32): a link with a bigger number names no waiver. */
const MAX_WAIVER_ID = 2_147_483_647;

/** The waiver a link points at (`/adrs/:id/waivers/:waiverId`, the URL the pushed set carries): a whole positive number in range, or null. */
function linkedWaiverId(param: string | undefined): number | null {
  return param !== undefined && /^[1-9]\d{0,9}$/.test(param) && Number(param) <= MAX_WAIVER_ID ? Number(param) : null;
}

/** The waiver the route names, shown above the list with its own verdicts; one that is gone (withdrawn, never there) is a short notice, not an error page. */
function LinkedWaiver({ adr, waiverId }: { adr: AdrResponse; waiverId: number | null }) {
  const { t } = useTranslation();
  const waiver = useQuery({
    queryKey: ["adrs", "waivers", adr.id, "one", waiverId],
    queryFn: () => getWaiver(adr.id, waiverId ?? 0),
    enabled: waiverId !== null,
  });
  if (waiverId !== null && waiver.isLoading) return <LoadingBlock py="sm" />;
  if (waiverId === null || (waiver.error instanceof ApiError && waiver.error.status === 404)) {
    return (
      <Alert color="gray" variant="light" role="status">
        {t("conformance.waivers.gone")}
      </Alert>
    );
  }
  if (waiver.isError || !waiver.data) return <ErrorAlert error={waiver.error} />;
  return (
    <Stack gap="xs" component="section" aria-label={t("conformance.waivers.linked")}>
      <Text size="sm" fw={600}>
        {t("conformance.waivers.linked")}
      </Text>
      <AdrWaiverCard waiver={waiver.data} adrExpiresOn={adr.expiresOn} />
    </Stack>
  );
}

/**
 * The waivers of an ADR (`adr-model.md` "Waivers"), the last section of the Applies to tab: who may ask is the server's `canRequestWaiver`,
 * the list is paged (newest first, 10 a page, one optional state filter) under `["adrs", "waivers", id, ...]` so any write that refreshes the
 * `["adrs"]` prefix refreshes it, and each card follows its own server verdicts. A request comes from a row of the conformance records
 * (that list is the rule's real scope) or, here, by typing the asset's blueprint and identifier. The heading is the `#waivers` target a
 * notice or Toadie's link lands on; on the route `adrs/:id/waivers/:waiverId` the named waiver is pinned above the list.
 */
export default function AdrWaivers({ adr }: { adr: AdrResponse }) {
  const { t } = useTranslation();
  const { waiverId: linkParam } = useParams();
  const linked = linkedWaiverId(linkParam);
  const [page, setPage] = useState(1);
  const [state, setState] = useState<WaiverState | null>(null);
  const [requesting, setRequesting] = useState(false);
  const { data, isLoading, isError, error, isPlaceholderData, refetch } = useQuery({
    queryKey: ["adrs", "waivers", adr.id, "list", page, state],
    queryFn: () => listWaivers(adr.id, { page, pageSize: WAIVERS_PAGE_SIZE, state: state ?? undefined }),
    placeholderData: keepPreviousData,
  });
  // Waivers went away (withdrawn elsewhere, or by this reader) and the page we are on no longer exists: step back to the last one.
  if (data && !isPlaceholderData && page > lastWaiverPage(data.total)) setPage(lastWaiverPage(data.total));
  // The linked waiver is drawn above the list AND stays in it when its page is the one shown: filtering it out would make the pager's
  // count (the server's `total`) lie about the page, which would show a card fewer, or none, on the last page.
  const items = data?.items ?? [];

  return (
    <Stack gap="sm" component="section" aria-label={t("conformance.waivers.title")}>
      <Group justify="space-between" align="center">
        <Title order={4} size="h5" id={ADR_WAIVERS_ID} tabIndex={-1} className={classes.scrollTarget}>
          {t("conformance.waivers.title")}
        </Title>
        {adr.canRequestWaiver && (
          <Button size="xs" variant="default" onClick={() => setRequesting(true)}>
            {t("conformance.waivers.request.open")}
          </Button>
        )}
      </Group>
      <Text size="sm" c="dimmed">
        {t("conformance.waivers.intro")}
      </Text>
      <Text size="xs" c="dimmed">
        {t(adr.canRequestWaiver ? "conformance.waivers.requestHint" : "conformance.waivers.closedNote")}
      </Text>
      {linkParam !== undefined && <LinkedWaiver adr={adr} waiverId={linked} />}
      <Select
        size="xs"
        label={t("conformance.waivers.filterState")}
        placeholder={t("conformance.waivers.anyState")}
        data={WAIVER_STATES.map((entry) => ({ value: entry, label: t(`conformance.waivers.state.${entry}`) }))}
        value={state}
        onChange={(value) => {
          setState(value as WaiverState | null);
          setPage(1);
        }}
        clearable
        clearButtonProps={{ "aria-label": t("conformance.waivers.clearState") }}
        w={200}
      />
      {isLoading ? (
        <LoadingBlock py="sm" />
      ) : isError ? (
        <Stack gap="sm" align="flex-start">
          <ErrorAlert error={error} />
          <Button variant="default" size="compact-sm" onClick={() => void refetch()}>
            {t("common.action.retry")}
          </Button>
        </Stack>
      ) : items.length > 0 ? (
        <Stack gap="sm" aria-busy={isPlaceholderData} style={isPlaceholderData ? { opacity: 0.6 } : undefined}>
          {items.map((waiver) => (
            <AdrWaiverCard key={waiver.id} waiver={waiver} adrExpiresOn={adr.expiresOn} />
          ))}
        </Stack>
      ) : (
        data !== undefined && data.total === 0 && <EmptyState compact icon={IconShieldOff} label={t(state === null ? "conformance.waivers.empty" : "conformance.waivers.emptyFiltered")} />
      )}
      <CompactPagination page={page} totalPages={lastWaiverPage(data?.total ?? 0)} onChange={setPage} />
      {requesting && <AdrWaiverRequestModal adrId={adr.id} onClose={() => setRequesting(false)} />}
    </Stack>
  );
}
