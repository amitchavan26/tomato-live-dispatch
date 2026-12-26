import { api, setHealthBadge, showToast } from './api.js';
import { clearSession, getIdentity, getToken, login, onLogout, register } from './auth.js';
import { subscribeOrderTracking } from './tracking.js';

setHealthBadge(document.getElementById('health-pill'));

let authMode = 'login';
let currentOrder = null;
let stopSse = null;
let lastOrderFingerprint = null;
let map = null;
let markers = { restaurant: null, customer: null, rider: null };
const recentIds = [];

const authSection = document.getElementById('auth-section');
const dashSection = document.getElementById('dash-section');
const logoutBtn = document.getElementById('logout-btn');
const regNameWrap = document.getElementById('reg-name-wrap');
const authSubmit = document.getElementById('auth-submit');
const authError = document.getElementById('auth-error');

function newIdemKey() {
  return `ui-${crypto.randomUUID()}`;
}

function setIdemKey(val) {
  document.getElementById('ord-idem').value = val;
}
setIdemKey(newIdemKey());

document.getElementById('regen-idem-btn').addEventListener('click', () => setIdemKey(newIdemKey()));
document.getElementById('copy-ov-id').addEventListener('click', () => {
  if (currentOrder?.id) navigator.clipboard?.writeText(currentOrder.id).then(() => showToast('Copied Order ID', 'success'));
});

document.getElementById('tab-login').addEventListener('click', () => {
  authMode = 'login';
  document.getElementById('tab-login').classList.add('active');
  document.getElementById('tab-register').classList.remove('active');
  regNameWrap.classList.add('hidden');
  authSubmit.textContent = 'Sign In';
});

document.getElementById('tab-register').addEventListener('click', () => {
  authMode = 'register';
  document.getElementById('tab-register').classList.add('active');
  document.getElementById('tab-login').classList.remove('active');
  regNameWrap.classList.remove('hidden');
  authSubmit.textContent = 'Create Customer Account';
});

document.getElementById('auth-form').addEventListener('submit', async (e) => {
  e.preventDefault();
  authError.textContent = '';
  const email = document.getElementById('auth-email').value.trim();
  const password = document.getElementById('auth-password').value;
  try {
    const id = authMode === 'login'
      ? await login(email, password)
      : await register({ email, password, role: 'CUSTOMER', name: document.getElementById('auth-name').value.trim() || 'Customer' });
    if (id.role !== 'CUSTOMER') {
      clearSession();
      authError.textContent = `Account role is ${id.role}. Please use the ${id.role.toLowerCase()} dashboard.`;
      return;
    }
    enterDashboard(id);
  } catch (err) {
    authError.textContent = err.message;
  }
});

logoutBtn.addEventListener('click', () => clearSession());

onLogout(() => {
  if (stopSse) { stopSse(); stopSse = null; }
  currentOrder = null;
  document.getElementById('auth-form').reset();
  document.getElementById('tab-login').click();
  authSection.classList.remove('hidden');
  dashSection.classList.add('hidden');
  logoutBtn.classList.add('hidden');
});

function enterDashboard(identity) {
  authSection.classList.add('hidden');
  dashSection.classList.remove('hidden');
  logoutBtn.classList.remove('hidden');
  document.getElementById('prof-email').textContent = identity.email;
  document.getElementById('prof-role').textContent = identity.role;
  showToast('Signed in as Customer', 'success');
}

document.getElementById('order-form').addEventListener('submit', async (e) => {
  e.preventDefault();
  const body = {
    restaurant_id: document.getElementById('ord-rest-id').value.trim(),
    total: Number(document.getElementById('ord-total').value),
    delivery_lat: Number(document.getElementById('ord-lat').value),
    delivery_lng: Number(document.getElementById('ord-lng').value),
  };
  const fp = JSON.stringify(body);
  if (lastOrderFingerprint && lastOrderFingerprint !== fp) {
    setIdemKey(newIdemKey());
  }
  lastOrderFingerprint = fp;
  const key = document.getElementById('ord-idem').value.trim();
  const btn = document.getElementById('create-order-btn');
  btn.disabled = true;
  try {
    const { status, data } = await api.request('/api/orders', {
      method: 'POST',
      body,
      token: getToken(),
      headers: { 'Idempotency-Key': key },
    });
    showToast(status === 201 ? 'Order placed!' : 'Idempotent replay returned existing order', 'success');
    await loadOrder(data.id);
  } catch (err) {
    showToast(`${err.code}: ${err.message}`, 'error');
  } finally {
    btn.disabled = false;
  }
});

