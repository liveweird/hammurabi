import { useState, type SubmitEvent } from "react";
import { useTranslation } from "react-i18next";
import type { ParseKeys } from "i18next";
import { Alert, Button, Group, Stack, Text, Textarea, TextInput, Title } from "@mantine/core";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { replaceAdrEnforcement, type AdrResponse } from "../api/adrs";
import { useDraftGuard } from "../hooks/useDraftGuard";
import { invalidateConformanceSummary, MAX_SCOPE_QUERY_LENGTH } from "../utils/conformance";
import {
  addOverride,
  ENFORCEMENT_LIMITS,
  enforcementFormValues,
  enforcementProblems,
  toEnforcementRequest,
  type EnforcementField,
  type EnforcementFormValues,
} from "../utils/enforcementForm";
import { refreshQueriesAfterMutation } from "../utils/queryRefresh";
import { showSuccessToast } from "../utils/toast";
import AdrEnforcementFields from "./AdrEnforcementFields";
import AdrOverridesEditor from "./AdrOverridesEditor";
import AdrScopePreview from "./AdrScopePreview";
import AdrWriteError from "./AdrWriteError";
import { INK } from "../utils/inks";

/**
 * The "Applies to" form: the scope query (with Toadie's live preview under it), the enforcement mode and its fields, the comply-by day and,
 * once the ADR is `ACTIVE`, the reason of the amendment. One whole-document PUT under the revision the form was OPENED at (a refetch that
 * advances the page meanwhile makes the save a 409, not a lost update); the per-asset overrides are edited in `AdrOverridesEditor`, typed or
 * picked from the preview's sample.
 * The caller shows it only to whoever `canEditEnforcement` says; the server re-judges the write and, for a new scope, asks Toadie first.
 */
export default function AdrEnforcementEditor({ adr, onClose }: { adr: AdrResponse; onClose: () => void }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  // The document this form edits: what it was opened on, whatever a later refetch makes of the prop.
  const [opened] = useState(adr);
  const [initial] = useState(() => enforcementFormValues(adr));
  const [values, setValues] = useState<EnforcementFormValues>(initial);
  const [attempted, setAttempted] = useState(false);
  const [pickProblem, setPickProblem] = useState<ParseKeys>();
  const dirty = JSON.stringify(values) !== JSON.stringify(initial);
  const { markSaved, requestDiscard } = useDraftGuard(dirty);
  const save = useMutation({
    mutationFn: () => replaceAdrEnforcement(opened.id, opened.revision, toEnforcementRequest(values, opened)),
    onSuccess: async () => {
      markSaved();
      await refreshQueriesAfterMutation(queryClient, ["adrs"]);
      // The rule Toadie holds may have changed under the panel: mark it stale (the server's own cache answers cheaply).
      void invalidateConformanceSummary(queryClient, opened.id);
      showSuccessToast(t("conformance.toast.saved"));
      onClose();
    },
  });
  const problems = enforcementProblems(values, opened);
  const change = <K extends EnforcementField>(field: K, value: EnforcementFormValues[K]) => setValues((current) => ({ ...current, [field]: value }));
  const error = (field: EnforcementField) => (attempted && problems[field] ? <span role="alert">{t(problems[field], ENFORCEMENT_LIMITS)}</span> : undefined);

  // The preview's "Add override" on a sample row: the same gate as the typed way in; what it refuses is said under the overrides' heading.
  function pickSample(entity: { blueprint: string; identifier: string }) {
    const result = addOverride(values.overrides, entity, values.mode);
    if ("problems" in result) {
      setPickProblem(result.problems.blueprint ?? result.problems.identifier ?? result.problems.list);
      return;
    }
    setPickProblem(undefined);
    change("overrides", result.overrides);
  }

  function submit(event: SubmitEvent<HTMLFormElement>) {
    event.preventDefault();
    if (save.isPending) return;
    setAttempted(true);
    if (Object.keys(problems).length === 0) save.mutate();
  }

  return (
    <form noValidate onSubmit={submit}>
      <Stack gap="md">
        {opened.status === "ACTIVE" && (
          <Alert color="orange" variant="light" title={t("conformance.amend.title")}>
            {t("conformance.amend.notice")}
          </Alert>
        )}
        <Textarea
          label={t("conformance.enforcement.scopeLabel")}
          description={t("conformance.enforcement.scopeHint")}
          autosize
          minRows={3}
          maxRows={14}
          // A style prop (`ff`) lands on the wrapper, so the label and the hint would turn monospace: only the query text is.
          styles={{ input: { fontFamily: "var(--mantine-font-family-monospace)" } }}
          spellCheck={false}
          autoCapitalize="off"
          autoCorrect="off"
          value={values.scopeQuery}
          disabled={save.isPending}
          error={error("scopeQuery")}
          onChange={(e) => change("scopeQuery", e.currentTarget.value)}
        />
        {values.scopeQuery.length >= MAX_SCOPE_QUERY_LENGTH * 0.8 && (
          <Text size="xs" c={values.scopeQuery.length > MAX_SCOPE_QUERY_LENGTH ? INK.error : "dimmed"} ta="right">
            {t("common.charCount", { current: values.scopeQuery.length, max: MAX_SCOPE_QUERY_LENGTH })}
          </Text>
        )}
        <Stack gap="xs">
          <Title order={4} size="h5">
            {t("conformance.preview.title")}
          </Title>
          <AdrScopePreview query={values.scopeQuery} baseline={initial.scopeQuery} onPickSample={save.isPending ? undefined : pickSample} />
        </Stack>
        <AdrEnforcementFields values={values} problems={attempted ? problems : {}} disabled={save.isPending} onChange={change} />
        <AdrOverridesEditor
          overrides={values.overrides}
          ruleMode={values.mode}
          problem={problems.overrides}
          showProblems={attempted}
          pickProblem={pickProblem}
          disabled={save.isPending}
          onChange={(next) => {
            setPickProblem(undefined);
            change("overrides", next);
          }}
        />
        {opened.status === "ACTIVE" && (
          <TextInput
            label={t("conformance.amend.reason")}
            description={t("conformance.amend.reasonHint")}
            required
            value={values.reason}
            disabled={save.isPending}
            error={error("reason")}
            onChange={(e) => change("reason", e.currentTarget.value)}
          />
        )}
        {save.isError && <AdrWriteError error={save.error} kind="enforcement" onReloaded={onClose} />}
        <Group gap="xs">
          <Button type="submit" size="xs" loading={save.isPending}>
            {t("conformance.enforcement.save")}
          </Button>
          <Button type="button" size="xs" variant="default" onClick={() => requestDiscard(onClose)} disabled={save.isPending}>
            {t("common.action.cancel")}
          </Button>
        </Group>
      </Stack>
    </form>
  );
}
