import { useState } from "react";
import { useTranslation } from "react-i18next";
import { Button, Group, Select, Stack, Table, Text, Title, VisuallyHidden } from "@mantine/core";
import { IconShieldCheck } from "@tabler/icons-react";
import { keepPreviousData, useQuery, useQueryClient } from "@tanstack/react-query";
import { listAdrConformanceRecords } from "../api/conformance";
import { clampText, CONFORMANCE_STATUSES, MAX_COUNT, RECORDS_PAGE_SIZE, teamFilterOptions, webLink, wholeCount, type ConformanceStatus } from "../utils/conformance";
import classes from "../theme.module.css";
import AdrConformanceReviewCell from "./AdrConformanceReviewCell";
import CompactPagination from "./CompactPagination";
import ConformanceLink from "./ConformanceLink";
import ConformanceLoadAlert from "./ConformanceLoadAlert";
import ConformanceStatusBadge from "./ConformanceStatusBadge";
import EmptyState from "./EmptyState";
import ErrorBoundary from "./ErrorBoundary";
import FormErrorAlert from "./FormErrorAlert";
import LoadingBlock from "./LoadingBlock";
import WorkspaceTable from "./WorkspaceTable";

/** The server caches a page for ten seconds: asking again sooner only spends the user's one place with Toadie. */
const RECORDS_STALE_MS = 10_000;

/** What the filter reads of a summary row: its team name (the summary's own breakdown rows carry more). */
type Team = { team: string | null };

