import { useState } from "react";
import { describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import type { ParseKeys } from "i18next";
import { fireEvent, renderWithProviders, screen, within } from "../test/render";
import type { OverrideFormValue } from "../utils/enforcementForm";
import AdrOverridesEditor from "./AdrOverridesEditor";

const row = (patch: Partial<OverrideFormValue> = {}): OverrideFormValue => ({
  blueprint: "service",
  identifier: "legacy-billing",
  mode: "MANUAL",
  checkId: "",
  freshnessDays: "",
  cadenceDays: 30,
  instructions: "Look",
  ...patch,
});

/** The editor in a form of its own, with the list held in state the way `AdrEnforcementEditor` holds it; `seen` is the latest list. */
function Harness({
  initial = [],
  ruleMode = "AUTOMATED",
  showProblems = false,
  problem,
  pickProblem,
  disabled = false,
  seen,
  onSubmit = () => undefined,
}: {
  initial?: OverrideFormValue[];
  ruleMode?: "" | "AUTOMATED" | "MANUAL";
  showProblems?: boolean;
  problem?: ParseKeys;
  pickProblem?: ParseKeys;
  disabled?: boolean;
  seen?: (overrides: OverrideFormValue[]) => void;
  onSubmit?: () => void;
}) {
  const [overrides, setOverrides] = useState(initial);
  return (
    <form
      onSubmit={(event) => {
        event.preventDefault();
        onSubmit();
      }}
    >
      <AdrOverridesEditor
        overrides={overrides}
        ruleMode={ruleMode}
        problem={problem}
        showProblems={showProblems}
        pickProblem={pickProblem}
        disabled={disabled}
        onChange={(next) => {
          seen?.(next);
          setOverrides(next);
        }}
      />
    </form>
  );
}

describe("AdrOverridesEditor", () => {
  test("an empty list says so, counts against the limit and offers the typed way in", () => {
    renderWithProviders(<Harness />);
    expect(screen.getByRole("heading", { name: "Per-asset overrides" })).toBeInTheDocument();
    expect(screen.getByText("No per-asset overrides.")).toBeInTheDocument();
    expect(screen.getByText("0 of 200 overrides")).toBeInTheDocument();
    expect(screen.getByRole("textbox", { name: "Blueprint" })).toBeInTheDocument();
    expect(screen.getByRole("textbox", { name: "Identifier" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Add override" })).toBeInTheDocument();
  });

  test("an asset typed in is trimmed, added in the other mode than the rule's and the fields are cleared", async () => {
    const seen = vi.fn();
    const user = userEvent.setup();
    renderWithProviders(<Harness seen={seen} />);
    await user.type(screen.getByRole("textbox", { name: "Blueprint" }), " service ");
    await user.type(screen.getByRole("textbox", { name: "Identifier" }), "payments-api");
    await user.click(screen.getByRole("button", { name: "Add override" }));
    const group = screen.getByRole("group", { name: "payments-api (service)" });
    expect(within(group).getByText("payments-api (service)")).toBeInTheDocument();
    expect(seen).toHaveBeenLastCalledWith([expect.objectContaining({ blueprint: "service", identifier: "payments-api", mode: "MANUAL" })]);
    expect(screen.getByText("1 of 200 overrides")).toBeInTheDocument();
    expect(screen.getByRole("textbox", { name: "Blueprint" })).toHaveValue("");
    expect(screen.getByRole("textbox", { name: "Identifier" })).toHaveValue("");
    expect(screen.queryByText("No per-asset overrides.")).not.toBeInTheDocument();
  });

  test("a manual rule gets an automated override to start from", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Harness ruleMode="MANUAL" />);
    await user.type(screen.getByRole("textbox", { name: "Blueprint" }), "service");
    await user.type(screen.getByRole("textbox", { name: "Identifier" }), "modern");
    await user.click(screen.getByRole("button", { name: "Add override" }));
    expect(within(screen.getByRole("group", { name: "modern (service)" })).getByRole("textbox", { name: "Check name" })).toBeInTheDocument();
  });

  test("Enter in a field adds the asset and does not submit the surrounding form", async () => {
    const onSubmit = vi.fn();
    const user = userEvent.setup();
    renderWithProviders(<Harness onSubmit={onSubmit} />);
    await user.type(screen.getByRole("textbox", { name: "Blueprint" }), "service");
    await user.type(screen.getByRole("textbox", { name: "Identifier" }), "a{Enter}");
    expect(screen.getByRole("group", { name: "a (service)" })).toBeInTheDocument();
    // Enter in the blueprint field tries too (and is refused: the identifier is empty).
    await user.type(screen.getByRole("textbox", { name: "Blueprint" }), "service{Enter}");
    expect(screen.getByText(/The identifier is 1 to 200 letters/)).toBeInTheDocument();
    expect(screen.getAllByRole("group")).toHaveLength(1);
    expect(onSubmit).not.toHaveBeenCalled();
  });

  test("a name outside Toadie's grammar is refused beside its field, nothing is added and what was typed stays", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Harness />);
    await user.type(screen.getByRole("textbox", { name: "Blueprint" }), "has space");
    await user.type(screen.getByRole("textbox", { name: "Identifier" }), "..");
    await user.click(screen.getByRole("button", { name: "Add override" }));
    expect(screen.getByText(/The blueprint is 1 to 100 ASCII letters/)).toBeInTheDocument();
    expect(screen.getByText(/The identifier is 1 to 200 letters/)).toBeInTheDocument();
    expect(screen.getByRole("textbox", { name: "Blueprint" })).toHaveValue("has space");
    expect(screen.getByText("0 of 200 overrides")).toBeInTheDocument();
    // The next successful add clears the refusals.
    await user.clear(screen.getByRole("textbox", { name: "Blueprint" }));
    await user.clear(screen.getByRole("textbox", { name: "Identifier" }));
    await user.type(screen.getByRole("textbox", { name: "Blueprint" }), "service");
    await user.type(screen.getByRole("textbox", { name: "Identifier" }), "ok");
    await user.click(screen.getByRole("button", { name: "Add override" }));
    expect(screen.queryByText(/The blueprint is 1 to 100/)).not.toBeInTheDocument();
  });

  test("an asset that is listed already (in any case) and a full list are refused in words", async () => {
    const user = userEvent.setup();
    const { unmount } = renderWithProviders(<Harness initial={[row()]} />);
    await user.type(screen.getByRole("textbox", { name: "Blueprint" }), "SERVICE");
    await user.type(screen.getByRole("textbox", { name: "Identifier" }), "Legacy-Billing");
    await user.click(screen.getByRole("button", { name: "Add override" }));
    expect(screen.getByText("This asset already has an override.")).toBeInTheDocument();
    expect(screen.getAllByRole("group")).toHaveLength(1);
    unmount();
    const full = Array.from({ length: 200 }, (_, i) => row({ identifier: `svc-${i}`, mode: "AUTOMATED", checkId: "t", freshnessDays: 1, cadenceDays: "", instructions: "" }));
    renderWithProviders(<Harness initial={full} />);
    expect(screen.getByText("200 of 200 overrides")).toBeInTheDocument();
    await user.type(screen.getByRole("textbox", { name: "Blueprint" }), "service");
    await user.type(screen.getByRole("textbox", { name: "Identifier" }), "one-more");
    await user.click(screen.getByRole("button", { name: "Add override" }));
    expect(screen.getByText("An ADR carries at most 200 overrides.")).toBeInTheDocument();
  });

  test("a row is edited in place: its mode switches to the other fields and each field is kept", async () => {
    const seen = vi.fn();
    const user = userEvent.setup();
    renderWithProviders(<Harness initial={[row(), row({ identifier: "other" })]} seen={seen} />);
    const group = screen.getByRole("group", { name: "legacy-billing (service)" });
    expect(within(group).getByRole("textbox", { name: /What the person checks/ })).toHaveValue("Look");
    await user.click(within(group).getByText("Automated check"));
    await user.type(within(group).getByRole("textbox", { name: "Check name" }), "tls.min");
    await user.type(within(group).getByRole("textbox", { name: /A result counts as fresh/ }), "7");
    expect(seen).toHaveBeenLastCalledWith([
      expect.objectContaining({ identifier: "legacy-billing", mode: "AUTOMATED", checkId: "tls.min", freshnessDays: 7 }),
      expect.objectContaining({ identifier: "other", mode: "MANUAL" }),
    ]);
    // The other row is untouched.
    expect(within(screen.getByRole("group", { name: "other (service)" })).getByRole("textbox", { name: /What the person checks/ })).toHaveValue("Look");
    await user.click(within(group).getByText("Manual check"));
    await user.clear(within(group).getByRole("textbox", { name: /A person checks every/ }));
    await user.type(within(group).getByRole("textbox", { name: /A person checks every/ }), "90");
    await user.type(within(group).getByRole("textbox", { name: /What the person checks/ }), " twice");
    expect(seen).toHaveBeenLastCalledWith(expect.arrayContaining([expect.objectContaining({ identifier: "legacy-billing", mode: "MANUAL", cadenceDays: 90, instructions: "Look twice" })]));
  });

  test("Remove drops that row only", async () => {
    const seen = vi.fn();
    const user = userEvent.setup();
    renderWithProviders(<Harness initial={[row({ identifier: "a" }), row({ identifier: "b" }), row({ identifier: "c" })]} seen={seen} />);
    await user.click(screen.getByRole("button", { name: "Remove b (service)" }));
    expect(screen.queryByRole("group", { name: "b (service)" })).not.toBeInTheDocument();
    expect(screen.getAllByRole("group").map((g) => g.textContent?.startsWith("a (service)") || g.textContent?.startsWith("c (service)"))).toEqual([true, true]);
    expect(screen.getByText(/^2 of 200 overrides/)).toBeInTheDocument();
  });

  test("blueprint a/b + identifier c and blueprint a + identifier b/c are two rows: distinct names, and Remove drops the right one", async () => {
    const seen = vi.fn();
    const user = userEvent.setup();
    const initial = [row({ blueprint: "a/b", identifier: "c" }), row({ blueprint: "a", identifier: "b/c" })];
    renderWithProviders(<Harness initial={initial} seen={seen} />);
    expect(screen.getByRole("group", { name: "c (a/b)" })).toBeInTheDocument();
    expect(screen.getByRole("group", { name: "b/c (a)" })).toBeInTheDocument();
    expect(screen.getByRole("radiogroup", { name: "How it is checked: c (a/b)" })).toBeInTheDocument();
    expect(screen.getByRole("radiogroup", { name: "How it is checked: b/c (a)" })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Remove c (a/b)" }));
    expect(screen.queryByRole("group", { name: "c (a/b)" })).not.toBeInTheDocument();
    expect(screen.getByRole("group", { name: "b/c (a)" })).toBeInTheDocument();
    expect(seen).toHaveBeenLastCalledWith([expect.objectContaining({ blueprint: "a", identifier: "b/c" })]);
  });

  test("Enter that confirms an IME composition does not add the asset; a plain Enter does", () => {
    renderWithProviders(<Harness />);
    const blueprint = screen.getByRole("textbox", { name: "Blueprint" });
    fireEvent.change(blueprint, { target: { value: "service" } });
    fireEvent.change(screen.getByRole("textbox", { name: "Identifier" }), { target: { value: "a" } });
    fireEvent.keyDown(blueprint, { key: "Enter", isComposing: true });
    expect(screen.queryByRole("group")).not.toBeInTheDocument();
    fireEvent.keyDown(blueprint, { key: "Enter" });
    expect(screen.getByRole("group", { name: "a (service)" })).toBeInTheDocument();
  });

  test("the instructions of the manual rows are counted against their 20,000, an automated one adds nothing", () => {
    renderWithProviders(<Harness initial={[row({ instructions: "x".repeat(1500) }), row({ identifier: "b", mode: "AUTOMATED", checkId: "t", freshnessDays: 1, instructions: "" })]} />);
    expect(screen.getByText(/instructions together 1,500 \/ 20,000/)).toBeInTheDocument();
  });

  test("no instructions, no instructions counter", () => {
    renderWithProviders(<Harness initial={[row({ mode: "AUTOMATED", checkId: "t", freshnessDays: 1, instructions: "" })]} />);
    expect(screen.queryByText(/instructions together/)).not.toBeInTheDocument();
  });

  test("a row's own problems and the list's show only once a save was tried", () => {
    const incomplete = [row({ cadenceDays: "", instructions: "" })];
    const { unmount } = renderWithProviders(<Harness initial={incomplete} problem="conformance.overrides.rowInvalid" />);
    expect(screen.queryByText("Enter a whole number of days from 7 to 730.")).not.toBeInTheDocument();
    expect(screen.queryByText("Fix the overrides marked below before saving.")).not.toBeInTheDocument();
    unmount();
    renderWithProviders(<Harness initial={incomplete} problem="conformance.overrides.rowInvalid" showProblems />);
    expect(screen.getByText("Enter a whole number of days from 7 to 730.")).toBeInTheDocument();
    expect(screen.getByText("Write the instructions (not blank, at most 4,000 characters).")).toBeInTheDocument();
    expect(screen.getByText("Fix the overrides marked below before saving.")).toBeInTheDocument();
  });

  test("tried with nothing wrong, no problem line", () => {
    renderWithProviders(<Harness initial={[row()]} showProblems />);
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("what the preview's pick could not add is said, and nothing is said without one", () => {
    const { unmount } = renderWithProviders(<Harness />);
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    unmount();
    renderWithProviders(<Harness pickProblem="conformance.overrides.alreadyListed" />);
    expect(screen.getByRole("alert")).toHaveTextContent("This asset already has an override.");
  });

  test("while a save runs nothing can be added, removed or changed", () => {
    renderWithProviders(<Harness initial={[row()]} disabled />);
    expect(screen.getByRole("button", { name: "Add override" })).toBeDisabled();
    expect(screen.getByRole("button", { name: "Remove legacy-billing (service)" })).toBeDisabled();
    expect(screen.getByRole("textbox", { name: "Blueprint" })).toBeDisabled();
  });
});
