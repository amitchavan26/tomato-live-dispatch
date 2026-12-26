import { api, setHealthBadge, showToast } from './api.js';
import { clearSession, getToken, login, onLogout } from './auth.js';

setHealthBadge(document.getElementById('health-pill'));

const authSection = document.getElementById('auth-section');
const dashSection = document.getElementById('dash-section');
const logoutBtn = document.getElementById('logout-btn');
const authError = document.getElementById('auth-error');

document.getElementById('auth-form').addEventListener('submit', async (e) => {
  e.preventDefault();
  authError.textContent = '';
  try {
    const id = await login(document.getElementById('auth-email').value.trim(), document.getElementById('auth-password').value);
    if (id.role !== 'ADMIN') {
      clearSession();
      authError.textContent = `Access denied: role ${id.role} is not ADMIN.`;
      return;
    }
    authSection.classList.add('hidden');
    dashSection.classList.remove('hidden');
    logoutBtn.classList.remove('hidden');
    await loadMetrics();
  } catch (err) {
    authError.textContent = err.message;
  }
});

logoutBtn.addEventListener('click', () => clearSession());
onLogout(() => {
  document.getElementById('auth-form').reset();
  authSection.classList.remove('hidden');
  dashSection.classList.add('hidden');
  logoutBtn.classList.add('hidden');
});

async function loadMetrics() {
  try {
    const { data } = await api.request('/api/support/ops/metrics', { token: getToken() });
    const grid = document.getElementById('metrics-grid');
    grid.innerHTML = '';
    Object.entries(data || {}).forEach(([k, v]) => {
      const item = document.createElement('div');
      item.className = 'kv-item';
      item.innerHTML = `<div class="kv-label"></div><div class="kv-val"></div>`;
      item.querySelector('.kv-label').textContent = k;
      item.querySelector('.kv-val').textContent = String(v);
      grid.appendChild(item);
    });
  } catch (err) {
    showToast(`${err.code}: ${err.message}`, 'error');
  }
}

document.getElementById('refresh-metrics-btn').addEventListener('click', loadMetrics);

document.getElementById('inspect-form').addEventListener('submit', async (e) => {
  e.preventDefault();
  const oid = document.getElementById('inspect-id').value.trim();
  const out = document.getElementById('inspect-result');
  try {
    const [ordRes, delayRes] = await Promise.all([
      api.request(`/api/orders/${encodeURIComponent(oid)}`, { token: getToken() }),
      api.request(`/api/support/ops/orders/${encodeURIComponent(oid)}/delay`, { token: getToken() }),
    ]);
    out.className = 'kv-grid';
    out.innerHTML = '';
    const entries = [
      ['Order Status', ordRes.data.status],
      ['Payment Status', ordRes.data.payment_status],
      ['Delay Reason', delayRes.data.delay_reason || delayRes.data.delayReason || 'NONE'],
      ['Minutes In State', delayRes.data.minutes_in_current_state ?? delayRes.data.minutesInCurrentState ?? '-'],
      ['Rider ID', ordRes.data.rider_id || 'Unassigned'],
      ['Summary', delayRes.data.summary || '-'],
    ];
    entries.forEach(([label, val]) => {
      const item = document.createElement('div');
      item.className = 'kv-item';
      item.innerHTML = `<div class="kv-label"></div><div class="kv-val"></div>`;
      item.querySelector('.kv-label').textContent = label;
      item.querySelector('.kv-val').textContent = String(val);
      out.appendChild(item);
    });
  } catch (err) {
    showToast(`${err.code}: ${err.message}`, 'error');
  }
});
