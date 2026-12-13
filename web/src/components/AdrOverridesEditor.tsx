import { useId, useState, type KeyboardEvent } from "react";
import { useTranslation } from "react-i18next";
import { Button, Group, Paper, SegmentedControl, Stack, Text, TextInput, Title, VisuallyHidden } from "@mantine/core";
import type { ParseKeys } from "i18next";
import { IconPlus, IconTrash } from "@tabler/icons-react";
import type { AdrEnforcementMode } from "../api/adrs";
import {
  addOverride,
  ENFORCEMENT_LIMITS,
  entityKey,
  overrideInstructionsTotal,
  overrideProblems,
  type AddOverrideProblems,
  type EnforcementFormValues,
  type ModeField,
  type OverrideFormValue,
} from "../utils/enforcementForm";
import classes from "../theme.module.css";
import { ModeFields } from "./AdrEnforcementFields";
import { INK } from "../utils/inks";

const MODES: readonly AdrEnforcementMode[] = ["AUTOMATED", "MANUAL"];

/**
 * One override: the asset, the mode and that mode's fields, and Remove. The asset is drawn as "identifier (blueprint)", two text nodes, and
 * every accessible name is built from that node (`aria-labelledby`), never by an i18n template (the names are Toadie's text), so
 * `a/b` + `c` and `a` + `b/c` read differently.
 */
function OverrideRow({
  override,
  showProblems,
  disabled,
  onChange,
  onRemove,
}: {
  override: OverrideFormValue;
  showProblems: boolean;
  disabled: boolean;
  onChange: (next: OverrideFormValue) => void;
  onRemove: () => void;
}) {
  const { t } = useTranslation();
  const nameId = useId();
  const removeId = useId();
  const modeId = useId();
  const change = <K extends ModeField>(field: K, value: EnforcementFormValues[K]) => onChange({ ...override, [field]: value });
  return (
    <Paper withBorder p="sm" role="group" aria-labelledby={nameId}>
      <Stack gap="xs">
        <Group justify="space-between" wrap="nowrap" align="flex-start">
          <Text id={nameId} size="sm" fw={600} className={classes.breakAnywhere}>
            {override.identifier} ({override.blueprint})
          </Text>
          <Button
            id={removeId}
            type="button"
            size="compact-xs"
            variant="subtle"
            color="red"
            leftSection={<IconTrash size={12} />}
            disabled={disabled}
            aria-labelledby={`${removeId} ${nameId}`}
            onClick={onRemove}
          >
            {t("conformance.overrides.remove")}
          </Button>
        </Group>
        <VisuallyHidden id={modeId}>{t("conformance.overrides.modeLabel")}</VisuallyHidden>
        <SegmentedControl
          size="xs"
          disabled={disabled}
          aria-labelledby={`${modeId} ${nameId}`}
          value={override.mode}
          onChange={(mode) => onChange({ ...override, mode: mode as AdrEnforcementMode })}
          data={MODES.map((mode) => ({ value: mode, label: t(`conformance.mode.${mode}`) }))}
        />
        <ModeFields mode={override.mode} values={override} problems={showProblems ? overrideProblems(override) : {}} disabled={disabled} onChange={change} />
      </Stack>
    </Paper>
  );
}

