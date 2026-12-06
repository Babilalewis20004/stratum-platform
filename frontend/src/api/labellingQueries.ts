import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useSyncExternalStore } from "react";
import {
  type Agreement,
  type Answer,
  type CreatedLabeller,
  type DawidSkeneReport,
  type Dispute,
  type ImportResult,
  type Labeller,
  type LabellerQuality,
  type NewProject,
  type Payout,
  type PayoutRun,
  type Project,
  type Stats,
  type Task,
  labellerKeyStore,
  lbFetch,
} from "./labelling";

/** The labeller key in use; part of every labeller query key, so switching labellers refetches. */
export function useLabellerKey(): string | null {
  return useSyncExternalStore(labellerKeyStore.subscribe, labellerKeyStore.get);
}

export const lbKeys = {
  projects: ["lb-admin", "projects"] as const,
  project: (id: string) => ["lb-admin", "projects", id] as const,
  stats: (id: string) => ["lb-admin", "projects", id, "stats"] as const,
  agreement: (id: string, metric: string) => ["lb-admin", "projects", id, "agreement", metric] as const,
  quality: (id: string) => ["lb-admin", "projects", id, "labellers"] as const,
  dawidSkene: (id: string) => ["lb-admin", "projects", id, "dawid-skene"] as const,
  disputes: (id: string) => ["lb-admin", "projects", id, "disputes"] as const,
  payouts: (id: string) => ["lb-admin", "projects", id, "payouts"] as const,
  labellers: ["lb-admin", "labellers"] as const,
  myProjects: (key: string | null) => ["lb", key, "projects"] as const,
  myPayouts: (key: string | null) => ["lb", key, "payouts"] as const,
};

// --- operator ---------------------------------------------------------------------------

export function useLbProjects() {
  return useQuery({
    queryKey: lbKeys.projects,
    queryFn: () => lbFetch<Project[]>("/admin/projects", { as: "operator" }),
  });
}

export function useLbProject(id: string) {
  return useQuery({
    queryKey: lbKeys.project(id),
    queryFn: () => lbFetch<Project>(`/admin/projects/${id}`, { as: "operator" }),
  });
}

export function useLbStats(id: string) {
  return useQuery({
    queryKey: lbKeys.stats(id),
    queryFn: () => lbFetch<Stats>(`/admin/projects/${id}/stats`, { as: "operator" }),
    refetchInterval: 5_000,
  });
}

export function useCreateLbProject() {
  const client = useQueryClient();
  return useMutation({
    mutationFn: (p: NewProject) => lbFetch<Project>("/admin/projects", { method: "POST", body: p, as: "operator" }),
    onSuccess: () => client.invalidateQueries({ queryKey: lbKeys.projects }),
  });
}

export function useImportItems(id: string) {
  const client = useQueryClient();
  return useMutation({
    mutationFn: (jsonl: string) =>
      lbFetch<ImportResult>(`/admin/projects/${id}/items`, { method: "POST", body: jsonl, as: "operator" }),
    onSuccess: () => client.invalidateQueries({ queryKey: lbKeys.project(id) }),
  });
}

export function useAgreement(id: string, metric: "nominal" | "interval") {
  return useQuery({
    queryKey: lbKeys.agreement(id, metric),
    queryFn: () => lbFetch<Agreement>(`/admin/projects/${id}/agreement?metric=${metric}`, { as: "operator" }),
  });
}

export function useLabellerQuality(id: string) {
  return useQuery({
    queryKey: lbKeys.quality(id),
    queryFn: () => lbFetch<LabellerQuality[]>(`/admin/projects/${id}/labellers`, { as: "operator" }),
  });
}

/** Dawid-Skene fits classification projects only, so it is asked for only then. */
export function useDawidSkene(id: string, enabled: boolean) {
  return useQuery({
    queryKey: lbKeys.dawidSkene(id),
    queryFn: () => lbFetch<DawidSkeneReport>(`/admin/projects/${id}/dawid-skene`, { as: "operator" }),
    enabled,
  });
}

export function useDisputes(id: string) {
  return useQuery({
    queryKey: lbKeys.disputes(id),
    queryFn: () => lbFetch<Dispute[]>(`/admin/projects/${id}/disputes`, { as: "operator" }),
    refetchInterval: 10_000,
  });
}

