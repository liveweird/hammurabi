import { useTranslation } from "react-i18next";
import { Badge, Group, Stack, Text } from "@mantine/core";
import type { components } from "../api/schema";
import { clampText, reviewDue, safeToadieTime, verdictView } from "../utils/conformance";
import { browserTimeZone, formatDateTime } from "../utils/formatDate";

type ConformanceRecord = components["schemas"]["ConformanceRecord"];

/**
 * A record's review at a glance (ported from Toadie's `ConformanceReviewCell`): the newest result's verdict, who reported it and when, and,
 * for a record with a due date, the due text. The reporter is a person's name and the verdict a runner's token: both are Toadie's, so they
 * are React text nodes (never inside an i18n template), the verdict goes through a Map with a gray fallback, and the reporter is clamped.
 * The overdue wording follows the record's STATUS (`reviewDue`), never the browser clock. No link: the evidence address is not drawn here. A record with no result and no due date (an automated one not yet run) reads as a dash.
 */
export default function AdrConformanceReviewCell({ latest, dueOn, status }: { latest: ConformanceRecord["latest"]; dueOn: ConformanceRecord["dueOn"]; status: string }) {
  const { t } = useTranslation();
  const due = reviewDue(status, dueOn, t);
  if (!latest && (dueOn === null || dueOn === undefined)) {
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
  return (
    <Stack gap={2} align="flex-start">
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
        <Text size="xs" c={due.overdue ? "orange.8" : "dimmed"}>
          {due.text}
        </Text>
      )}
    </Stack>
  );
}
