import { useId } from "react";
import { useTranslation } from "react-i18next";
import { Badge, Button, Group, List, Stack, Table, Text, Title } from "@mantine/core";
import type { components } from "../api/schema";
import {
  clampText,
  diagnosticLabel,
  formatCount,
  MAX_DIAGNOSTIC_ROWS,
  MAX_GROUP_ROWS,
  MAX_SAMPLE_ROWS,
  position,
  safeToadieTime,
} from "../utils/conformance";
import { browserTimeZone, formatDateTime } from "../utils/formatDate";
import classes from "../theme.module.css";
import ScrollRegion from "./ScrollRegion";

type ScopePreview = components["schemas"]["ScopePreviewResponse"];
type Diagnostic = components["schemas"]["ConformanceDiagnostic"];
/** The pick action of a sample row: the asset's blueprint and identifier, as Toadie sent them. */
type PickSample = (entity: { blueprint: string; identifier: string }) => void;

const SHORT = 100;
const LONG = 500;

/** One finding: the code (words when we know it, else the clamped token), where, and Toadie's message and suggestion as TEXT nodes. */
function DiagnosticItem({ diagnostic }: { diagnostic: Diagnostic }) {
  const { t } = useTranslation();
  const label = diagnosticLabel(diagnostic.code);
  const line = position(diagnostic.line);
  const column = position(diagnostic.column);
  const message = clampText(diagnostic.message, LONG);
  const suggestion = clampText(diagnostic.suggestion, LONG);
  return (
    <List.Item>
      <Group gap="xs" align="center">
        <Badge color="red" variant="light">
          {label ? t(label) : clampText(diagnostic.code, 64)}
        </Badge>
        {line !== null && column !== null && <Text size="xs" c="dimmed">{t("conformance.preview.position", { line, column })}</Text>}
      </Group>
      {message !== "" && (
        <Text size="sm" className={classes.breakWord}>
          {message}
        </Text>
      )}
      {suggestion !== "" && (
        <Text size="xs" c="dimmed" className={classes.breakWord}>
          {t("conformance.preview.suggestion")}
          {suggestion}
        </Text>
      )}
    </List.Item>
  );
}

function CountTable({ label, head, rows }: { label: string; head: string; rows: { key: string; name: string; count: number }[] }) {
  const { t } = useTranslation();
  return (
    <ScrollRegion label={label} minWidth={260}>
      <Table aria-label={label}>
        <Table.Thead>
          <Table.Tr>
            <Table.Th>{head}</Table.Th>
            <Table.Th>{t("conformance.preview.count")}</Table.Th>
          </Table.Tr>
        </Table.Thead>
        <Table.Tbody>
          {rows.map((row) => (
            <Table.Tr key={row.key}>
              <Table.Td className={classes.breakWord}>{row.name}</Table.Td>
              <Table.Td>{formatCount(row.count)}</Table.Td>
            </Table.Tr>
          ))}
        </Table.Tbody>
      </Table>
    </ScrollRegion>
  );
}

/**
 * One sample row's "Add override": named by its own words, the row's identifier cell and its blueprint cell (`aria-labelledby`: two assets can share an identifier), never by an i18n template, since
 * the identifier is Toadie's text and must stay a text node. The names go on RAW: the form's grammar gate judges them, not `clampText`.
 */
function PickButton({ entity, identifierId, blueprintId, onPick }: { entity: ScopePreview["sample"][number]; identifierId: string; blueprintId: string; onPick: PickSample }) {
  const { t } = useTranslation();
  const id = useId();
  return (
    <Button id={id} type="button" size="compact-xs" variant="default" aria-labelledby={`${id} ${identifierId} ${blueprintId}`} onClick={() => onPick({ blueprint: entity.blueprint, identifier: entity.identifier })}>
      {t("conformance.overrides.pick")}
    </Button>
  );
}

