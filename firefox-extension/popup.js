'use strict';

// ── DOM refs ──────────────────────────────────────────────────────────────────────
const statusIndicator = document.getElementById('statusIndicator');
const statusText      = document.getElementById('statusText');
const responseArea    = document.getElementById('responseArea');
const integrationStatus = document.getElementById('integrationStatus');
const streamCountBadge  = document.getElementById('streamCountBadge');
const streamList        = document.getElementById('streamList');
const streamsSection    = document.getElementById('streamsSection');
const refreshBtn        = document.getElementById('refreshBtn');

const TIMEOUT_MS = 5000;

// ── Helpers ───────────────────────────────────────────────────────────────────────

/** Send a message to the background script and return its response. */
function sendToBackground(request, timeoutMs = TIMEOUT_MS) {
  return new Promise((resolve) => {
    const timer = setTimeout(() => {
      resolve({ ok: false, body: { message: 'Request timed out' } });
    }, timeoutMs);
    try {
      const reply = chrome.runtime.sendMessage(request, (response) => {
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

// ── Stream list rendering ─────────────────────────────────────────────────────────

function fmtTime(ts) {
  const diff = Date.now() - ts;
  if (diff < 5000) return 'just now';
  if (diff < 60_000) return `${Math.floor(diff / 1000)}s ago`;
  if (diff < 3600_000) return `${Math.floor(diff / 60_000)}m ago`;
  return new Date(ts).toLocaleTimeString();
}

function getSegmentFromUrl(url) {
  // e.g. "…/ivxf5et89v8m_h/index-v1-a1.m3u8?t=…" → ivxf5et89v8m_h
  const m = url.match(/\/([a-z0-9_]+)(?:\/|$)/i);
  return m ? m[1] : '?';
}

function renderStreams(streams) {
  streamList.innerHTML = '';
  if (!streams || streams.length === 0) {
    streamsSection.style.display = 'none';
    return;
  }
  streamsSection.style.display = 'block';

  const countEl = streamCountBadge;
  countEl.textContent = streams.length;
  countEl.style.display = 'inline-block';

  for (const s of streams) {
    const item = document.createElement('div');
    item.className = 'stream-item';

    const info = document.createElement('div');
    info.className = 'stream-info';

    const urlEl = document.createElement('div');
    urlEl.className = 'stream-url';
    urlEl.textContent = s.url;

    const meta = document.createElement('div');
    meta.className = 'stream-meta';
    // Build with textContent/appendChild — innerHTML with interpolated values
    // triggers UNSAFE_VAR_ASSIGNMENT and risks XSS if a URL contains markup.
    const tag = document.createElement('span');
    tag.className = 'tag-hls';
    tag.textContent = '🍒 HLS';
    const time = document.createElement('span');
    time.textContent = fmtTime(s.ts);
    meta.appendChild(tag);
    meta.appendChild(time);

    info.appendChild(urlEl);
    info.appendChild(meta);

    const btn = document.createElement('button');
    btn.className = 'stream-download-btn';
    btn.textContent = '⬇ Download';
    btn.addEventListener('click', () => {
      btn.disabled = true;
      btn.textContent = '📥 Opening…';
      sendToBackground({ type: 'download_hls', url: s.url }).then(r => {
        if (r.ok) {
          btn.textContent = '✓ Done';
          btn.style.background = '#2f855a';
          setTimeout(() => { btn.disabled = false; btn.textContent = '⬇ Download'; btn.style.background = ''; }, 2000);
        } else {
          btn.textContent = '✗ Fail';
          btn.style.background = '#e53e3e';
          showResponse(`Download failed: ${r.error || JSON.stringify(r)}`, 'error');
          setTimeout(() => { btn.disabled = false; btn.textContent = '⬇ Download'; btn.style.background = ''; }, 2000);
        }
      });
    });

    item.appendChild(info);
    item.appendChild(btn);
    streamList.appendChild(item);
  }
}

/** Fetch and render detected streams from background script. */
async function refreshStreams() {
  const result = await sendToBackground({ type: 'get_recent_streams' });
  if (result?.ok && result.body?.streams) {
    renderStreams(result.body.streams);
  } else {
    // Fallback: no streams found — show test stream so button works
    renderStreams([]);
  }
}

// Periodic poll (every 3s) — streams are ephemeral (60s TTL on bg side)
let streamPollInterval = null;
function startStreamPolling() {
  if (streamPollInterval) clearInterval(streamPollInterval);
  streamPollInterval = setInterval(refreshStreams, 3000);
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
      await refreshStreams();
      startStreamPolling();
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

// ── Init ──────────────────────────────────────────────────────────────────────────

let currentServerUrl = null;

document.addEventListener('DOMContentLoaded', async () => {
  // Auto-connect on load
  currentServerUrl = await findServerUrl();
  if (currentServerUrl) {
    await checkHealth();
    startStreamPolling();
  } else {
    setDisconnected('Android app not found. Start the app and try again.');
  }
});

// Wire buttons
if (refreshBtn) refreshBtn.addEventListener('click', refreshStreams);
