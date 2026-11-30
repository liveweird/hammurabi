import { useEffect, useRef, useState } from "react";
import { useTranslation } from "react-i18next";
import { useLocation, useNavigate, useParams } from "react-router-dom";
import { Button, Grid, Paper, Stack } from "@mantine/core";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { IconPencil, IconTrash } from "@tabler/icons-react";
import { deleteAdr, exportAdr, getAdr, type AdrResponse } from "../api/adrs";
import { ApiError } from "../api/http";
import { useAdmin } from "../auth";
import AdrContentSections from "../components/AdrContentSections";
import AdrEditForm from "../components/AdrEditForm";
import AdrExportButton from "../components/AdrExportButton";
import AdrMainPane, { type AdrTab } from "../components/AdrMainPane";
import AdrSidePanel from "../components/AdrSidePanel";
import AdrSupersededBanner from "../components/AdrSupersededBanner";
import ConfirmDeleteModal from "../components/ConfirmDeleteModal";
import EditPageLoadState from "../components/EditPageLoadState";
import PageHeader from "../components/PageHeader";
import { useDeleteConfirm } from "../hooks/useDeleteConfirm";
import { ADR_APPLIES_TO_ID, ADR_DISCUSSION_ID, ADR_ISSUES_ID, ADR_VALIDITY_ID, ADR_WAIVERS_ID, adrsPath } from "../utils/adrLinks";
import { refreshQueriesAfterMutation } from "../utils/queryRefresh";
import { loadErrorMessage, saveErrorMessage } from "../utils/saveError";
import { WORKSPACE_MAX_WIDTH } from "../utils/layout";
import classes from "../theme.module.css";
import styles from "./AdrWorkspace.module.css";

/**
 * One ADR (`/adrs/:id`). The main pane is four tabs - the five Markdown sections (or their editor while editing), the discussion, the
 * issues and the lifecycle diagram - plus Applies to when the conformance integration is on or the ADR holds a scope (`AdrMainPane`); the side panel holds Status, DACI, Details and History. What the signed-in user may do comes from the server's verdicts on the ADR (`allowedTransitions`, `canEditContent`,
 * `canEditExpiry`, `canManageParticipants`, ...); only an ADMIN deletes. Every write refreshes the `["adrs"]` prefix, so the page, the history and the list
 * follow, and each write carries the revision the page holds.
 */
export default function AdrDetails() {
  const { id, waiverId } = useParams();
  // `/adrs/:id/waivers/:waiverId` (the link Toadie shows beside a waiver) is this page with the waivers section as its target.
  return <AdrDetailsPage key={id} id={Number(id)} onWaiver={waiverId !== undefined} />;
}

