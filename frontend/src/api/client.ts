import createClient, { type Middleware } from "openapi-fetch";
import { authStore } from "../auth/authStore";
import type { components, paths } from "./schema";

/** Generated request/response types, e.g. `Schemas["TransactionResponse"]`. */
export type Schemas = components["schemas"];

/** An RFC 9457 problem response from the API, as a throwable error. */
export class ApiError extends Error {
  readonly status: number;
  readonly title: string;
  readonly detail: string | undefined;
  readonly type: string | undefined;
  /**
   * The request's ID, to quote to support: it finds the matching gateway access-log line and
   * ledger log lines. From the problem body, else the X-Request-Id response header.
   */
  readonly requestId: string | undefined;

  constructor(status: number, body: unknown, headerRequestId?: string | null) {
    const problem = (typeof body === "object" && body !== null ? body : {}) as Record<string, unknown>;
    const title = typeof problem.title === "string" ? problem.title : `HTTP ${status}`;
    const detail = typeof problem.detail === "string" ? problem.detail : undefined;
    super(detail ?? title);
    this.name = "ApiError";
    this.status = status;
    this.title = title;
    this.detail = detail;
    this.type = typeof problem.type === "string" ? problem.type : undefined;
    this.requestId = typeof problem.requestId === "string" ? problem.requestId : (headerRequestId ?? undefined);
  }

  /** The last path segment of the problem type, e.g. "insufficient-funds". */
  get code(): string | undefined {
    return this.type?.split("/").pop();
  }
}

const authMiddleware: Middleware = {
  onRequest({ request }) {
    const token = authStore.getToken();
    if (token) {
      request.headers.set("Authorization", `Bearer ${token}`);
    }
    return request;
  },
  onResponse({ response }) {
    if (response.status === 401) {
      authStore.logout("Your session has expired. Please sign in again.");
    }
    return response;
  },
};

export const api = createClient<paths>({ baseUrl: "" });
api.use(authMiddleware);

/** Returns the typed body of a successful call, or throws {@link ApiError}. */
export function unwrap<T>(result: { data?: T; error?: unknown; response: Response }): T {
  if (result.error !== undefined || !result.response.ok) {
    throw new ApiError(result.response.status, result.error, result.response.headers.get("X-Request-Id"));
  }
  return result.data as T;
}
