import { afterEach, describe, expect, it, vi } from "vitest";
import { authStore } from "./authStore";

function mockFetch(status: number, body?: unknown) {
  const fn = vi.fn(async () => new Response(body === undefined ? null : JSON.stringify(body), { status }));
  vi.stubGlobal("fetch", fn);
  return fn;
}

afterEach(() => {
  authStore.logout();
  vi.unstubAllGlobals();
  vi.useRealTimers();
  sessionStorage.clear();
});

describe("authStore", () => {
  it("exchanges Basic credentials for a bearer token and keeps it for the tab", async () => {
    const fetchMock = mockFetch(200, { accessToken: "jwt-123", tokenType: "Bearer", expiresIn: 3600, roles: ["OPERATOR"] });

    await authStore.login("operator", "pa:ss£");

    const [url, init] = fetchMock.mock.calls[0] as unknown as [string, RequestInit];
    expect(url).toBe("/api/v1/auth/token");
    const header = (init.headers as Record<string, string>).Authorization!;
    // UTF-8 safe Basic encoding (btoa alone would throw on "£").
    expect(new TextDecoder().decode(Uint8Array.from(atob(header.slice(6)), (c) => c.charCodeAt(0)))).toBe("operator:pa:ss£");
    expect(authStore.getToken()).toBe("jwt-123");
    expect(authStore.getState().session?.roles).toEqual(["OPERATOR"]);
    expect(sessionStorage.getItem("ledger.session")).toContain("jwt-123");
  });

  it("reports bad credentials without storing anything", async () => {
    mockFetch(401);
    await expect(authStore.login("operator", "nope")).rejects.toThrow("Incorrect username or password.");
    expect(authStore.getToken()).toBeNull();
  });

  it("drops an expired token and says why", async () => {
    vi.useFakeTimers();
    mockFetch(200, { accessToken: "short", tokenType: "Bearer", expiresIn: 60, roles: ["AUDITOR"] });
    await authStore.login("auditor", "auditor");

    vi.advanceTimersByTime(61_000);

    expect(authStore.getToken()).toBeNull();
    expect(authStore.getState().notice).toMatch(/expired/);
    expect(sessionStorage.getItem("ledger.session")).toBeNull();
  });
});
