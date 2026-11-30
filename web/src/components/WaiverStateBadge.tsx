import { Badge } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { WaiverState } from "../api/waivers";
import { WAIVER_STATE_COLOR } from "../utils/waivers";

/** A waiver's state as a light badge in its one colour and its localized name. */
export default function WaiverStateBadge({ state }: { state: WaiverState }) {
  const { t } = useTranslation();
  return (
    <Badge color={WAIVER_STATE_COLOR[state]} variant="light" style={{ flexShrink: 0 }}>
      {t(`conformance.waivers.state.${state}`)}
    </Badge>
  );
}
