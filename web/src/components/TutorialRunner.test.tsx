import userEvent from "@testing-library/user-event";
import { afterEach, expect, test, vi } from "vitest";
import { renderWithProviders, screen, within } from "../test/render";
import { appTour, featureTutorials } from "../tutorials/definitions";
import TutorialRunner from "./TutorialRunner";

afterEach(() => {
  vi.restoreAllMocks();
});

test("the quick tour presents named dialogs with progress, a figure, Back, Pause and Escape", async () => {
  const onClose = vi.fn();
  const onPause = vi.fn();
  renderWithProviders(
    <TutorialRunner definitions={appTour} feature={false} pathname="/my-work" onPause={onPause} onClose={onClose} />,
  );
  const user = userEvent.setup();
  const dialog = within(await screen.findByRole("dialog", { name: "Welcome to Hammurabi" }));
  expect(dialog.getByText("Step 1 of 5")).toBeVisible();
  expect(dialog.queryByRole("button", { name: "Back" })).not.toBeInTheDocument();

  await user.click(dialog.getByRole("button", { name: "Next" }));
  const workspace = within(await screen.findByRole("dialog", { name: "Your decision workspace" }));
  await user.click(workspace.getByRole("button", { name: "Pause" }));
  expect(onPause).toHaveBeenCalledWith(1);
  await user.click(workspace.getByRole("button", { name: "Next" }));
  const decision = await screen.findByRole("dialog", { name: "A decision has a lifecycle" });
  expect(within(decision).getByRole("figure", { name: /^The ADR lifecycle/ })).toBeVisible();
  await user.click(within(decision).getByRole("button", { name: "Back" }));
  const previous = await screen.findByRole("dialog", { name: "Your decision workspace" });
  within(previous).getByRole("button", { name: "Next" }).focus();
  await user.keyboard("{Escape}");
  expect(onClose).toHaveBeenCalledOnce();
});

test("a feature tutorial waits for the destination heading, then runs to Done", async () => {
  const onClose = vi.fn();
  const user = userEvent.setup();
  const runner = <TutorialRunner definitions={featureTutorials["/teams"]!} feature pathname="/teams" onClose={onClose} />;
  const { rerender } = renderWithProviders(
    <><h2 data-tour="page-heading" data-tour-path="/my-work">Previous heading</h2>{runner}</>,
  );
  expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  rerender(<><h2 data-tour="page-heading" data-tour-path="/teams">Teams heading</h2>{runner}</>);
  const dialog = within(await screen.findByRole("dialog", { name: "Teams" }));
  expect(dialog.getByText("Step 1 of 3")).toBeVisible();
  expect(dialog.queryByRole("button", { name: "Pause" })).not.toBeInTheDocument();
  await user.click(dialog.getByRole("button", { name: "Next" }));
  const example = within(await screen.findByRole("dialog", { name: "A team has a clear owner" }));
  expect(example.getByRole("figure", { name: /optional manager/ })).toBeVisible();
  await user.click(example.getByRole("button", { name: "Next" }));
  const last = within(await screen.findByRole("dialog", { name: "Shared reading, controlled editing" }));
  await user.click(last.getByRole("button", { name: "Done" }));
  expect(onClose).toHaveBeenCalledOnce();
});

test("a resumed tour opens at its saved step and Abandon closes it", async () => {
  const onClose = vi.fn();
  renderWithProviders(
    <TutorialRunner definitions={appTour} feature={false} pathname="/my-work" initialStep={2} onClose={onClose} />,
  );
  const dialog = within(await screen.findByRole("dialog", { name: "A decision has a lifecycle" }));
  expect(dialog.getByText("Step 3 of 5")).toBeVisible();
  await userEvent.setup().click(dialog.getByRole("button", { name: "Abandon" }));
  expect(onClose).toHaveBeenCalledOnce();
});
