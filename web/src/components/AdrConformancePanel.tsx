import { useTranslation } from "react-i18next";
import { Alert, Badge, Button, Group, Stack, Table, Text, Title } from "@mantine/core";
import { useIsFetching, useQuery, type UseQueryResult } from "@tanstack/react-query";
import type { AdrEnforcementMode, AdrStatus } from "../api/adrs";
import { getAdrConformance } from "../api/conformance";
import type { components } from "../api/schema";
import { clampText, CONFORMANCE_STATUSES, formatCount, healthView, MAX_GROUP_ROWS, safeToadieTime, staleLegendKey, teamStatusParts, webLink, wholeCount } from "../utils/conformance";
import { browserTimeZone, formatDateTime } from "../utils/formatDate";
import classes from "../theme.module.css";
import AdrConformanceRecords from "./AdrConformanceRecords";
import ConformanceLink from "./ConformanceLink";
import ConformanceLoadAlert from "./ConformanceLoadAlert";
import ConformanceStatusBadge from "./ConformanceStatusBadge";
import ErrorBoundary from "./ErrorBoundary";
import FormErrorAlert from "./FormErrorAlert";
import LoadingBlock from "./LoadingBlock";
import ScrollRegion from "./ScrollRegion";

type Summary = components["schemas"]["ConformanceSummary"];
type AdrConformance = components["schemas"]["AdrConformance"];

/** A summary stays fresh for a minute (the server caches it as long): no polling, no refetch on focus, no retries. */
const SUMMARY_STALE_MS = 60_000;

function ScopeHealth({ token }: { token: string }) {
  const { t } = useTranslation();
  const view = healthView(token);
  return (
    <Alert color={view.color} variant="light" title={t("conformance.panel.healthTitle")}>
      {view.label ? t(view.label) : (
        <>
          {t("conformance.panel.healthOther")}
          {clampText(token, 64)}
        </>
      )}
    </Alert>
  );
}

/** One team's counts: the statuses we know, each with its own badge, and one "Other statuses" sum. */
function TeamStatuses({ byStatus }: { byStatus: Record<string, unknown> }) {
  const { t } = useTranslation();
  const { known, other } = teamStatusParts(byStatus);
  return (
    <Group gap={4}>
      {known.map(({ status, count }) => (
        <Group key={status} gap={4} wrap="nowrap">
          <ConformanceStatusBadge token={status} />
          <Text size="xs">{formatCount(count)}</Text>
        </Group>
      ))}
      {other > 0 && (
        <Group gap={4} wrap="nowrap">
          <Badge color="gray" variant="light">
            {t("conformance.panel.other")}
          </Badge>
          <Text size="xs">{formatCount(other)}</Text>
        </Group>
      )}
    </Group>
  );
}

/** The counts per status (all seven, worst first) and the per-team breakdown, every figure clamped and every name a text node. */
function SummaryTables({ summary }: { summary: Summary }) {
  const { t } = useTranslation();
  const teams = summary.byTeam.slice(0, MAX_GROUP_ROWS);
  return (
    <Stack gap="sm">
      <ScrollRegion label={t("conformance.panel.countsAria")} minWidth={260}>
        <Table aria-label={t("conformance.panel.countsAria")}>
          <Table.Thead>
            <Table.Tr>
              <Table.Th>{t("conformance.panel.status")}</Table.Th>
              <Table.Th>{t("conformance.panel.count")}</Table.Th>
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {CONFORMANCE_STATUSES.map((status) => (
              <Table.Tr key={status}>
                <Table.Td>
                  <ConformanceStatusBadge token={status} />
                </Table.Td>
                <Table.Td>{formatCount(summary.byStatus[status])}</Table.Td>
              </Table.Tr>
            ))}
          </Table.Tbody>
        </Table>
      </ScrollRegion>
      {teams.length > 0 && (
        <ScrollRegion label={t("conformance.panel.teamsAria")} minWidth={420}>
          <Table aria-label={t("conformance.panel.teamsAria")}>
            <Table.Thead>
              <Table.Tr>
                <Table.Th>{t("conformance.panel.team")}</Table.Th>
                <Table.Th>{t("conformance.panel.count")}</Table.Th>
                <Table.Th>{t("conformance.panel.status")}</Table.Th>
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {teams.map((team, index) => (
                <Table.Tr key={`${index}-${team.team ?? ""}`}>
                  <Table.Td className={classes.breakWord}>{team.team === null ? t("conformance.panel.noTeam") : clampText(team.team, 100)}</Table.Td>
                  <Table.Td>{formatCount(team.total)}</Table.Td>
                  <Table.Td>
                    <TeamStatuses byStatus={team.byStatus} />
                  </Table.Td>
                </Table.Tr>
              ))}
            </Table.Tbody>
          </Table>
        </ScrollRegion>
      )}
    </Stack>
  );
}

