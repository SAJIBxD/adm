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

/** Send a message to the background script and return the response. */
async function sendToBackground(message) {
  return new Promise((resolve, reject) => {
    if (typeof chrome !== 'undefined' && chrome.runtime && chrome.runtime.sendMessage) {
      chrome.runtime.sendMessage(message, (response) => {
        if (chrome.runtime.lastError) {
          reject(new Error(chrome.runtime.lastError.message));
        } else {
          resolve(response);
        }
      });
    } else {
      reject(new Error('chrome.runtime not available'));
    }
  });
}

/** Helper: fetch with timeout for direct server calls (fallback). */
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
  testBtn.disabled = loading;
}

function setConnected() {
  statusIndicator.className = 'status-dot connected';
  statusText.textContent = 'Connected';
  statusText.style.color = 'var(--color-success)';
  testBtn.disabled = false;
  detailsBox.style.display = 'block';
  showResponse('Integration active. HLS detection running.', 'success');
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

/** Ask background script for health check. */
async function checkHealth() {
  setLoading(true);
  showResponse('', '');
  try {
    const response = await sendToBackground({ type: 'health_check' });
    if (response?.ok) {
      setConnected();
      showIntegrationStatus(response.body);
      await updateStreamCount();
    } else {
      setDisconnected(response?.body?.message || 'Health check failed');
    }
  } catch (err) {
    console.error('[Popup] Health check error:', err);
    setDisconnected('Background script not responding. Extension may need to be reinstalled.');
  }
}

/** Show integration status details. */
function showIntegrationStatus(serverInfo) {
  if (!serverInfo) return;
  serverStatus.textContent = serverInfo.status || 'unknown';
  integrationStatus.textContent = 'Auto-pairing';
}

/** Ask background script for stream count. */
async function updateStreamCount() {
  try {
    const response = await sendToBackground({ type: 'get_stream_count' });
    if (response?.ok && response.body) {
      const count = response.body.detectedStreams ? response.body.detectedStreams.length : 0;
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

/** Send a test message via background script. */
async function sendTestMessage() {
  showResponse('Sending test message...', 'info');
  try {
    const response = await sendToBackground({ type: 'send_test_message' });
    if (response?.ok) {
      showResponse(JSON.stringify(response.body, null, 2), 'success');
    } else {
      showResponse(`Error: ${response?.body?.message || 'Unknown error'}`, 'error');
    }
  } catch (err) {
    console.error('[Popup] Test message error:', err);
    showResponse(`Request failed: ${err.message}`, 'error');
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