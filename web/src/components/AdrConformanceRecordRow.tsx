import { useId } from "react";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import { Anchor, Button, Table, Text } from "@mantine/core";
import type { components } from "../api/schema";
import { adrWaiverPath } from "../utils/adrLinks";
import { clampText, recordWaiver, webLink } from "../utils/conformance";
import classes from "../theme.module.css";
import AdrConformanceReviewCell from "./AdrConformanceReviewCell";
import type { WaiverRequestEntity } from "./AdrWaiverRequestModal";
import ConformanceLink from "./ConformanceLink";
import ConformanceStatusBadge from "./ConformanceStatusBadge";

type ConformanceRecord = components["schemas"]["ConformanceRecord"];

/**
 * One asset of the records list, as Toadie sent it (every string a text node, identity first, the title dimmed). With `onRequestWaiver`
 * (the server said the ADR takes a waiver request) the last cell holds the **Request waiver** action, named by its own words plus the asset's
 * identifier and blueprint nodes (`aria-labelledby`), never an i18n template, since those names are Toadie's text. An EXEMPT row (by its
 * `status`) draws "Exempt until <day>" in that cell, linked to the waiver's card on this ADR's page, from the record's `waiver` WHEN it is
 * fit to draw (`recordWaiver`: a real day and an id of ours); the object is read for those two members only and the link is a router link
 * to our own route, never Toadie's `url`. The day is its own text node (never inside the i18n template).
 */
export default function AdrConformanceRecordRow({
  adrId,
  record,
  waiverColumn,
  onRequestWaiver,
}: {
  adrId: number;
  record: ConformanceRecord;
  /** Whether the table has the Waiver column (the list decides once, for every row). */
  waiverColumn: boolean;
  onRequestWaiver: ((entity: WaiverRequestEntity) => void) | null;
}) {
  const { t } = useTranslation();
  const identifierId = useId();
  const blueprintId = useId();
  const requestId = useId();
  const exemptId = useId();
  const dayId = useId();
  // The link is the server's (built from its own TOADIE_BROWSER_URL), and still only drawn when it passes the one gate.
  const entityLink = webLink(record.entityUrl);
  const identifier = clampText(record.entity.identifier, 200);
  const waiver = record.status === "EXEMPT" ? recordWaiver(record.waiver) : null;
  return (
    <Table.Tr className={classes.topAligned}>
      <Table.Td className={classes.breakAnywhere}>
        {entityLink === null ? (
          <Text id={identifierId} size="sm" ff="monospace">
            {identifier}
          </Text>
        ) : (
          // The id sits on the text itself: the anchor's own name also says "opens in a new tab", which a button's name must not repeat.
          <ConformanceLink link={entityLink} monospace>
            <span id={identifierId}>{identifier}</span>
          </ConformanceLink>
        )}
        <Text id={blueprintId} size="xs" c="dimmed">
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
      {waiverColumn && (
        <Table.Td>
          {/* An exempt asset has its waiver already: nothing to ask for (the cell stays, so the column keeps its shape). */}
          {record.status !== "EXEMPT" && onRequestWaiver !== null && (
            <Button
              id={requestId}
              size="compact-xs"
              variant="default"
              aria-labelledby={`${requestId} ${identifierId} ${blueprintId}`}
              onClick={() => onRequestWaiver({ blueprint: record.entity.blueprint, identifier: record.entity.identifier, title: record.entity.title })}
            >
              {t("conformance.waivers.request.row")}
            </Button>
          )}
          {waiver !== null && (
            <Anchor
              component={RouterLink}
              to={adrWaiverPath(adrId, waiver.waiverId)}
              size="sm"
              aria-labelledby={`${exemptId} ${dayId} ${identifierId} ${blueprintId}`}
            >
              <span id={exemptId}>{t("conformance.records.exemptUntil")}</span> <span id={dayId}>{waiver.until}</span>
            </Anchor>
          )}
        </Table.Td>
      )}
    </Table.Tr>
  );
}
