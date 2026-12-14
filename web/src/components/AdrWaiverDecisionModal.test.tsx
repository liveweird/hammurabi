import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { fireEvent } from "@testing-library/react";
import { jsonResponse } from "../test/http";
import { problem, stubFetch } from "../test/fetchStub";
import { renderWithProviders, screen, waitFor, within } from "../test/render";
import { approvedWaiverFixture, waiverFixture } from "../test/waiverFixtures";
import AdrWaiverDecisionModal, { type WaiverDecision } from "./AdrWaiverDecisionModal";

const WAIVER = waiverFixture({ requestedUntil: "2099-12-31", canApprove: true, canReject: true });

function setup(decision: WaiverDecision, adrExpiresOn: string | null = null, onClose = vi.fn()) {
  const user = userEvent.setup();
  renderWithProviders(<AdrWaiverDecisionModal waiver={WAIVER} decision={decision} adrExpiresOn={adrExpiresOn} onClose={onClose} />);
  const day = () => screen.getByLabelText(/^Exempt until/);
  const note = () => screen.getByRole("textbox", { name: /^Note/ });
  const submit = (name: string) => user.click(screen.getByRole("button", { name }));
  return { user, onClose, day, note, submit };
}

const IN_FORCE = approvedWaiverFixture({ until: "2099-06-30", canExtend: true, canRevoke: true });

function setupExtend(adrExpiresOn: string | null = null, waiver = IN_FORCE, onClose = vi.fn()) {
  const user = userEvent.setup();
  renderWithProviders(<AdrWaiverDecisionModal waiver={waiver} decision="EXTENDED" adrExpiresOn={adrExpiresOn} onClose={onClose} />);
  const day = () => screen.getByLabelText(/^New last exempt day/);
  const note = () => screen.getByRole("textbox", { name: /^Note/ });
  const submit = () => user.click(screen.getByRole("button", { name: "Extend" }));
  return { user, onClose, day, note, submit };
}

