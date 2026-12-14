import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { act, renderWithProviders, screen } from "../test/render";
import { usePinnedBrowserTimeZone } from "../test/timeZone";
import { formatTime } from "../utils/formatDate";
import SessionEndNotice from "./SessionEndNotice";

// The real formatter, spied on: the notice must run it only for the alert it renders.
vi.mock("../utils/formatDate", async (importOriginal) => {
  const actual = await importOriginal<typeof import("../utils/formatDate")>();
  return { ...actual, formatTime: vi.fn(actual.formatTime) };
});

const END_KEY = "hammurabi.auth.sessionExpiresAt";
const MINUTE = 60_000;
// 10:30 UTC is 11:30 in Warsaw in January.
const END = Date.UTC(2030, 0, 15, 10, 30, 0);

const storeEnd = (end: number) => {
  localStorage.setItem(END_KEY, String(end));
  act(() => {
    window.dispatchEvent(new StorageEvent("storage", { key: END_KEY }));
  });
};

describe("SessionEndNotice", () => {
  usePinnedBrowserTimeZone("Europe/Warsaw");
  beforeEach(() => {
    vi.useFakeTimers({ toFake: ["Date"] });
    vi.setSystemTime(END - 4 * MINUTE);
  });
  afterEach(() => {
    vi.useRealTimers();
  });

  test("renders nothing for a session without an end", () => {
    renderWithProviders(<SessionEndNotice />);
    expect(screen.queryByRole("status")).not.toBeInTheDocument();
    expect(screen.queryByRole("group")).not.toBeInTheDocument();
  });

  test.each(["8640000000000001", "9007199254740991"])("a stored end above Date's range (%s) renders nothing and does not throw", (raw) => {
    localStorage.setItem(END_KEY, raw);
    renderWithProviders(<SessionEndNotice />);
    expect(screen.queryByRole("status")).not.toBeInTheDocument();
    expect(screen.queryByRole("group")).not.toBeInTheDocument();
  });

  test("inside the window it shows the absolute end time in the browser's zone, as a group and not an alert", () => {
    localStorage.setItem(END_KEY, String(END));
    renderWithProviders(<SessionEndNotice />);
    const group = screen.getByRole("group");
    expect(group).toHaveTextContent("Your session ends at 11:30");
    expect(group).toHaveTextContent("cannot be extended");
    expect(group).toHaveTextContent("text that is not saved by then is lost");
    expect(group).toHaveAttribute("data-print", "hide");
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("the time is formatted only when the alert renders", () => {
    vi.mocked(formatTime).mockClear();
    vi.setSystemTime(END - 3 * 60 * MINUTE);
    localStorage.setItem(END_KEY, String(END));
    renderWithProviders(<SessionEndNotice />);
    expect(screen.getByRole("status")).toBeEmptyDOMElement();
    expect(formatTime).not.toHaveBeenCalled();
    act(() => {
      vi.setSystemTime(END - 4 * MINUTE);
      document.dispatchEvent(new Event("visibilitychange"));
    });
    expect(screen.getByRole("group")).toHaveTextContent("Your session ends at 11:30");
    expect(formatTime).toHaveBeenCalled();
  });

  test("the live region exists before its text does", () => {
    vi.setSystemTime(END - 30 * MINUTE);
    localStorage.setItem(END_KEY, String(END));
    renderWithProviders(<SessionEndNotice />);
    const region = screen.getByRole("status");
    expect(region).toBeEmptyDOMElement();
    act(() => {
      vi.setSystemTime(END - 4 * MINUTE);
      document.dispatchEvent(new Event("visibilitychange"));
    });
    expect(screen.getByRole("status")).toBe(region);
    expect(region).toHaveTextContent("Your session ends at 11:30");
  });

  test("closing hides it but keeps the region; a new end shows it again", async () => {
    localStorage.setItem(END_KEY, String(END));
    renderWithProviders(<SessionEndNotice />);
    await userEvent.setup({ advanceTimers: () => undefined }).click(screen.getByRole("button", { name: "Close" }));
    expect(screen.queryByRole("group")).not.toBeInTheDocument();
    expect(screen.getByRole("status")).toBeInTheDocument();
    // The same end again (a refresh repeats it): still dismissed.
    storeEnd(END);
    expect(screen.queryByRole("group")).not.toBeInTheDocument();
    // A different end is a different warning.
    storeEnd(END + MINUTE);
    expect(screen.getByRole("group")).toHaveTextContent("Your session ends at 11:31");
  });

  test("past the end it says the session ended and to sign in again; a closed warning does not hide it", async () => {
    localStorage.setItem(END_KEY, String(END));
    renderWithProviders(<SessionEndNotice />);
    await userEvent.setup().click(screen.getByRole("button", { name: "Close" }));
    expect(screen.queryByRole("group")).not.toBeInTheDocument();
    act(() => {
      vi.setSystemTime(END + MINUTE);
      document.dispatchEvent(new Event("visibilitychange"));
    });
    const group = screen.getByRole("group");
    expect(group).toHaveTextContent("Your session ended at 11:30");
    expect(group).toHaveTextContent("Sign in again to continue.");
    expect(group).not.toHaveTextContent("Save your work now");
  });

  test("when the end is removed mid-session (a sign-out, a password session) the region goes with it", () => {
    localStorage.setItem(END_KEY, String(END));
    renderWithProviders(<SessionEndNotice />);
    expect(screen.getByRole("group")).toBeInTheDocument();
    act(() => {
      localStorage.removeItem(END_KEY);
      window.dispatchEvent(new StorageEvent("storage", { key: END_KEY }));
    });
    expect(screen.queryByRole("status")).not.toBeInTheDocument();
    expect(screen.queryByRole("group")).not.toBeInTheDocument();
  });
});
