import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import type { Waiver, WaiverState } from "../api/waivers";
import { noContent, problem, stubFetch } from "../test/fetchStub";
import { jsonResponse } from "../test/http";
import { renderWithProviders, screen, waitFor, within } from "../test/render";
import { usePinnedBrowserTimeZone } from "../test/timeZone";
import { approvedWaiverFixture, waiverFixture } from "../test/waiverFixtures";
import AdrWaiverCard from "./AdrWaiverCard";

const STATES: readonly WaiverState[] = ["REQUESTED", "APPROVED", "REJECTED", "REVOKED", "EXPIRED"];
const VERDICTS = ["canApprove", "canReject", "canRevoke", "canExtend", "canDelete"] as const;
const BUTTON_OF = { canApprove: "Approve", canReject: "Reject", canRevoke: "Revoke", canExtend: "Extend", canDelete: "Withdraw request" } as const;

/** Every one of the 32 sets of verdicts the server could send for a state, in order. */
const combos = () =>
  Array.from({ length: 32 }, (_, bits) => Object.fromEntries(VERDICTS.map((verdict, index) => [verdict, (bits & (1 << index)) !== 0])) as Record<(typeof VERDICTS)[number], boolean>);

describe("AdrWaiverCard", () => {
  usePinnedBrowserTimeZone("UTC");
  beforeEach(() => localStorage.setItem("hammurabi.auth.token", "fake-token"));
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    localStorage.clear();
  });

  test("every state with every set of verdicts: a button is there exactly when ITS verdict says so, whatever the state", () => {
    for (const state of STATES) {
      for (const verdicts of combos()) {
        const waiver = waiverFixture({ state, ...verdicts });
        const { unmount } = renderWithProviders(<AdrWaiverCard waiver={waiver} adrExpiresOn={null} />);
        for (const verdict of VERDICTS) {
          const name = `${BUTTON_OF[verdict]} checkout (service)`;
          const label = `${state} ${JSON.stringify(verdicts)} ${name}`;
          if (verdicts[verdict]) expect(screen.getByRole("button", { name }), label).toBeInTheDocument();
          else expect(screen.queryByRole("button", { name }), label).not.toBeInTheDocument();
        }
        unmount();
      }
    }
  });

  test("each state wears its badge and its lines; an approval the server says is not in force says so, one that is does not, and the clock decides nothing", () => {
    const lines: Record<WaiverState, Partial<Waiver>> = {
      REQUESTED: {},
      APPROVED: { state: "APPROVED", decidedByName: "Alex Approver", decidedAt: Date.UTC(2026, 10, 21, 8, 0), until: "2020-01-01", inForce: true },
      REJECTED: { decidedByName: "Alex Approver", decidedAt: Date.UTC(2026, 10, 21, 8, 0) },
      REVOKED: { decidedByName: "Alex Approver", decidedAt: Date.UTC(2026, 10, 21, 8, 0), until: "2099-06-30" },
      EXPIRED: { decidedByName: "Alex Approver", decidedAt: Date.UTC(2026, 10, 21, 8, 0), until: "2026-11-25" },
    };
    const badge = { REQUESTED: "Requested", APPROVED: "Approved", REJECTED: "Rejected", REVOKED: "Revoked", EXPIRED: "Expired" } as const;
    for (const state of STATES) {
      const { container, unmount } = renderWithProviders(<AdrWaiverCard waiver={waiverFixture({ ...lines[state], state })} adrExpiresOn={null} />);
      expect(within(container).getByText(badge[state])).toBeInTheDocument();
      expect(container).toHaveTextContent("Requested by Rita Requester on 2026-11-20 09:30, until 2099-12-31.");
      if (state === "REQUESTED") expect(screen.queryByText(/by Alex Approver/)).not.toBeInTheDocument();
      else expect(container).toHaveTextContent(`${state === "REJECTED" ? "Rejected" : state === "REVOKED" ? "Revoked" : "Approved"} by Alex Approver on 2026-11-21 08:00.`);
      // An approval whose `until` the browser's clock calls long past is still in force: the server said so.
      expect(screen.queryByText("Not in force")).not.toBeInTheDocument();
      unmount();
    }
    const lapsed = renderWithProviders(<AdrWaiverCard waiver={approvedWaiverFixture({ inForce: false, until: "2099-06-30" })} adrExpiresOn={null} />);
    expect(screen.getByText("Not in force")).toBeInTheDocument();
    expect(screen.getByText("Its last day has passed or the ADR is no longer in force.")).toBeInTheDocument();
    lapsed.unmount();
    const live = renderWithProviders(<AdrWaiverCard waiver={approvedWaiverFixture()} adrExpiresOn={null} />);
    expect(screen.getByText("Last exempt day: 2099-06-30")).toBeInTheDocument();
    live.unmount();
    renderWithProviders(<AdrWaiverCard waiver={waiverFixture({ state: "EXPIRED", until: "2026-11-25" })} adrExpiresOn={null} />);
    expect(screen.getByText("Expired after 2026-11-25, its last exempt day.")).toBeInTheDocument();
  });

  test("the asset comes first and the title is dimmed under it; a deleted requester says so; the note shows", () => {
    renderWithProviders(
      <AdrWaiverCard
        waiver={waiverFixture({ requestedByDeleted: true, state: "REJECTED", decisionNote: "Not this quarter\nask again", decidedByName: "Alex", decidedAt: 1 })}
        adrExpiresOn={null}
      />,
    );
    const article = screen.getByRole("article", { name: "checkout (service)" });
    expect(within(article).getByText("Checkout service")).toBeInTheDocument();
    expect(article).toHaveTextContent("Rita Requester (deleted account)");
    expect(within(article).getByText(/Not this quarter/)).toHaveTextContent("Not this quarter ask again");
  });

  test("the asset and the reason are text, never markup", () => {
    renderWithProviders(<AdrWaiverCard waiver={waiverFixture({ reason: "<b>bold</b> **not**", entityTitle: "<img src=x>", entity: { blueprint: "service", identifier: "<i>x</i>" } })} adrExpiresOn={null} />);
    expect(document.querySelector("b, i, img, strong")).toBeNull();
    expect(screen.getByText("<b>bold</b> **not**")).toBeInTheDocument();
  });

  test("withdrawing asks first, sends the DELETE and says nothing else; a settled request is told in words with the reload notice", async () => {
    const calls = stubFetch((r) => {
      if (r.method === "DELETE" && r.url === "/api/v1/adrs/1/waivers/7") return noContent();
      return null;
    });
    const user = userEvent.setup();
    renderWithProviders(<AdrWaiverCard waiver={waiverFixture({ canDelete: true })} adrExpiresOn={null} />);
    await user.click(screen.getByRole("button", { name: "Withdraw request checkout (service)" }));
    const dialog = await screen.findByRole("dialog", { name: "Withdraw this request?" });
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    expect(calls.count("DELETE", "/api/v1/adrs/1/waivers/7")).toBe(0);
    await user.click(screen.getByRole("button", { name: "Withdraw request checkout (service)" }));
    await user.click(within(await screen.findByRole("dialog", { name: "Withdraw this request?" })).getByRole("button", { name: "Withdraw request" }));
    await waitFor(() => expect(calls.count("DELETE", "/api/v1/adrs/1/waivers/7")).toBe(1));
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test.each([
    [409, "urn:hammurabi:problem:waiver-settled", "Someone already decided, withdrew or ended this waiver"],
    [409, undefined, "would exceed what Toadie accepts"],
    [403, undefined, "Your role on this ADR does not allow this."],
    [404, undefined, "This ADR or waiver no longer exists."],
    [429, undefined, "Too many requests"],
  ])("a failed withdrawal (%i %s) is told in words", async (status, type, words) => {
    stubFetch((r) => (r.method === "DELETE" ? problem(status, type) : null));
    const user = userEvent.setup();
    renderWithProviders(<AdrWaiverCard waiver={waiverFixture({ canDelete: true })} adrExpiresOn={null} />);
    await user.click(screen.getByRole("button", { name: "Withdraw request checkout (service)" }));
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Withdraw request" }));
    const alert = await screen.findByRole("alert");
    expect(alert).toHaveTextContent(words);
    // The typed conflict is the orange notice with its reload button; the rest are red alerts.
    if (type) expect(within(alert).getByRole("button", { name: "Reload the ADR" })).toBeInTheDocument();
  });

  test("a verdict button opens the decision, and the dialog is gone once it is cancelled", async () => {
    stubFetch(() => jsonResponse(200, waiverFixture()));
    const user = userEvent.setup();
    renderWithProviders(<AdrWaiverCard waiver={waiverFixture({ canApprove: true, canReject: true })} adrExpiresOn={null} />);
    await user.click(screen.getByRole("button", { name: "Reject checkout (service)" }));
    const dialog = await screen.findByRole("dialog", { name: "Reject the waiver" });
    expect(within(dialog).queryByLabelText("Exempt until")).not.toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
  });

  test("an extended waiver says who extended it and when, and the extension's note stands beside its own author, apart from the approval's note", () => {
    renderWithProviders(
      <AdrWaiverCard
        waiver={approvedWaiverFixture({
          decisionNote: "Approved for the migration",
          until: "2099-09-30",
          extendedById: 8,
          extendedByName: "Eve Extender",
          extendedAt: Date.UTC(2026, 10, 25, 14, 5),
          extensionNote: "Cut-over slipped\nto autumn",
        })}
        adrExpiresOn={null}
      />,
    );
    const article = screen.getByRole("article", { name: "checkout (service)" });
    expect(article).toHaveTextContent("Approved by Alex Approver on 2026-11-21 08:00.");
    expect(article).toHaveTextContent("Extended by Eve Extender on 2026-11-25 14:05.");
    expect(within(article).getByText("Last exempt day: 2099-09-30")).toBeInTheDocument();
    expect(within(article).getByText("Approved for the migration")).toBeInTheDocument();
    expect(within(article).getByText("Extension note by Eve Extender")).toBeInTheDocument();
    expect(within(article).getByText(/Cut-over slipped/)).toHaveTextContent("Cut-over slipped to autumn");
  });

  test("a deleted extender is marked like a deleted decider; an extension without a note draws no note box", () => {
    renderWithProviders(
      <AdrWaiverCard
        waiver={approvedWaiverFixture({ extendedById: 8, extendedByName: "Eve Extender", extendedByDeleted: true, extendedAt: Date.UTC(2026, 10, 25, 14, 5), extensionNote: null })}
        adrExpiresOn={null}
      />,
    );
    expect(screen.getByRole("article")).toHaveTextContent("Extended by Eve Extender (deleted account) on 2026-11-25 14:05.");
    expect(screen.queryByText(/^Extension note by/)).not.toBeInTheDocument();
  });

  test("a waiver never extended has no extended line", () => {
    renderWithProviders(<AdrWaiverCard waiver={approvedWaiverFixture({ canExtend: true })} adrExpiresOn={null} />);
    expect(screen.queryByText(/Extended by/)).not.toBeInTheDocument();
  });

  test("Extend opens the extension dialog on the card's day and is named with the asset", async () => {
    stubFetch(() => jsonResponse(200, approvedWaiverFixture()));
    const user = userEvent.setup();
    renderWithProviders(<AdrWaiverCard waiver={approvedWaiverFixture({ canExtend: true })} adrExpiresOn="2099-12-31" />);
    await user.click(screen.getByRole("button", { name: "Extend checkout (service)" }));
    const dialog = await screen.findByRole("dialog", { name: "Extend the waiver" });
    expect(within(dialog).getByLabelText(/^New last exempt day/)).toHaveValue("2099-07-30");
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
  });

  test("a successful extension closes the dialog and refreshes the ADR's data", async () => {
    const calls = stubFetch((r) => (r.method === "PUT" ? jsonResponse(200, approvedWaiverFixture({ until: "2099-07-30" })) : null));
    const user = userEvent.setup();
    renderWithProviders(<AdrWaiverCard waiver={approvedWaiverFixture({ canExtend: true })} adrExpiresOn={null} />);
    await user.click(screen.getByRole("button", { name: "Extend checkout (service)" }));
    const dialog = await screen.findByRole("dialog", { name: "Extend the waiver" });
    await user.click(within(dialog).getByRole("button", { name: "Extend" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(calls.find("PUT", "/api/v1/adrs/1/waivers/7/until")?.body).toEqual({ until: "2099-07-30" });
  });
});