describe("AdrWaiverDecisionModal", () => {
  beforeEach(() => localStorage.setItem("hammurabi.auth.token", "fake-token"));
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    localStorage.clear();
  });

  test("approving shows the asset and the reason, defaults to the requested day and sends the day and the note", async () => {
    const calls = stubFetch((r) => (r.method === "PUT" ? jsonResponse(200, waiverFixture({ state: "APPROVED" })) : null));
    const { user, onClose, day, note, submit } = setup("APPROVED");
    const dialog = screen.getByRole("dialog", { name: "Approve the waiver" });
    expect(within(dialog).getByText("checkout")).toBeInTheDocument();
    expect(within(dialog).getByText("Migration in flight")).toBeInTheDocument();
    expect(within(dialog).getByText("Requested until 2099-12-31")).toBeInTheDocument();
    expect(day()).toHaveValue("2099-12-31");
    fireEvent.change(day(), { target: { value: "2099-06-30" } });
    await user.type(note(), "  Fine until June  ");
    await submit("Approve");
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    // The note goes as typed, the first line's indentation included: the server does the sanitising.
    expect(calls.find("PUT", "/api/v1/adrs/1/waivers/7/state")?.body).toEqual({ state: "APPROVED", until: "2099-06-30", note: "  Fine until June  " });
  });

  test("when the requested day has already passed no day is left to grant, and the dialog says so instead of naming an inverted range", async () => {
    const calls = stubFetch(() => jsonResponse(200, waiverFixture()));
    const user = userEvent.setup();
    renderWithProviders(<AdrWaiverDecisionModal waiver={waiverFixture({ requestedUntil: "2020-01-01" })} decision="APPROVED" adrExpiresOn={null} onClose={vi.fn()} />);
    await user.click(screen.getByRole("button", { name: "Approve" }));
    expect(screen.getByText("No day is left to grant: the requested day or the ADR's expiry date has passed.")).toBeInTheDocument();
    expect(calls.requests).toHaveLength(0);
  });

  test("a server refusal of the day stands beside it and names the range that applies", async () => {
    stubFetch((r) => (r.method === "PUT" ? jsonResponse(400, { type: "about:blank", title: "x", status: 400, detail: "until must not be in the past" }) : null));
    const user = userEvent.setup();
    // The browser sees room (the clock disagrees with the server's), the server refuses: the bounds themselves are what is wrong.
    renderWithProviders(<AdrWaiverDecisionModal waiver={waiverFixture({ requestedUntil: "2099-01-01" })} decision="APPROVED" adrExpiresOn="2099-01-01" onClose={vi.fn()} />);
    await user.click(screen.getByRole("button", { name: "Approve" }));
    expect(await screen.findByText(/The server refused this day: choose a day from today up to 2099-01-01/)).toBeInTheDocument();
  });

  test("a 400 about a field this dialog does not draw is the alert, never nothing (a note refused on a rejection, a day on a revocation)", async () => {
    stubFetch((r) => (r.method === "PUT" ? jsonResponse(400, { type: "about:blank", title: "x", status: 400, detail: "until is given only when approving a waiver" }) : null));
    const { submit } = setup("REVOKED");
    await submit("Revoke");
    expect(await screen.findByRole("alert")).toHaveTextContent("The server refused this: check the asset, the reason and the days.");
    expect(screen.getByRole("dialog", { name: "Revoke the waiver" })).toBeInTheDocument();
  });

  test("the day is bounded by the earlier of the requested day and the ADR's expiry date", async () => {
    const calls = stubFetch(() => jsonResponse(200, waiverFixture()));
    const { day, submit } = setup("APPROVED", "2099-03-15");
    expect(day()).toHaveValue("2099-03-15");
    expect(day()).toHaveAttribute("max", "2099-03-15");
    expect(screen.getByText(/from today up to 2099-03-15/)).toBeInTheDocument();
    fireEvent.change(day(), { target: { value: "2099-03-16" } });
    await submit("Approve");
    expect(screen.getByText(/The last day is at most 2099-03-15/)).toBeInTheDocument();
    fireEvent.change(day(), { target: { value: "2020-01-01" } });
    await submit("Approve");
    expect(screen.getByText("Choose today or a later day (UTC).")).toBeInTheDocument();
    fireEvent.change(day(), { target: { value: "" } });
    await submit("Approve");
    expect(screen.getByText("Use a real day, as YYYY-MM-DD.")).toBeInTheDocument();
    expect(calls.requests).toHaveLength(0);
  });

  test("a note over 2000 characters or with a control character is refused beside the field", async () => {
    const calls = stubFetch(() => jsonResponse(200, waiverFixture()));
    const { note, submit } = setup("REJECTED");
    fireEvent.change(note(), { target: { value: "x".repeat(2001) } });
    await submit("Reject");
    expect(screen.getByText("The note is at most 2,000 characters.")).toBeInTheDocument();
    fireEvent.change(note(), { target: { value: "a\u0000b" } });
    await submit("Reject");
    expect(screen.getByText(/The note is optional text of at most 2,000 characters/)).toBeInTheDocument();
    expect(calls.requests).toHaveLength(0);
  });

  test.each([
    ["REJECTED", "Reject the waiver", "Reject"],
    ["REVOKED", "Revoke the waiver", "Revoke"],
  ] as const)("%s takes the note only: no day is asked or sent", async (decision, title, button) => {
    const calls = stubFetch((r) => (r.method === "PUT" ? jsonResponse(200, waiverFixture()) : null));
    const { user, onClose, note, submit } = setup(decision);
    expect(screen.getByRole("dialog", { name: title })).toBeInTheDocument();
    expect(screen.queryByLabelText(/^Exempt until/)).not.toBeInTheDocument();
    await user.type(note(), "Because");
    await submit(button);
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(calls.find("PUT", "/api/v1/adrs/1/waivers/7/state")?.body).toEqual({ state: decision, note: "Because" });
  });

  test("without a note none is sent", async () => {
    const calls = stubFetch((r) => (r.method === "PUT" ? jsonResponse(200, waiverFixture()) : null));
    const { onClose, submit } = setup("REJECTED");
    await submit("Reject");
    await waitFor(() => expect(onClose).toHaveBeenCalled());
    expect(calls.find("PUT", "/api/v1/adrs/1/waivers/7/state")?.body).toEqual({ state: "REJECTED" });
  });

  test.each([
    ["urn:hammurabi:problem:waiver-settled", "Someone already decided, withdrew or ended this waiver"],
    ["urn:hammurabi:problem:waiver-closed", "Waivers cannot be requested, approved or extended now"],
    ["urn:hammurabi:problem:waiver-duplicate", "This asset already has a waiver request pending or a waiver in force"],
    ["urn:hammurabi:problem:revision-conflict", "Someone else changed this ADR"],
  ])("the typed conflict %s is told in words with the reload notice, and the dialog stays", async (type, words) => {
    stubFetch((r) => (r.method === "PUT" ? problem(409, type) : null));
    const { submit } = setup("APPROVED");
    await submit("Approve");
    const notice = await screen.findByRole("alert");
    expect(notice).toHaveTextContent(words);
    expect(within(notice).getByRole("button", { name: "Reload the ADR" })).toBeInTheDocument();
    expect(screen.getByRole("dialog", { name: "Approve the waiver" })).toBeInTheDocument();
  });

  test.each([
    ["waiver-in-force-limit", "already has 1,000 waivers in force. Revoke one, or wait for one to end"],
    ["waiver-set-too-large", "would outgrow what Toadie accepts: the total length of their texts is limited. Revoke a waiver first."],
  ])("the typed %s 409 of an approval says what to revoke, with no reload", async (name, words) => {
    stubFetch((r) => (r.method === "PUT" ? problem(409, `urn:hammurabi:problem:${name}`) : null));
    const { submit } = setup("APPROVED");
    await submit("Approve");
    const alert = await screen.findByRole("alert");
    expect(alert).toHaveTextContent(words);
    expect(within(alert).queryByRole("button", { name: "Reload the ADR" })).not.toBeInTheDocument();
  });

  test.each([
    [403, "Your role on this ADR does not allow this."],
    [404, "This ADR or waiver no longer exists."],
    [429, "Too many requests"],
  ])("a %i is told in words", async (status, words) => {
    stubFetch((r) => (r.method === "PUT" ? problem(status) : null));
    const { submit } = setup("REVOKED");
    await submit("Revoke");
    expect(await screen.findByRole("alert")).toHaveTextContent(words);
  });

  test.each([
    ["until must not be after the requested day (2099-12-31)", /The server refused this day: choose a day from today up to 2099-12-31/],
    ["note must be at most 2000 characters", /The note is optional text of at most 2,000 characters/],
  ])("a 400 the mirror missed (%s) stands beside its field", async (detail, words) => {
    stubFetch((r) => (r.method === "PUT" ? jsonResponse(400, { type: "about:blank", title: "x", status: 400, detail }) : null));
    const { submit } = setup("APPROVED");
    await submit("Approve");
    expect(await screen.findByText(words)).toBeInTheDocument();
    expect(screen.queryByText("The server refused this: check the asset, the reason and the days.")).not.toBeInTheDocument();
  });

  test("a 400 naming no field is the red alert", async () => {
    stubFetch((r) => (r.method === "PUT" ? jsonResponse(400, { type: "about:blank", title: "x", status: 400, detail: "state must be APPROVED" }) : null));
    const { submit } = setup("APPROVED");
    await submit("Approve");
    expect(await screen.findByRole("alert")).toHaveTextContent("The server refused this");
  });

  test("cancel closes it without a request", async () => {
    const calls = stubFetch(() => null);
    const { user, onClose } = setup("REVOKED");
    await user.click(screen.getByRole("button", { name: "Cancel" }));
    expect(onClose).toHaveBeenCalledTimes(1);
    expect(calls.requests).toHaveLength(0);
  });

  describe("extending (1.8.0)", () => {
    test("opens on a month past the current last day with the bounds after it, and sends the day and the note to the until route", async () => {
      const calls = stubFetch((r) => (r.method === "PUT" ? jsonResponse(200, approvedWaiverFixture({ until: "2099-09-30" })) : null));
      const { user, onClose, day, note, submit } = setupExtend();
      const dialog = screen.getByRole("dialog", { name: "Extend the waiver" });
      expect(within(dialog).getByText("checkout")).toBeInTheDocument();
      expect(within(dialog).getByText("Last exempt day: 2099-06-30")).toBeInTheDocument();
      expect(day()).toHaveValue("2099-07-30");
      expect(day()).toHaveAttribute("min", "2099-07-01");
      expect(day()).toHaveAttribute("max", "9999-12-31");
      fireEvent.change(day(), { target: { value: "2099-09-30" } });
      await user.type(note(), "Migration slipped");
      await submit();
      await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
      expect(calls.find("PUT", "/api/v1/adrs/1/waivers/7/until")?.body).toEqual({ until: "2099-09-30", note: "Migration slipped" });
      expect(calls.count("PUT", "/api/v1/adrs/1/waivers/7/state")).toBe(0);
    });

    test("without a note none is sent, and the default day is clamped to the ADR's expiry date", async () => {
      const calls = stubFetch((r) => (r.method === "PUT" ? jsonResponse(200, IN_FORCE) : null));
      const { day, submit, onClose } = setupExtend("2099-07-10");
      expect(day()).toHaveValue("2099-07-10");
      expect(day()).toHaveAttribute("max", "2099-07-10");
      await submit();
      await waitFor(() => expect(onClose).toHaveBeenCalled());
      expect(calls.find("PUT", "/api/v1/adrs/1/waivers/7/until")?.body).toEqual({ until: "2099-07-10" });
    });

    test("a day that is not later than the current one, past the expiry date or not a day is refused beside the field, with no request", async () => {
      const calls = stubFetch(() => jsonResponse(200, IN_FORCE));
      const { day, submit } = setupExtend("2099-12-31");
      fireEvent.change(day(), { target: { value: "2099-06-30" } });
      await submit();
      expect(screen.getByText("Choose a day after the current last day (UTC).")).toBeInTheDocument();
      fireEvent.change(day(), { target: { value: "2100-01-01" } });
      await submit();
      expect(screen.getByText("The new last day must be no later than 2099-12-31.")).toBeInTheDocument();
      fireEvent.change(day(), { target: { value: "" } });
      await submit();
      expect(screen.getByText("Use a real day, as YYYY-MM-DD.")).toBeInTheDocument();
      expect(calls.requests).toHaveLength(0);
    });

    test("an expiry date that is not after the current last day leaves no day and says so", async () => {
      const calls = stubFetch(() => jsonResponse(200, IN_FORCE));
      const { submit } = setupExtend("2099-06-30");
      await submit();
      expect(screen.getByText("No later day is left: the ADR's expiry date is not after the current last day.")).toBeInTheDocument();
      expect(calls.requests).toHaveLength(0);
    });

    test("a note over 2000 characters is refused beside the field", async () => {
      const calls = stubFetch(() => jsonResponse(200, IN_FORCE));
      const { note, submit } = setupExtend();
      fireEvent.change(note(), { target: { value: "x".repeat(2001) } });
      await submit();
      expect(screen.getByText("The note is at most 2,000 characters.")).toBeInTheDocument();
      expect(calls.requests).toHaveLength(0);
    });

    test.each([
      ["urn:hammurabi:problem:waiver-settled", "Someone already decided, withdrew or ended this waiver"],
      ["urn:hammurabi:problem:waiver-closed", "Waivers cannot be requested, approved or extended now"],
    ])("the typed conflict %s is told in words with the reload notice, and the dialog stays", async (type, words) => {
      stubFetch((r) => (r.method === "PUT" ? problem(409, type) : null));
      const { submit } = setupExtend();
      await submit();
      const notice = await screen.findByRole("alert");
      expect(notice).toHaveTextContent(words);
      expect(within(notice).getByRole("button", { name: "Reload the ADR" })).toBeInTheDocument();
      expect(screen.getByRole("dialog", { name: "Extend the waiver" })).toBeInTheDocument();
    });

    test.each([
      [403, "Your role on this ADR does not allow this."],
      [404, "This ADR or waiver no longer exists."],
      [429, "Too many requests"],
    ])("a %i is told in words", async (status, words) => {
      stubFetch((r) => (r.method === "PUT" ? problem(status) : null));
      const { submit } = setupExtend();
      await submit();
      expect(await screen.findByRole("alert")).toHaveTextContent(words);
    });

    test("a 400 about the day the mirror missed stands beside it and names the range that applies", async () => {
      stubFetch((r) => (r.method === "PUT" ? jsonResponse(400, { type: "about:blank", title: "x", status: 400, detail: "until must be after the waiver's current last day (2099-06-30)" }) : null));
      const { submit } = setupExtend("2099-12-31");
      await submit();
      expect(await screen.findByText("The server refused this day: choose a day from 2099-07-01 up to 2099-12-31 (UTC).")).toBeInTheDocument();
      expect(screen.queryByText("The server refused this: check the asset, the reason and the days.")).not.toBeInTheDocument();
    });

    test("a 400 about the note stands beside the note", async () => {
      stubFetch((r) => (r.method === "PUT" ? jsonResponse(400, { type: "about:blank", title: "x", status: 400, detail: "note must be at most 2000 characters" }) : null));
      const { submit } = setupExtend();
      await submit();
      expect(await screen.findByText(/The note is optional text of at most 2,000 characters/)).toBeInTheDocument();
    });
  });
});
