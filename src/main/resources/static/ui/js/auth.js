import { api } from './api.js';

/**
 * In-memory session store (no JWTs in URLs, localStorage, or rendered HTML).
 * Uses sessionStorage only for non-sensitive role/email display if needed,
 * while keeping the actual JWT strictly in memory for the active page session.
 */
const state = {
  token: null,
  identity: null,
  onLogoutHandlers: [],
};

export function getToken() {
  return state.token;
}

export function getIdentity() {
  return state.identity;
}

export function onLogout(fn) {
  state.onLogoutHandlers.push(fn);
}

export function clearSession() {
  state.token = null;
  state.identity = null;
  for (const fn of state.onLogoutHandlers) {
    try { fn(); } catch {}
  }
}

export async function login(email, password) {
  const { data } = await api.request('/api/auth/login', {
    method: 'POST',
    body: { email, password },
  });
  state.token = data.token;
  const me = await api.request('/api/auth/me', { token: state.token });
  state.identity = me.data;
  return state.identity;
}

export async function register(payload) {
  const { data } = await api.request('/api/auth/register', {
    method: 'POST',
    body: payload,
  });
  state.token = data.token;
  const me = await api.request('/api/auth/me', { token: state.token });
  state.identity = me.data;
  return state.identity;
}

export function requireRole(expectedRole) {
  if (!state.token || !state.identity) return false;
  return state.identity.role === expectedRole;
}
