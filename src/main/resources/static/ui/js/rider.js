import { api, setHealthBadge, showToast } from './api.js';
import { clearSession, getIdentity, getToken, login, onLogout, register } from './auth.js';

setHealthBadge(document.getElementById('health-pill'));

let authMode = 'login';
let pingTimer = null;
let pollTimer = null;
let countdownTimer = null;
let activeOrder = null;

const authSection = document.getElementById('auth-section');
const dashSection = document.getElementById('dash-section');
const logoutBtn = document.getElementById('logout-btn');
const regFields = document.getElementById('reg-fields');
const authSubmit = document.getElementById('auth-submit');
const authError = document.getElementById('auth-error');

function stopAllTimers() {
  if (pingTimer) { clearInterval(pingTimer); pingTimer = null; }
  if (pollTimer) { clearInterval(pollTimer); pollTimer = null; }
  if (countdownTimer) { clearInterval(countdownTimer); countdownTimer = null; }
  document.getElementById('btn-toggle-auto').textContent = 'Start 5s Auto-Location Updates';
  document.getElementById('btn-toggle-poll').textContent = 'Start Auto-Poll';
}

window.addEventListener('beforeunload', stopAllTimers);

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
  authSubmit.textContent = 'Register Rider';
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
          email, password, role: 'RIDER',
          name: document.getElementById('auth-name').value.trim() || 'Rider',
          capacity: Number(document.getElementById('auth-cap').value),
        });
    if (id.role !== 'RIDER') {
      clearSession();
      authError.textContent = `Account role is ${id.role}. Please use the ${id.role.toLowerCase()} dashboard.`;
      return;
    }
    authSection.classList.add('hidden');
    dashSection.classList.remove('hidden');
    logoutBtn.classList.remove('hidden');
    document.getElementById('prof-email').textContent = id.email;
    document.getElementById('prof-id').textContent = id.rider_id || '-';
    showToast('Signed in as Rider', 'success');
  } catch (err) {
    authError.textContent = err.message;
  }
});

logoutBtn.addEventListener('click', () => clearSession());
onLogout(() => {
  stopAllTimers();
  activeOrder = null;
  document.getElementById('auth-form').reset();
  document.getElementById('tab-login').click();
  authSection.classList.remove('hidden');
  dashSection.classList.add('hidden');
  logoutBtn.classList.add('hidden');
});

async function sendPing() {
  const id = getIdentity();
  if (!id?.rider_id) return;
  try {
    const lat = Number(document.getElementById('r-lat').value);
    const lng = Number(document.getElementById('r-lng').value);
    await api.request(`/api/riders/${id.rider_id}/location`, {
      method: 'POST',
      body: { lat, lng },
      token: getToken(),
    });
    const badge = document.getElementById('online-badge');
    badge.textContent = 'Online';
    badge.className = 'badge badge-success';
    document.getElementById('ping-freshness').textContent = new Date().toLocaleTimeString();
  } catch (err) {
    showToast(`${err.code}: ${err.message}`, 'error');
    if (err.status === 429) stopAllTimers();
  }
}

document.getElementById('btn-ping-once').addEventListener('click', sendPing);

document.getElementById('btn-geo').addEventListener('click', () => {
  if (!navigator.geolocation) {
    showToast('Geolocation not supported by browser', 'error');
    return;
  }
  navigator.geolocation.getCurrentPosition(
    (pos) => {
      document.getElementById('r-lat').value = pos.coords.latitude.toFixed(6);
      document.getElementById('r-lng').value = pos.coords.longitude.toFixed(6);
      showToast('Coordinates updated from browser GPS', 'success');
    },
    (err) => showToast(`GPS permission denied: ${err.message}`, 'error')
  );
});

document.getElementById('btn-toggle-auto').addEventListener('click', () => {
  if (pingTimer) {
    clearInterval(pingTimer);
    pingTimer = null;
    document.getElementById('btn-toggle-auto').textContent = 'Start 5s Auto-Location Updates';
  } else {
    sendPing();
    pingTimer = setInterval(sendPing, 5000);
    document.getElementById('btn-toggle-auto').textContent = 'Stop 5s Auto-Location Updates';
  }
});

async function pollOffers() {
  const id = getIdentity();
  if (!id?.rider_id) return;
  try {
    const { data } = await api.request(`/api/riders/${id.rider_id}/offers`, { token: getToken() });
    renderOffers(data.offers || []);
  } catch (err) {
    showToast(`${err.code}: ${err.message}`, 'error');
  }
}

