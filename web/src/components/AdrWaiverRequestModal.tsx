import { useState, type FormEvent } from "react";
import { useTranslation } from "react-i18next";
import { Button, Group, Modal, Stack, Text, TextInput } from "@mantine/core";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { requestWaiver } from "../api/waivers";
import { useDraftGuard } from "../hooks/useDraftGuard";
import { charCountDescription } from "../utils/charCount";
import { clampText } from "../utils/conformance";
import { refreshQueriesAfterMutation } from "../utils/queryRefresh";
import { showSuccessToast } from "../utils/toast";
import {
  REFUSED_BY_SERVER,
  usableEntityTitle,
  utcToday,
  WAIVER_LIMITS,
  waiverProblemField,
  waiverRequestBody,
  waiverRequestProblems,
  type WaiverField,
} from "../utils/waivers";
import { adrConflict } from "../utils/adrErrors";
import AdrWriteError from "./AdrWriteError";
import { INK } from "../utils/inks";

/** The asset a request is for when it comes from a row of the records list: Toadie's own text, shown as text nodes and never edited. */
export type WaiverRequestEntity = { blueprint: string; identifier: string; title: string | null | undefined };

/**
 * Asks for a waiver for ONE asset. From a row of the conformance records the asset is given (identity first, its title dimmed); from the
 * waivers section it is typed (a blueprint and an identifier in Toadie's grammar, `utils/entityGrammar.ts`: a waiver may be asked for an asset
 * that is not in scope yet). The reason is ONE line and leaves this application once approved, so the form says so. The browser mirrors the
 * server's bounds (`utils/waivers.ts`); a 400 that still comes back is shown beside its field, the typed 409s as the orange notice. The modal is
 * mounted only while it is open, so each opening starts empty.
 */
