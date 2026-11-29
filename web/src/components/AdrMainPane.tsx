import { useState, type ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { Badge, Stack, Tabs, Title, VisuallyHidden } from "@mantine/core";
import type { AdrResponse } from "../api/adrs";
import { DISCUSSION_KIND_COLOR } from "../utils/adrDiscussion";
import { hasAppliesToTab } from "../utils/conformance";
import AdrAppliesTo from "./AdrAppliesTo";
import AdrDiscussion from "./AdrDiscussion";
import AdrLifecycleDiagram from "./AdrLifecycleDiagram";

export type AdrTab = "document" | "discussion" | "issues" | "lifecycle" | "appliesTo";

/** A count badge: the number is what sighted users read, the visually hidden words are what the tab's accessible name adds. */
function CountBadge({ count, color, label }: { count: number; color: string; label: string }) {
  return (
    <Badge size="sm" circle color={color} variant="light">
      <span aria-hidden>{count}</span>
      <VisuallyHidden>{label}</VisuallyHidden>
    </Badge>
  );
}

/**
 * The ADR page's main pane: four tabs (a fifth, "Applies to", when the conformance integration is on or the ADR holds a scope) - the document (its five Markdown sections, or their editor: the caller passes it), the discussion
 * (comments and questions), the issues (issues and escalations) and the lifecycle (the workflow as a picture: where this ADR is, which moves
 * the caller may make). The active tab belongs to the PAGE (`tab`/`onTabChange`: Edit has to
 * bring the document forward). The discussion and issue tabs carry the counts the ADR serves (unanswered questions, open issues) and stay
 * readable in every status. A tab's panel is first rendered when the tab is first opened (no fetch before) and then STAYS mounted, hidden
 * while another tab is up, so an unsaved document edit, a composer draft and an inline entry editor survive a tab switch.
 */
export default function AdrMainPane({
  adr,
  tab,
  onTabChange,
  children,
}: {
  adr: AdrResponse;
  tab: AdrTab;
  onTabChange: (tab: AdrTab) => void;
  children: ReactNode;
}) {
  const { t } = useTranslation();
  // The Applies to tab exists only while the integration is on or the ADR holds a scope to remove; without it a request for the tab shows the document.
  const showAppliesTo = hasAppliesToTab(adr);
  const current: AdrTab = tab === "appliesTo" && !showAppliesTo ? "document" : tab;
  const [visited, setVisited] = useState<ReadonlySet<AdrTab>>(() => new Set([current]));
  if (!visited.has(current)) setVisited(new Set([...visited, current]));

  return (
    <Tabs value={current} onChange={(next) => next && onTabChange(next as AdrTab)} keepMounted>
      <Tabs.List>
        <Tabs.Tab value="document">{t("adrs.tab.document")}</Tabs.Tab>
        <Tabs.Tab
          value="discussion"
          rightSection={
            adr.unansweredQuestionCount > 0 && (
              <CountBadge count={adr.unansweredQuestionCount} color={DISCUSSION_KIND_COLOR.QUESTION} label={t("adrs.tab.unansweredAria", { count: adr.unansweredQuestionCount })} />
            )
          }
        >
          {t("adrs.tab.discussion")}
        </Tabs.Tab>
        <Tabs.Tab
          value="issues"
          rightSection={
            adr.openIssueCount > 0 && (
              <CountBadge count={adr.openIssueCount} color={DISCUSSION_KIND_COLOR.ISSUE} label={t("adrs.tab.openIssuesAria", { count: adr.openIssueCount })} />
            )
          }
        >
          {t("adrs.tab.issues")}
        </Tabs.Tab>
        <Tabs.Tab value="lifecycle">{t("adrs.tab.lifecycle")}</Tabs.Tab>
        {showAppliesTo && <Tabs.Tab value="appliesTo">{t("conformance.tab")}</Tabs.Tab>}
      </Tabs.List>
      <Tabs.Panel value="document" pt="md">
        {children}
      </Tabs.Panel>
      <Tabs.Panel value="discussion" pt="md">
        {visited.has("discussion") && <AdrDiscussion adr={adr} variant="discussion" />}
      </Tabs.Panel>
      <Tabs.Panel value="issues" pt="md">
        {visited.has("issues") && <AdrDiscussion adr={adr} variant="issues" />}
      </Tabs.Panel>
      <Tabs.Panel value="lifecycle" pt="md">
        {visited.has("lifecycle") && (
          <Stack gap="md">
            <Title order={3} size="h4">
              {t("adrs.lifecycle.title")}
            </Title>
            <AdrLifecycleDiagram currentStatus={adr.status} allowedTransitions={adr.allowedTransitions} expiresOn={adr.expiresOn} />
          </Stack>
        )}
      </Tabs.Panel>
      {showAppliesTo && (
        <Tabs.Panel value="appliesTo" pt="md">
          {visited.has("appliesTo") && <AdrAppliesTo adr={adr} />}
        </Tabs.Panel>
      )}
    </Tabs>
  );
}
