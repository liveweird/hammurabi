import { useTranslation } from "react-i18next";
import { Badge, Group, Stack, Text } from "@mantine/core";
import type { components } from "../api/schema";
import { clampText, hostLabel, resultFresh, reviewDue, safeToadieTime, verdictView, webLink } from "../utils/conformance";
import { browserTimeZone, formatDateTime } from "../utils/formatDate";
import classes from "../theme.module.css";
import ConformanceLink from "./ConformanceLink";
import { INK } from "../utils/inks";

type ConformanceRecord = components["schemas"]["ConformanceRecord"];

/**
 * A record's review at a glance (ported from Toadie's `ConformanceReviewCell`): the newest result's verdict, who reported it and when, and,
 * for a manual record with a due date, the due text, and for an automated one the freshness line. The reporter is a person's name and the verdict a runner's token: both are Toadie's, so they
 * are React text nodes (never inside an i18n template), the verdict goes through a Map with a gray fallback, and the reporter is clamped.
 * The overdue wording follows the record's STATUS (`reviewDue`), never the browser clock, and so does the freshness line (`resultFresh`: "fresh until" or, for `STALE`, "out of date since"; `freshUntil` is an instant, drawn in the reader's zone). An `ERROR` verdict is a warning badge (the runner failed to run, no result yet). Any Toadie user or runner can plant an evidence
 * address, so the server sends it as `evidenceUrl` only for a host the operator listed; it is then a link only through `webLink` (http(s),
 * no credentials, ASCII, the raw text starting with the scheme), opening in a new tab and labelled with its host, which is what a reader
 * judges it by. Otherwise the server's `evidenceHost` is drawn as plain text, so readers see that evidence exists and where it lives.
 * Hosts are cut from the START (`hostLabel`), and the cell wraps. A record with no result, no due date and no `freshUntil` (an automated one not yet
 * run) reads as a dash.
 */
export default function AdrConformanceReviewCell({
  latest,
  dueOn,
  freshUntil,
  status,
}: {
  latest: ConformanceRecord["latest"];
  dueOn: ConformanceRecord["dueOn"];
  freshUntil: ConformanceRecord["freshUntil"];
  status: string;
}) {
  const { t } = useTranslation();
  const due = reviewDue(status, dueOn, t);
  const fresh = resultFresh(status, freshUntil, t);
  if (!latest && (dueOn === null || dueOn === undefined) && (freshUntil === null || freshUntil === undefined)) {
    return (
      <Text size="sm" c="dimmed">
        —
      </Text>
    );
  }
  const reporter = clampText(latest?.reporter, 100).trim();
  const checkedAt = safeToadieTime(latest?.checkedAt);
  const when = checkedAt === null ? null : formatDateTime(checkedAt, browserTimeZone());
  const verdict = verdictView(latest?.verdict);
  const token = clampText(latest?.verdict, 32).trim();
  // The server sends the address only when its host is on the operator's list (TOADIE_EVIDENCE_HOSTS), else the host alone: text, no anchor.
  const evidence = webLink(latest?.evidenceUrl);
  const evidenceHost = hostLabel(latest?.evidenceHost);
  return (
    <Stack gap={2} align="flex-start" className={classes.breakAnywhere}>
      {!latest ? (
        <Text size="xs" c="dimmed">
          {t("conformance.review.never")}
        </Text>
      ) : (
        <>
          <Group gap={6} wrap="wrap">
            <Badge variant="light" color={verdict.color} size="sm" tt="none">
              {verdict.label ? t(verdict.label) : token || t("conformance.review.verdict.other")}
            </Badge>
          </Group>
          {evidence !== null ? (
            <ConformanceLink link={evidence} size="xs">
              {t("conformance.review.evidence")} <Text span inherit>({hostLabel(evidence.host)})</Text>
            </ConformanceLink>
          ) : (
            evidenceHost !== "" && (
              <Text size="xs" c="dimmed">
                {t("conformance.review.evidenceHost")} <Text span inherit>{evidenceHost}</Text>
              </Text>
            )
          )}
          {(reporter !== "" || when !== null) && (
            <Text size="xs" c="dimmed">
              {reporter !== "" && (
                <>
                  {t("conformance.review.by")} <Text span inherit>{reporter}</Text>
                  {when !== null && t("conformance.review.separator")}
                </>
              )}
              {when}
            </Text>
          )}
        </>
      )}
      {due !== null && (
        <Text size="xs" c={due.overdue ? INK.warning : "dimmed"}>
          {due.text}
        </Text>
      )}
      {fresh !== null && (
        <Text size="xs" c={fresh.stale ? INK.warning : "dimmed"}>
          {fresh.text}
        </Text>
      )}
    </Stack>
  );
}
