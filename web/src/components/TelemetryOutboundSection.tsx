import { useTranslation } from "react-i18next";
import type { TFunction } from "i18next";
import { Alert, Stack, Text } from "@mantine/core";
import type { TelemetryCurrent } from "../api/telemetry";
import { formatCount } from "../utils/telemetryFormat";
import TelemetryValueTable from "./TelemetryValueTable";

/** The target in words (today only `toadie`, the conformance service); an unknown target reads as the server sent it. */
function targetName(t: TFunction, target: string): string {
  return target === "toadie" ? t("telemetry.outbound.target.toadie") : target;
}

/**
 * Outbound: what the pushes to another service did over the latest sample interval (delivered, failed and will retry, refused for good)
 * and how many are still waiting. Shown by the panel only while an integration is on (the server lists a target only then). Figures
 * only, no trend.
 */
export default function TelemetryOutboundSection({ current }: { current: TelemetryCurrent }) {
  const { t } = useTranslation();
  const minutes = Math.max(1, Math.round(current.sampleIntervalSeconds / 60));
  return (
    <Stack gap="md">
      <Text size="xs" c="dimmed">
        {t("telemetry.outbound.window", { minutes })}
      </Text>
      {current.outbound.map((target) => (
        <Stack key={target.target} gap="xs">
          {target.registryFull && (
            <Alert color="orange" variant="light" title={t("telemetry.outbound.registryFull.title", { target: targetName(t, target.target) })}>
              {t("telemetry.outbound.registryFull.message", { target: targetName(t, target.target) })}
            </Alert>
          )}
          <TelemetryValueTable
            label={t("telemetry.outbound.tableAria", { target: targetName(t, target.target) })}
            rows={[
              { label: t("telemetry.outbound.pending", { target: targetName(t, target.target) }), value: formatCount(target.pending) },
              { label: t("telemetry.outbound.delivered"), value: formatCount(target.delivered) },
              { label: t("telemetry.outbound.failed"), value: formatCount(target.failed) },
              { label: t("telemetry.outbound.rejected"), value: formatCount(target.rejected) },
              { label: t("telemetry.outbound.diverged"), value: formatCount(target.diverged) },
            ]}
          />
        </Stack>
      ))}
    </Stack>
  );
}
