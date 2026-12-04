/**
 * Session state outside React, so the API middleware can read the token synchronously.
 * Components subscribe through {@link useAuth}. The token is kept in sessionStorage: it
 * survives a reload but not closing the tab, and is never written to localStorage.
 */

export type Role = "OPERATOR" | "RECONCILER" | "AUDITOR";

export interface Session {
  username: string;
  token: string;
  roles: Role[];
  expiresAt: number; // epoch ms
}

export interface AuthState {
  session: Session | null;
  /** Why the user was signed out, shown on the login page. */
  notice: string | null;
}

const STORAGE_KEY = "ledger.session";

function load(): Session | null {
  try {
    const raw = sessionStorage.getItem(STORAGE_KEY);
    if (!raw) return null;
    const s = JSON.parse(raw) as Session;
    return s.expiresAt > Date.now() ? s : null;
  } catch {
    return null;
  }
}

let state: AuthState = { session: typeof sessionStorage === "undefined" ? null : load(), notice: null };
const listeners = new Set<() => void>();
let expiryTimer: ReturnType<typeof setTimeout> | undefined;

function setState(next: AuthState) {
  state = next;
  if (next.session) {
    sessionStorage.setItem(STORAGE_KEY, JSON.stringify(next.session));
  } else {
    sessionStorage.removeItem(STORAGE_KEY);
  }
  scheduleExpiry();
  listeners.forEach((l) => l());
}

function scheduleExpiry() {
  clearTimeout(expiryTimer);
  if (state.session) {
    const ms = state.session.expiresAt - Date.now();
    expiryTimer = setTimeout(() => authStore.logout("Your session has expired. Please sign in again."), Math.max(ms, 0));
  }
}

function base64(text: string): string {
  const bytes = new TextEncoder().encode(text);
  let binary = "";
  bytes.forEach((b) => (binary += String.fromCharCode(b)));
  return btoa(binary);
}

export const authStore = {
  subscribe(listener: () => void) {
    listeners.add(listener);
    return () => listeners.delete(listener);
  },

  getState(): AuthState {
    return state;
  },

  getToken(): string | null {
    const s = state.session;
    if (s && s.expiresAt <= Date.now()) {
      this.logout("Your session has expired. Please sign in again.");
      return null;
    }
    return s?.token ?? null;
  },

  /** Exchanges username/password for a bearer token via POST /api/v1/auth/token. */
  async login(username: string, password: string): Promise<void> {
    const response = await fetch("/api/v1/auth/token", {
      method: "POST",
      headers: { Authorization: `Basic ${base64(`${username}:${password}`)}` },
    });
    if (response.status === 401) {
      throw new Error("Incorrect username or password.");
    }
    if (!response.ok) {
      throw new Error(`Sign-in failed (HTTP ${response.status}).`);
    }
    const body = (await response.json()) as { accessToken: string; expiresIn: number; roles: Role[] };
    setState({
      session: {
        username,
        token: body.accessToken,
        roles: body.roles,
        expiresAt: Date.now() + body.expiresIn * 1000,
      },
      notice: null,
    });
  },

  logout(notice: string | null = null) {
    if (state.session || notice !== state.notice) {
      setState({ session: null, notice });
    }
  },
};

scheduleExpiry();
