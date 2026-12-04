import { describe, expect, it } from "vitest";
import { ApiError, unwrap } from "./client";

const problem = {
  type: "https://ledger.example/problems/insufficient-funds",
  title: "Insufficient funds",
  status: 422,
  detail: "account x would go negative",
};

describe("ApiError", () => {
  it("reads RFC 9457 problem details", () => {
    const e = new ApiError(422, problem);
    expect(e.status).toBe(422);
    expect(e.title).toBe("Insufficient funds");
    expect(e.message).toBe("account x would go negative");
    expect(e.code).toBe("insufficient-funds");
  });

  it("keeps the request ID from the body, else from the response header", () => {
    expect(new ApiError(429, { ...problem, requestId: "from-body" }, "from-header").requestId).toBe("from-body");
    expect(new ApiError(502, "<html>Bad gateway</html>", "from-header").requestId).toBe("from-header");
    expect(new ApiError(502, "<html>Bad gateway</html>").requestId).toBeUndefined();
  });

  it("copes with a non-problem body", () => {
    const e = new ApiError(502, "<html>Bad gateway</html>");
    expect(e.title).toBe("HTTP 502");
    expect(e.detail).toBeUndefined();
    expect(e.code).toBeUndefined();
  });
});

describe("unwrap", () => {
  it("returns data for a successful response", () => {
    expect(unwrap({ data: { id: "1" }, response: new Response(null, { status: 200 }) })).toEqual({ id: "1" });
  });

  it("throws ApiError for an error response", () => {
    expect(() => unwrap({ error: problem, response: new Response(null, { status: 422 }) })).toThrow(ApiError);
  });

  it("reads the request ID header when the body has none", () => {
    const response = new Response(null, { status: 503, headers: { "X-Request-Id": "abc-123" } });
    try {
      unwrap({ response });
      expect.unreachable();
    } catch (e) {
      expect((e as ApiError).requestId).toBe("abc-123");
    }
  });

  it("treats a non-2xx without a parsed body as an error too", () => {
    expect(() => unwrap({ response: new Response(null, { status: 500 }) })).toThrow("HTTP 500");
  });
});
