import { keepPreviousData, useInfiniteQuery, useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useSyncExternalStore } from "react";
import {
  type Approval,
  type ApprovalStatus,
  type CreatedTenant,
  type DeadLetter,
  type HistoryEntry,
  type Instance,
  type InstancePage,
  type InstanceStatus,
  type Replayed,
  type Tenant,
  type TenantUsage,
  isFinal,
  query,
  tenantKeyStore,
  wfFetch,
} from "./workflow";

/** The tenant key in use; part of every tenant query key, so switching tenants refetches everything. */
export function useTenantKey(): string | null {
  return useSyncExternalStore(tenantKeyStore.subscribe, tenantKeyStore.get);
}

export const wfKeys = {
  tenant: (key: string | null) => ["wf", key, "tenant"] as const,
  instances: (key: string | null, status: InstanceStatus | null) => ["wf", key, "instances", { status }] as const,
  instance: (key: string | null, id: string) => ["wf", key, "instances", id] as const,
  history: (key: string | null, id: string) => ["wf", key, "instances", id, "history"] as const,
  approvals: (key: string | null, status: ApprovalStatus | null) => ["wf", key, "approvals", { status }] as const,
  tenants: ["wf-admin", "tenants"] as const,
  deadLetters: ["wf-admin", "dead-letters"] as const,
};

// --- tenant -----------------------------------------------------------------------------

/** Who the key belongs to; a wrong key fails here first. */
export function useCurrentTenant() {
  const key = useTenantKey();
  return useQuery({
    queryKey: wfKeys.tenant(key),
    queryFn: () => wfFetch<Tenant>("/api/v1/tenant", { as: "tenant" }),
    enabled: key !== null,
    staleTime: 60_000,
  });
}

export function useInstances(status: InstanceStatus | null) {
  const key = useTenantKey();
  return useInfiniteQuery({
    queryKey: wfKeys.instances(key, status),
    enabled: key !== null,
    initialPageParam: undefined as string | undefined,
    queryFn: ({ pageParam }) =>
      wfFetch<InstancePage>(`/api/v1/instances${query({ status, limit: 25, cursor: pageParam })}`, { as: "tenant" }),
    getNextPageParam: (last) => last.nextCursor ?? undefined,
    placeholderData: keepPreviousData,
    refetchInterval: 5_000,
  });
}

/** Refreshes every 2 s until the instance finishes. */
export function useInstance(id: string) {
  const key = useTenantKey();
  return useQuery({
    queryKey: wfKeys.instance(key, id),
    enabled: key !== null,
    queryFn: () => wfFetch<Instance>(`/api/v1/instances/${id}`, { as: "tenant" }),
    refetchInterval: (q) => (q.state.data && isFinal(q.state.data.status) ? false : 2_000),
  });
}

export function useHistory(id: string, live: boolean) {
  const key = useTenantKey();
  return useQuery({
    queryKey: wfKeys.history(key, id),
    enabled: key !== null,
    queryFn: () => wfFetch<HistoryEntry[]>(`/api/v1/instances/${id}/history`, { as: "tenant" }),
    refetchInterval: live ? 2_000 : false,
  });
}

export function useCancelInstance(id: string) {
  const key = useTenantKey();
  const client = useQueryClient();
  return useMutation({
    mutationFn: (reason: string) =>
      wfFetch<Instance>(`/api/v1/instances/${id}/cancel`, { method: "POST", body: reason ? { reason } : {}, as: "tenant" }),
    onSuccess: (instance) => {
      client.setQueryData(wfKeys.instance(key, id), instance);
      void client.invalidateQueries({ queryKey: ["wf", key] });
    },
  });
}

export function useApprovals(status: ApprovalStatus | null) {
  const key = useTenantKey();
  return useQuery({
    queryKey: wfKeys.approvals(key, status),
    enabled: key !== null,
    queryFn: () => wfFetch<Approval[]>(`/api/v1/approvals${query({ status, limit: 100 })}`, { as: "tenant" }),
    refetchInterval: 5_000,
  });
}

export function useDecide() {
  const key = useTenantKey();
  const client = useQueryClient();
  return useMutation({
    mutationFn: (d: { id: string; decision: "approve" | "reject"; decidedBy: string; comment?: string }) =>
      wfFetch<Approval>(`/api/v1/approvals/${d.id}/decision`, {
        method: "POST",
        body: { decision: d.decision, decidedBy: d.decidedBy, comment: d.comment || undefined },
        as: "tenant",
      }),
    onSuccess: () => client.invalidateQueries({ queryKey: ["wf", key] }),
  });
}

// --- operator ---------------------------------------------------------------------------

export function useTenants() {
  return useQuery({
    queryKey: wfKeys.tenants,
    queryFn: () => wfFetch<TenantUsage[]>("/admin/tenants", { as: "operator" }),
    refetchInterval: 5_000,
  });
}

export function useCreateTenant() {
  const client = useQueryClient();
  return useMutation({
    mutationFn: (name: string) => wfFetch<CreatedTenant>("/admin/tenants", { method: "POST", body: { name }, as: "operator" }),
    onSuccess: () => client.invalidateQueries({ queryKey: wfKeys.tenants }),
  });
}

export function useSetQuota() {
  const client = useQueryClient();
  return useMutation({
    mutationFn: (q: { id: string; maxConcurrent: number }) =>
      wfFetch<TenantUsage>(`/admin/tenants/${q.id}/quota`, {
        method: "PUT",
        body: { maxConcurrent: q.maxConcurrent },
        as: "operator",
      }),
    onSuccess: () => client.invalidateQueries({ queryKey: wfKeys.tenants }),
  });
}

export function useDeadLetters() {
  return useQuery({
    queryKey: wfKeys.deadLetters,
    queryFn: () => wfFetch<DeadLetter[]>("/admin/dead-letters?limit=100", { as: "operator" }),
  });
}

export function useReplay() {
  const client = useQueryClient();
  return useMutation({
    mutationFn: (d: { partition: number; offset: number; force: boolean }) =>
      wfFetch<Replayed>(`/admin/dead-letters/${d.partition}/${d.offset}/replay${d.force ? "?force=true" : ""}`, {
        method: "POST",
        as: "operator",
      }),
    onSuccess: () => client.invalidateQueries({ queryKey: wfKeys.deadLetters }),
  });
}

export function useReplayAll() {
  const client = useQueryClient();
  return useMutation({
    mutationFn: () => wfFetch<{ replayed: Replayed[] }>("/admin/dead-letters/replay", { method: "POST", as: "operator" }),
    onSuccess: () => client.invalidateQueries({ queryKey: wfKeys.deadLetters }),
  });
}
