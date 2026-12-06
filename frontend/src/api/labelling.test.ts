import { afterEach, describe, expect, it, vi } from "vitest";
import { authStore } from "../auth/authStore";
import { ApiError } from "./client";
import {
  MissingLabellingCredentialError,
  alphaVerdict,
  labellerKeyStore,
  lbFetch,
  looksLikeLabellerKey,
  parseLabels,
  percent,
  previewImport,
} from "./labelling";

const KEY = "lb_abcdefghijklmnopqrstuvwxyz012345";

function respond(status: number, body?: string) {
  return vi.fn(async (_url: string, _init?: RequestInit) => new Response(body ?? null, { status }));
}

function sent(fetch: ReturnType<typeof respond>): [string, RequestInit] {
  const c = fetch.mock.calls[0];
  if (!c) throw new Error("no call");
  return [c[0], c[1] ?? {}];
}

describe("lbFetch", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    labellerKeyStore.set(null);
  });

  it("sends labeller calls under /lb with the labeller's key", async () => {
    labellerKeyStore.set(KEY);
    const fetch = respond(200, "[]");
    vi.stubGlobal("fetch", fetch);

    await expect(lbFetch("/api/v1/projects", { as: "labeller" })).resolves.toEqual([]);
    const [url, init] = sent(fetch);
    expect(url).toBe("/lb/api/v1/projects");
    expect((init.headers as Record<string, string>).Authorization).toBe(`Bearer ${KEY}`);
  });

  it("sends operator calls with the ledger session's token", async () => {
    labellerKeyStore.set(KEY);
    vi.spyOn(authStore, "getToken").mockReturnValue("ledger-jwt");
    const fetch = respond(200, "[]");
    vi.stubGlobal("fetch", fetch);

    await lbFetch("/admin/projects", { as: "operator" });
    expect((sent(fetch)[1].headers as Record<string, string>).Authorization).toBe("Bearer ledger-jwt");
  });

  it("sends a string body as JSON Lines and an object as JSON", async () => {
    vi.spyOn(authStore, "getToken").mockReturnValue("ledger-jwt");
    let fetch = respond(200, '{"imported":1,"gold":0,"alreadyPresent":0}');
    vi.stubGlobal("fetch", fetch);
    await lbFetch("/admin/projects/p/items", { method: "POST", body: '{"text":"a"}\n', as: "operator" });
    expect((sent(fetch)[1].headers as Record<string, string>)["Content-Type"]).toBe("application/x-ndjson");
    expect(sent(fetch)[1].body).toBe('{"text":"a"}\n');

    fetch = respond(201, "{}");
    vi.stubGlobal("fetch", fetch);
    await lbFetch("/admin/labellers", { method: "POST", body: { name: "ann" }, as: "operator" });
    expect((sent(fetch)[1].headers as Record<string, string>)["Content-Type"]).toBe("application/json");
    expect(sent(fetch)[1].body).toBe('{"name":"ann"}');
  });

  it("returns null for 204 (no task left) and raw text when asked", async () => {
    labellerKeyStore.set(KEY);
    vi.stubGlobal("fetch", respond(204));
    await expect(lbFetch("/api/v1/projects/p/tasks/next", { method: "POST", as: "labeller" })).resolves.toBeNull();

    vi.spyOn(authStore, "getToken").mockReturnValue("ledger-jwt");
    vi.stubGlobal("fetch", respond(200, '{"a":1}\n{"a":2}\n'));
    await expect(lbFetch("/admin/projects/p/results", { as: "operator", text: true })).resolves.toBe('{"a":1}\n{"a":2}\n');
  });

  it("refuses to call without the credential, before touching the network", async () => {
    const fetch = respond(200, "{}");
    vi.stubGlobal("fetch", fetch);
    vi.spyOn(authStore, "getToken").mockReturnValue(null);

    await expect(lbFetch("/api/v1/projects", { as: "labeller" })).rejects.toBeInstanceOf(MissingLabellingCredentialError);
    await expect(lbFetch("/admin/projects", { as: "operator" })).rejects.toBeInstanceOf(MissingLabellingCredentialError);
    expect(fetch).not.toHaveBeenCalled();
  });

  it("turns problem responses into ApiError, even when text was asked for", async () => {
    vi.spyOn(authStore, "getToken").mockReturnValue("ledger-jwt");
    vi.stubGlobal("fetch", respond(404, '{"title":"Not Found","detail":"No project p."}'));

    const error = (await lbFetch("/admin/projects/p/results", { as: "operator", text: true }).catch((e: unknown) => e)) as ApiError;
    expect(error).toBeInstanceOf(ApiError);
    expect(error.status).toBe(404);
    expect(error.message).toBe("No project p.");
  });
});

describe("labellerKeyStore", () => {
  afterEach(() => labellerKeyStore.set(null));

  it("keeps the key in sessionStorage, trimmed, and tells subscribers", () => {
    const listener = vi.fn();
    const unsubscribe = labellerKeyStore.subscribe(listener);
    labellerKeyStore.set(`  ${KEY}\n`);
    expect(labellerKeyStore.get()).toBe(KEY);
    expect(sessionStorage.getItem("labelling.labellerKey")).toBe(KEY);
    labellerKeyStore.set(null);
    expect(sessionStorage.getItem("labelling.labellerKey")).toBeNull();
    expect(listener).toHaveBeenCalledTimes(2);
    unsubscribe();
  });

  it("recognises the shape of a labeller key", () => {
    expect(looksLikeLabellerKey(KEY)).toBe(true);
    expect(looksLikeLabellerKey("wf_abcdefghijklmnopqrstuvwxyz012345")).toBe(false);
    expect(looksLikeLabellerKey("lb_short")).toBe(false);
  });
});

describe("helpers", () => {
  it("reads alpha by Krippendorff's thresholds", () => {
    expect(alphaVerdict(0.85).tone).toBe("success");
    expect(alphaVerdict(0.8).tone).toBe("success");
    expect(alphaVerdict(0.7).tone).toBe("warning");
    expect(alphaVerdict(0.5).tone).toBe("danger");
    expect(alphaVerdict(null).tone).toBe("neutral");
  });

  it("parses labels and formats shares", () => {
    expect(parseLabels(" pos, neg,,pos , neutral ")).toEqual(["pos", "neg", "neutral"]);
    expect(percent(0.836)).toBe("84%");
    expect(percent(null)).toBe("—");
  });

  it("previews an import, counting gold and pointing at bad lines", () => {
    const preview = previewImport('{"externalId":"1","text":"a"}\n\n{"externalId":"2","text":"b","gold":{"label":"x"}}\nnot json\n[1]\n');
    expect(preview).toEqual({ lines: 4, gold: 1, errors: ["line 4: not valid JSON", "line 5: not a JSON object"] });
  });
});