function RecordsList({ adrId, byTeam, summaryBusy }: { adrId: number; byTeam: readonly Team[]; summaryBusy: boolean }) {
  const { t } = useTranslation();
  const [page, setPage] = useState(1);
  const [status, setStatus] = useState<ConformanceStatus | null>(null);
  const [team, setTeam] = useState<string | null>(null);
  // Enabled only once the summary has answered and is not being asked again: the server allows ONE call to Toadie in flight per user, so a
  // page asked beside the summary (or beside another page) is a `toadie-busy`.
  const records = useQuery({
    queryKey: ["conformance", adrId, "records", page, status, team],
    queryFn: ({ signal }) => listAdrConformanceRecords(adrId, { page, pageSize: RECORDS_PAGE_SIZE, status: status ?? undefined, team: team ?? undefined }, signal),
    enabled: !summaryBusy,
    placeholderData: keepPreviousData,
    retry: false,
    staleTime: RECORDS_STALE_MS,
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
  });
  // The filters and the pager rest while a page is on its way, for the same reason. They stay focusable (`aria-disabled`, their changes ignored):
  // a native `disabled` would drop a keyboard user's focus to the page body for the length of the call.
  const waiting = summaryBusy || records.isFetching;
  const items = records.data?.items.slice(0, RECORDS_PAGE_SIZE) ?? [];
  const total = wholeCount(records.data?.total);
  const totalPages = Math.ceil(total / RECORDS_PAGE_SIZE);
  const answered = records.data !== undefined && !records.isPlaceholderData && !waiting;
  // A page past the end (the filter or the rule shrank the list under the pager) answers no rows but a positive total: move to the last page.
  const pastTheEnd = answered && items.length === 0 && total > 0 && page > 1;
  // Adjusted during render (React re-renders at once, no effect): the same page again, from an answer that contradicts itself, is a no-op.
  if (pastTheEnd) setPage(Math.max(1, totalPages));
  const filtered = status !== null || team !== null;
  const teams = teamFilterOptions(byTeam);

  // `refetch()` ignores `enabled`: a Retry while the summary is being asked again would be the second call in flight (a `toadie-busy`).
  const retry = () => {
    if (!summaryBusy) void records.refetch();
  };

  return (
    <Stack gap="xs">
      <Group justify="space-between" align="flex-end" wrap="wrap">
        <Title order={5}>{t("conformance.records.title")}</Title>
        <Group gap="sm" align="flex-end" wrap="wrap">
          <Select
            size="xs"
            label={t("conformance.records.filterStatus")}
            placeholder={t("conformance.records.anyStatus")}
            data={CONFORMANCE_STATUSES.map((entry) => ({ value: entry, label: t(`conformance.status.${entry}`) }))}
            value={status}
            onChange={(value) => {
              if (waiting) return;
              setStatus(value as ConformanceStatus | null);
              setPage(1);
            }}
            readOnly={waiting}
            dropdownOpened={waiting ? false : undefined}
            aria-disabled={waiting || undefined}
            clearable
            clearButtonProps={{ "aria-label": t("conformance.records.clearStatus") }}
            w={180}
          />
          <Select
            size="xs"
            label={t("conformance.records.filterTeam")}
            placeholder={t("conformance.records.anyTeam")}
            data={teams}
            value={team}
            onChange={(value) => {
              if (waiting) return;
              setTeam(value);
              setPage(1);
            }}
            readOnly={waiting}
            dropdownOpened={waiting ? false : undefined}
            aria-disabled={waiting || undefined}
            clearable
            clearButtonProps={{ "aria-label": t("conformance.records.clearTeam") }}
            searchable
            nothingFoundMessage={t("conformance.records.noTeams")}
            w={220}
          />
        </Group>
      </Group>
      {records.isError && <ConformanceLoadAlert error={records.error} fetching={waiting} onRetry={retry} />}
      {!records.isError && records.data === undefined && <LoadingBlock />}
      {records.data !== undefined && (
        <div aria-busy={waiting} style={waiting ? { opacity: 0.6 } : undefined}>
          {items.length === 0 ? (
            // Rows missing under a positive total are a page past the end (the effect above is moving off it), never an empty rule.
            total > 0 ? null : <EmptyState compact icon={IconShieldCheck} label={t(filtered ? "conformance.records.emptyFiltered" : "conformance.records.empty")} />
          ) : (
            <WorkspaceTable label={t("conformance.records.tableAria")} minWidth={620}>
              <Table.Thead>
                <Table.Tr>
                  <Table.Th>{t("conformance.records.column.asset")}</Table.Th>
                  <Table.Th>{t("conformance.records.column.team")}</Table.Th>
                  <Table.Th>{t("conformance.records.column.status")}</Table.Th>
                  <Table.Th>{t("conformance.records.column.review")}</Table.Th>
                </Table.Tr>
              </Table.Thead>
              <Table.Tbody>
                {items.map((record, index) => {
                  // The link is the server's (built from its own TOADIE_BROWSER_URL), and still only drawn when it passes the one gate.
                  const entityLink = webLink(record.entityUrl);
                  return (
                    <Table.Tr key={`${index}-${record.entity.id}`} className={classes.topAligned}>
                      <Table.Td className={classes.breakAnywhere}>
                        {entityLink === null ? (
                          <Text size="sm" ff="monospace">
                            {clampText(record.entity.identifier, 200)}
                          </Text>
                        ) : (
                          <ConformanceLink link={entityLink} monospace>
                            {clampText(record.entity.identifier, 200)}
                          </ConformanceLink>
                        )}
                        <Text size="xs" c="dimmed">
                          {clampText(record.entity.blueprint, 100)}
                        </Text>
                        {record.entity.title !== null && record.entity.title !== "" && (
                          <Text size="xs" c="dimmed">
                            {clampText(record.entity.title, 300)}
                          </Text>
                        )}
                      </Table.Td>
                      <Table.Td className={classes.breakWord}>
                        {record.entity.team === null || record.entity.team === undefined ? (
                          <Text size="sm" c="dimmed">
                            —
                          </Text>
                        ) : (
                          <Text size="sm">{clampText(record.entity.team, 100)}</Text>
                        )}
                      </Table.Td>
                      <Table.Td>
                        <ConformanceStatusBadge token={record.status} />
                      </Table.Td>
                      <Table.Td>
                        <AdrConformanceReviewCell latest={record.latest} dueOn={record.dueOn} freshUntil={record.freshUntil} status={record.status} />
                      </Table.Td>
                    </Table.Tr>
                  );
                })}
              </Table.Tbody>
            </WorkspaceTable>
          )}
        </div>
      )}
      <CompactPagination page={page} totalPages={totalPages} onChange={setPage} disabled={waiting} />
      <VisuallyHidden role="status" aria-live="polite">
        {answered ? t("conformance.records.announce", { count: Math.min(total, MAX_COUNT), page, pages: Math.max(1, totalPages) }) : ""}
      </VisuallyHidden>
    </Stack>
  );
}

/**
 * The assets an ADR governs, worst first (Toadie's own order: there is no sort), with a status and a team filter and a pager. It sits under
 * the summary and asks for nothing while the summary is being asked for (`summaryBusy`). Its own error boundary: Toadie's page is another
 * trust domain, and a surprise in it must not take the summary down with it.
 */
export default function AdrConformanceRecords({ adrId, byTeam, summaryBusy }: { adrId: number; byTeam: readonly Team[]; summaryBusy: boolean }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  // Bumping the key remounts the boundary (the panel's own fallback does the same); the cached pages go too, or the remount would draw the
  // same answer that crashed it.
  const [attempt, setAttempt] = useState(0);
  const refresh = () => {
    queryClient.removeQueries({ queryKey: ["conformance", adrId, "records"] });
    setAttempt((current) => current + 1);
  };
  return (
    <ErrorBoundary
      key={attempt}
      fallback={
        <FormErrorAlert>
          <Stack gap="xs" align="flex-start">
            <Text size="sm">{t("conformance.records.crashed")}</Text>
            <Button size="compact-sm" variant="default" onClick={refresh}>
              {t("conformance.panel.refresh")}
            </Button>
          </Stack>
        </FormErrorAlert>
      }
    >
      <RecordsList adrId={adrId} byTeam={byTeam} summaryBusy={summaryBusy} />
    </ErrorBoundary>
  );
}
