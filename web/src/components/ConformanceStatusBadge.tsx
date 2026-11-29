import { useTranslation } from "react-i18next";
import { Badge } from "@mantine/core";
import { statusView } from "../utils/conformance";

/** A conformance status as its coloured badge: Toadie's token is looked up in a Map, so a status this build does not know is a neutral gray "Other status". */
export default function ConformanceStatusBadge({ token }: { token: string }) {
  const { t } = useTranslation();
  const view = statusView(token);
  return (
    <Badge color={view.color} variant="light">
      {t(view.label)}
    </Badge>
  );
}
