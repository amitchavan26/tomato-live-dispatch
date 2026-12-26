/**
 * Authenticated fetch-based SSE client (passes Bearer token in Authorization header, never in URL).
 */
export function subscribeOrderTracking(orderId, token, { onEvent, onStatus, onError }) {
  const controller = new AbortController();
  let stopped = false;

  async function connect() {
    if (stopped) return;
    onStatus?.('CONNECTING');
    try {
      const resp = await fetch(`/api/orders/${encodeURIComponent(orderId)}/track`, {
        method: 'GET',
        headers: {
          'Authorization': `Bearer ${token}`,
          'Accept': 'text/event-stream',
        },
        signal: controller.signal,
      });

      if (!resp.ok) {
        const text = await resp.text();
        let msg = `HTTP ${resp.status}`;
        try { msg = JSON.parse(text)?.message || msg; } catch {}
        onStatus?.('ERROR');
        onError?.(resp.status, msg);
        return;
      }

      onStatus?.('LIVE');
      const reader = resp.body.getReader();
      const decoder = new TextDecoder('utf-8');
      let buffer = '';
      let eventName = 'message';
      let dataLines = [];

      while (!stopped) {
        const { value, done } = await reader.read();
        if (done) break;
        buffer += decoder.decode(value, { stream: true });
        const lines = buffer.split(/\r?\n/);
        buffer = lines.pop() ?? '';

        for (const line of lines) {
          if (line === '') {
            if (dataLines.length > 0) {
              const raw = dataLines.join('\n');
              let parsed = raw;
              try { parsed = JSON.parse(raw); } catch {}
              onEvent?.(eventName, parsed);
              if (eventName === 'delivered' || eventName === 'cancelled') {
                stopped = true;
                onStatus?.('CLOSED');
                return;
              }
              eventName = 'message';
              dataLines = [];
            }
          } else if (line.startsWith('event:')) {
            eventName = line.slice(6).trim();
          } else if (line.startsWith('data:')) {
            dataLines.push(line.slice(5).trim());
          }
        }
      }
      if (!stopped) onStatus?.('DISCONNECTED');
    } catch (err) {
      if (stopped || err.name === 'AbortError') return;
      onStatus?.('ERROR');
      onError?.(0, err.message || 'Stream disconnected');
    }
  }

  connect();

  return () => {
    stopped = true;
    controller.abort();
  };
}
