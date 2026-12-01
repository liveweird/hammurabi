import { Anchor, Badge, Box, Group, Text } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import type { AdrMyWorkWaiverRequest } from "../api/adrs";
import { adrWaiverPath } from "../utils/adrLinks";
import { epochMillisToIsoDate } from "../utils/isoDate";
import { relativeTime } from "../utils/relativeTime";
import classes from "../theme.module.css";

/**
 * The waiver requests that wait for the caller's decision (the Approver's queue in "Needs your action"): the asset (the requester's title when
 * there is one, else its identifier, then its blueprint, all text nodes), the ADR, who asked and when, and the day asked for. A row opens that
 * waiver's card on its ADR (`adrWaiverPath`). A request whose day is before TODAY (the server's UTC day, `generatedAt`, never the browser's
 * clock) can only be rejected now, and says so.
 */
export default function MyWorkWaiverRequests({ items, generatedAt }: { items: AdrMyWorkWaiverRequest[]; generatedAt: number }) {
  const { t } = useTranslation();
  const today = epochMillisToIsoDate(generatedAt);
  return (
    <ul className={`${classes.plainList} ${classes.divided}`} aria-label={t("myWork.waiverRequests.title")}>
      {items.map((request) => {
        const title = request.entityTitle !== null && request.entityTitle !== "" ? request.entityTitle : request.entity.identifier;
        const name = request.requestedByDeleted ? t("adrs.history.deletedAccount", { name: request.requestedByName }) : request.requestedByName;
        return (
          <Box component="li" key={request.waiverId} mx="md" py="sm" className={classes.breakAnywhere}>
            <Group justify="space-between" align="flex-start" wrap="nowrap" gap="sm">
              <div>
                <Anchor component={RouterLink} to={adrWaiverPath(request.adr.id, request.waiverId)} fw={600} size="sm">
                  {title}
                </Anchor>
                <Text size="xs" c="dimmed">
                  {request.entity.identifier} ({request.entity.blueprint})
                </Text>
                <Text size="xs" c="dimmed">
                  {request.adr.key} · {request.adr.name}
                </Text>
                <Text size="xs" c="dimmed">
                  {t("myWork.waiverRequests.requestedLine", { name, time: relativeTime(request.requestedAt, generatedAt, t), until: request.requestedUntil })}
                </Text>
              </div>
              {request.requestedUntil < today && (
                <Badge color="orange" variant="light" size="sm" style={{ flexShrink: 0 }}>
                  {t("myWork.waiverRequests.rejectOnly")}
                </Badge>
              )}
            </Group>
          </Box>
        );
      })}
    </ul>
  );
}
