import { api, setHealthBadge, showToast } from './api.js';
import { subscribeOrderTracking } from './tracking.js';

setHealthBadge(document.getElementById('health-pill'));

const demo = {
  actors: null,
  order: null,
  stopSse: null,
};

function appendLog(label, status, durationMs, detail) {
  const list = document.getElementById('d-logs');
  const row = document.createElement('div');
  row.className = 'log-entry';
  row.textContent = `[${new Date().toLocaleTimeString()}] ${label} -> HTTP ${status} (${durationMs}ms) ${detail || ''}`;
  list.prepend(row);
}

function copyText(val, label) {
  if (!val || val === '-') return;
  navigator.clipboard?.writeText(val).then(() => showToast(`Copied ${label}`, 'success'));
}

document.getElementById('copy-oid').addEventListener('click', () => copyText(demo.order?.id, 'Order ID'));
document.getElementById('copy-rest').addEventListener('click', () => copyText(demo.actors?.restaurants?.[0]?.id, 'Restaurant ID'));
document.getElementById('copy-rider').addEventListener('click', () => copyText(demo.actors?.riders?.[0]?.id, 'Rider ID'));

function updateUi() {
  const o = demo.order;
  document.getElementById('d-oid').textContent = o?.id || '-';
  document.getElementById('d-status').textContent = o?.status || '-';
  document.getElementById('d-pay').textContent = o?.payment_status || '-';
  document.getElementById('d-rider').textContent = o?.rider_id || 'Unassigned';
  document.getElementById('d-rest-id').textContent = demo.actors?.restaurants?.[0]?.id || '-';
  document.getElementById('d-rider-id').textContent = demo.actors?.riders?.[0]?.id || '-';

  document.getElementById('btn-create-order').disabled = !demo.actors;
  document.getElementById('btn-refresh-order').disabled = !o;
  document.getElementById('btn-accept').disabled = !(o && o.status === 'PLACED' && o.payment_status === 'SUCCEEDED');
  document.getElementById('btn-ready').disabled = !(o && o.status === 'ACCEPTED');
  document.getElementById('btn-ping').disabled = !demo.actors;
  document.getElementById('btn-poll-accept').disabled = !(o && o.status === 'READY' && !o.rider_id);
  document.getElementById('btn-pickup').disabled = !(o && o.status === 'READY' && o.rider_id);
  document.getElementById('btn-deliver').disabled = !(o && o.status === 'PICKED_UP');
  document.getElementById('btn-ai').disabled = !o;

  if (o) {
    document.getElementById('d-webhook-cmd').textContent =
      `python scripts/mock_payment.py --base-url ${window.location.origin} --order-id ${o.id} --amount ${o.total}`;
  }
}

document.getElementById('btn-seed').addEventListener('click', async () => {
  try {
    const { status, data, durationMs } = await api.request('/api/eval/actors', {
      method: 'POST',
      body: { riders: 1, restaurants: 1, customers: 1, near: { lat: 18.5204, lng: 73.8567 }, rider_capacity: 2 },
    });
    demo.actors = data;
    appendLog('POST /api/eval/actors', status, durationMs, `riders=1 restaurants=1 customers=1`);
    showToast('Evaluation actors provisioned', 'success');
    updateUi();
  } catch (err) {
    appendLog('POST /api/eval/actors', err.status, 0, `${err.code}: ${err.message}`);
    showToast(`${err.code}: ${err.message}`, 'error');
  }
});

document.getElementById('btn-create-order').addEventListener('click', async () => {
  const cust = demo.actors.customers[0];
  const rest = demo.actors.restaurants[0];
  try {
    const { status, data, durationMs } = await api.request('/api/orders', {
      method: 'POST',
      body: { restaurant_id: rest.id, total: 250.0, delivery_lat: 18.5280, delivery_lng: 73.8620 },
      token: cust.token,
      headers: { 'Idempotency-Key': `demo-${crypto.randomUUID()}` },
    });
    demo.order = data;
    appendLog('POST /api/orders', status, durationMs, `status=${data.status} payment=${data.payment_status}`);
    if (demo.stopSse) demo.stopSse();
    demo.stopSse = subscribeOrderTracking(data.id, cust.token, {
      onStatus: (s) => { document.getElementById('d-sse').textContent = s; },
      onEvent: (ev, payload) => {
        appendLog(`SSE:${ev}`, 200, 0, `status=${payload?.status ?? '-'}`);
        if (payload?.eta_minutes != null) document.getElementById('d-eta').textContent = `${payload.eta_minutes} min`;
        if (payload?.status && demo.order) {
          demo.order.status = payload.status;
          if (payload.rider_id) demo.order.rider_id = payload.rider_id;
          updateUi();
        }
      },
    });
    updateUi();
  } catch (err) {
    showToast(`${err.code}: ${err.message}`, 'error');
  }
});