function SummaryView({
  adrId,
  summary,
  ruleUrl,
  modes,
  summaryBusy,
  canRequestWaiver,
}: {
  adrId: number;
  summary: Summary;
  ruleUrl: string | null | undefined;
  modes: readonly AdrEnforcementMode[];
  summaryBusy: boolean;
  canRequestWaiver: boolean;
}) {
  const { t } = useTranslation();
  const legend = staleLegendKey(modes);
  // The server's link to the rule's page in Toadie (null when it has no TOADIE_BROWSER_URL), drawn only through the one gate.
  const ruleLink = webLink(ruleUrl);
  const reconciledAt = safeToadieTime(summary.lastReconciledAt);
  const reconciled = reconciledAt === null ? null : formatDateTime(reconciledAt, browserTimeZone());
  return (
    <Stack gap="sm">
      {ruleLink !== null && (
        <Group>
          <ConformanceLink link={ruleLink}>{t("conformance.link.rule")}</ConformanceLink>
        </Group>
      )}
      {summary.scopeHealth !== null && summary.scopeHealth !== "" && <ScopeHealth token={summary.scopeHealth} />}
      <Group gap="lg">
        <Text size="sm">
          {t("conformance.panel.total")}: <strong>{formatCount(summary.total)}</strong>
        </Text>
        <Text size="sm">
          {t("conformance.panel.undetermined")}: <strong>{formatCount(summary.undetermined)}</strong>
        </Text>
      </Group>
      <Text size="xs" c="dimmed">
        {reconciled === null ? t("conformance.panel.neverReconciled") : t("conformance.panel.reconciled", { when: reconciled })}{" "}
        {t("conformance.panel.revision", { revision: formatCount(summary.revision) })}
      </Text>
      <SummaryTables summary={summary} />
      {/* "Stale" means an overdue review for a manual rule, a result older than the freshness window for an automated one, and either when the
          rule and its overrides use both modes (the legend explains the whole rule's count, never just the rows of the page shown). */}
      {legend !== null && (
        <Text size="xs" c="dimmed">
          {t(legend)}
        </Text>
      )}
      {wholeCount(summary.byStatus.NOT_APPLICABLE) > 0 && (
        <Text size="xs" c="dimmed">
          {t("conformance.panel.notApplicableLegend")}
        </Text>
      )}
      <AdrConformanceRecords adrId={adrId} byTeam={summary.byTeam} summaryBusy={summaryBusy} canRequestWaiver={canRequestWaiver} />
    </Stack>
  );
}

function PanelBody({
  summary,
  adrId,
  status,
  modes,
  canRequestWaiver,
}: {
  summary: UseQueryResult<AdrConformance>;
  adrId: number;
  status: AdrStatus;
  modes: readonly AdrEnforcementMode[];
  canRequestWaiver: boolean;
}) {
  const { t } = useTranslation();
  if (summary.isLoading) return <LoadingBlock />;
  if (summary.isError) {
    // Toadie's silence and its busyness each get a Retry; the server's one fixed sentence says why (the key, a lost rule), as its own line.
    return <ConformanceLoadAlert error={summary.error} fetching={summary.isFetching} onRetry={() => void summary.refetch()} />;
  }
  if (!summary.data?.pushed || summary.data.summary === null) {
    // A decision in force whose rule has not arrived is on its way (the outbox sends it within seconds); before that, it is not owed yet.
    return (
      <Text size="sm" c="dimmed">
        {t(status === "ACTIVE" ? "conformance.panel.notPushedActive" : "conformance.panel.notPushed")}
      </Text>
    );
  }
  // Keyed by the answer: a boundary that caught one bad summary starts afresh with the next one, which the panel's Refresh asks for.
  return (
    <ErrorBoundary key={summary.dataUpdatedAt} fallback={<FormErrorAlert>{t("conformance.panel.crashed")}</FormErrorAlert>}>
      <SummaryView
        adrId={adrId}
        summary={summary.data.summary}
        ruleUrl={summary.data.ruleUrl}
        modes={modes}
        summaryBusy={summary.isFetching}
        canRequestWaiver={canRequestWaiver}
      />
    </ErrorBoundary>
  );
}

/**
 * How far the assets an ADR governs comply, from Toadie's summary (a counts table) and, under it, the records with their review (no
 * overrides editor); links into Toadie only when the server sent them. Fetches nothing unless the ADR has a scope. Its own error boundary:
 * Toadie's data is another trust domain, so a surprise in it must never take the ADR page down. **Refresh** is always there: it asks for the
 * summary again and the records follow it (a rule reaches Toadie, and a waiver changes a record, a moment after the write). It rests, still
 * focusable, while a page of records is on its way: the server allows one call to Toadie in flight per user.
 */
export default function AdrConformancePanel({
  adrId,
  status,
  hasScope,
  modes = [],
  canRequestWaiver = false,
}: {
  adrId: number;
  status: AdrStatus;
  hasScope: boolean;
  /**
   * The modes the rule uses (its own and its overrides', `enforcementModes`): only MANUAL gets the legend that reads STALE as an overdue review,
   * only AUTOMATED the one that reads it as an old result, both a sentence that says either, none no legend.
   */
  modes?: readonly AdrEnforcementMode[];
  /** The server's verdict on the ADR (`canRequestWaiver`): a row of the records then offers "Request waiver". */
  canRequestWaiver?: boolean;
}) {
  const { t } = useTranslation();
  const summary = useQuery({
    // Outside the `["adrs"]` prefix: an ADR write refreshes that whole area and must not re-ask Toadie on every save.
    queryKey: ["conformance", adrId],
    queryFn: ({ signal }) => getAdrConformance(adrId, signal),
    enabled: hasScope,
    retry: false,
    staleTime: SUMMARY_STALE_MS,
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
  });
  const recordsFetching = useIsFetching({ queryKey: ["conformance", adrId, "records"] }) > 0;
  if (!hasScope) return null;
  return (
    <Stack gap="xs">
      <Group justify="space-between" align="center">
        <Title order={4} size="h5">
          {t("conformance.panel.title")}
        </Title>
        <Button
          size="compact-sm"
          variant="default"
          loading={summary.isFetching}
          aria-disabled={recordsFetching || undefined}
          onClick={() => {
            if (!recordsFetching) void summary.refetch();
          }}
        >
          {t("conformance.panel.refresh")}
        </Button>
      </Group>
      <ErrorBoundary fallback={<FormErrorAlert>{t("conformance.panel.crashed")}</FormErrorAlert>}>
        <PanelBody summary={summary} adrId={adrId} status={status} modes={modes} canRequestWaiver={canRequestWaiver} />
      </ErrorBoundary>
    </Stack>
  );
}
