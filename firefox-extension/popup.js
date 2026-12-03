'use strict';

// ── DOM refs ──────────────────────────────────────────────────────────────────────
const statusIndicator = document.getElementById('statusIndicator');
const statusText      = document.getElementById('statusText');
const connectBtn      = document.getElementById('connectBtn');
const testBtn         = document.getElementById('testBtn');
const responseArea    = document.getElementById('responseArea');
const integrationStatus = document.getElementById('integrationStatus');
const streamCount     = document.getElementById('streamCount');
const serverStatus    = document.getElementById('serverStatus');
const detailsBox      = document.getElementById('detailsBox');

const TIMEOUT_MS = 5000;

// ── Helpers ───────────────────────────────────────────────────────────────────────

/** Helper: fetch with timeout for direct server calls. */
async function fetchWithTimeout(url, options = {}) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), TIMEOUT_MS);
  try {
    const res = await fetch(url, { ...options, signal: controller.signal, credentials: 'omit' });
    clearTimeout(timer);
    const text = await res.text();
    try {
      return { ok: res.ok, status: res.status, body: JSON.parse(text) };
    } catch {
      return { ok: res.ok, status: res.status, body: text };
    }
  } catch (err) {
    clearTimeout(timer);
    throw err;
  }
}

/** Get auth token from storage. */
function getAuthToken() {
  return new Promise(resolve => {
    if (typeof chrome !== 'undefined' && chrome.storage && chrome.storage.local) {
      chrome.storage.local.get(['bb_auth_token'], result => resolve(result['bb_auth_token'] || ''));
    } else {
      resolve(localStorage.getItem('bb_auth_token') || '');
    }
  });
}

/** Find the actual server URL (try localhost first, then LAN IP). */
async function findServerUrl() {
  // Try localhost first
  const localResult = await fetchWithTimeout('http://127.0.0.1:8765/health').catch(() => null);
  if (localResult?.ok) {
    console.log('[Popup] Using localhost');
    return 'http://127.0.0.1:8765';
  }

  // Fall back to LAN IP
  const lanResult = await fetchWithTimeout('http://127.0.0.1:8765/server-ip').catch(() => null);
  if (lanResult?.ok) {
    const ip = lanResult.body?.localIP;
    if (ip) {
      console.log('[Popup] Using LAN IP:', ip);
      return `http://${ip}:8765`;
    }
  }

  return null;
}

// ── UI updaters ───────────────────────────────────────────────────────────────────

function setLoading(loading) {
  statusIndicator.className = 'status-dot' + (loading ? ' loading' : '');
  statusText.textContent = loading ? 'Connecting…' : 'Checking…';
  statusText.style.color = '';
  testBtn.disabled = loading;
}

function setConnected(serverUrl) {
  statusIndicator.className = 'status-dot connected';
  statusText.textContent = 'Connected';
  statusText.style.color = 'var(--color-success)';
  testBtn.disabled = false;
  detailsBox.style.display = 'block';
  showResponse(`Integration active via ${serverUrl}`, 'success');
}

function setDisconnected(msg) {
  statusIndicator.className = 'status-dot disconnected';
  statusText.textContent = 'Disconnected';
  statusText.style.color = 'var(--color-error)';
  testBtn.disabled = true;
  detailsBox.style.display = 'none';
  showResponse(msg || 'Android app is not running or unreachable.', 'error');
}

function showResponse(content, mode = '') {
  responseArea.textContent = content;
  responseArea.className = 'response-area' + (mode ? ' ' + mode : '');
}

// ── Actions ───────────────────────────────────────────────────────────────────────

/** Check health by calling server directly. */
async function checkHealth() {
  setLoading(true);
  showResponse('', '');

  const serverUrl = await findServerUrl();
  if (!serverUrl) {
    setDisconnected('Cannot reach Android server. Make sure the app is running.');
    return;
  }

  try {
    const result = await fetchWithTimeout(`${serverUrl}/health`);
    if (result?.ok) {
      setConnected(serverUrl);
      showIntegrationStatus(result.body);
      await updateStreamCount(serverUrl);
    } else {
      setDisconnected('Health check failed');
    }
  } catch (err) {
    console.error('[Popup] Health check error:', err);
    setDisconnected('Connection error: ' + err.message);
  }
}

/** Show integration status details. */
function showIntegrationStatus(serverInfo) {
  if (!serverInfo) return;
  serverStatus.textContent = serverInfo.status || 'unknown';
  integrationStatus.textContent = 'Auto-pairing';
}

/** Update stream count by calling server directly. */
async function updateStreamCount(serverUrl) {
  if (!serverUrl) return;

  try {
    const token = await getAuthToken();
    const headers = token ? { 'Authorization': `Bearer ${token}` } : {};

    const result = await fetchWithTimeout(`${serverUrl}/status`, { headers }).catch(() => null);
    if (result?.ok && result.body) {
      const count = result.body.detectedStreams ? result.body.detectedStreams.length : 0;
      streamCount.textContent = count;
    } else {
      streamCount.textContent = '0';
    }
  } catch (e) {
    console.error('[Popup] Stream count error:', e);
    streamCount.textContent = '0';
  }
}

/** Periodically refresh the stream count. */
let pollInterval = null;
function startStreamCountPolling(serverUrl) {
  if (pollInterval) clearInterval(pollInterval);
  pollInterval = setInterval(() => {
    if (serverUrl) updateStreamCount(serverUrl);
  }, 3000);
}

/** Send a test message via direct POST. */
async function sendTestMessage(serverUrl) {
  if (!serverUrl) {
    showResponse('No server URL available', 'error');
    return;
  }

  showResponse('Sending test message...', 'info');

  try {
    const token = await getAuthToken();
    const result = await fetchWithTimeout(`${serverUrl}/message`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'Authorization': `Bearer ${token}`,
      },
      body: JSON.stringify({
        id: `test_${Date.now()}`,
        type: 'test',
        timestamp: Date.now(),
        payload: { message: 'Test ping from extension' }
      }),
    });

    if (result?.ok) {
      showResponse(JSON.stringify(result.body, null, 2), 'success');
    } else {
      showResponse(`Error: ${result?.body?.message || 'Unknown error'}`, 'error');
    }
  } catch (err) {
    console.error('[Popup] Test message error:', err);
    showResponse(`Request failed: ${err.message}`, 'error');
  }
}

// ── Init ──────────────────────────────────────────────────────────────────────────

let currentServerUrl = null;

document.addEventListener('DOMContentLoaded', async () => {
  // Auto-connect on load
  currentServerUrl = await findServerUrl();
  if (currentServerUrl) {
    await checkHealth();
    startStreamCountPolling(currentServerUrl);
  } else {
    setDisconnected('Android app not found. Start the app and try again.');
  }
});