async function refreshOrder() {
  const cust = demo.actors.customers[0];
  const { status, data, durationMs } = await api.request(`/api/orders/${demo.order.id}`, { token: cust.token });
  demo.order = data;
  appendLog('GET /api/orders/{id}', status, durationMs, `status=${data.status} payment=${data.payment_status}`);
  updateUi();
}
document.getElementById('btn-refresh-order').addEventListener('click', refreshOrder);

document.getElementById('btn-accept').addEventListener('click', async () => {
  const rest = demo.actors.restaurants[0];
  const { status, data, durationMs } = await api.request(`/api/orders/${demo.order.id}/status`, {
    method: 'POST', body: { status: 'ACCEPTED' }, token: rest.token,
  });
  demo.order = data;
  appendLog('POST /status ACCEPTED', status, durationMs, '');
  updateUi();
});

document.getElementById('btn-ready').addEventListener('click', async () => {
  const rest = demo.actors.restaurants[0];
  const { status, data, durationMs } = await api.request(`/api/orders/${demo.order.id}/status`, {
    method: 'POST', body: { status: 'READY' }, token: rest.token,
  });
  demo.order = data;
  appendLog('POST /status READY', status, durationMs, 'Queued to Redis Streams');
  updateUi();
});

document.getElementById('btn-ping').addEventListener('click', async () => {
  const rider = demo.actors.riders[0];
  const { status, durationMs } = await api.request(`/api/riders/${rider.id}/location`, {
    method: 'POST', body: { lat: 18.5206, lng: 73.8569 }, token: rider.token,
  });
  appendLog('POST /riders/{id}/location', status, durationMs, 'Rider online');
});

document.getElementById('btn-poll-accept').addEventListener('click', async () => {
  const rider = demo.actors.riders[0];
  const { status, data, durationMs } = await api.request(`/api/riders/${rider.id}/offers`, { token: rider.token });
  const off = (data.offers || []).find((o) => o.order_id === demo.order.id);
  appendLog('GET /riders/{id}/offers', status, durationMs, `found=${Boolean(off)}`);
  if (!off) { showToast('No offer yet — ensure rider pinged and wait 1-2s', 'error'); return; }
  const acc = await api.request(`/api/riders/${rider.id}/offers/${off.offer_id}/accept`, {
    method: 'POST', token: rider.token,
  });
  appendLog('POST /offers/{id}/accept', acc.status, acc.durationMs, 'Assigned');
  await refreshOrder();
});

document.getElementById('btn-pickup').addEventListener('click', async () => {
  const rider = demo.actors.riders[0];
  const { status, data, durationMs } = await api.request(`/api/orders/${demo.order.id}/status`, {
    method: 'POST', body: { status: 'PICKED_UP' }, token: rider.token,
  });
  demo.order = data;
  appendLog('POST /status PICKED_UP', status, durationMs, '');
  updateUi();
});

document.getElementById('btn-deliver').addEventListener('click', async () => {
  const rider = demo.actors.riders[0];
  const { status, data, durationMs } = await api.request(`/api/orders/${demo.order.id}/status`, {
    method: 'POST', body: { status: 'DELIVERED' }, token: rider.token,
  });
  demo.order = data;
  appendLog('POST /status DELIVERED', status, durationMs, '');
  updateUi();
});

document.getElementById('btn-ai').addEventListener('click', async () => {
  const cust = demo.actors.customers[0];
  const { status, data, durationMs } = await api.request('/api/support/ask', {
    method: 'POST', body: { order_id: demo.order.id, question: 'Where is my order?' }, token: cust.token,
  });
  appendLog('POST /api/support/ask', status, durationMs, `source=${data.source} answer="${data.answer}"`);
});
