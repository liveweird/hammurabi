import { useContext, useEffect } from "react";
import userEvent from "@testing-library/user-event";
import { useLocation, useNavigate } from "react-router-dom";
import { expect, test, vi } from "vitest";
import { DraftGuardContext } from "../hooks/useDraftGuard";
import { renderWithProviders, screen, waitFor, within } from "../test/render";
import { TutorialContext } from "../tutorials/context";
import { visibleSections } from "../utils/navigation";
import TutorialButton from "./TutorialButton";
import TutorialProvider from "./TutorialProvider";

vi.mock("./TutorialRunner", () => ({
  default: ({ feature, initialStep, onPause, onClose }: {
    feature: boolean; initialStep?: number; onPause?: (index: number) => void; onClose: () => void;
  }) => (
    <>
      <button type="button" onClick={onClose}>{feature ? "End feature guide" : "End app tour"}</button>
      {onPause && <button type="button" onClick={() => onPause(2)}>Pause app tour</button>}
      {initialStep !== undefined && <span>Resumed at step {initialStep + 1}</span>}
    </>
  ),
}));

function DemoShell({ draft = false }: { draft?: boolean }) {
  const { pathname } = useLocation();
  const navigate = useNavigate();
  const tutorials = useContext(TutorialContext);
  const guard = useContext(DraftGuardContext);
  useEffect(() => {
    if (draft) return guard?.register(undefined);
  }, [draft, guard]);
  return (
    <>
      <button type="button" onClick={(event) => tutorials?.openLibrary(event.currentTarget)}>Choose a guide</button>
      <button type="button" onClick={() => void navigate(-1)}>Go back</button>
      <button type="button" onClick={() => void navigate("/adrs")}>Go to ADRs</button>
      <header><TutorialButton /></header>
      <h2>{pathname}</h2>
    </>
  );
}

function mountDemo({ admin = false, route = "/changelog", draft = false } = {}) {
  renderWithProviders(
    <TutorialProvider sections={visibleSections(admin)}>
      <DemoShell draft={draft} />
    </TutorialProvider>,
    { route, dataRouter: true },
  );
}

test.each([false, true])("the tutorial library mirrors the sidebar (admin %s)", async (admin) => {
  mountDemo({ admin, route: "/tags" });
  const user = userEvent.setup();
  const label = admin ? "How this page works" : "Tutorials";
  expect(within(screen.getByRole("banner")).getByRole("button", { name: label })).toBeVisible();
  const launcher = screen.getByRole("button", { name: "Choose a guide" });
  await user.click(launcher);
  const library = within(screen.getByRole("dialog", { name: "Tutorials" }));
  for (const name of ["My work", "Decision log", "ADRs", "Teams"]) {
    expect(library.getByRole("button", { name })).toBeVisible();
  }
  for (const name of ["Tags", "Users", "Feature flags"]) {
    expect(Boolean(library.queryByRole("button", { name }))).toBe(admin);
  }
  await user.click(library.getByRole("button", { name: "Close" }));
  await waitFor(() => expect(launcher).toHaveFocus());
});

test("the header button opens the current guide in place, including filtered landing routes", async () => {
  mountDemo({ route: "/adrs/?status=ACTIVE" });
  const user = userEvent.setup();
  const help = screen.getByRole("button", { name: "How this page works" });
  await user.click(help);
  await user.click(await screen.findByRole("button", { name: "End feature guide" }));
  expect(screen.getByRole("heading", { name: "/adrs/" })).toBeVisible();
  await waitFor(() => expect(help).toHaveFocus());
});

test("the library starts an overview on the current page and a feature guide at its destination", async () => {
  mountDemo();
  const user = userEvent.setup();
  const help = within(screen.getByRole("banner")).getByRole("button", { name: "Tutorials" });
  await user.click(help);
  await user.click(screen.getByRole("button", { name: "Quick app tour" }));
  await user.click(await screen.findByRole("button", { name: "End app tour" }));
  expect(screen.getByRole("heading", { name: "/changelog" })).toBeVisible();

  await user.click(help);
  await user.click(within(screen.getByRole("dialog", { name: "Tutorials" })).getByRole("button", { name: "ADRs" }));
  expect(screen.getByRole("heading", { name: "/adrs" })).toBeVisible();
  expect(await screen.findByRole("button", { name: "End feature guide" })).toBeVisible();

  await user.click(screen.getByRole("button", { name: "Go back" }));
  expect(screen.getByRole("heading", { name: "/changelog" })).toBeVisible();
  expect(screen.queryByRole("button", { name: "End feature guide" })).not.toBeInTheDocument();
  await waitFor(() => expect(help).toHaveFocus());
});

test("keeping a draft cancels the launch even if the user later opens that page", async () => {
  mountDemo({ draft: true, route: "/adrs/new" });
  const user = userEvent.setup();
  await user.click(within(screen.getByRole("banner")).getByRole("button", { name: "Tutorials" }));
  await user.click(within(screen.getByRole("dialog", { name: "Tutorials" })).getByRole("button", { name: "ADRs" }));
  await user.click(await screen.findByRole("button", { name: "Keep editing" }));
  expect(screen.getByRole("heading", { name: "/adrs/new" })).toBeVisible();
  await user.click(screen.getByRole("button", { name: "Go to ADRs" }));
  await user.click(await screen.findByRole("button", { name: "Discard changes" }));
  expect(screen.getByRole("heading", { name: "/adrs" })).toBeVisible();
  expect(screen.queryByRole("button", { name: "End feature guide" })).not.toBeInTheDocument();
});

test("pausing offers resume in the header and library until the route changes", async () => {
  mountDemo({ route: "/my-work" });
  const user = userEvent.setup();
  const account = screen.getByRole("button", { name: "Choose a guide" });
  await user.click(account);
  await user.click(screen.getByRole("button", { name: "Quick app tour" }));
  await user.click(await screen.findByRole("button", { name: "Pause app tour" }));
  const resume = within(screen.getByRole("banner")).getByRole("button", { name: "Resume app tour" });
  await waitFor(() => expect(account).toHaveFocus());
  expect(screen.queryByRole("button", { name: "End app tour" })).not.toBeInTheDocument();

  await user.click(account);
  const library = within(screen.getByRole("dialog", { name: "Tutorials" }));
  expect(library.getByRole("button", { name: "Resume app tour" })).toBeVisible();
  await user.click(library.getByRole("button", { name: "Close" }));
  await user.click(resume);
  expect(await screen.findByText("Resumed at step 3")).toBeVisible();

  await user.click(screen.getByRole("button", { name: "Pause app tour" }));
  await user.click(screen.getByRole("button", { name: "Go to ADRs" }));
  expect(screen.queryByRole("button", { name: "Resume app tour" })).not.toBeInTheDocument();
  expect(screen.getByRole("button", { name: "How this page works" })).toBeVisible();
});