document.getElementById('btn-poll-offers').addEventListener('click', pollOffers);
document.getElementById('btn-toggle-poll').addEventListener('click', () => {
  if (pollTimer) {
    clearInterval(pollTimer);
    pollTimer = null;
    document.getElementById('btn-toggle-poll').textContent = 'Start Auto-Poll';
  } else {
    pollOffers();
    pollTimer = setInterval(pollOffers, 2000);
    document.getElementById('btn-toggle-poll').textContent = 'Stop Auto-Poll';
  }
});

function renderOffers(offers) {
  const wrap = document.getElementById('offers-list');
  if (countdownTimer) { clearInterval(countdownTimer); countdownTimer = null; }
  if (!offers.length) {
    wrap.className = 'empty-state';
    wrap.textContent = 'No active pending offers.';
    return;
  }
  wrap.className = 'dash-main';
  wrap.innerHTML = '';
  offers.forEach((off) => {
    const card = document.createElement('div');
    card.className = 'card';
    card.style.cssText = 'display:flex;justify-content:space-between;align-items:center;flex-wrap:wrap;gap:12px;';
    const left = document.createElement('div');
    const expHtml = off.expires_at ? `<div class="offer-ttl" data-exp="${off.expires_at}" style="font-size:0.82rem;color:var(--red-600);font-weight:600;"></div>` : '';
    left.innerHTML = `<div><strong>Order:</strong> ${off.order_id}</div><div style="font-size:0.82rem;color:var(--text-muted);">Offer: ${off.offer_id}</div>${expHtml}`;
    const btn = document.createElement('button');
    btn.className = 'btn btn-primary btn-lg';
    btn.textContent = 'Accept Offer';
    btn.addEventListener('click', () => acceptOffer(off.offer_id, off.order_id));
    card.appendChild(left);
    card.appendChild(btn);
    wrap.appendChild(card);
  });

  countdownTimer = setInterval(() => {
    document.querySelectorAll('.offer-ttl').forEach((el) => {
      const rem = Math.max(0, Math.ceil((new Date(el.dataset.exp).getTime() - Date.now()) / 1000));
      el.textContent = rem > 0 ? `Expires in ${rem}s` : 'Expired';
    });
  }, 1000);
}

async function acceptOffer(offerId, orderId) {
  const id = getIdentity();
  try {
    await api.request(`/api/riders/${id.rider_id}/offers/${offerId}/accept`, {
      method: 'POST',
      token: getToken(),
    });
    showToast('Offer accepted!', 'success');
    await pollOffers();
    await loadAssignedOrder(orderId);
  } catch (err) {
    showToast(`${err.code}: ${err.message}`, 'error');
  }
}

document.getElementById('order-lookup-form').addEventListener('submit', async (e) => {
  e.preventDefault();
  const oid = document.getElementById('r-order-id').value.trim();
  if (oid) await loadAssignedOrder(oid);
});

async function loadAssignedOrder(orderId) {
  try {
    const { data } = await api.request(`/api/orders/${encodeURIComponent(orderId)}`, { token: getToken() });
    activeOrder = data;
    document.getElementById('r-order-id').value = data.id;
    document.getElementById('active-order-empty').classList.add('hidden');
    document.getElementById('active-order-view').classList.remove('hidden');
    document.getElementById('ro-id').textContent = data.id;
    document.getElementById('ro-status').textContent = data.status;
    document.getElementById('btn-pickup').disabled = data.status !== 'READY';
    document.getElementById('btn-deliver').disabled = data.status !== 'PICKED_UP';
  } catch (err) {
    showToast(`${err.code}: ${err.message}`, 'error');
  }
}

async function transitionOrder(status) {
  if (!activeOrder) return;
  try {
    const { data } = await api.request(`/api/orders/${activeOrder.id}/status`, {
      method: 'POST',
      body: { status },
      token: getToken(),
    });
    showToast(`Order marked ${status}`, 'success');
    await loadAssignedOrder(data.id);
  } catch (err) {
    showToast(`${err.code}: ${err.message}`, 'error');
  }
}

document.getElementById('btn-pickup').addEventListener('click', () => transitionOrder('PICKED_UP'));
document.getElementById('btn-deliver').addEventListener('click', () => transitionOrder('DELIVERED'));
