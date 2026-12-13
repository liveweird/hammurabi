import { useState } from "react";
import { useTranslation } from "react-i18next";
import { Alert, Box } from "@mantine/core";
import { useSessionExpiresAt } from "../auth";
import { useSessionEndWarning } from "../hooks/useSessionEndWarning";
import { browserTimeZone, formatTime } from "../utils/formatDate";

/**
 * The warning a few minutes before an Okta-started session reaches its absolute limit (`LoginResponse.sessionExpiresAt`): the absolute
 * end time, no countdown, nothing that extends the session (nothing can: the server ends it at the cap). It is informational: the
 * server alone ends the session. Nothing renders for a session without an end. The live region is mounted for the whole session so it
 * exists BEFORE its text does (a region that appears with its content is often not announced); the alert inside is a plain group, not
 * `role="alert"`. Dismissal is remembered per end time, so a new end shows the notice again.
 */
export default function SessionEndNotice() {
  const { t } = useTranslation();
  const end = useSessionExpiresAt();
  const due = useSessionEndWarning();
  const [dismissedEnd, setDismissedEnd] = useState<number | null>(null);
  if (end === null) return null;
  return (
    <Box role="status">
      {due && dismissedEnd !== end && (
        <Alert
          color="orange"
          variant="light"
          role="group"
          title={t("auth.sessionEnd.title", { time: formatTime(end, browserTimeZone()) })}
          withCloseButton
          closeButtonLabel={t("common.action.close")}
          onClose={() => setDismissedEnd(end)}
          mb="md"
          data-print="hide"
        >
          {t("auth.sessionEnd.body")}
        </Alert>
      )}
    </Box>
  );
}