document.getElementById('lookup-form').addEventListener('submit', async (e) => {
  e.preventDefault();
  const oid = document.getElementById('lookup-id').value.trim();
  if (oid) await loadOrder(oid);
});

document.getElementById('refresh-order-btn').addEventListener('click', () => {
  if (currentOrder) loadOrder(currentOrder.id, false);
});

document.getElementById('cancel-order-btn').addEventListener('click', async () => {
  if (!currentOrder) return;
  try {
    const { data } = await api.request(`/api/orders/${currentOrder.id}/status`, {
      method: 'POST',
      body: { status: 'CANCELLED' },
      token: getToken(),
    });
    renderOrder(data);
    showToast('Order cancelled', 'success');
  } catch (err) {
    showToast(`${err.code}: ${err.message}`, 'error');
  }
});

document.getElementById('reconnect-sse-btn').addEventListener('click', () => {
  if (currentOrder) startSse(currentOrder.id);
});

async function loadOrder(orderId, restartStream = true) {
  try {
    const { data } = await api.request(`/api/orders/${encodeURIComponent(orderId)}`, { token: getToken() });
    if (!recentIds.includes(data.id)) {
      recentIds.unshift(data.id);
      if (recentIds.length > 5) recentIds.pop();
      renderRecent();
    }
    renderOrder(data);
    if (restartStream) startSse(data.id);
  } catch (err) {
    showToast(`${err.code}: ${err.message}`, 'error');
  }
}

function renderRecent() {
  const wrap = document.getElementById('recent-orders');
  wrap.innerHTML = '';
  for (const id of recentIds) {
    const b = document.createElement('button');
    b.type = 'button';
    b.className = 'chip';
    b.textContent = id.slice(0, 8) + '…';
    b.title = id;
    b.addEventListener('click', () => loadOrder(id));
    wrap.appendChild(b);
  }
}

function renderOrder(ord) {
  currentOrder = ord;
  document.getElementById('order-empty').classList.add('hidden');
  document.getElementById('order-view').classList.remove('hidden');
  document.getElementById('ov-id').textContent = ord.id;
  document.getElementById('ov-total').textContent = `₹${Number(ord.total).toFixed(2)}`;
  document.getElementById('ov-rider').textContent = ord.rider_id || 'Unassigned';

  const stBadge = document.getElementById('ov-status');
  stBadge.textContent = ord.status;
  stBadge.className = `badge ${ord.status === 'DELIVERED' ? 'badge-success' : ord.status === 'CANCELLED' ? 'badge-danger' : 'badge-info'}`;

  const payBadge = document.getElementById('ov-payment');
  payBadge.textContent = `Payment: ${ord.payment_status}`;
  payBadge.className = `badge ${ord.payment_status === 'SUCCEEDED' ? 'badge-success' : 'badge-warning'}`;

  const cancelBtn = document.getElementById('cancel-order-btn');
  cancelBtn.classList.toggle('hidden', ord.status !== 'PLACED');

  renderTimeline(ord.status);
  updateMapCoordinates({ customer: { lat: ord.delivery_lat, lng: ord.delivery_lng } });
}

function renderTimeline(currentStatus) {
  const steps = ['PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED'];
  const tl = document.getElementById('ov-timeline');
  tl.innerHTML = '';
  if (currentStatus === 'CANCELLED') {
    tl.innerHTML = `<div class="timeline-step cancelled"><div class="timeline-dot">×</div><div><strong>CANCELLED</strong><div style="font-size:0.84rem;color:var(--text-muted);">Order was cancelled.</div></div></div>`;
    return;
  }
  const idx = steps.indexOf(currentStatus);
  steps.forEach((step, i) => {
    const cls = i < idx ? 'done' : i === idx ? 'active' : '';
    const div = document.createElement('div');
    div.className = `timeline-step ${cls}`;
    div.innerHTML = `<div class="timeline-dot">${i < idx ? '✓' : i + 1}</div><div><strong>${step}</strong></div>`;
    tl.appendChild(div);
  });
}

