import { useSyncExternalStore } from "react";
import { type Role, authStore } from "./authStore";

export function useAuth() {
  const state = useSyncExternalStore(authStore.subscribe, authStore.getState);
  const roles = state.session?.roles ?? [];
  return {
    session: state.session,
    notice: state.notice,
    hasRole: (role: Role) => roles.includes(role),
    login: authStore.login.bind(authStore),
    logout: () => authStore.logout(),
  };
}
