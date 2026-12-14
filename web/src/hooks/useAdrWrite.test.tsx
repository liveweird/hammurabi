import { afterEach, describe, expect, test, vi } from "vitest";
import type { ReactNode } from "react";
import { act, renderHook, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { useAdrWrite } from "./useAdrWrite";
import { ApiError } from "../api/http";
import { adrConflict } from "../utils/adrErrors";
import { showSuccessToast } from "../utils/toast";

vi.mock("../utils/toast", () => ({ showSuccessToast: vi.fn() }));

function setup() {
  const queryClient = new QueryClient({ defaultOptions: { mutations: { retry: false } } });
  const cancel = vi.spyOn(queryClient, "cancelQueries");
  const invalidate = vi.spyOn(queryClient, "invalidateQueries");
  const wrapper = ({ children }: { children: ReactNode }) => <QueryClientProvider client={queryClient}>{children}</QueryClientProvider>;
  return { wrapper, cancel, invalidate };
}

/** A promise the test settles by hand, to hold a refresh open and look at what has (not) happened meanwhile. */
function deferred() {
  let resolve: () => void = () => undefined;
  const promise = new Promise<void>((done) => {
    resolve = done;
  });
  return { promise, resolve };
}

const adrsPrefix = { queryKey: ["adrs"] };
const revisionConflict = new ApiError(409, { type: "urn:hammurabi:problem:revision-conflict", status: 409 });

describe("useAdrWrite", () => {
  afterEach(() => {
    // Reset, not just clear: an implementation one test gave the shared toast mock must not leak into the next.
    vi.resetAllMocks();
  });

  test("a success settles local state, refreshes the adrs prefix, marks the conformance summary stale, toasts, then runs afterToast - in that order", async () => {
    const { wrapper, cancel, invalidate } = setup();
    const order: string[] = [];
    cancel.mockImplementation(async () => void order.push("cancel"));
    invalidate.mockImplementation(async (filters) => void order.push(filters?.predicate ? "summary" : "invalidate"));
    vi.mocked(showSuccessToast).mockImplementation(() => void order.push("toast"));
    const { result } = renderHook(
      () =>
        useAdrWrite({
          mutationFn: async (id: number) => ({ id }),
          successMessage: "Saved",
          beforeRefresh: () => order.push("before"),
          conformanceOf: (_data, id) => id,
          afterToast: () => order.push("after"),
        }),
      { wrapper },
    );

    act(() => result.current.mutate(7));

    await waitFor(() => expect(result.current.isSuccess).toBe(true));
    expect(order).toEqual(["before", "cancel", "invalidate", "summary", "toast", "after"]);
    expect(cancel).toHaveBeenCalledWith(adrsPrefix);
    expect(invalidate).toHaveBeenCalledWith(adrsPrefix);
    expect(showSuccessToast).toHaveBeenCalledWith("Saved");
  });

  test("the toast, afterToast and the success state wait for the refresh to finish", async () => {
    const { wrapper, invalidate } = setup();
    const refresh = deferred();
    invalidate.mockReturnValue(refresh.promise);
    const afterToast = vi.fn();
    const { result } = renderHook(() => useAdrWrite({ mutationFn: async () => "ok", successMessage: "Saved", afterToast }), { wrapper });

    act(() => result.current.mutate());
    await waitFor(() => expect(invalidate).toHaveBeenCalledWith(adrsPrefix));
    expect(showSuccessToast).not.toHaveBeenCalled();
    expect(afterToast).not.toHaveBeenCalled();
    expect(result.current.isSuccess).toBe(false);

    await act(async () => refresh.resolve());
    await waitFor(() => expect(result.current.isSuccess).toBe(true));
    expect(showSuccessToast).toHaveBeenCalledWith("Saved");
    expect(afterToast).toHaveBeenCalledTimes(1);
  });

  test("conformanceOf marks stale exactly the summary of that ADR, never another's, the records or the ADR prefix", async () => {
    const { wrapper, invalidate } = setup();
    const { result } = renderHook(() => useAdrWrite({ mutationFn: async (id: number) => id, successMessage: "Saved", conformanceOf: (_data, id) => id }), { wrapper });

    act(() => result.current.mutate(7));
    await waitFor(() => expect(result.current.isSuccess).toBe(true));

    const summary = invalidate.mock.calls.map(([filters]) => filters).find((filters) => filters?.predicate);
    const matches = (queryKey: unknown[]) => summary?.predicate?.({ queryKey } as never);
    expect(matches(["conformance", 7])).toBe(true);
    expect(matches(["conformance", 8])).toBe(false);
    expect(matches(["conformance", 7, "records", 1, "ALL", ""])).toBe(false);
    expect(matches(["adrs", 7])).toBe(false);
  });

  test("the success message may be picked from the result and the variables, and the extras are optional", async () => {
    const { wrapper, invalidate } = setup();
    const { result } = renderHook(
      () =>
        useAdrWrite({
          mutationFn: async (target: number | null) => target,
          successMessage: (_data, target) => (target === null ? "Unlinked" : "Linked"),
        }),
      { wrapper },
    );

    act(() => result.current.mutate(null));
    await waitFor(() => expect(result.current.isSuccess).toBe(true));

    expect(showSuccessToast).toHaveBeenCalledWith("Unlinked");
    // No conformanceOf: only the adrs prefix is refreshed, no predicate-keyed summary invalidation.
    expect(invalidate).toHaveBeenCalledTimes(1);
  });

  test("a typed 409 refreshes nothing, toasts nothing and stays on the mutation for AdrWriteError to read as the conflict", async () => {
    const { wrapper, cancel, invalidate } = setup();
    const beforeRefresh = vi.fn();
    const afterToast = vi.fn();
    const onError = vi.fn();
    const { result } = renderHook(
      () => useAdrWrite({ mutationFn: () => Promise.reject(revisionConflict), successMessage: "Saved", beforeRefresh, afterToast, onError }),
      { wrapper },
    );

    act(() => result.current.mutate());

    await waitFor(() => expect(result.current.isError).toBe(true));
    expect(adrConflict(result.current.error, "save")).toBe("revision");
    expect(onError).toHaveBeenCalledWith(revisionConflict, undefined);
    expect(beforeRefresh).not.toHaveBeenCalled();
    expect(afterToast).not.toHaveBeenCalled();
    expect(showSuccessToast).not.toHaveBeenCalled();
    expect(cancel).not.toHaveBeenCalled();
    expect(invalidate).not.toHaveBeenCalled();
  });

  test("a transient failure is the same: no refresh, no toast, the error is kept for the red alert", async () => {
    const { wrapper, invalidate } = setup();
    const boom = new TypeError("Failed to fetch");
    const { result } = renderHook(() => useAdrWrite({ mutationFn: () => Promise.reject(boom), successMessage: "Saved" }), { wrapper });

    act(() => result.current.mutate());

    await waitFor(() => expect(result.current.isError).toBe(true));
    expect(result.current.error).toBe(boom);
    expect(adrConflict(result.current.error, "save")).toBeNull();
    expect(showSuccessToast).not.toHaveBeenCalled();
    expect(invalidate).not.toHaveBeenCalled();
  });

  test("refreshOnError refreshes the adrs prefix before the mutation settles as failed - only when it says the page is stale", async () => {
    const { wrapper, invalidate } = setup();
    const refresh = deferred();
    const { result } = renderHook(
      () => useAdrWrite({ mutationFn: (stale: boolean) => Promise.reject(stale ? revisionConflict : new Error("other")), successMessage: "Saved", refreshOnError: (error) => adrConflict(error, "save") === "revision" }),
      { wrapper },
    );

    act(() => result.current.mutate(false));
    await waitFor(() => expect(result.current.isError).toBe(true));
    expect(invalidate).not.toHaveBeenCalled();

    act(() => result.current.reset());
    invalidate.mockReturnValue(refresh.promise);
    act(() => result.current.mutate(true));
    await waitFor(() => expect(invalidate).toHaveBeenCalledWith(adrsPrefix));
    // The failure is not shown until the page it shows to be stale has been re-read.
    expect(result.current.isError).toBe(false);
    expect(result.current.isPending).toBe(true);

    await act(async () => refresh.resolve());
    await waitFor(() => expect(result.current.isError).toBe(true));
    expect(result.current.error).toBe(revisionConflict);
  });

  test("pending is true while the write runs, with its variables, and a reset clears a failure", async () => {
    const { wrapper } = setup();
    const settlers: { resolve: (value: string) => void; reject: (reason: Error) => void }[] = [];
    const { result } = renderHook(
      () =>
        useAdrWrite({
          mutationFn: (_to: string) => new Promise<string>((resolve, reject) => settlers.push({ resolve, reject })),
          successMessage: "Moved",
        }),
      { wrapper },
    );

    act(() => result.current.mutate("IN_REVIEW"));
    await waitFor(() => expect(result.current.isPending).toBe(true));
    expect(result.current.variables).toBe("IN_REVIEW");
    act(() => settlers[0].reject(new Error("no")));
    await waitFor(() => expect(result.current.isError).toBe(true));
    expect(result.current.isPending).toBe(false);

    act(() => result.current.reset());
    await waitFor(() => expect(result.current.isError).toBe(false));

    act(() => result.current.mutate("ACTIVE"));
    await waitFor(() => expect(result.current.isPending).toBe(true));
    act(() => settlers[1].resolve("done"));
    await waitFor(() => expect(result.current.isSuccess).toBe(true));
    expect(showSuccessToast).toHaveBeenCalledWith("Moved");
  });
});