/** The typed way in: a blueprint and an identifier in Toadie's grammar, added to the list. Enter adds (it must not submit the whole form). */
function AddByName({ disabled, onAdd }: { disabled: boolean; onAdd: (entity: { blueprint: string; identifier: string }) => AddOverrideProblems | null }) {
  const { t } = useTranslation();
  const [blueprint, setBlueprint] = useState("");
  const [identifier, setIdentifier] = useState("");
  const [problems, setProblems] = useState<AddOverrideProblems>({});
  const add = () => {
    const refused = onAdd({ blueprint, identifier });
    setProblems(refused ?? {});
    if (refused === null) {
      setBlueprint("");
      setIdentifier("");
    }
  };
  // Enter that confirms an IME composition is not "add": the user is still choosing the characters.
  const onEnter = (event: KeyboardEvent<HTMLInputElement>) => {
    if (event.key !== "Enter" || event.nativeEvent.isComposing) return;
    event.preventDefault();
    add();
  };
  const error = (key: ParseKeys | undefined) => (key ? <span role="alert">{t(key)}</span> : undefined);
  return (
    <Stack gap="xs">
      <Group gap="xs" align="flex-start" grow>
        <TextInput
          label={t("conformance.overrides.blueprint")}
          description={t("conformance.overrides.blueprintHint")}
          value={blueprint}
          disabled={disabled}
          error={error(problems.blueprint)}
          onChange={(e) => setBlueprint(e.currentTarget.value)}
          onKeyDown={onEnter}
        />
        <TextInput
          label={t("conformance.overrides.identifier")}
          description={t("conformance.overrides.identifierHint")}
          value={identifier}
          disabled={disabled}
          error={error(problems.identifier)}
          onChange={(e) => setIdentifier(e.currentTarget.value)}
          onKeyDown={onEnter}
        />
      </Group>
      {problems.list && (
        <Text size="sm" c={INK.error} role="alert">
          {t(problems.list, ENFORCEMENT_LIMITS)}
        </Text>
      )}
      <Button type="button" size="xs" variant="default" style={{ alignSelf: "flex-start" }} leftSection={<IconPlus size={14} />} disabled={disabled} onClick={add}>
        {t("conformance.overrides.add")}
      </Button>
    </Stack>
  );
}

/**
 * The per-asset overrides of the "Applies to" form: an override changes ONE asset's mode (a legacy service reviewed by hand under an
 * automated rule). A list of rows (the asset, its mode and that mode's fields, Remove), a count against the 200 limit, and two ways to add:
 * by typing the asset's blueprint and identifier here, or by picking a row of the scope preview's sample (`AdrEnforcementEditor` wires that
 * pick to the same `addOverride` and passes what it refused as `pickProblem`). The server's bounds are mirrored (`utils/enforcementForm.ts`);
 * the server judges every write.
 */
export default function AdrOverridesEditor({
  overrides,
  ruleMode,
  problem,
  showProblems,
  pickProblem,
  disabled,
  onChange,
}: {
  overrides: OverrideFormValue[];
  /** The rule's mode: a new override starts in the other one. */
  ruleMode: EnforcementFormValues["mode"];
  /** The list-level problem (the limit, the instructions total, a row to fix), shown once the user tried to save. */
  problem: ParseKeys | undefined;
  showProblems: boolean;
  /** Why the last asset picked from the preview was not added (its name is not one Toadie takes, it is listed already, the list is full). */
  pickProblem: ParseKeys | undefined;
  disabled: boolean;
  onChange: (next: OverrideFormValue[]) => void;
}) {
  const { t } = useTranslation();
  const total = overrideInstructionsTotal(overrides);
  const add = (entity: { blueprint: string; identifier: string }): AddOverrideProblems | null => {
    const result = addOverride(overrides, entity, ruleMode);
    if ("problems" in result) return result.problems;
    onChange(result.overrides);
    return null;
  };
  return (
    <Stack gap="xs">
      <Title order={4} size="h5">
        {t("conformance.overrides.title")}
      </Title>
      <Text size="sm" c="dimmed">
        {t("conformance.overrides.intro")}
      </Text>
      <Text size="xs" c="dimmed">
        {t("conformance.overrides.count", { used: overrides.length, max: ENFORCEMENT_LIMITS.overrides })}
        {total > 0 && ` · ${t("conformance.overrides.instructionsTotal", { current: total, max: ENFORCEMENT_LIMITS.overrideInstructionsTotal })}`}
      </Text>
      {showProblems && problem && (
        <Text size="sm" c={INK.error} role="alert">
          {t(problem, ENFORCEMENT_LIMITS)}
        </Text>
      )}
      {pickProblem && (
        <Text size="sm" c={INK.error} role="alert">
          {t(pickProblem, ENFORCEMENT_LIMITS)}
        </Text>
      )}
      {overrides.length === 0 ? (
        <Text size="sm">{t("conformance.overrides.none")}</Text>
      ) : (
        overrides.map((override, index) => (
          <OverrideRow
            key={entityKey(override)}
            override={override}
            showProblems={showProblems}
            disabled={disabled}
            onChange={(next) => onChange(overrides.map((o, i) => (i === index ? next : o)))}
            onRemove={() => onChange(overrides.filter((_, i) => i !== index))}
          />
        ))
      )}
      <AddByName disabled={disabled} onAdd={add} />
    </Stack>
  );
}
