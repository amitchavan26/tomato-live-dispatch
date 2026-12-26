/**
 * Same-origin API client with in-memory JWT support and standardized ErrorResponse parsing.
 */
export class ApiError extends Error {
  constructor(status, code, message, details = {}) {
    super(message || `HTTP ${status}`);
    this.status = status;
    this.code = code || 'HTTP_ERROR';
    this.details = details;
  }
}

export const api = {
  async request(path, { method = 'GET', body = null, token = null, headers = {} } = {}) {
    const reqHeaders = { 'Accept': 'application/json', ...headers };
    if (token) {
      reqHeaders['Authorization'] = `Bearer ${token}`;
    }
    let payload = null;
    if (body !== null) {
      reqHeaders['Content-Type'] = 'application/json';
      payload = JSON.stringify(body);
    }

    const t0 = performance.now();
    const resp = await fetch(path, { method, headers: reqHeaders, body: payload });
    const durationMs = Math.round(performance.now() - t0);
    const text = await resp.text();
    let data = null;
    try {
      data = text ? JSON.parse(text) : null;
    } catch {
      data = { raw: text };
    }

    if (!resp.ok) {
      const code = data?.code || `HTTP_${resp.status}`;
      const msg = data?.message || resp.statusText || 'Request failed';
      throw new ApiError(resp.status, code, msg, data?.details || {});
    }
    return { status: resp.status, data, durationMs };
  },

  health() {
    return this.request('/health');
  },
};

export function showToast(message, type = 'info') {
  let container = document.getElementById('toast-container');
  if (!container) {
    container = document.createElement('div');
    container.id = 'toast-container';
    container.className = 'toast-container';
    document.body.appendChild(container);
  }
  const el = document.createElement('div');
  el.className = `toast ${type}`;
  el.textContent = message;
  container.appendChild(el);
  setTimeout(() => el.remove(), 4200);
}

export function setHealthBadge(el) {
  if (!el) return;
  api.health()
    .then(({ data }) => {
      const up = data?.status === 'UP';
      el.className = `health-pill ${up ? 'up' : 'down'}`;
      el.innerHTML = `<span class="health-dot"></span><span>Backend ${up ? 'UP' : 'DOWN'}</span>`;
    })
    .catch(() => {
      el.className = 'health-pill down';
      el.innerHTML = `<span class="health-dot"></span><span>Backend Unreachable</span>`;
    });
}
