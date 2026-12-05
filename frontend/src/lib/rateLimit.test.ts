import { afterEach, describe, expect, it, vi } from "vitest";
import { type Shot, readShot, runBurst, summarize } from "./rateLimit";

function shot(seq: number, status: number, extra: Partial<Shot> = {}): Shot {
  return {
    seq,
    phase: "burst",
    status,
    at: seq * 10,
    latencyMs: 5,
    policy: "default",
    limit: 30,
    remaining: null,
    resetSeconds: null,
    retryAfterSeconds: null,
    requestId: null,
    ...extra,
  };
}

describe("readShot", () => {
  it("reads the gateway's rate-limit headers", () => {
    const headers = new Headers({
      "Gateway-RateLimit-Policy": "default",
      "RateLimit-Limit": "30",
      "RateLimit-Remaining": "0",
      "RateLimit-Reset": "6",
      "Retry-After": "1",
      "X-Request-Id": "abc-123",
    });
    expect(readShot(7, "burst", 429, headers, 120, 4)).toEqual({
      seq: 7,
      phase: "burst",
      status: 429,
      at: 120,
      latencyMs: 4,
      policy: "default",
      limit: 30,
      remaining: 0,
      resetSeconds: 6,
      retryAfterSeconds: 1,
      requestId: "abc-123",
    });
  });

  it("leaves missing or malformed headers empty, never NaN", () => {
    const s = readShot(1, "probe", 200, new Headers({ "RateLimit-Remaining": "lots" }), 0, 0);
    expect(s.remaining).toBeNull();
    expect(s.limit).toBeNull();
    expect(s.policy).toBeNull();
  });
});

describe("summarize", () => {
  it("counts outcomes and finds the first 429 by send order, not arrival order", () => {
    const shots = [
      shot(3, 429, { at: 5, retryAfterSeconds: 1 }), // arrived first
      shot(1, 200, { at: 10, remaining: 1 }),
      shot(2, 200, { at: 20, remaining: 0 }),
      shot(4, 429, { at: 30, retryAfterSeconds: 2 }),
      shot(5, 503, { at: 40 }),
    ];
    expect(summarize(shots)).toEqual({
      sent: 5,
      allowed: 2,
      limited: 2,
      other: 1,
      firstLimitedAt: 3,
      policy: "default",
      limit: 30,
      retryAfterSeconds: 2,
      lastRemaining: 0,
    });
  });

  it("is empty for no shots", () => {
    expect(summarize([])).toMatchObject({ sent: 0, allowed: 0, limited: 0, firstLimitedAt: null, lastRemaining: null });
  });
});

describe("runBurst", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("sends the bearer token, numbers the requests and reports each response", async () => {
    let left = 2;
    const fetchMock = vi.fn(async () => {
      const ok = left-- > 0;
      return new Response(null, {
        status: ok ? 200 : 429,
        headers: ok ? { "RateLimit-Remaining": String(left) } : { "Retry-After": "1" },
      });
    });
    vi.stubGlobal("fetch", fetchMock);

    const shots: Shot[] = [];
    await runBurst({
      count: 3,
      parallel: false,
      probes: 0,
      probeEveryMs: 0,
      url: "/api/v1/accounts?limit=1",
      token: "t0k3n",
      signal: new AbortController().signal,
      onShot: (s) => shots.push(s),
    });

    expect(shots.map((s) => [s.seq, s.status, s.remaining])).toEqual([
      [1, 200, 1],
      [2, 200, 0],
      [3, 429, null],
    ]);
    expect(shots[2]?.retryAfterSeconds).toBe(1);
    const init = fetchMock.mock.calls[0] as unknown as [string, RequestInit];
    expect(init[1].headers).toEqual({ Authorization: "Bearer t0k3n" });
  });

  it("records a network failure as status 0 and stops when aborted", async () => {
    const controller = new AbortController();
    let calls = 0;
    vi.stubGlobal("fetch", vi.fn(async () => {
      if (++calls === 2) controller.abort(); // the user pressed Stop during the second request
      throw new TypeError("Failed to fetch");
    }));
    const shots: Shot[] = [];
    await runBurst({
      count: 5,
      parallel: false,
      probes: 3,
      probeEveryMs: 10,
      url: "/x",
      token: null,
      signal: controller.signal,
      onShot: (s) => shots.push(s),
    });
    expect(shots.map((s) => [s.seq, s.status])).toEqual([[1, 0]]); // nothing after Stop, no probes
    expect(calls).toBe(2);
  });
});