function SampleTable({ sample, onPick }: { sample: ScopePreview["sample"]; onPick?: PickSample }) {
  const { t } = useTranslation();
  const label = t("conformance.preview.sample");
  const rowId = useId();
  return (
    <ScrollRegion label={label} minWidth={onPick ? 600 : 480}>
      <Table aria-label={label}>
        <Table.Thead>
          <Table.Tr>
            <Table.Th>{t("conformance.preview.blueprint")}</Table.Th>
            <Table.Th>{t("conformance.preview.identifier")}</Table.Th>
            <Table.Th>{t("conformance.preview.assetTitle")}</Table.Th>
            <Table.Th>{t("conformance.preview.team")}</Table.Th>
            {onPick && <Table.Th>{t("conformance.overrides.pickHead")}</Table.Th>}
          </Table.Tr>
        </Table.Thead>
        <Table.Tbody>
          {sample.slice(0, MAX_SAMPLE_ROWS).map((entity, index) => (
            <Table.Tr key={`${index}-${entity.id}`}>
              <Table.Td className={classes.breakWord} id={`${rowId}-${index}-blueprint`}>
                {clampText(entity.blueprint, SHORT)}
              </Table.Td>
              <Table.Td className={classes.breakWord} id={`${rowId}-${index}`}>
                {clampText(entity.identifier, SHORT)}
              </Table.Td>
              <Table.Td className={classes.breakWord}>{clampText(entity.title, SHORT)}</Table.Td>
              <Table.Td className={classes.breakWord}>{clampText(entity.team, SHORT)}</Table.Td>
              {onPick && (
                <Table.Td>
                  <PickButton entity={entity} identifierId={`${rowId}-${index}`} blueprintId={`${rowId}-${index}-blueprint`} onPick={onPick} />
                </Table.Td>
              )}
            </Table.Tr>
          ))}
        </Table.Tbody>
      </Table>
    </ScrollRegion>
  );
}

/**
 * Toadie's answer to a scope query: its diagnostics, or the counts, the two breakdowns and a sample - every string clamped, all text. With
 * `onPick` each sample row also offers "Add override" (the overrides editor's way in from the preview).
 */
export default function AdrScopePreviewResult({ preview, onPick }: { preview: ScopePreview; onPick?: PickSample }) {
  const { t } = useTranslation();
  const diagnostics = preview.diagnostics.slice(0, MAX_DIAGNOSTIC_ROWS);
  if (diagnostics.length > 0) {
    return (
      <Stack gap="xs">
        <Title order={4} size="h5">
          {t("conformance.preview.diagnostics")}
        </Title>
        <List spacing="xs" aria-label={t("conformance.preview.diagnosticsAria")}>
          {diagnostics.map((diagnostic, index) => (
            <DiagnosticItem key={`${index}-${diagnostic.code}`} diagnostic={diagnostic} />
          ))}
        </List>
      </Stack>
    );
  }
  const byBlueprint = preview.byBlueprint.slice(0, MAX_GROUP_ROWS).map((row, index) => ({ key: `${index}-${row.blueprint}`, name: clampText(row.blueprint, SHORT), count: row.count }));
  const byTeam = preview.byTeam.slice(0, MAX_GROUP_ROWS).map((row, index) => ({
    key: `${index}-${row.team ?? ""}`,
    name: row.team === null ? t("conformance.preview.noTeam") : clampText(row.team, SHORT),
    count: row.count,
  }));
  const evaluatedAt = safeToadieTime(preview.evaluatedAt);
  const evaluated = evaluatedAt === null ? null : formatDateTime(evaluatedAt, browserTimeZone());
  return (
    <Stack gap="sm">
      <Group gap="lg">
        <Text size="sm">
          {t("conformance.preview.total")}: <strong>{formatCount(preview.total)}</strong>
        </Text>
        <Text size="sm">
          {t("conformance.preview.undetermined")}: <strong>{formatCount(preview.undetermined)}</strong>
        </Text>
        {evaluated !== null && <Text size="xs" c="dimmed">{t("conformance.preview.evaluatedAt", { when: evaluated })}</Text>}
      </Group>
      {byBlueprint.length > 0 && (
        <>
          <Title order={4} size="h5">
            {t("conformance.preview.byBlueprint")}
          </Title>
          <CountTable label={t("conformance.preview.byBlueprint")} head={t("conformance.preview.blueprint")} rows={byBlueprint} />
        </>
      )}
      {byTeam.length > 0 && (
        <>
          <Title order={4} size="h5">
            {t("conformance.preview.byTeam")}
          </Title>
          <CountTable label={t("conformance.preview.byTeam")} head={t("conformance.preview.team")} rows={byTeam} />
        </>
      )}
      {preview.sample.length > 0 ? (
        <>
          <Title order={4} size="h5">
            {t("conformance.preview.sample")}
          </Title>
          <SampleTable sample={preview.sample} onPick={onPick} />
        </>
      ) : (
        preview.total === 0 && <Text size="sm" c="dimmed">{t("conformance.preview.sampleNone")}</Text>
      )}
    </Stack>
  );
}
