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
const authTokenInput  = document.getElementById('authToken');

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
  const storage = typeof chrome !== 'undefined' ? chrome.storage : null;
  if (storage && storage.local) {
    storage.local.set({ [AUTH_KEY]: token });
  }
  localStorage.setItem(AUTH_KEY, token);
}

/** Derive the Authorization header value for a given token. */
function authHeader(token) {
  return token.trim() ? `Bearer ${token.trim()}` : '';
}

/**
 * Perform a fetch with a timeout.
 * Returns { ok, status, body } where body is already parsed JSON when possible.
 */
async function fetchWithTimeout(url, options = {}, timeout = TIMEOUT_MS) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeout);

  try {
    const response = await fetch(url, {
      ...options,
      signal: controller.signal,
      // Browsers normally omit Authorization on cross-origin requests without
      // CORS exposing it — we include it anyway and rely on the server's
      // Access-Control-Allow-Headers responding appropriately.
      credentials: 'omit',
    });
    clearTimeout(timer);

    const text = await response.text();
    let json = null;
    try { json = JSON.parse(text); } catch (_) { /* keep raw text */ }

    return { ok: response.ok, status: response.status, body: json ?? text };
  } catch (err) {
    clearTimeout(timer);
    throw err;
  }
}

// ── UI updaters ───────────────────────────────────────────────────────────────────

function setLoading(loading) {
  statusIndicator.className = 'status-dot' + (loading ? ' loading' : '');
  statusText.textContent = loading ? 'Connecting…' : 'Disconnected';
  statusText.style.color = '';
  connectBtn.disabled = loading;
  testBtn.disabled = loading;
}

function setConnected(token) {
  statusIndicator.className = 'status-dot connected';
  statusText.textContent = 'Connected';
  statusText.style.color = 'var(--color-success)';
  connectBtn.disabled = true;
  testBtn.disabled = false;
  if (token) authTokenInput.value = token;
}

function setDisconnected(msg) {
  statusIndicator.className = 'status-dot disconnected';
  statusText.textContent = 'Disconnected';
  statusText.style.color = 'var(--color-error)';
  connectBtn.disabled = false;
  testBtn.disabled = true;
  showResponse(msg || 'Android app is not running or unreachable.', 'error');
}

function showResponse(content, mode = '') {
  responseArea.textContent = content;
  responseArea.className = 'response-area' + (mode ? ' ' + mode : '');
}

// ── Actions ───────────────────────────────────────────────────────────────────────

/** Check /health and update UI accordingly. */
async function checkHealth() {
  setLoading(true);
  showResponse('', '');

  try {
    const { ok, status, body } = await fetchWithTimeout(HEALTH_URL);
    if (ok) {
      // Extract token from response if present
      const token = (body && body.authToken) ? body.authToken : authTokenInput.value.trim();
      setConnected(token);
      if (token) setStoredToken(token);
      showResponse(JSON.stringify(body, null, 2), 'success');
    } else {
      setDisconnected(`Server returned HTTP ${status}`);
    }
  } catch (err) {
    let msg = 'Connection failed.';
    if (err.name === 'AbortError') {
      msg += ' Timed out after 5 s — Android app may not be running.';
    } else if (err.message.includes('fetch') || err.name === 'TypeError') {
      msg += ' Network error — check that the Android app\'s server is active and that Firefox has local-network access enabled (Settings → Site settings → Local network).';
    } else {
      msg += ` ${err.message}`;
    }
    setDisconnected(msg);
  } finally {
    setLoading(false);
  }
}

/** Send a test message to POST /message. */
async function sendTestMessage() {
  const token = authTokenInput.value.trim();
  if (!token) {
    showResponse('Please enter the auth token shown in the Android app.', 'error');
    return;
  }

  setStoredToken(token);
  showResponse('Sending…', 'loading');

  const payload = {
    type: 'test_message',
    id: `msg_${Date.now()}`,
    timestamp: Date.now(),
    payload: { message: 'Hello from Firefox Android' },
  };

  try {
    const { ok, status, body } = await fetchWithTimeout(MESSAGE_URL, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'Authorization': authHeader(token) },
      body: JSON.stringify(payload),
    });

    if (ok) {
      showResponse(JSON.stringify(body, null, 2), 'success');
    } else {
      showResponse(`HTTP ${status}: ${JSON.stringify(body)}`, 'error');
    }
  } catch (err) {
    let msg = 'Request failed.';
    if (err.name === 'AbortError') msg += ' Timed out.';
    else if (err.message.includes('Failed to fetch')) {
      msg += ' CORS or network error — ensure the Android app is running and Firefox has local-network permission.';
    }
    showResponse(msg, 'error');
  }
}

// ── Init ──────────────────────────────────────────────────────────────────────────

document.addEventListener('DOMContentLoaded', async () => {
  const savedToken = await getStoredToken();
  if (savedToken) authTokenInput.value = savedToken;

  connectBtn.addEventListener('click', checkHealth);
  testBtn.addEventListener('click', sendTestMessage);

  // Auto-connect on load if we have a stored token
  if (savedToken) {
    await checkHealth();
  }
});