export default function AdrWaiverRequestModal({ adrId, entity, onClose }: { adrId: number; entity?: WaiverRequestEntity; onClose: () => void }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [blueprint, setBlueprint] = useState(entity?.blueprint ?? "");
  const [identifier, setIdentifier] = useState(entity?.identifier ?? "");
  const [entityTitle, setEntityTitle] = useState(usableEntityTitle(entity?.title));
  const [reason, setReason] = useState("");
  const [requestedUntil, setRequestedUntil] = useState("");
  const [showProblems, setShowProblems] = useState(false);
  const typed = entity === undefined;
  const { markSaved, requestDiscard } = useDraftGuard(reason !== "" || requestedUntil !== "" || (typed && (blueprint !== "" || identifier !== "" || entityTitle !== "")));
  const today = utcToday();
  const values = { blueprint, identifier, entityTitle, reason, requestedUntil };
  const problems = waiverRequestProblems(values, today);

  const send = useMutation({
    mutationFn: () => requestWaiver(adrId, waiverRequestBody(values)),
    onSuccess: async () => {
      markSaved();
      await refreshQueriesAfterMutation(queryClient, ["adrs"]);
      showSuccessToast(t("conformance.waivers.toast.requested"));
      onClose();
    },
  });
  // A 400 the mirror did not catch is shown beside the field the server named; one that names none stays the alert below.
  const refusedField = send.isError ? waiverProblemField(send.error) : null;
  // Only a field the form DRAWS can carry the refusal (a given asset has no inputs, the title is drawn only when typed); any other 400 is the alert.
  const refused = refusedField !== null && (typed || refusedField === "reason" || refusedField === "requestedUntil") ? refusedField : null;
  const message = (field: WaiverField) => {
    const key = showProblems ? problems[field] : undefined;
    const shown = key ?? (refused === field ? REFUSED_BY_SERVER[field] : undefined);
    return shown ? <span role="alert">{t(shown, WAIVER_LIMITS)}</span> : undefined;
  };
  const edit = (change: () => void) => {
    change();
    if (send.isError) send.reset();
  };
  const submit = (event: FormEvent) => {
    event.preventDefault();
    if (send.isPending) return;
    setShowProblems(true);
    if (Object.keys(problems).length === 0) send.mutate();
  };
  // A given asset has no field to put its problem beside (it is Toadie's name, which the grammar refuses): say it once, above the form.
  const givenAssetProblem = !typed && showProblems && (problems.blueprint ?? problems.identifier);

  return (
    <Modal opened onClose={() => !send.isPending && requestDiscard(onClose)} title={t("conformance.waivers.request.title")} closeButtonProps={{ "aria-label": t("common.action.close") }} centered size="lg">
      <form onSubmit={submit} noValidate>
        <Stack gap="md">
          {typed ? (
            <Stack gap="xs">
              <Group gap="xs" align="flex-start" grow>
                <TextInput required label={t("conformance.overrides.blueprint")} description={t("conformance.overrides.blueprintHint")} value={blueprint} error={message("blueprint")} onChange={(e) => edit(() => setBlueprint(e.currentTarget.value))} data-autofocus />
                <TextInput required label={t("conformance.overrides.identifier")} description={t("conformance.overrides.identifierHint")} value={identifier} error={message("identifier")} onChange={(e) => edit(() => setIdentifier(e.currentTarget.value))} />
              </Group>
              <TextInput label={t("conformance.waivers.request.assetTitle")} description={t("conformance.waivers.request.assetTitleHint")} value={entityTitle} error={message("entityTitle")} onChange={(e) => edit(() => setEntityTitle(e.currentTarget.value))} />
            </Stack>
          ) : (
            <Stack gap={2}>
              <Text size="sm" fw={500}>
                {t("conformance.waivers.request.asset")}
              </Text>
              <Text size="sm" ff="monospace" fw={600} style={{ overflowWrap: "anywhere" }}>
                {clampText(identifier, 200)}
              </Text>
              <Text size="xs" c="dimmed">
                {clampText(blueprint, 100)}
              </Text>
              {entityTitle !== "" && (
                <Text size="xs" c="dimmed">
                  {entityTitle}
                </Text>
              )}
              {givenAssetProblem && (
                <Text size="sm" c={INK.error} role="alert">
                  {t(givenAssetProblem)}
                </Text>
              )}
            </Stack>
          )}
          {/* ONE line: a text input never holds a line break, and the 2,000 characters fit it with the counter below. */}
          <TextInput
            required
            label={t("conformance.waivers.request.reason")}
            description={t("conformance.waivers.request.reasonHint")}
            value={reason}
            onChange={(e) => edit(() => setReason(e.currentTarget.value))}
            data-autofocus={typed ? undefined : true}
            error={message("reason")}
            inputWrapperOrder={["label", "description", "input", "error"]}
          />
          {charCountDescription(reason.trim().length, WAIVER_LIMITS.reason)}
          <TextInput
            required
            type="date"
            label={t("conformance.waivers.request.until")}
            description={t("conformance.waivers.request.untilHint")}
            value={requestedUntil}
            min={today}
            error={message("requestedUntil")}
            onChange={(e) => edit(() => setRequestedUntil(e.currentTarget.value))}
          />
          {send.isError && refused === null && (
            // The typed conflicts mean the window moved: Reload refreshes the ADR but keeps this dialog and what was typed.
            <AdrWriteError error={send.error} kind="waiver" title={adrConflict(send.error, "waiver") === null ? undefined : t("conformance.waivers.error.requestBlockedTitle")} onReloaded={send.reset} />
          )}
          <Group justify="flex-end" gap="sm">
            <Button variant="default" onClick={() => requestDiscard(onClose)} disabled={send.isPending}>
              {t("common.action.cancel")}
            </Button>
            <Button type="submit" loading={send.isPending}>
              {t("conformance.waivers.request.submit")}
            </Button>
          </Group>
        </Stack>
      </form>
    </Modal>
  );
}
