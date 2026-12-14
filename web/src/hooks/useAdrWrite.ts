import { useMutation, useQueryClient, type UseMutationResult } from "@tanstack/react-query";
import { invalidateConformanceSummary } from "../utils/conformance";
import { refreshQueriesAfterMutation } from "../utils/queryRefresh";
import { showSuccessToast } from "../utils/toast";

export type AdrWriteOptions<TData, TVariables> = {
  mutationFn: (variables: TVariables) => Promise<TData>;
  /** The success toast: fixed vocabulary only (never user-entered values), or a pick made from the result and the variables. */
  successMessage: string | ((data: TData, variables: TVariables) => string);
  /** Runs first on success, before the refresh: settle local state (close the confirmation, clear the draft, `markSaved()`). */
  beforeRefresh?: (data: TData, variables: TVariables) => void;
  /** The ADR whose conformance summary the write may have changed: marked stale after the refresh, before the toast. */
  conformanceOf?: (data: TData, variables: TVariables) => number;
  /** Runs last on success, after the toast: leave the editor, tell the thread to jump to its last page. */
  afterToast?: (data: TData, variables: TVariables) => void;
  /** Runs on any failure (the failure itself renders through `AdrWriteError` from the returned mutation's `error`): e.g. close the confirmation. */
  onError?: (error: Error, variables: TVariables) => void;
  /** Whether a failure showed the page to be stale, so the `["adrs"]` prefix is refreshed (awaited before the mutation settles as failed). */
  refreshOnError?: (error: Error, variables: TVariables) => boolean;
};

/**
 * The one ADR write: mutate, then on success `beforeRefresh`, refresh the whole `["adrs"]` prefix (the record, its history, the lists, the
 * counts, My work; cancelling in-flight reads first, `refreshQueriesAfterMutation`), mark the conformance summary stale, show the success
 * toast, `afterToast`. A failure refreshes nothing and toasts nothing (a failed write is an inline `AdrWriteError`, a typed 409 the orange
 * reload notice); the mutation is returned as is, so a site reads `isPending`/`isError`/`error`/`variables`/`reset` from it. Everything a
 * site does differently - the toast words, what closes, the ADR whose Toadie answer goes stale - is a parameter.
 */
export function useAdrWrite<TData = unknown, TVariables = void>({
  mutationFn,
  successMessage,
  beforeRefresh,
  conformanceOf,
  afterToast,
  onError,
  refreshOnError,
}: AdrWriteOptions<TData, TVariables>): UseMutationResult<TData, Error, TVariables> {
  const queryClient = useQueryClient();
  return useMutation<TData, Error, TVariables>({
    mutationFn,
    onSuccess: async (data, variables) => {
      beforeRefresh?.(data, variables);
      await refreshQueriesAfterMutation(queryClient, ["adrs"]);
      if (conformanceOf) void invalidateConformanceSummary(queryClient, conformanceOf(data, variables));
      showSuccessToast(typeof successMessage === "function" ? successMessage(data, variables) : successMessage);
      afterToast?.(data, variables);
    },
    onError: async (error, variables) => {
      onError?.(error, variables);
      if (refreshOnError?.(error, variables)) await refreshQueriesAfterMutation(queryClient, ["adrs"]);
    },
  });
}
