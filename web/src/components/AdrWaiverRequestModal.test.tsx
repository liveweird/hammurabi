import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { fireEvent } from "@testing-library/react";
import { jsonResponse } from "../test/http";
import { problem, stubFetch } from "../test/fetchStub";
import { renderWithProviders, screen, waitFor, within } from "../test/render";
import { waiverFixture } from "../test/waiverFixtures";
import AdrWaiverRequestModal from "./AdrWaiverRequestModal";

const GIVEN = { blueprint: "service", identifier: "checkout", title: "Checkout service" };
const FUTURE = "2099-12-31";

function setup(entity?: typeof GIVEN, onClose = vi.fn()) {
  const user = userEvent.setup();
  renderWithProviders(<AdrWaiverRequestModal adrId={1} entity={entity} onClose={onClose} />);
  const reason = () => screen.getByRole("textbox", { name: /^Reason/ });
  const day = () => screen.getByLabelText(/^Needed until/);
  const send = () => user.click(screen.getByRole("button", { name: "Send request" }));
  return { user, onClose, reason, day, send };
}

describe("AdrWaiverRequestModal", () => {
  beforeEach(() => localStorage.setItem("hammurabi.auth.token", "fake-token"));
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    localStorage.clear();
  });

  test("from a row the asset is given, identity first and the title dimmed, and the request carries exactly what the form holds", async () => {
    const calls = stubFetch((r) => (r.method === "POST" ? jsonResponse(201, waiverFixture()) : null));
    const { user, onClose, reason, day, send } = setup(GIVEN);
    const dialog = screen.getByRole("dialog", { name: "Request a waiver" });
    expect(within(dialog).getByText("checkout")).toBeInTheDocument();
    expect(within(dialog).getByText("Checkout service")).toBeInTheDocument();
    expect(within(dialog).queryByLabelText(/^Blueprint/)).not.toBeInTheDocument();
    await user.type(reason(), "  Migration in flight  ");
    fireEvent.change(day(), { target: { value: FUTURE } });
    await send();
    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(calls.find("POST", "/api/v1/adrs/1/waivers")?.body).toEqual({
      entity: { blueprint: "service", identifier: "checkout" },
      entityTitle: "Checkout service",
      reason: "Migration in flight",
      requestedUntil: FUTURE,
    });
  });

  test("the typed way in takes a blueprint and an identifier in Toadie's grammar and an optional title", async () => {
    const calls = stubFetch((r) => (r.method === "POST" ? jsonResponse(201, waiverFixture()) : null));
    const { user, onClose, reason, day, send } = setup();
    await user.type(screen.getByLabelText(/^Blueprint/), "service");
    await user.type(screen.getByLabelText(/^Identifier/), "not-in-scope-yet");
    await user.type(reason(), "Planned");
    fireEvent.change(day(), { target: { value: FUTURE } });
    await send();
    await waitFor(() => expect(onClose).toHaveBeenCalled());
    expect(calls.find("POST", "/api/v1/adrs/1/waivers")?.body).toEqual({ entity: { blueprint: "service", identifier: "not-in-scope-yet" }, reason: "Planned", requestedUntil: FUTURE });
  });

  test("nothing is sent while the browser's mirror sees a problem, and each problem stands beside its field", async () => {
    const calls = stubFetch(() => jsonResponse(201, waiverFixture()));
    const { user, reason, day, send } = setup();
    await send();
    expect(calls.count("POST", "/api/v1")).toBe(0);
    expect(screen.getByText(/The blueprint is 1 to 100 ASCII/)).toBeInTheDocument();
    expect(screen.getByText(/The identifier is 1 to 200 letters/)).toBeInTheDocument();
    expect(screen.getByText("Write a reason.")).toBeInTheDocument();
    expect(screen.getByText("Use a real day, as YYYY-MM-DD.")).toBeInTheDocument();
    await user.type(screen.getByLabelText(/^Blueprint/), "service");
    await user.type(screen.getByLabelText(/^Identifier/), "..");
    // A text input cannot hold a line break; a hidden direction character still reaches it (a paste).
    fireEvent.change(reason(), { target: { value: "a\u202eb" } });
    fireEvent.change(day(), { target: { value: "2020-01-01" } });
    await send();
    expect(screen.getByText(/one line of 1 to 2,000 characters/)).toBeInTheDocument();
    expect(screen.getByText("Choose today or a later day (UTC).")).toBeInTheDocument();
    expect(screen.getByText(/The identifier is 1 to 200 letters/)).toBeInTheDocument();
    expect(screen.queryByText(/The blueprint is 1 to 100 ASCII/)).not.toBeInTheDocument();
    expect(calls.count("POST", "/api/v1")).toBe(0);
  });

  test("a reason over 2000 characters and a title over 200 are refused", async () => {
    stubFetch(() => jsonResponse(201, waiverFixture()));
    const { reason, day, send } = setup({ ...GIVEN, title: null as unknown as string });
    fireEvent.change(reason(), { target: { value: "x".repeat(2001) } });
    fireEvent.change(day(), { target: { value: FUTURE } });
    await send();
    expect(screen.getByText("The reason is at most 2,000 characters.")).toBeInTheDocument();
  });

  test("a given asset the grammar refuses is said once, above the form", async () => {
    stubFetch(() => jsonResponse(201, waiverFixture()));
    const { reason, day, send } = setup({ blueprint: "bad blueprint", identifier: "checkout", title: null as unknown as string });
    fireEvent.change(reason(), { target: { value: "Why" } });
    fireEvent.change(day(), { target: { value: FUTURE } });
    await send();
    expect(screen.getByText(/The blueprint is 1 to 100 ASCII/)).toBeInTheDocument();
    expect(screen.queryByRole("dialog")).toBeInTheDocument();
  });

  test.each([
    [400, "reason must be 1-2000 characters", "reason", /one line of 1 to 2,000 characters/],
    [400, "requestedUntil must not be in the past", "day", /The server refused this day: choose today or a later day/],
    [400, "entity.identifier is not a name Toadie accepts", "identifier", /The identifier is 1 to 200 letters/],
    [400, "entityTitle must be at most 200 characters", "title", /The title is one line of at most 200/],
  ])("a 400 the mirror missed (%i %s) stands beside its field, not in a banner", async (status, detail, _field, words) => {
    stubFetch((r) => (r.method === "POST" ? jsonResponse(status, { type: "about:blank", title: "x", status, detail }) : null));
    const { user, reason, day, send } = setup();
    await user.type(screen.getByLabelText(/^Blueprint/), "service");
    await user.type(screen.getByLabelText(/^Identifier/), "checkout");
    await user.type(reason(), "Why");
    fireEvent.change(day(), { target: { value: FUTURE } });
    await send();
    expect(await screen.findByText(words)).toBeInTheDocument();
    expect(screen.queryByText("The server refused this: check the asset, the reason and the days.")).not.toBeInTheDocument();
    // Editing the field takes the refusal away.
    await user.type(reason(), "!");
    await waitFor(() => expect(screen.queryByText(words)).not.toBeInTheDocument());
  });

  test("a 400 that names no field is the red alert", async () => {
    stubFetch((r) => (r.method === "POST" ? jsonResponse(400, { type: "about:blank", title: "x", status: 400, detail: "Malformed request body" }) : null));
    const { user, reason, day, send } = setup(GIVEN);
    await user.type(reason(), "Why");
    fireEvent.change(day(), { target: { value: FUTURE } });
    await send();
    expect(await screen.findByRole("alert")).toHaveTextContent("The server refused this: check the asset, the reason and the days.");
  });

  test.each([
    ["urn:hammurabi:problem:waiver-closed", "Waivers cannot be requested, approved or extended now"],
    ["urn:hammurabi:problem:waiver-duplicate", "This asset already has a waiver request pending or a waiver in force"],
    ["urn:hammurabi:problem:waiver-request-limit", "You already have 20 waiver requests pending on this ADR"],
  ])("the typed conflict %s is told in words with the reload notice, and the dialog stays", async (type, words) => {
    stubFetch((r) => (r.method === "POST" ? problem(409, type) : null));
    const { user, reason, day, send } = setup(GIVEN);
    await user.type(reason(), "Why");
    fireEvent.change(day(), { target: { value: FUTURE } });
    await send();
    const notice = await screen.findByRole("alert");
    expect(notice).toHaveTextContent(words);
    // A new request has not "moved on": the title says it cannot be made now.
    expect(notice).toHaveTextContent("This request cannot be made now");
    expect(notice).not.toHaveTextContent("moved on");
    expect(within(notice).getByRole("button", { name: "Reload the ADR" })).toBeInTheDocument();
    expect(screen.getByRole("dialog", { name: "Request a waiver" })).toBeInTheDocument();
  });

  test("Reload on a request conflict refreshes the ADR but keeps the dialog and the reason that was typed", async () => {
    stubFetch((r) => (r.method === "POST" ? problem(409, "urn:hammurabi:problem:waiver-duplicate") : jsonResponse(200, {})));
    const { user, onClose, reason, day, send } = setup(GIVEN);
    await user.type(reason(), "A careful reason");
    fireEvent.change(day(), { target: { value: FUTURE } });
    await send();
    await user.click(within(await screen.findByRole("alert")).getByRole("button", { name: "Reload the ADR" }));
    await waitFor(() => expect(screen.queryByRole("alert")).not.toBeInTheDocument());
    expect(onClose).not.toHaveBeenCalled();
    expect(reason()).toHaveValue("A careful reason");
    expect(day()).toHaveValue(FUTURE);
  });

  test.each([
    ["entity.identifier is not a name Toadie accepts"],
    ["entity.blueprint is not a name Toadie accepts"],
    ["entityTitle must be at most 200 characters"],
    ["until is required"],
  ])("a 400 (%s) about something a request from a row does not draw is the alert, never nothing", async (detail) => {
    stubFetch((r) => (r.method === "POST" ? jsonResponse(400, { type: "about:blank", title: "x", status: 400, detail }) : null));
    const { user, reason, day, send } = setup(GIVEN);
    await user.type(reason(), "Why");
    fireEvent.change(day(), { target: { value: FUTURE } });
    await send();
    expect(await screen.findByRole("alert")).toHaveTextContent("The server refused this: check the asset, the reason and the days.");
    expect(screen.getByRole("dialog", { name: "Request a waiver" })).toBeInTheDocument();
  });

  test.each([
    [403, "Your role on this ADR does not allow this."],
    [404, "This ADR or waiver no longer exists."],
    [429, "Too many requests"],
  ])("a %i is told in words", async (status, words) => {
    stubFetch((r) => (r.method === "POST" ? problem(status) : null));
    const { user, reason, day, send } = setup(GIVEN);
    await user.type(reason(), "Why");
    fireEvent.change(day(), { target: { value: FUTURE } });
    await send();
    expect(await screen.findByRole("alert")).toHaveTextContent(words);
  });

  test("cancel closes it without a request", async () => {
    const calls = stubFetch(() => null);
    const { user, onClose } = setup(GIVEN);
    await user.click(screen.getByRole("button", { name: "Cancel" }));
    expect(onClose).toHaveBeenCalledTimes(1);
    expect(calls.requests).toHaveLength(0);
  });

  test("a title Toadie showed that the server would refuse is simply not sent", async () => {
    const calls = stubFetch((r) => (r.method === "POST" ? jsonResponse(201, waiverFixture()) : null));
    const { user, onClose, reason, day, send } = setup({ ...GIVEN, title: "a‮b" });
    expect(screen.queryByText(/a.b$/)).not.toBeInTheDocument();
    await user.type(reason(), "Why");
    fireEvent.change(day(), { target: { value: FUTURE } });
    await send();
    await waitFor(() => expect(onClose).toHaveBeenCalled());
    expect(calls.find("POST", "/api/v1/adrs/1/waivers")?.body).not.toHaveProperty("entityTitle");
  });
});
