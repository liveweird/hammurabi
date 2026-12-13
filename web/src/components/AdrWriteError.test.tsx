import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { QueryClient } from "@tanstack/react-query";
import { ApiError } from "../api/http";
import { renderWithProviders, screen, waitFor } from "../test/render";
import AdrWriteError from "./AdrWriteError";

const conflict = (type: string) => new ApiError(409, { type, status: 409, title: "Conflict", detail: "d", instance: "/x" });

describe("AdrWriteError", () => {
  beforeEach(() => localStorage.setItem("hammurabi.auth.token", "fake-token"));
  afterEach(() => localStorage.clear());

  test("an ordinary failure is the red alert in fixed words", () => {
    renderWithProviders(<AdrWriteError error={new ApiError(403, null)} kind="save" onReloaded={vi.fn()} />);
    const alert = screen.getByRole("alert");
    expect(alert).toHaveTextContent("Your role on this ADR does not allow this.");
    expect(screen.queryByRole("button", { name: "Reload the ADR" })).not.toBeInTheDocument();
  });

  test("a revision conflict is a notice offering to reload, which refreshes the ADR queries and then calls back", async () => {
    const onReloaded = vi.fn();
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const invalidate = vi.spyOn(queryClient, "invalidateQueries");
    renderWithProviders(<AdrWriteError error={conflict("urn:hammurabi:problem:revision-conflict")} kind="save" onReloaded={onReloaded} />, { queryClient });
    expect(screen.getByRole("alert")).toHaveTextContent("Someone else changed this ADR after you opened it");
    expect(screen.getByText("This ADR has moved on")).toBeInTheDocument();
    await userEvent.setup().click(screen.getByRole("button", { name: "Reload the ADR" }));
    await waitFor(() => expect(onReloaded).toHaveBeenCalled());
    expect(invalidate).toHaveBeenCalledWith({ queryKey: ["adrs"] });
    // The page's conformance panel answers for the same ADR: it is asked again too, its summary only (the records follow the new summary).
    expect(invalidate).toHaveBeenCalledWith({ predicate: expect.any(Function) });
  });

  test("the server's own sentence for an unavailable Toadie is shown as its own line under the fixed words", () => {
    const unavailable = new ApiError(503, { type: "urn:hammurabi:problem:toadie-unavailable", status: 503, detail: "The conformance service rejected this deployment's integration key" });
    renderWithProviders(<AdrWriteError error={unavailable} kind="transition" onReloaded={vi.fn()} />);
    expect(screen.getByRole("alert")).toHaveTextContent("Toadie cannot be used right now, nothing was changed.");
    expect(screen.getByText("The conformance service rejected this deployment's integration key")).toBeInTheDocument();
  });

  test("the frozen and illegal-transition conflicts have their own messages and the same reload", () => {
    const { unmount } = renderWithProviders(<AdrWriteError error={conflict("urn:hammurabi:problem:adr-frozen")} kind="save" onReloaded={vi.fn()} />);
    expect(screen.getByRole("alert")).toHaveTextContent("This ADR is frozen");
    expect(screen.getByRole("button", { name: "Reload the ADR" })).toBeInTheDocument();
    unmount();
    renderWithProviders(<AdrWriteError error={conflict("urn:hammurabi:problem:illegal-transition")} kind="transition" title="Move failed" onReloaded={vi.fn()} />);
    expect(screen.getByRole("alert")).toHaveTextContent("This ADR cannot move there from its current status");
    expect(screen.getByText("Move failed")).toBeInTheDocument();
  });

  test("a successor that waits for its predecessor's Approver is not titled as a stale page", () => {
    renderWithProviders(<AdrWriteError error={conflict("urn:hammurabi:problem:successor-not-accepted")} kind="transition" onReloaded={vi.fn()} />);
    expect(screen.getByText("Waiting for the predecessor's Approver")).toBeInTheDocument();
    expect(screen.queryByText("This ADR has moved on")).not.toBeInTheDocument();
    expect(screen.getByRole("alert")).toHaveTextContent("the Approver of the decision it replaces has to accept it first");
  });

  test("an activation whose predecessor changed is the stale-page notice with the reload, never a name clash", () => {
    renderWithProviders(<AdrWriteError error={conflict("urn:hammurabi:problem:predecessor-changed")} kind="transition" onReloaded={vi.fn()} />);
    expect(screen.getByText("This ADR has moved on")).toBeInTheDocument();
    expect(screen.getByRole("alert")).toHaveTextContent("The ADR this one replaces changed while you were making the move");
    expect(screen.getByRole("button", { name: "Reload the ADR" })).toBeInTheDocument();
  });

  test("an untyped 409 of a write with no name clash is the stale-page notice with the reload its words promise", () => {
    renderWithProviders(<AdrWriteError error={new ApiError(409, { type: "about:blank", status: 409 })} kind="participants" onReloaded={vi.fn()} />);
    expect(screen.getByRole("alert")).toHaveTextContent("Someone else changed this ADR");
    expect(screen.getByRole("button", { name: "Reload the ADR" })).toBeInTheDocument();
  });

  test("the successor link's loop and the waiver caps are red refusals with no reload", () => {
    for (const [type, kind, words] of [
      ["successor-cycle", "supersedes", "would close a loop"],
      ["waiver-in-force-limit", "waiver", "already has 1,000 waivers in force"],
      ["waiver-set-too-large", "waiver", "outgrow what Toadie accepts"],
    ] as const) {
      const { unmount } = renderWithProviders(<AdrWriteError error={conflict(`urn:hammurabi:problem:${type}`)} kind={kind} onReloaded={vi.fn()} />);
      expect(screen.getByRole("alert")).toHaveTextContent(words);
      expect(screen.queryByRole("button", { name: "Reload the ADR" })).not.toBeInTheDocument();
      unmount();
    }
  });
});
