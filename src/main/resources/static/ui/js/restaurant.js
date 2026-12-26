import { api, setHealthBadge, showToast } from './api.js';
import { clearSession, getToken, login, onLogout, register } from './auth.js';

setHealthBadge(document.getElementById('health-pill'));

let authMode = 'login';
let currentOrder = null;

const authSection = document.getElementById('auth-section');
const dashSection = document.getElementById('dash-section');
const logoutBtn = document.getElementById('logout-btn');
const regFields = document.getElementById('reg-fields');
const authSubmit = document.getElementById('auth-submit');
const authError = document.getElementById('auth-error');

document.getElementById('tab-login').addEventListener('click', () => {
  authMode = 'login';
  document.getElementById('tab-login').classList.add('active');
  document.getElementById('tab-register').classList.remove('active');
  regFields.classList.add('hidden');
  authSubmit.textContent = 'Sign In';
});

document.getElementById('tab-register').addEventListener('click', () => {
  authMode = 'register';
  document.getElementById('tab-register').classList.add('active');
  document.getElementById('tab-login').classList.remove('active');
  regFields.classList.remove('hidden');
  authSubmit.textContent = 'Register Restaurant';
});

document.getElementById('auth-form').addEventListener('submit', async (e) => {
  e.preventDefault();
  authError.textContent = '';
  const email = document.getElementById('auth-email').value.trim();
  const password = document.getElementById('auth-password').value;
  try {
    const id = authMode === 'login'
      ? await login(email, password)
      : await register({
          email, password, role: 'RESTAURANT',
          name: document.getElementById('auth-name').value.trim() || 'Restaurant',
          address: document.getElementById('auth-addr').value.trim() || '123 Main St',
          latitude: Number(document.getElementById('auth-lat').value),
          longitude: Number(document.getElementById('auth-lng').value),
        });
    if (id.role !== 'RESTAURANT') {
      clearSession();
      authError.textContent = `Account role is ${id.role}. Please use the ${id.role.toLowerCase()} dashboard.`;
      return;
    }
    authSection.classList.add('hidden');
    dashSection.classList.remove('hidden');
    logoutBtn.classList.remove('hidden');
    document.getElementById('prof-email').textContent = id.email;
    document.getElementById('prof-id').textContent = id.restaurant_id || '-';
    showToast('Signed in as Restaurant', 'success');
  } catch (err) {
    authError.textContent = err.message;
  }
});

logoutBtn.addEventListener('click', () => clearSession());
onLogout(() => {
  currentOrder = null;
  document.getElementById('auth-form').reset();
  document.getElementById('tab-login').click();
  authSection.classList.remove('hidden');
  dashSection.classList.add('hidden');
  logoutBtn.classList.add('hidden');
});

document.getElementById('lookup-form').addEventListener('submit', async (e) => {
  e.preventDefault();
  const oid = document.getElementById('lookup-id').value.trim();
  if (oid) await loadOrder(oid);
});

document.getElementById('rv-refresh').addEventListener('click', () => {
  if (currentOrder) loadOrder(currentOrder.id);
});

async function loadOrder(id) {
  try {
    const { data } = await api.request(`/api/orders/${encodeURIComponent(id)}`, { token: getToken() });
    renderOrder(data);
  } catch (err) {
    showToast(`${err.code}: ${err.message}`, 'error');
  }
}

async function updateStatus(status) {
  if (!currentOrder) return;
  try {
    const { data } = await api.request(`/api/orders/${currentOrder.id}/status`, {
      method: 'POST',
      body: { status },
      token: getToken(),
    });
    renderOrder(data);
    showToast(`Order updated to ${status}`, 'success');
  } catch (err) {
    showToast(`${err.code}: ${err.message}`, 'error');
  }
}

document.getElementById('btn-accept').addEventListener('click', () => updateStatus('ACCEPTED'));
document.getElementById('btn-ready').addEventListener('click', () => updateStatus('READY'));
document.getElementById('btn-cancel').addEventListener('click', () => updateStatus('CANCELLED'));

function renderOrder(ord) {
  currentOrder = ord;
  document.getElementById('order-empty').classList.add('hidden');
  document.getElementById('order-view').classList.remove('hidden');
  document.getElementById('rv-id').textContent = ord.id;
  document.getElementById('rv-total').textContent = `₹${Number(ord.total).toFixed(2)}`;
  document.getElementById('rv-rider').textContent = ord.rider_id || 'Unassigned';

  const st = document.getElementById('rv-status');
  st.textContent = ord.status;
  st.className = `badge ${ord.status === 'DELIVERED' ? 'badge-success' : ord.status === 'CANCELLED' ? 'badge-danger' : 'badge-info'}`;

  const pay = document.getElementById('rv-payment');
  pay.textContent = ord.payment_status === 'SUCCEEDED' ? 'PAID' : 'UNPAID';
  pay.className = `badge ${ord.payment_status === 'SUCCEEDED' ? 'badge-success' : 'badge-warning'}`;

  document.getElementById('btn-accept').disabled = !(ord.status === 'PLACED' && ord.payment_status === 'SUCCEEDED');
  document.getElementById('btn-ready').disabled = ord.status !== 'ACCEPTED';
  document.getElementById('btn-cancel').disabled = !['PLACED', 'ACCEPTED', 'READY'].includes(ord.status);

  const steps = ['PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED'];
  const tl = document.getElementById('rv-timeline');
  tl.innerHTML = '';
  if (ord.status === 'CANCELLED') {
    tl.innerHTML = `<div class="timeline-step cancelled"><div class="timeline-dot">×</div><div><strong>CANCELLED</strong></div></div>`;
    return;
  }
  const idx = steps.indexOf(ord.status);
  steps.forEach((s, i) => {
    const div = document.createElement('div');
    div.className = `timeline-step ${i < idx ? 'done' : i === idx ? 'active' : ''}`;
    div.innerHTML = `<div class="timeline-dot">${i < idx ? '✓' : i + 1}</div><div><strong>${s}</strong></div>`;
    tl.appendChild(div);
  });
}
