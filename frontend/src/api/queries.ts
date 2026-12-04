import { keepPreviousData, useInfiniteQuery, useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { api, type Schemas, unwrap } from "./client";

export type SettlementStatus = Schemas["Settlement"]["status"];

/** Query keys in one place so mutations invalidate exactly what they change. */
export const keys = {
  accounts: ["accounts"] as const,
  account: (id: string) => ["accounts", id] as const,
  entries: (id: string) => ["accounts", id, "entries"] as const,
  transaction: (id: string) => ["transactions", id] as const,
  settlements: (statuses: SettlementStatus[]) => ["settlements", { statuses }] as const,
  settlement: (id: string) => ["settlements", id] as const,
  settlementEvents: (id: string) => ["settlements", id, "events"] as const,
};

const PAGE = 50;

// --- accounts & ledger ------------------------------------------------------------------

export function useAccounts() {
  return useInfiniteQuery({
    queryKey: keys.accounts,
    initialPageParam: undefined as string | undefined,
    queryFn: async ({ pageParam }) =>
      unwrap(await api.GET("/api/v1/accounts", { params: { query: { limit: PAGE, cursor: pageParam } } })),
    getNextPageParam: (last) => last.nextCursor ?? undefined,
  });
}

/** Every account (up to 200) for pickers; the transfer simulator doesn't need more. */
export function useAccountOptions() {
  return useQuery({
    queryKey: [...keys.accounts, "options"],
    queryFn: async () => unwrap(await api.GET("/api/v1/accounts", { params: { query: { limit: 200 } } })).items,
  });
}

export function useAccount(id: string) {
  return useQuery({
    queryKey: keys.account(id),
    queryFn: async () => unwrap(await api.GET("/api/v1/accounts/{id}", { params: { path: { id } } })),
  });
}

export function useAccountEntries(id: string) {
  return useInfiniteQuery({
    queryKey: keys.entries(id),
    initialPageParam: undefined as string | undefined,
    queryFn: async ({ pageParam }) =>
      unwrap(
        await api.GET("/api/v1/accounts/{id}/entries", {
          params: { path: { id }, query: { limit: PAGE, cursor: pageParam } },
        }),
      ),
    getNextPageParam: (last) => last.nextCursor ?? undefined,
  });
}

export function useTransaction(id: string) {
  return useQuery({
    queryKey: keys.transaction(id),
    queryFn: async () => unwrap(await api.GET("/api/v1/transactions/{id}", { params: { path: { id } } })),
  });
}

export function useCreateAccount() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async (body: Schemas["CreateAccountRequest"]) => unwrap(await api.POST("/api/v1/accounts", { body })),
    onSuccess: () => qc.invalidateQueries({ queryKey: keys.accounts }),
  });
}

export interface TransferOutcome {
  status: number;
  replayed: boolean;
  transaction: Schemas["TransactionResponse"];
}

/**
 * Posts a transfer with an explicit Idempotency-Key. Returns the HTTP status and whether the
 * server replayed a stored response, so the simulator can show idempotency at work.
 */
export async function postTransfer(key: string, body: Schemas["TransferRequest"]): Promise<TransferOutcome> {
  const result = await api.POST("/api/v1/transfers", { params: { header: { "Idempotency-Key": key } }, body });
  const transaction = unwrap(result);
  return {
    status: result.response.status,
    replayed: result.response.headers.get("Idempotent-Replayed") === "true",
    transaction,
  };
}

export function useReverse(transactionId: string) {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ key, body }: { key: string; body: Schemas["ReversalRequest"] }) =>
      unwrap(
        await api.POST("/api/v1/transactions/{id}/reversals", {
          params: { path: { id: transactionId }, header: { "Idempotency-Key": key } },
          body,
        }),
      ),
    onSuccess: () => {
      qc.invalidateQueries({ queryKey: keys.transaction(transactionId) });
      qc.invalidateQueries({ queryKey: keys.accounts });
    },
  });
}

// --- reconciliation ---------------------------------------------------------------------

export function useSettlements(statuses: SettlementStatus[]) {
  return useInfiniteQuery({
    queryKey: keys.settlements(statuses),
    initialPageParam: undefined as string | undefined,
    queryFn: async ({ pageParam }) =>
      unwrap(
        await api.GET("/api/v1/settlements", {
          params: { query: { status: statuses, limit: PAGE, cursor: pageParam } },
        }),
      ),
    getNextPageParam: (last) => last.nextCursor ?? undefined,
    placeholderData: keepPreviousData,
  });
}

export function useSettlement(id: string) {
  return useQuery({
    queryKey: keys.settlement(id),
    queryFn: async () => unwrap(await api.GET("/api/v1/settlements/{id}", { params: { path: { id } } })),
  });
}

export function useSettlementEvents(id: string) {
  return useQuery({
    queryKey: keys.settlementEvents(id),
    queryFn: async () => unwrap(await api.GET("/api/v1/settlements/{id}/events", { params: { path: { id } } })),
  });
}

export function useImportCsv() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async ({ source, file }: { source: string; file: File }) => {
      const form = new FormData();
      form.append("file", file);
      return unwrap(
        await api.POST("/api/v1/settlements/imports", {
          params: { query: { source } },
          // The generated type models the binary part as a string; send the real FormData.
          body: { file: "" },
          bodySerializer: () => form,
        }),
      );
    },
    onSuccess: () => qc.invalidateQueries({ queryKey: ["settlements"] }),
  });
}

export function useRunMatching() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: async () => unwrap(await api.POST("/api/v1/reconciliation/runs")),
    onSuccess: () => qc.invalidateQueries({ queryKey: ["settlements"] }),
  });
}

/** On success AND on failure (e.g. 409 stale version), refetch so the reviewer sees current state. */
function useRefreshSettlement() {
  const qc = useQueryClient();
  return (id: string) => {
    qc.invalidateQueries({ queryKey: ["settlements"] });
    qc.invalidateQueries({ queryKey: keys.settlement(id) });
  };
}

export function useManualMatch() {
  const refresh = useRefreshSettlement();
  return useMutation({
    mutationFn: async ({ id, body }: { id: string; body: Schemas["ManualMatchRequest"] }) =>
      unwrap(await api.POST("/api/v1/settlements/{id}/match", { params: { path: { id } }, body })),
    onSettled: (_data, _error, { id }) => refresh(id),
  });
}

export function useWriteOff() {
  const refresh = useRefreshSettlement();
  return useMutation({
    mutationFn: async ({ id, body }: { id: string; body: Schemas["WriteOffRequest"] }) =>
      unwrap(await api.POST("/api/v1/settlements/{id}/write-off", { params: { path: { id } }, body })),
    onSettled: (_data, _error, { id }) => refresh(id),
  });
}