export function useResolve(projectId: string) {
  const client = useQueryClient();
  return useMutation({
    mutationFn: (r: { itemId: string; answer: Answer }) =>
      lbFetch<Dispute>(`/admin/projects/${projectId}/items/${r.itemId}/resolution`, {
        method: "POST",
        body: { answer: r.answer },
        as: "operator",
      }),
    onSuccess: () => client.invalidateQueries({ queryKey: lbKeys.project(projectId) }),
  });
}

export function usePayouts(projectId: string) {
  return useQuery({
    queryKey: lbKeys.payouts(projectId),
    queryFn: () => lbFetch<Payout[]>(`/admin/projects/${projectId}/payouts`, { as: "operator" }),
    // A pending payout is resent in the background; keep watching until none is left.
    refetchInterval: (q) => (q.state.data?.some((p) => p.status === "PENDING") ? 5_000 : false),
  });
}

export function useRunPayouts(projectId: string) {
  const client = useQueryClient();
  return useMutation({
    mutationFn: () => lbFetch<PayoutRun>(`/admin/projects/${projectId}/payouts`, { method: "POST", as: "operator" }),
    onSuccess: () => client.invalidateQueries({ queryKey: lbKeys.payouts(projectId) }),
  });
}

export function useRetryPayout(projectId: string) {
  const client = useQueryClient();
  return useMutation({
    mutationFn: (payoutId: string) => lbFetch<Payout>(`/admin/payouts/${payoutId}/retry`, { method: "POST", as: "operator" }),
    onSettled: () => client.invalidateQueries({ queryKey: lbKeys.payouts(projectId) }),
  });
}

/** The results file, fetched with the operator's token (a plain link couldn't send it). */
export function downloadResults(projectId: string): Promise<string> {
  return lbFetch<string>(`/admin/projects/${projectId}/results`, { as: "operator", text: true });
}

export function useLabellers() {
  return useQuery({
    queryKey: lbKeys.labellers,
    queryFn: () => lbFetch<Labeller[]>("/admin/labellers", { as: "operator" }),
  });
}

export function useCreateLabeller() {
  const client = useQueryClient();
  return useMutation({
    mutationFn: (name: string) => lbFetch<CreatedLabeller>("/admin/labellers", { method: "POST", body: { name }, as: "operator" }),
    onSuccess: () => client.invalidateQueries({ queryKey: lbKeys.labellers }),
  });
}

export function useSetLedgerAccount() {
  const client = useQueryClient();
  return useMutation({
    mutationFn: (a: { labellerId: string; accountId: string }) =>
      lbFetch<Labeller>(`/admin/labellers/${a.labellerId}/ledger-account`, {
        method: "PUT",
        body: { accountId: a.accountId },
        as: "operator",
      }),
    onSuccess: () => client.invalidateQueries({ queryKey: lbKeys.labellers }),
  });
}

// --- labeller ---------------------------------------------------------------------------

/** The projects open to labellers; a wrong key fails here first. */
export function useMyProjects() {
  const key = useLabellerKey();
  return useQuery({
    queryKey: lbKeys.myProjects(key),
    queryFn: () => lbFetch<Project[]>("/api/v1/projects", { as: "labeller" }),
    enabled: key !== null,
  });
}

export function useMyPayouts() {
  const key = useLabellerKey();
  return useQuery({
    queryKey: lbKeys.myPayouts(key),
    queryFn: () => lbFetch<Payout[]>("/api/v1/payouts", { as: "labeller" }),
    enabled: key !== null,
  });
}

/** Leases the next task; null when there is nothing left for this labeller. */
export function useNextTask() {
  return useMutation({
    mutationFn: (projectId: string) => lbFetch<Task | null>(`/api/v1/projects/${projectId}/tasks/next`, { method: "POST", as: "labeller" }),
  });
}

export function useSubmit() {
  return useMutation({
    mutationFn: (s: { task: Task; answer: Answer }) =>
      lbFetch<unknown>(`/api/v1/tasks/${s.task.assignmentId}/annotation`, {
        method: "POST",
        body: { leaseToken: s.task.leaseToken, annotation: s.answer },
        as: "labeller",
      }),
  });
}

export function useRelease() {
  return useMutation({
    mutationFn: (task: Task) =>
      lbFetch<void>(`/api/v1/tasks/${task.assignmentId}/release`, {
        method: "POST",
        body: { leaseToken: task.leaseToken },
        as: "labeller",
      }),
  });
}
