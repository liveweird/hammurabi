import { useTranslation } from "react-i18next";
import { Alert, Anchor, Code, Stack, Text } from "@mantine/core";
import type { AdrResponse } from "../api/adrs";

/**
 * Next to the activate action: what activating makes of this ADR. An Approver must SEE the scope before approving (a Contributor may have
 * attached it through the API, and activating turns it into a rule Toadie enforces), so while the ADR is in review with a scope, and only for
 * a caller whose move to `ACTIVE` is offered, the Status section carries this orange notice with the WHOLE scope (at most 2,000 characters, in
 * a bounded, scrollable, focusable block: a cut-off could hide a broad clause behind a long run of blanks), the mode, how many per-asset
 * overrides it carries (a line only when there are any) and a link to the tab.
 * Our own stored data, drawn as text.
 */
export default function AdrReviewScopeNotice({ adr, onOpenAppliesTo }: { adr: AdrResponse; onOpenAppliesTo: () => void }) {
  const { t } = useTranslation();
  if (adr.status !== "IN_REVIEW" || adr.scopeQuery === null || !adr.allowedTransitions.includes("ACTIVE")) return null;
  return (
    <Alert color="orange" variant="light" title={t("conformance.gate.title")}>
      <Stack gap={6} align="flex-start">
        <Text size="xs">{t("conformance.gate.body")}</Text>
        <Text size="xs" fw={600}>
          {t("conformance.gate.scope")}
        </Text>
        <Code
          block
          fz="xs"
          w="100%"
          mah={160}
          // The theme's Code never scrolls; this one must (a long query), so it is a labelled, keyboard-reachable region.
          style={{ overflow: "auto" }}
          tabIndex={0}
          role="region"
          aria-label={t("conformance.gate.scopeAria")}
          data-testid="gate-scope"
        >
          {adr.scopeQuery}
        </Code>
        <Text size="xs">
          <strong>{t("conformance.gate.mode")}</strong>{" "}
          {adr.enforcement ? t(`conformance.mode.${adr.enforcement.mode}`) : t("conformance.gate.missing")}
        </Text>
        {adr.overrides.length > 0 && (
          <Text size="xs">
            <strong>{t("conformance.gate.overrides")}</strong> {adr.overrides.length}
          </Text>
        )}
        <Anchor component="button" type="button" size="xs" onClick={onOpenAppliesTo}>
          {t("conformance.gate.open")}
        </Anchor>
      </Stack>
    </Alert>
  );
}
