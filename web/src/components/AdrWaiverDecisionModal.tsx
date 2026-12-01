import { useState, type FormEvent } from "react";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import { Button, Group, Modal, Stack, Text, Textarea, TextInput } from "@mantine/core";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { decideWaiver, extendWaiver, type Waiver } from "../api/waivers";
import { useDraftGuard } from "../hooks/useDraftGuard";
import { charCountDescription } from "../utils/charCount";
import { refreshQueriesAfterMutation } from "../utils/queryRefresh";
import { showSuccessToast } from "../utils/toast";
import {
  approvalBounds,
  approvalDayProblem,
  extensionBounds,
  extensionDayProblem,
  extensionDefaultDay,
  noteLength,
  noteProblem,
  REFUSED_BY_SERVER,
  utcToday,
  WAIVER_LIMITS,
  waiverProblemField,
  type WaiverField,
} from "../utils/waivers";
import AdrWriteError from "./AdrWriteError";

/** What the Approver is doing: approving and extending need a last exempt day, rejecting and revoking only take the note. */
export type WaiverDecision = "APPROVED" | "REJECTED" | "REVOKED" | "EXTENDED";

const TITLE = {
  APPROVED: "conformance.waivers.decide.approveTitle",
  REJECTED: "conformance.waivers.decide.rejectTitle",
  REVOKED: "conformance.waivers.decide.revokeTitle",
  EXTENDED: "conformance.waivers.decide.extendTitle",
} as const;
const SUBMIT = {
  APPROVED: "conformance.waivers.action.approve",
  REJECTED: "conformance.waivers.action.reject",
  REVOKED: "conformance.waivers.action.revoke",
  EXTENDED: "conformance.waivers.action.extend",
} as const;
const TOAST = {
  APPROVED: "conformance.waivers.toast.approved",
  REJECTED: "conformance.waivers.toast.rejected",
  REVOKED: "conformance.waivers.toast.revoked",
  EXTENDED: "conformance.waivers.toast.extended",
} as const;

/**
 * The day an approval or an extension asks for: its bounds, the day the field opens on and the browser's mirror of the server's verdict on a
 * day. An approval runs from today to the earlier of the requested day and the ADR's expiry date and opens on that latest day; an extension
 * runs from the day after the current last day to the ADR's expiry date (or the last day a date has) and opens a month past the current one.
 */
function dayRules(waiver: Waiver, extending: boolean, adrExpiresOn: string | null, today: string) {
  if (extending) {
    const current = waiver.until ?? today;
    const bounds = extensionBounds(current, adrExpiresOn);
    const noRoom = bounds.max <= current;
    return { bounds, noRoom, initial: extensionDefaultDay(current, bounds), problem: (day: string) => extensionDayProblem(day, current, bounds) };
  }
  const bounds = approvalBounds(waiver.requestedUntil, adrExpiresOn, today);
  return { bounds, noRoom: bounds.max < bounds.min, initial: bounds.max, problem: (day: string) => approvalDayProblem(day, bounds) };
}

/** What stands beside a day the server refused although the browser's mirror let it through (`REFUSED_BY_SERVER` for any other field). */
function refusedDayKey(field: WaiverField, noRoom: boolean, extending: boolean): ParseKeys {
  if (field !== "until") return REFUSED_BY_SERVER[field];
  if (extending) return noRoom ? "conformance.waivers.problem.extendNoRoom" : "conformance.waivers.problem.extendRefused";
  return noRoom ? "conformance.waivers.problem.untilNoRoom" : REFUSED_BY_SERVER.until;
}

/**
 * The Approver's decision on one waiver. An approval picks the last exempt day, from today to the earlier of the requested day and the
 * ADR's expiry date (the default is that latest day); an extension (1.8.0) picks a later one than the current last day (`dayRules`); every
 * decision takes an optional note of at most 2,000 characters. The asset and the reason are shown first, as the requester wrote them (text nodes). The caller owns when it is open (only while the server's verdict
 * allows the decision); a 400 the browser's mirror missed is shown beside its field and a typed 409 as the orange notice, which closes the
 * dialog once the page has reloaded. Mounted only while open, so each opening starts fresh.
 */
