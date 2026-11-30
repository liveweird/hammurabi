import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { Code, Stack, Table, Text } from "@mantine/core";
import type { AdrEnforcement, AdrOverride, AdrResponse } from "../api/adrs";
import { entityKey } from "../utils/enforcementForm";
import classes from "../theme.module.css";
import ScrollRegion from "./ScrollRegion";

function Row({ label, children }: { label: string; children: ReactNode }) {
  return (
    <div>
      <Text size="xs" c="dimmed">
        {label}
      </Text>
      <Text size="sm" component="div" className={classes.breakWord}>
        {children}
      </Text>
    </div>
  );
}

/** The mode of a stored enforcement document and its parameters, as read-only rows. Manual instructions are PLAIN text, never Markdown. */
function ModeRows({ enforcement }: { enforcement: AdrEnforcement }) {
  const { t } = useTranslation();
  return (
    <>
      <Row label={t("conformance.view.mode")}>{t(`conformance.mode.${enforcement.mode}`)}</Row>
      {enforcement.mode === "AUTOMATED" && enforcement.automated && (
        <>
          <Row label={t("conformance.view.checkId")}>{enforcement.automated.checkId}</Row>
          <Row label={t("conformance.view.freshnessDays")}>{enforcement.automated.freshnessDays}</Row>
        </>
      )}
      {enforcement.mode === "MANUAL" && enforcement.manual && (
        <>
          <Row label={t("conformance.view.cadenceDays")}>{enforcement.manual.cadenceDays}</Row>
          <Row label={t("conformance.view.instructions")}>
            <span className={classes.preWrap}>{enforcement.manual.instructions}</span>
          </Row>
        </>
      )}
      <Row label={t("conformance.view.complyBy")}>{enforcement.complyBy ?? t("conformance.view.complyByNone")}</Row>
    </>
  );
}

/** One override's parameters, as small labelled lines: the check name and freshness, or the cadence and the PLAIN-text instructions. */
function OverrideParameters({ override }: { override: AdrOverride }) {
  const { t } = useTranslation();
  const line = (label: string, value: ReactNode) => (
    <Text size="xs" component="div" className={classes.breakWord}>
      <Text span size="xs" c="dimmed">
        {label}:
      </Text>{" "}
      {value}
    </Text>
  );
  // The server stores exactly the body of the mode (the other is null); a document that has neither shows no parameters.
  if (override.automated) {
    return (
      <>
        {line(t("conformance.view.checkId"), override.automated.checkId)}
        {line(t("conformance.view.freshnessDays"), override.automated.freshnessDays)}
      </>
    );
  }
  if (!override.manual) return null;
  return (
    <>
      {line(t("conformance.view.cadenceDays"), override.manual.cadenceDays)}
      {line(t("conformance.view.instructions"), <span className={classes.preWrap}>{override.manual.instructions}</span>)}
    </>
  );
}

function OverridesTable({ overrides }: { overrides: AdrOverride[] }) {
  const { t } = useTranslation();
  return (
    <ScrollRegion label={t("conformance.view.overridesAria")} minWidth={620}>
      <Table aria-label={t("conformance.view.overridesAria")}>
        <Table.Thead>
          <Table.Tr>
            <Table.Th>{t("conformance.view.blueprint")}</Table.Th>
            <Table.Th>{t("conformance.view.identifier")}</Table.Th>
            <Table.Th>{t("conformance.view.overrideMode")}</Table.Th>
            <Table.Th>{t("conformance.view.overrideParameters")}</Table.Th>
          </Table.Tr>
        </Table.Thead>
        <Table.Tbody>
          {overrides.map((override) => (
            <Table.Tr key={entityKey(override.entity)} className={classes.topAligned}>
              <Table.Td className={classes.breakWord}>{override.entity.blueprint}</Table.Td>
              <Table.Td className={classes.breakWord}>{override.entity.identifier}</Table.Td>
              <Table.Td>{t(`conformance.mode.${override.mode}`)}</Table.Td>
              <Table.Td>
                <OverrideParameters override={override} />
              </Table.Td>
            </Table.Tr>
          ))}
        </Table.Tbody>
      </Table>
    </ScrollRegion>
  );
}

/**
 * What an ADR applies to, read-only, in every status: the scope query (monospace), the mode and its parameters, the comply-by day and the
 * per-asset overrides. It is our own stored data (an Approver reads it before approving), shown as plain text nodes only.
 */
export default function AdrEnforcementView({ adr }: { adr: AdrResponse }) {
  const { t } = useTranslation();
  return (
    <Stack gap="sm">
      <div>
        <Text size="xs" c="dimmed">
          {t("conformance.view.scope")}
        </Text>
        {adr.scopeQuery === null ? (
          <Text size="sm">{t("conformance.view.scopeNone")}</Text>
        ) : (
          <Code block data-testid="scope-query">
            {adr.scopeQuery}
          </Code>
        )}
      </div>
      {adr.enforcement ? <ModeRows enforcement={adr.enforcement} /> : <Row label={t("conformance.view.mode")}>{t("conformance.mode.none")}</Row>}
      <div>
        <Text size="xs" c="dimmed">
          {t("conformance.view.overrides")}
        </Text>
        {adr.overrides.length === 0 ? <Text size="sm">{t("conformance.view.overridesNone")}</Text> : <OverridesTable overrides={adr.overrides} />}
      </div>
    </Stack>
  );
}