function AdrDetailsPage({ id, onWaiver }: { id: number; onWaiver: boolean }) {
  const { t } = useTranslation();
  const location = useLocation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const admin = useAdmin();
  const [editing, setEditing] = useState(false);
  const sectionId = onWaiver ? ADR_WAIVERS_ID : location.hash.slice(1);
  // The waivers are a section of the Applies to tab. An ADR without that tab (no scope, or no integration) shows the document, silently
  // (`AdrMainPane` falls back), and the missing heading is simply not focused.
  const linkedTab: AdrTab | null =
    sectionId === ADR_DISCUSSION_ID || sectionId === ADR_ISSUES_ID
      ? sectionId
      : sectionId === ADR_APPLIES_TO_ID || sectionId === ADR_WAIVERS_ID
        ? "appliesTo"
        : null;
  // A navigation supplies the initial tab. Manual switches on that visit keep the mounted drafts.
  const [selectedTab, setSelectedTab] = useState<{ locationKey: string; tab: AdrTab } | null>(null);
  const tab = selectedTab?.locationKey === location.key ? selectedTab.tab : linkedTab ?? "document";
  const selectTab = (next: AdrTab) => setSelectedTab({ locationKey: location.key, tab: next });
  // Set once the ADR is deleted: the page is on its way out and must not fetch the 404 of the ADR it just removed.
  const [deleted, setDeleted] = useState(false);
  const adr = useQuery({ queryKey: ["adrs", "detail", id], queryFn: () => getAdr(id), enabled: Number.isInteger(id) && id > 0 && !deleted });
  const handledSectionNavigation = useRef<string | null>(null);

  useEffect(() => {
    if (sectionId !== ADR_VALIDITY_ID && linkedTab === null) {
      handledSectionNavigation.current = null;
      return;
    }
    if (!adr.data || handledSectionNavigation.current === location.key) return;
    const target = document.getElementById(sectionId);
    if (!target) return;
    handledSectionNavigation.current = location.key;
    target.focus({ preventScroll: true });
    target.scrollIntoView({ block: "start" });
  }, [adr.data, linkedTab, location.key, sectionId]);

  const remove = useDeleteConfirm<AdrResponse>({
    mutationFn: (row) => deleteAdr(row.id),
    onSuccess: async (row) => {
      // Stop reading the ADR, leave, refresh the list and drop the deleted ADR's own queries (nothing observes them any more).
      setDeleted(true);
      navigate(adrsPath);
      await refreshQueriesAfterMutation(queryClient, ["adrs", "list"], ["adrs", "my-work"]);
      queryClient.removeQueries({ queryKey: ["adrs", "detail", row.id] });
      queryClient.removeQueries({ queryKey: ["adrs", "events", row.id] });
    },
    successMessage: t("adrs.toast.deleted"),
  });

  if (adr.isLoading || adr.isError || !adr.data) {
    const notFound = !Number.isInteger(id) || id <= 0 || (adr.error instanceof ApiError && adr.error.status === 404);
    return (
      <EditPageLoadState
        isLoading={adr.isLoading}
        message={notFound ? t("adrs.notFound") : loadErrorMessage(adr.error, t)}
        backTo={adrsPath}
        backLabel={t("adrs.backToList")}
        title={t("adrs.title")}
      />
    );
  }
  const data = adr.data;
  const mayEdit = data.canEditContent;

  return (
    <Stack gap="lg" maw={WORKSPACE_MAX_WIDTH}>
      <PageHeader
        title={data.name}
        documentTitle={`${data.key} · ${data.name}`}
        description={data.key}
        backTo={{ to: adrsPath, label: t("adrs.backToList") }}
        actions={
          <>
            <AdrExportButton label={t("adrs.export.markdown")} run={() => exportAdr(data.id)} />
            {mayEdit && !editing && (
              <Button variant="default" leftSection={<IconPencil size={16} />} onClick={() => {
                  selectTab("document");
                  setEditing(true);
                }}>
                {t("adrs.edit")}
              </Button>
            )}
            {admin && (
              <Button variant="light" color="red" leftSection={<IconTrash size={16} />} onClick={() => remove.requestDelete(data)}>
                {t("common.action.delete")}
              </Button>
            )}
          </>
        }
      />
      <AdrSupersededBanner adr={data} />
      <Grid gap={{ base: "md", lg: "lg" }} align="flex-start" className={styles.detailGrid}>
        <Grid.Col span={{ base: 12, lg: 8 }}>
          <Paper withBorder radius="lg" p={{ base: "sm", sm: "md" }} className={`${classes.surface} ${styles.pane}`}>
            <AdrMainPane adr={data} tab={tab} onTabChange={selectTab}>
              {editing ? <AdrEditForm adr={data} onClose={() => setEditing(false)} /> : <AdrContentSections adr={data} />}
            </AdrMainPane>
          </Paper>
        </Grid.Col>
        <Grid.Col span={{ base: 12, lg: 4 }}>
          <Paper withBorder radius="lg" p={{ base: "md", sm: "lg" }} className={`${classes.surface} ${styles.pane} ${styles.sidePanel}`}>
            <AdrSidePanel adr={data} onOpenAppliesTo={() => selectTab("appliesTo")} />
          </Paper>
        </Grid.Col>
      </Grid>
      <ConfirmDeleteModal
        confirm={remove}
        title={t("adrs.deleteTitle")}
        errorTitle={t("adrs.deleteFailed")}
        errorMessage={(err) => saveErrorMessage(err, t, { tooManyRequests: "common.error.tooManyRequests", forbidden: "adrs.error.forbidden", notFound: "adrs.error.gone", failedStatus: "common.error.actionFailedStatus", failed: "common.error.actionFailed" })}
        body={(target) => t("adrs.deleteBody", { key: target.key, name: target.name })}
      />
    </Stack>
  );
}
