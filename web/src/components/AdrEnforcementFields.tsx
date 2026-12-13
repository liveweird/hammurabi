import { useTranslation } from "react-i18next";
import { NumberInput, SegmentedControl, Stack, Text, Textarea, TextInput, Input } from "@mantine/core";
import type { ParseKeys } from "i18next";
import type { AdrEnforcementMode } from "../api/adrs";
import { ENFORCEMENT_LIMITS, sanitizedInstructions, type EnforcementField, type EnforcementFormValues, type ModeField, type ModeFieldValues } from "../utils/enforcementForm";
import { INK } from "../utils/inks";

// SegmentedControl needs a non-empty value for its first segment: NONE stands for "no enforcement document yet" (the form's "").
const MODES = ["NONE", "AUTOMATED", "MANUAL"] as const;

/**
 * The fields of ONE check - the check name and freshness of an automated mode, the cadence and instructions of a manual one - shared by the
 * rule's own form and by every per-asset override row (`AdrOverridesEditor`).
 */
export function ModeFields({
  mode,
  values,
  problems,
  disabled,
  onChange,
}: {
  mode: AdrEnforcementMode;
  values: ModeFieldValues;
  problems: Partial<Record<ModeField, ParseKeys>>;
  disabled: boolean;
  onChange: <K extends ModeField>(field: K, value: EnforcementFormValues[K]) => void;
}) {
  const { t } = useTranslation();
  const error = (field: ModeField) => (problems[field] ? <span role="alert">{t(problems[field], ENFORCEMENT_LIMITS)}</span> : undefined);
  const number = (value: string | number) => (typeof value === "number" ? value : "");
  if (mode === "AUTOMATED") {
    return (
      <>
        <TextInput
          label={t("conformance.enforcement.checkId")}
          description={t("conformance.enforcement.checkIdHint")}
          value={values.checkId}
          disabled={disabled}
          error={error("checkId")}
          onChange={(e) => onChange("checkId", e.currentTarget.value)}
        />
        <NumberInput
          label={t("conformance.enforcement.freshnessDays")}
          value={values.freshnessDays}
          min={1}
          max={365}
          allowDecimal={false}
          disabled={disabled}
          error={error("freshnessDays")}
          onChange={(v) => onChange("freshnessDays", number(v))}
        />
      </>
    );
  }
  const instructionsLength = sanitizedInstructions(values.instructions).length;
  return (
    <>
      <NumberInput
        label={t("conformance.enforcement.cadenceDays")}
        value={values.cadenceDays}
        min={7}
        max={730}
        allowDecimal={false}
        disabled={disabled}
        error={error("cadenceDays")}
        onChange={(v) => onChange("cadenceDays", number(v))}
      />
      <Textarea
        label={t("conformance.enforcement.instructions")}
        description={t("conformance.enforcement.instructionsHint", ENFORCEMENT_LIMITS)}
        autosize
        minRows={3}
        value={values.instructions}
        disabled={disabled}
        error={error("instructions")}
        onChange={(e) => onChange("instructions", e.currentTarget.value)}
      />
      <Text size="xs" c={instructionsLength > ENFORCEMENT_LIMITS.instructions ? INK.error : "dimmed"} ta="right">
        {t("common.charCount", { current: instructionsLength, max: ENFORCEMENT_LIMITS.instructions })}
      </Text>
    </>
  );
}

/** The enforcement half of the form: the mode and the fields of the chosen one, and the comply-by day. */
export default function AdrEnforcementFields({
  values,
  problems,
  disabled,
  onChange,
}: {
  values: EnforcementFormValues;
  problems: Partial<Record<EnforcementField, ParseKeys>>;
  disabled: boolean;
  onChange: <K extends EnforcementField>(field: K, value: EnforcementFormValues[K]) => void;
}) {
  const { t } = useTranslation();
  const error = (field: EnforcementField) => (problems[field] ? <span role="alert">{t(problems[field], ENFORCEMENT_LIMITS)}</span> : undefined);
  return (
    <Stack gap="xs">
      <Input.Wrapper label={t("conformance.enforcement.mode")} error={error("mode")}>
        <SegmentedControl
          fullWidth
          disabled={disabled}
          aria-label={t("conformance.enforcement.mode")}
          value={values.mode === "" ? "NONE" : values.mode}
          onChange={(mode) => onChange("mode", mode === "NONE" ? "" : (mode as AdrEnforcementMode))}
          data={MODES.map((mode) => ({ value: mode, label: t(mode === "NONE" ? "conformance.mode.none" : `conformance.mode.${mode}`) }))}
        />
      </Input.Wrapper>
      {values.mode !== "" && <ModeFields mode={values.mode} values={values} problems={problems} disabled={disabled} onChange={onChange} />}
      {values.mode !== "" && (
        <TextInput
          type="date"
          label={t("conformance.enforcement.complyBy")}
          description={t("conformance.enforcement.complyByHint")}
          value={values.complyBy}
          disabled={disabled}
          error={error("complyBy")}
          onChange={(e) => onChange("complyBy", e.currentTarget.value)}
        />
      )}
    </Stack>
  );
}
