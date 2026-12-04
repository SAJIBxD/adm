'use strict';

// ── DOM refs ──────────────────────────────────────────────────────────────────────
const statusIndicator = document.getElementById('statusIndicator');
const statusText      = document.getElementById('statusText');
const responseArea    = document.getElementById('responseArea');
const integrationStatus = document.getElementById('integrationStatus');
const detectionToggle = document.getElementById('detectionToggle');
const floatingToggle  = document.getElementById('floatingToggle');
const openStreamsBtn  = document.getElementById('openStreamsBtn');

const TIMEOUT_MS = 5000;
const SETTINGS_DETECTION = 'bb_detection_enabled';
const SETTINGS_FLOATING = 'bb_floating_button_enabled';

// ── Helpers ───────────────────────────────────────────────────────────────────────

/** Send a message to the background script and return its response. */
function sendToBackground(request, timeoutMs = TIMEOUT_MS) {
  return new Promise((resolve) => {
    const timer = setTimeout(() => {
      resolve({ ok: false, body: { message: 'Request timed out' } });
    }, timeoutMs);
    try {
      chrome.runtime.sendMessage(request, (response) => {
        clearTimeout(timer);
        if (chrome.runtime.lastError) {
          resolve({ ok: false, body: { message: chrome.runtime.lastError.message } });
        } else {
          resolve(response || { ok: false, body: { message: 'No response' } });
        }
      });
    } catch (err) {
      clearTimeout(timer);
      resolve({ ok: false, body: { message: err.message } });
    }
  });
}

/** Find the actual server URL (localhost only — no LAN fallback). */
async function findServerUrl() {
  const result = await sendToBackground({ type: 'find_server' });
  if (result?.ok && result.body?.url) {
    console.log('[Popup] Server URL resolved:', result.body.url);
    return result.body.url;
  }
  return null;
}

// ── UI updaters ───────────────────────────────────────────────────────────────────

function setLoading(loading) {
  statusIndicator.className = 'status-dot' + (loading ? ' loading' : '');
  statusText.textContent = loading ? 'Connecting…' : 'Checking…';
  statusText.style.color = '';
}

function setConnected(serverUrl) {
  statusIndicator.className = 'status-dot connected';
  statusText.textContent = 'Connected';
  statusText.style.color = 'var(--color-success)';
  showResponse(`Integration active via ${serverUrl}`, 'success');
}

function setDisconnected(msg) {
  statusIndicator.className = 'status-dot disconnected';
  statusText.textContent = 'Disconnected';
  statusText.style.color = 'var(--color-error)';
  showResponse(msg || 'Android app is not running or unreachable.', 'error');
}

function showResponse(content, mode = '') {
  responseArea.textContent = content;
  responseArea.className = 'response-area' + (mode ? ' ' + mode : '');
}

// ── Settings toggles ─────────────────────────────────────────────────────────────

function setSwitchState(btn, enabled) {
  if (!btn) return;
  btn.setAttribute('aria-checked', enabled ? 'true' : 'false');
}

/** Load settings from storage into the toggles (detection defaults ON). */
function loadSettings() {
  try {
    chrome.storage.local.get([SETTINGS_DETECTION, SETTINGS_FLOATING], (result) => {
      setSwitchState(detectionToggle, result[SETTINGS_DETECTION] !== false);
      setSwitchState(floatingToggle, result[SETTINGS_FLOATING] !== false);
    });
  } catch (_) { /* storage unavailable — keep defaults */ }
}

function wireToggle(btn, key) {
  if (!btn) return;
  btn.addEventListener('click', () => {
    const next = btn.getAttribute('aria-checked') !== 'true';
    setSwitchState(btn, next);
    try {
      chrome.storage.local.set({ [key]: next }, () => {
        if (chrome.runtime.lastError) {
          showResponse('Could not save setting: ' + chrome.runtime.lastError.message, 'error');
        }
      });
    } catch (err) {
      showResponse('Could not save setting: ' + err.message, 'error');
    }
  });
}

// ── Actions ───────────────────────────────────────────────────────────────────────

/** Check health by asking the background script to probe the server. */
async function checkHealth() {
  setLoading(true);
  showResponse('', '');

  const serverUrl = await findServerUrl();
  if (!serverUrl) {
    setDisconnected('Cannot reach Android server. Make sure the app is running.');
    return;
  }

  try {
    const result = await sendToBackground({ type: 'health_check' });
    if (result?.ok) {
      setConnected(serverUrl);
      showIntegrationStatus(result.body);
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
  integrationStatus.textContent = 'Auto-pairing';
}

/** Open the dedicated streams page for the active tab. */
async function openStreamsPage() {
  if (openStreamsBtn) {
    openStreamsBtn.disabled = true;
    openStreamsBtn.textContent = 'Opening…';
  }
  let tabId = null;
  let pageUrl = '';
  try {
    const tabs = await new Promise((resolve) => {
      chrome.tabs.query({ active: true, currentWindow: true }, (list) => resolve(list || []));
    });
    const tab = tabs[0];
    if (tab) {
      tabId = tab.id;
      pageUrl = tab.url || '';
    }
  } catch (_) { /* tabs unavailable — page will fall back to pageUrl matching */ }

  const result = await sendToBackground({ type: 'open_streams_page', tabId, pageUrl });
  if (openStreamsBtn) {
    openStreamsBtn.disabled = false;
    openStreamsBtn.textContent = 'Open detected streams';
  }
  if (!result?.ok) {
    showResponse('Could not open streams page: ' + (result?.error || 'unknown error'), 'error');
  }
}

// ── Init ──────────────────────────────────────────────────────────────────────────

let currentServerUrl = null;

document.addEventListener('DOMContentLoaded', async () => {
  loadSettings();
  // Auto-connect on load
  currentServerUrl = await findServerUrl();
  if (currentServerUrl) {
    await checkHealth();
  } else {
    setDisconnected('Android app not found. Start the app and try again.');
  }
});

// Wire controls
wireToggle(detectionToggle, SETTINGS_DETECTION);
wireToggle(floatingToggle, SETTINGS_FLOATING);
if (openStreamsBtn) openStreamsBtn.addEventListener('click', openStreamsPage);
