'use strict';

// ── Endpoints (match Android ServerService defaults) ─────────────────────────────
const HEALTH_URL = 'http://127.0.0.1:8765/health';
const MESSAGE_URL = 'http://127.0.0.1:8765/message';
const STATUS_URL = 'http://127.0.0.1:8765/status';
const TIMEOUT_MS = 5000;

// Must match AUTH_KEY in background.js so the background script sees the token.
const AUTH_KEY = 'bb_auth_token';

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

// ── Helpers ───────────────────────────────────────────────────────────────────────

/** Returns the stored auth token, or empty string if none. */
function getStoredToken() {
  return new Promise(resolve => {
    const storage = typeof chrome !== 'undefined' ? chrome.storage : null;
    if (storage && storage.local) {
      storage.local.get([AUTH_KEY], result => resolve(result[AUTH_KEY] || ''));
    } else {
      resolve(localStorage.getItem(AUTH_KEY) || '');
    }
  });
}

/** Persist an auth token. */
function setStoredToken(token) {
  return new Promise(resolve => {
    const storage = typeof chrome !== 'undefined' ? chrome.storage : null;
    if (storage && storage.local) {
      storage.local.set({ [AUTH_KEY]: token }, () => resolve(token));
    } else {
      localStorage.setItem(AUTH_KEY, token);
      resolve(token);
    }
  });
}

/** Derive the Authorization header value for a given token. */
function authHeader(token) {
  return token.trim() ? `Bearer ${token.trim()}` : '';
}

/** Helper: fetch with timeout and JSON/text response parsing. */
async function fetchWithTimeout(url, options = {}) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), TIMEOUT_MS);
  try {
    const res = await fetch(url, { ...options, signal: controller.signal });
    clearTimeout(timer);
    const text = await res.text();
    let body;
    try {
      body = JSON.parse(text);
    } catch {
      body = text;
    }
    return { ok: res.ok, status: res.status, body };
  } catch (err) {
    clearTimeout(timer);
    throw err;
  }
}

// ── UI updaters ───────────────────────────────────────────────────────────────────

function setLoading(loading) {
  statusIndicator.className = 'status-dot' + (loading ? ' loading' : '');
  statusText.textContent = loading ? 'Connecting…' : 'Checking…';
  statusText.style.color = '';
  // connectBtn.disabled = loading;  // Removed - auto-connect workflow
  testBtn.disabled = loading;
}

async function pollHealth(retries = 5, delayMs = 800) {
  for (let i = 0; i < retries; i++) {
    try {
      const { ok, status, body } = await fetchWithTimeout(HEALTH_URL);
      if (ok) {
        setConnected();
        showIntegrationStatus(body);
        showResponse(JSON.stringify(body, null, 2), 'success');
        return;
      }
      // Server responded but returned error — keep trying briefly
      await new Promise(r => setTimeout(r, delayMs));
    } catch (err) {
      // Connection refused / timeout — server may still be starting up
      if (i < retries - 1) {
        await new Promise(r => setTimeout(r, delayMs));
      } else {
        let msg = 'Server unreachable.';
        if (err.name === 'AbortError') {
          msg += ' Timed out — Android app may not be running.';
        } else if (err.message && err.message.includes('Failed to fetch')) {
          msg += ' Network error — ensure Firefox has local-network access enabled.';
        }
        setDisconnected(msg);
      }
    }
  }
}

function setConnected() {
  statusIndicator.className = 'status-dot connected';
  statusText.textContent = 'Connected';
  statusText.style.color = 'var(--color-success)';
  // connectBtn.disabled = true;  // Removed - auto-connect workflow
  testBtn.disabled = false;
  detailsBox.style.display = 'block';
  showResponse('Integration active - HLS detection running.', 'success');
}

function setDisconnected(msg) {
  statusIndicator.className = 'status-dot disconnected';
  statusText.textContent = 'Disconnected';
  statusText.style.color = 'var(--color-error)';
  // connectBtn.disabled = false;  // Removed - auto-connect workflow
  testBtn.disabled = true;
  detailsBox.style.display = 'none';
  showResponse(msg || 'Android app is not running or unreachable.', 'error');
}

function showResponse(content, mode = '') {
  responseArea.textContent = content;
  responseArea.className = 'response-area' + (mode ? ' ' + mode : '');
}

// ── Actions ───────────────────────────────────────────────────────────────────────

/** Check /health and update UI accordingly. Uses retry polling for reliability. */
async function checkHealth() {
  setLoading(true);
  showResponse('', '');
  await pollHealth();
}

/** Show integration status details. */
function showIntegrationStatus(serverInfo) {
  if (!serverInfo) return;

  // Update server status
  serverStatus.textContent = serverInfo.status || 'unknown';

  // Update integration status (show auto-pairing status)
  integrationStatus.textContent = 'Auto-pairing';

  // Update stream count from background script
  updateStreamCount();
}

/** Update the detected stream count. */
async function updateStreamCount() {
  try {
    // Try to get stream count from the bridge
    const { ok, body } = await fetchWithTimeout(`${STATUS_URL}`, { credentials: 'omit' });
    if (ok && body) {
      const count = body.detectedStreams ? body.detectedStreams.length : 0;
      streamCount.textContent = count;
    } else {
      streamCount.textContent = '0';
    }
  } catch (e) {
    streamCount.textContent = '0';
  }
}

/** Periodically refresh the stream count so the popup stays current. */
function startStreamCountPolling() {
  setInterval(async () => {
    await updateStreamCount();
  }, 3000);
}

/** Send a test message to POST /message. */
async function sendTestMessage() {
  showResponse('Sending test message...', 'info');

  try {
    const token = await getStoredToken();
    const headers = { 'Content-Type': 'application/json' };
    if (token) {
      headers['Authorization'] = `Bearer ${token}`;
    }

    const { ok, status, body } = await fetchWithTimeout(MESSAGE_URL, {
      method: 'POST',
      headers,
      body: JSON.stringify({
        id: `test_${Date.now()}`,
        type: 'test',
        timestamp: Date.now(),
        payload: { message: 'Test ping from extension' }
      }),
      credentials: 'omit',
    });

    if (ok) {
      showResponse(JSON.stringify(body, null, 2), 'success');
    } else {
      showResponse(`HTTP ${status}: ${JSON.stringify(body)}`, 'error');
    }
  } catch (err) {
    let msg = 'Request failed.';
    if (err.name === 'AbortError') msg += ' Timed out.';
    else if (err.message && err.message.includes('Failed to fetch')) {
      msg += ' CORS or network error — ensure the Android app is running.';
    } else {
      msg += ` ${err.message || err}`;
    }
    showResponse(msg, 'error');
  }
}

// ── Init ──────────────────────────────────────────────────────────────────────────

document.addEventListener('DOMContentLoaded', async () => {
  if (testBtn) {
    testBtn.addEventListener('click', sendTestMessage);
  }

  // Auto-connect on load - no manual token entry needed
  await checkHealth();
  // Poll stream count every 3s so popup stays up-to-date
  startStreamCountPolling();
});