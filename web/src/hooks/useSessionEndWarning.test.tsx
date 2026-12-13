import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { act, renderHook } from "@testing-library/react";
import { notifyAuthChange } from "../auth";
import { SESSION_WARNING_LEAD_MS, useSessionEndWarning } from "./useSessionEndWarning";

const END_KEY = "hammurabi.auth.sessionExpiresAt";
const MINUTE = 60_000;
const NOW = Date.UTC(2030, 0, 15, 8, 0, 0);

const setEnd = (end: number | null) => {
  if (end === null) localStorage.removeItem(END_KEY);
  else localStorage.setItem(END_KEY, String(end));
};
const advance = (ms: number) => act(() => { vi.advanceTimersByTime(ms); });

describe("useSessionEndWarning", () => {
  beforeEach(() => {
    vi.useFakeTimers({ toFake: ["setTimeout", "clearTimeout", "Date"] });
    vi.setSystemTime(NOW);
  });
  afterEach(() => {
    // Spies first: a spy on the faked `setTimeout` restores to the FAKE one, which `useRealTimers` must then replace (the other
    // order leaves a fake `setTimeout` installed for every later file, `isolate: false`).
    vi.restoreAllMocks();
    vi.useRealTimers();
  });

  test("a password session (no stored end) never fires and arms no timer", () => {
    const { result } = renderHook(() => useSessionEndWarning());
    expect(result.current).toBe("none");
    expect(vi.getTimerCount()).toBe(0);
    advance(30 * 24 * 60 * MINUTE);
    expect(result.current).toBe("none");
  });

  test("is due exactly five minutes before the end, not a millisecond earlier", () => {
    setEnd(NOW + 12 * MINUTE);
    const { result } = renderHook(() => useSessionEndWarning());
    expect(result.current).toBe("none");
    advance(12 * MINUTE - SESSION_WARNING_LEAD_MS - 1);
    expect(result.current).toBe("none");
    advance(1);
    expect(result.current).toBe("warning");
  });

  test("is already due when mounted inside the window", () => {
    setEnd(NOW + 2 * MINUTE);
    const { result } = renderHook(() => useSessionEndWarning());
    expect(result.current).toBe("warning");
  });

  test("re-arms when a refresh moves the end, and in another tab's change", () => {
    setEnd(NOW + 10 * MINUTE);
    const { result } = renderHook(() => useSessionEndWarning());
    advance(2 * MINUTE);
    // The end moves an hour out: the old due time (T+5 min) must not fire.
    act(() => {
      setEnd(NOW + 60 * MINUTE);
      notifyAuthChange();
    });
    expect(result.current).toBe("none");
    advance(10 * MINUTE);
    expect(result.current).toBe("none");
    advance(60 * MINUTE - 12 * MINUTE - SESSION_WARNING_LEAD_MS);
    expect(result.current).toBe("warning");
  });

  test("drops back when the end is removed (signed out, or a password session replaced it)", () => {
    setEnd(NOW + 2 * MINUTE);
    const { result } = renderHook(() => useSessionEndWarning());
    expect(result.current).toBe("warning");
    act(() => {
      setEnd(null);
      notifyAuthChange();
    });
    expect(result.current).toBe("none");
    expect(vi.getTimerCount()).toBe(0);
  });

  test("a 30-day end does not fire at once and never arms a timer longer than a minute", () => {
    const timeout = vi.spyOn(globalThis, "setTimeout");
    setEnd(NOW + 30 * 24 * 60 * MINUTE);
    const { result } = renderHook(() => useSessionEndWarning());
    expect(result.current).toBe("none");
    advance(MINUTE);
    advance(MINUTE);
    expect(result.current).toBe("none");
    expect(timeout).toHaveBeenCalled();
    for (const [, delay] of timeout.mock.calls) expect(delay as number).toBeLessThanOrEqual(MINUTE);
  });

  test("a tab that slept past the due time catches up when it becomes visible again", () => {
    setEnd(NOW + 60 * MINUTE);
    const { result } = renderHook(() => useSessionEndWarning());
    // The clock jumps (a sleeping laptop) while no timer ran.
    act(() => {
      vi.setSystemTime(NOW + 58 * MINUTE);
      document.dispatchEvent(new Event("visibilitychange"));
    });
    expect(result.current).toBe("warning");
  });

  test("past the end it says ended, armed by its own timer, and goes quiet after", () => {
    setEnd(NOW + 7 * MINUTE);
    const { result } = renderHook(() => useSessionEndWarning());
    advance(2 * MINUTE);
    expect(result.current).toBe("warning");
    expect(vi.getTimerCount()).toBe(1);
    advance(5 * MINUTE - 1);
    expect(result.current).toBe("warning");
    advance(1);
    expect(result.current).toBe("ended");
    expect(vi.getTimerCount()).toBe(0);
  });

  test("a tab that slept past the end reads ended when it becomes visible again", () => {
    setEnd(NOW + 60 * MINUTE);
    const { result } = renderHook(() => useSessionEndWarning());
    act(() => {
      vi.setSystemTime(NOW + 90 * MINUTE);
      document.dispatchEvent(new Event("visibilitychange"));
    });
    expect(result.current).toBe("ended");
  });

  test("unmounting clears the timer and the listener", () => {
    const remove = vi.spyOn(document, "removeEventListener");
    setEnd(NOW + 60 * MINUTE);
    const { unmount } = renderHook(() => useSessionEndWarning());
    expect(vi.getTimerCount()).toBe(1);
    unmount();
    expect(vi.getTimerCount()).toBe(0);
    expect(remove).toHaveBeenCalledWith("visibilitychange", expect.any(Function));
  });
});