function startSse(orderId) {
  if (stopSse) stopSse();
  stopSse = subscribeOrderTracking(orderId, getToken(), {
    onStatus: (s) => { document.getElementById('ov-sse').textContent = s; },
    onError: (code, msg) => showToast(`SSE (${code}): ${msg}`, 'error'),
    onEvent: (name, data) => {
      if (!data || typeof data !== 'object') return;
      if (data.status && currentOrder) {
        currentOrder.status = data.status;
        if (data.rider_id) currentOrder.rider_id = data.rider_id;
        renderOrder(currentOrder);
      }
      const etaEl = document.getElementById('ov-eta');
      if (data.eta_minutes !== undefined && data.eta_minutes !== null) {
        etaEl.textContent = `${data.eta_minutes} min`;
      } else if (data.eta_reason) {
        etaEl.textContent = data.eta_reason;
      }
      if (data.location) {
        updateMapCoordinates({ rider: data.location });
        document.getElementById('map-freshness').textContent =
          `Rider ${data.rider_online === false ? 'offline' : 'online'} · ${new Date().toLocaleTimeString()}`;
      }
      if (name === 'delivered' || name === 'cancelled') {
        showToast(`Order ${name}`, 'success');
      }
    },
  });
}

function updateMapCoordinates({ customer, rider }) {
  const pts = [];
  if (customer?.lat != null && customer?.lng != null) pts.push(`Customer: ${customer.lat.toFixed(4)}, ${customer.lng.toFixed(4)}`);
  if (rider?.lat != null && rider?.lng != null) pts.push(`Rider: ${rider.lat.toFixed(4)}, ${rider.lng.toFixed(4)}`);
  if (pts.length) document.getElementById('coord-fallback').textContent = pts.join('  |  ');

  if (typeof L === 'undefined') return;
  const center = rider || customer;
  if (!center?.lat) return;

  if (!map) {
    map = L.map('map').setView([center.lat, center.lng], 14);
    L.tileLayer('https://{s}.tile.openstreetmap.org/{z}/{x}/{y}.png', {
      attribution: '&copy; OpenStreetMap contributors',
      maxZoom: 19,
    }).addTo(map);
  }
  if (customer?.lat != null) {
    if (!markers.customer) markers.customer = L.marker([customer.lat, customer.lng]).addTo(map).bindPopup('Delivery Location');
    else markers.customer.setLatLng([customer.lat, customer.lng]);
  }
  if (rider?.lat != null) {
    if (!markers.rider) markers.rider = L.marker([rider.lat, rider.lng]).addTo(map).bindPopup('Assigned Rider');
    else markers.rider.setLatLng([rider.lat, rider.lng]);
    map.panTo([rider.lat, rider.lng]);
  }
}

// AI Support
async function askSupport(question) {
  if (!currentOrder) { showToast('Load or create an order first', 'error'); return; }
  const msgs = document.getElementById('ai-messages');
  const uEl = document.createElement('div');
  uEl.className = 'chat-msg user';
  uEl.textContent = question;
  msgs.appendChild(uEl);

  const loadEl = document.createElement('div');
  loadEl.className = 'chat-msg bot';
  loadEl.innerHTML = '<div class="skeleton" style="width:180px;"></div>';
  msgs.appendChild(loadEl);
  msgs.scrollTop = msgs.scrollHeight;

  const btn = document.getElementById('ai-send-btn');
  btn.disabled = true;
  try {
    const { data } = await api.request('/api/support/ask', {
      method: 'POST',
      body: { order_id: currentOrder.id, question },
      token: getToken(),
    });
    loadEl.textContent = '';
    const ans = document.createElement('div');
    ans.textContent = data.answer || '';
    const meta = document.createElement('div');
    meta.style.cssText = 'margin-top:6px;font-size:0.76rem;color:var(--text-muted);';
    const toolsText = Array.isArray(data.tools_used) && data.tools_used.length ? data.tools_used.join(', ') : 'none';
    meta.textContent = `Source: ${data.source} · Tools: ${toolsText}${data.eta_minutes != null ? ` · ETA: ${data.eta_minutes}m` : ''}`;
    loadEl.appendChild(ans);
    loadEl.appendChild(meta);
  } catch (err) {
    loadEl.textContent = `${err.code}: ${err.message}`;
  } finally {
    btn.disabled = false;
    msgs.scrollTop = msgs.scrollHeight;
  }
}

document.getElementById('ai-chips').addEventListener('click', (e) => {
  const q = e.target?.dataset?.q;
  if (q) askSupport(q);
});

document.getElementById('ai-form').addEventListener('submit', (e) => {
  e.preventDefault();
  const inp = document.getElementById('ai-input');
  const q = inp.value.trim();
  if (!q) return;
  inp.value = '';
  askSupport(q);
});
