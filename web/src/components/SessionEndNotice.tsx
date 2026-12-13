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
 * `role="alert"`. Past the end (an idle tab: the server ends the session at its next request) the same alert says it ended and to sign
 * in again. Dismissal is remembered per end time and phase, so a new end, or the "ended" notice after a closed warning, shows again.
 */
export default function SessionEndNotice() {
  const { t } = useTranslation();
  const end = useSessionExpiresAt();
  const phase = useSessionEndWarning();
  // What was dismissed: this end, in this phase (a warning closed does not hide the later "ended" notice).
  const [dismissed, setDismissed] = useState<string | null>(null);
  if (end === null) return null;
  const key = `${end}:${phase}`;
  const shown = phase !== "none" && dismissed !== key;
  // Formatted only for the alert that renders (the stored end is range-checked, but a formatter is never run for nothing).
  const time = shown ? formatTime(end, browserTimeZone()) : "";
  return (
    <Box role="status">
      {shown && (
        <Alert
          color="orange"
          variant="light"
          role="group"
          title={phase === "ended" ? t("auth.sessionEnd.endedTitle", { time }) : t("auth.sessionEnd.title", { time })}
          withCloseButton
          closeButtonLabel={t("common.action.close")}
          onClose={() => setDismissed(key)}
          mb="md"
          data-print="hide"
        >
          {phase === "ended" ? t("auth.sessionEnd.endedBody") : t("auth.sessionEnd.body")}
        </Alert>
      )}
    </Box>
  );
}
