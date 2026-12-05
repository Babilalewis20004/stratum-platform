import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { authStore } from "../auth/authStore";
import { ApiError } from "./client";
import {
  MissingCredentialError,
  historyTone,
  isFinal,
  ledgerTransactionOf,
  looksLikeApiKey,
  query,
  statusTone,
  tenantKeyStore,
  wfFetch,
} from "./workflow";

const KEY = "wf_abcdefghijklmnopqrstuvwxyz012345";

type FetchMock = ReturnType<typeof respond>;

/** The n-th call's URL and options. */
function call(fetch: FetchMock, n = 0): [string, RequestInit] {
  const c = fetch.mock.calls[n];
  if (!c) throw new Error(`no call ${n}`);
  return [c[0], c[1] ?? {}];
}

function respond(status: number, body?: unknown) {
  return vi.fn(async (_url: string, _init?: RequestInit) =>
    new Response(body === undefined ? null : JSON.stringify(body), { status }),
  );
}

describe("wfFetch", () => {
  beforeEach(() => {
    tenantKeyStore.set(null);
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    tenantKeyStore.set(null);
  });

  it("sends tenant calls under /wf with the tenant's API key", async () => {
    tenantKeyStore.set(KEY);
    const fetch = respond(200, { items: [], nextCursor: null });
    vi.stubGlobal("fetch", fetch);

    await expect(wfFetch("/api/v1/instances", { as: "tenant" })).resolves.toEqual({ items: [], nextCursor: null });
    const [url, init] = call(fetch);
    expect(url).toBe("/wf/api/v1/instances");
    expect((init?.headers as Record<string, string>).Authorization).toBe(`Bearer ${KEY}`);
  });

  it("sends operator calls with the ledger session's token, not the tenant key", async () => {
    tenantKeyStore.set(KEY);
    vi.spyOn(authStore, "getToken").mockReturnValue("ledger-jwt");
    const fetch = respond(200, []);
    vi.stubGlobal("fetch", fetch);

    await wfFetch("/admin/tenants", { as: "operator" });
    expect((call(fetch)[1].headers as Record<string, string>).Authorization).toBe("Bearer ledger-jwt");
  });

  it("sends a JSON body", async () => {
    tenantKeyStore.set(KEY);
    const fetch = respond(200, {});
    vi.stubGlobal("fetch", fetch);

    await wfFetch("/api/v1/approvals/1/decision", { method: "POST", body: { decision: "approve" }, as: "tenant" });
    const [, init] = call(fetch);
    expect(init.method).toBe("POST");
    expect(init.body).toBe('{"decision":"approve"}');
    expect((init.headers as Record<string, string>)["Content-Type"]).toBe("application/json");
  });

  it("refuses to call without the credential, before touching the network", async () => {
    const fetch = respond(200, {});
    vi.stubGlobal("fetch", fetch);
    vi.spyOn(authStore, "getToken").mockReturnValue(null);

    await expect(wfFetch("/api/v1/instances", { as: "tenant" })).rejects.toBeInstanceOf(MissingCredentialError);
    await expect(wfFetch("/admin/tenants", { as: "operator" })).rejects.toBeInstanceOf(MissingCredentialError);
    expect(fetch).not.toHaveBeenCalled();
  });

  it("turns problem responses into ApiError", async () => {
    tenantKeyStore.set(KEY);
    vi.stubGlobal("fetch", respond(409, { title: "Conflict", detail: "Approval x is already APPROVED." }));

    const error = (await wfFetch("/api/v1/approvals/x/decision", { method: "POST", body: {}, as: "tenant" }).catch(
      (e: unknown) => e,
    )) as ApiError;
    expect(error).toBeInstanceOf(ApiError);
    expect(error.status).toBe(409);
    expect(error.message).toBe("Approval x is already APPROVED.");
  });

  it("copes with an empty or non-JSON error body", async () => {
    tenantKeyStore.set(KEY);
    vi.stubGlobal("fetch", vi.fn(async () => new Response("<html>502</html>", { status: 502 })));

    const error = (await wfFetch("/api/v1/instances", { as: "tenant" }).catch((e: unknown) => e)) as ApiError;
    expect(error).toBeInstanceOf(ApiError);
    expect(error.title).toBe("HTTP 502");
  });
});

describe("tenantKeyStore", () => {
  afterEach(() => tenantKeyStore.set(null));

  it("keeps the key in sessionStorage, trimmed, and tells subscribers", () => {
    const listener = vi.fn();
    const unsubscribe = tenantKeyStore.subscribe(listener);
    tenantKeyStore.set(`  ${KEY}\n`);
    expect(tenantKeyStore.get()).toBe(KEY);
    expect(sessionStorage.getItem("workflow.tenantKey")).toBe(KEY);
    expect(localStorage.length).toBe(0);
    tenantKeyStore.set(null);
    expect(sessionStorage.getItem("workflow.tenantKey")).toBeNull();
    expect(listener).toHaveBeenCalledTimes(2);
    unsubscribe();
  });

  it("recognises the shape of an API key", () => {
    expect(looksLikeApiKey(KEY)).toBe(true);
    expect(looksLikeApiKey(`  ${KEY} `)).toBe(true);
    expect(looksLikeApiKey("wf_short")).toBe(false);
    expect(looksLikeApiKey("eyJhbGciOiJIUzI1NiJ9.payload.signature")).toBe(false);
  });
});

describe("helpers", () => {
  it("builds query strings from defined values only", () => {
    expect(query({ status: "WAITING", limit: 25, cursor: undefined })).toBe("?status=WAITING&limit=25");
    expect(query({ status: null })).toBe("");
  });

  it("knows which statuses are final", () => {
    expect(isFinal("COMPLETED")).toBe(true);
    expect(isFinal("CANCELLED")).toBe(true);
    expect(isFinal("COMPENSATING")).toBe(false);
    expect(isFinal("WAITING")).toBe(false);
  });

  it("colours statuses and timeline lines by what they mean", () => {
    expect(statusTone("FAILED")).toBe("danger");
    expect(statusTone("WAITING")).toBe("warning");
    expect(historyTone("UNDONE")).toBe("success");
    expect(historyTone("COMPENSATION_FAILED")).toBe("danger");
    expect(historyTone("RETRY_SCHEDULED")).toBe("warning");
    expect(historyTone("SOMETHING_NEW")).toBe("neutral");
  });

  it("links an instance to its ledger transaction only for transaction events", () => {
    expect(ledgerTransactionOf({ eventType: "journal.transaction.posted", aggregateId: "tx-1" })).toBe("tx-1");
    expect(ledgerTransactionOf({ eventType: "account.opened", aggregateId: "acc-1" })).toBeNull();
  });
});