export default function AdrWaiverDecisionModal({
  waiver,
  decision,
  adrExpiresOn,
  onClose,
}: {
  waiver: Waiver;
  decision: WaiverDecision;
  adrExpiresOn: string | null;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const today = utcToday();
  const extending = decision === "EXTENDED";
  const picksDay = decision === "APPROVED" || extending;
  const rules = dayRules(waiver, extending, adrExpiresOn, today);
  const { bounds } = rules;
  const [until, setUntil] = useState(rules.initial);
  const [note, setNote] = useState("");
  const [showProblems, setShowProblems] = useState(false);
  const { markSaved, requestDiscard } = useDraftGuard(note !== "" || (picksDay && until !== rules.initial));
  const untilProblem = picksDay ? rules.problem(until) : undefined;
  const noteIssue = noteProblem(note);

  const send = useMutation({
    mutationFn: () => {
      const noteBody = note.trim() === "" ? {} : { note };
      return extending ? extendWaiver(waiver.adrId, waiver.id, { until, ...noteBody }) : decideWaiver(waiver.adrId, waiver.id, { state: decision, ...(picksDay ? { until } : {}), ...noteBody });
    },
    onSuccess: async () => {
      markSaved();
      await refreshQueriesAfterMutation(queryClient, ["adrs"]);
      showSuccessToast(t(TOAST[decision]));
      onClose();
    },
  });
  const refusedField = send.isError ? waiverProblemField(send.error) : null;
  // Only the fields the dialog draws carry a refusal: the day (approving or extending only) and the note; any other 400 is the alert.
  const refused = refusedField === "note" || (refusedField === "until" && picksDay) ? refusedField : null;
  const message = (field: WaiverField) => {
    const key = showProblems ? (field === "until" ? untilProblem : noteIssue) : undefined;
    // A server refusal of the day when no day is left (the requested day or the expiry date has passed) must not name an inverted range.
    const refusedDay = refusedDayKey(field, rules.noRoom, extending);
    const shown = key ?? (refused === field ? refusedDay : undefined);
    return shown ? <span role="alert">{t(shown, { ...WAIVER_LIMITS, min: bounds.min, max: bounds.max })}</span> : undefined;
  };
  const edit = (change: () => void) => {
    change();
    if (send.isError) send.reset();
  };
  const submit = (event: FormEvent) => {
    event.preventDefault();
    if (send.isPending) return;
    setShowProblems(true);
    if (untilProblem === undefined && noteIssue === undefined) send.mutate();
  };

  return (
    <Modal opened onClose={() => !send.isPending && requestDiscard(onClose)} title={t(TITLE[decision])} closeButtonProps={{ "aria-label": t("common.action.close") }} centered size="lg">
      <form onSubmit={submit} noValidate>
        <Stack gap="md">
          <Stack gap={2}>
            <Text size="sm" ff="monospace" fw={600} style={{ overflowWrap: "anywhere" }}>
              {waiver.entity.identifier}
            </Text>
            <Text size="xs" c="dimmed">
              {waiver.entity.blueprint}
            </Text>
            {waiver.entityTitle !== null && waiver.entityTitle !== "" && (
              <Text size="xs" c="dimmed">
                {waiver.entityTitle}
              </Text>
            )}
          </Stack>
          <Text size="sm" style={{ overflowWrap: "anywhere" }}>
            {waiver.reason}
          </Text>
          <Text size="xs" c="dimmed">
            {extending ? t("conformance.waivers.lastDay", { until: waiver.until ?? "" }) : t("conformance.waivers.requestedUntil", { until: waiver.requestedUntil })}
          </Text>
          {picksDay && (
            <TextInput
              required
              type="date"
              label={t(extending ? "conformance.waivers.decide.extendUntil" : "conformance.waivers.decide.until")}
              description={extending ? t("conformance.waivers.decide.extendUntilHint", { min: bounds.min, max: bounds.max }) : t("conformance.waivers.decide.untilHint", { max: bounds.max })}
              value={until}
              min={bounds.min}
              max={bounds.max}
              error={message("until")}
              onChange={(e) => edit(() => setUntil(e.currentTarget.value))}
              data-autofocus
            />
          )}
          <Textarea
            label={t("conformance.waivers.decide.note")}
            description={t(extending ? "conformance.waivers.decide.extendNoteHint" : "conformance.waivers.decide.noteHint", WAIVER_LIMITS)}
            value={note}
            onChange={(e) => edit(() => setNote(e.currentTarget.value))}
            autosize
            minRows={2}
            maxRows={8}
            data-autofocus={picksDay ? undefined : true}
            error={message("note")}
            inputWrapperOrder={["label", "description", "input", "error"]}
          />
          {charCountDescription(noteLength(note), WAIVER_LIMITS.note)}
          {send.isError && refused === null && <AdrWriteError error={send.error} kind="waiver" onReloaded={onClose} />}
          <Group justify="flex-end" gap="sm">
            <Button variant="default" onClick={() => requestDiscard(onClose)} disabled={send.isPending}>
              {t("common.action.cancel")}
            </Button>
            <Button type="submit" color={picksDay ? undefined : "red"} loading={send.isPending}>
              {t(SUBMIT[decision])}
            </Button>
          </Group>
        </Stack>
      </form>
    </Modal>
  );
}
