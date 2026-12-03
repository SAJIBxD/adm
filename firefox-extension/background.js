'use strict';

// ── Configuration ─────────────────────────────────────────────────────────────────
const BRIDGE_BASE_URL = 'http://127.0.0.1:8765';
let _activeBaseUrl = BRIDGE_BASE_URL;
const AUTH_KEY = 'bb_auth_token';
const BOOTSTRAP_PATH = '/bootstrap';
const PAIRING_PATH = '/message';
const DETECTION_THROTTLE_MS = 3000;
const REQUEST_TIMEOUT_MS = 5000;
const MAX_RECONNECT_ATTEMPTS = 10;
const INITIAL_RECONNECT_DELAY_MS = 2000;
const MAX_RECONNECT_DELAY_MS = 30000;

// Valid webRequest resource types (Firefox). 'xhr'/'fetch' are not valid names.
const HLS_RESOURCE_TYPES = [
  'main_frame', 'sub_frame', 'xmlhttprequest', 'media', 'object',
  'other', 'script', 'image', 'stylesheet', 'font',
];

// ── State ─────────────────────────────────────────────────────────────────────────
let authToken = '';
let pairingNonce = '';
/** url → timestamp of last notification */
const recentlyDetected = new Map();
/** Recently detected streams — shown in popup, kept for last 60s */
const lastDetectedStreams = [];
const STREAM_DISPLAY_TTL_MS = 60_000;
// Track connection state
let isConnected = false;
let reconnectAttempts = 0;
// Background script lifecycle tracking
let lastSuspensionTime = 0;

// ── Helpers ───────────────────────────────────────────────────────────────────────

/** Load stored auth token from browser.storage.local. */
function loadToken() {
  return new Promise(resolve => {
    const storage = typeof chrome !== 'undefined' ? chrome.storage : null;
    if (storage && storage.local) {
      storage.local.get([AUTH_KEY], result => resolve(result[AUTH_KEY] || ''));
    } else {
      resolve(localStorage.getItem(AUTH_KEY) || '');
    }
  });
}

/** Save auth token to browser.storage.local. */
function saveToken(token) {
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

/** Save pairing nonce to browser.storage.local. */
function savePairingNonce(nonce) {
  return new Promise(resolve => {
    const storage = typeof chrome !== 'undefined' ? chrome.storage : null;
    if (storage && storage.local) {
      storage.local.set({ 'bb_pairing_nonce': nonce }, () => resolve(nonce));
    } else {
      localStorage.setItem('bb_pairing_nonce', nonce);
      resolve(nonce);
    }
  });
}

/** Load pairing nonce from browser.storage.local. */
function loadPairingNonce() {
  return new Promise(resolve => {
    const storage = typeof chrome !== 'undefined' ? chrome.storage : null;
    if (storage && storage.local) {
      storage.local.get(['bb_pairing_nonce'], result => resolve(result['bb_pairing_nonce'] || ''));
    } else {
      resolve(localStorage.getItem('bb_pairing_nonce') || '');
    }
  });
}

/** Send a GET request to the Android server with auth token. */
async function getFromBridge(path) {
  if (!authToken) return { ok: false, error: 'No auth token available' };
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), REQUEST_TIMEOUT_MS);
  try {
    const response = await fetch(`${_activeBaseUrl}${path}`, {
      method: 'GET',
      headers: { 'Authorization': `Bearer ${authToken}` },
      credentials: 'omit',
      signal: controller.signal,
    });
    clearTimeout(timer);
    if (!response.ok) return { ok: false, status: response.status };
    const text = await response.text();
    try {
      return { ok: true, status: response.status, body: JSON.parse(text) };
    } catch {
      return { ok: true, status: response.status, body: text };
    }
  } catch (err) {
    clearTimeout(timer);
    console.error('[HLS Bridge] GET failed:', err.message);
    return { ok: false, error: err.message };
  }
}

/** Check if a request looks like an HLS stream. */
function isHlsRequest(detail) {
  return detectHlsStream(detail) !== null;
}

/** Try to extract the stream URL from a response or request. */
function detectHlsStream(detail) {
  const url = detail.url || '';
  // Guard against bridge traffic on either localhost or LAN URL
  if (!url || url.startsWith(BRIDGE_BASE_URL) || url.startsWith(_activeBaseUrl)) return null;

  // Check URL for .m3u8 (matches .m3u8 followed by ?, #, or end of string)
  if (/\.m3u8(?:[?#]|$)/i.test(url)) {
    return { url, reason: 'URL contains .m3u8' };
  }

  // Check response headers for HLS Content-Type
  const contentType = (detail.responseHeaders || [])
    .find(h => h.name && h.name.toLowerCase() === 'content-type')?.value || '';

  if (/(?:application|video|audio)\/(?:x-mpegurl|vnd\.apple\.mpegurl|mpegurl)/i.test(contentType)) {
    return { url, reason: 'Content-Type is HLS' };
  }

  return null;
}

/**
 * Throttle: allow at most one detection per URL within DETECTION_THROTTLE_MS.
 * Returns true if the URL should be reported now.
 */
function shouldDetect(url) {
  const now = Date.now();
  for (const [key, timestamp] of recentlyDetected) {
    if (now - timestamp > DETECTION_THROTTLE_MS) {
      recentlyDetected.delete(key);
    }
  }
  if (recentlyDetected.has(url)) return false;
  recentlyDetected.set(url, now);
  return true;
}

/** Notify Android about a detected HLS stream — purely local tracking now; no POST needed. */
function notifyAndroid(detail) {
  // Ignore requests directly to the Bridge server to prevent loop
  if (detail.url && (detail.url.startsWith(BRIDGE_BASE_URL) || detail.url.startsWith(_activeBaseUrl))) return;

  const streamInfo = detectHlsStream(detail);
  if (!streamInfo) return;

  const { url } = streamInfo;

  if (!shouldDetect(url)) {
    console.log('[HLS Bridge] Throttled duplicate detection for:', url);
    return;
  }

  console.log('[HLS Bridge] Detected HLS stream:', url);

  // Track in recent streams list (keep last 60s of entries for popup display)
  lastDetectedStreams.push({ url, ts: Date.now() });
  while (lastDetectedStreams.length > 0 && Date.now() - lastDetectedStreams[0].ts > STREAM_DISPLAY_TTL_MS) {
    lastDetectedStreams.shift();
  }
}

/**
 * Automatic server discovery and authentication.
 * - Discovers the Android server via bootstrap endpoint
 * - Obtains credential through pairing mechanism
 * - Stores token in browser.storage.local
 * - Handles expired/invalid credentials
 * - Automatic reconnection after service restarts
 */
async function autoDiscoverAndAuth() {
  console.log('[HLS Bridge] Attempting automatic server discovery and authentication...');
  console.log('[HLS Bridge] Connecting via:', _activeBaseUrl);

  let bootstrapResponse;

  try {
    bootstrapResponse = await fetch(`${_activeBaseUrl}${BOOTSTRAP_PATH}`, {
      method: 'GET',
      credentials: 'omit',
    });
    if (!bootstrapResponse.ok) throw new Error(`Bootstrap returned ${bootstrapResponse.status}`);
  } catch (err) {
    console.warn('[HLS Bridge] Bootstrap failed:', err.message);
    isConnected = false;
    return false;
  }

  const bootstrapData = await bootstrapResponse.json();
  console.log('[HLS Bridge] Bootstrap response:', bootstrapData);

  // Step 2: Use pairingNonce from bootstrap if provided, or load/generate one
  if (bootstrapData && bootstrapData.pairingNonce) {
    pairingNonce = bootstrapData.pairingNonce;
    await savePairingNonce(pairingNonce);
    console.log('[HLS Bridge] Received pairing nonce from bootstrap');
  } else if (!pairingNonce) {
    pairingNonce = await loadPairingNonce();
    if (!pairingNonce) {
      pairingNonce = `client_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`;
      await savePairingNonce(pairingNonce);
      console.log('[HLS Bridge] Generated client nonce for pairing');
    }
  }

  // Step 3: Tell Android about the pending pair request (triggers notification)
  try {
    const initResponse = await fetch(`${_activeBaseUrl}/pair/init`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ clientNonce: pairingNonce }),
      credentials: 'omit',
    });
    if (initResponse.ok) {
      console.log('[HLS Bridge] Pair init sent — awaiting user approval on Android...');
    } else {
      console.warn('[HLS Bridge] Pair init failed:', initResponse.status);
    }
  } catch (err) {
    console.warn('[HLS Bridge] Pair init error:', err.message);
  }

  // Step 4: Poll /pair until user approves (with exponential backoff)
  // Max ~30 seconds of retries (6 attempts × ~5s interval)
  const MAX_PAIR_RETRIES = 6;
  for (let attempt = 0; attempt < MAX_PAIR_RETRIES; attempt++) {
    await new Promise(r => setTimeout(r, 5000)); // Wait for user to see & tap notification

    try {
      const pairResponse = await fetch(`${_activeBaseUrl}/pair`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ clientNonce: pairingNonce }),
        credentials: 'omit',
      });

      if (pairResponse.ok) {
        const pairData = await pairResponse.json();
        if (pairData.success && pairData.credential) {
          authToken = pairData.credential;
          await saveToken(authToken);
          isConnected = true;
          reconnectAttempts = 0;
          console.log('[HLS Bridge] Paired successfully!');
          return true;
        }
      }

      if (pairResponse.status !== 401 && pairResponse.status !== 403) {
        console.log('[HLS Bridge] Pair succeeded with status', pairResponse.status);
        const pairData = await pairResponse.json().catch(() => null);
        if (pairData?.credential) {
          authToken = pairData.credential;
          await saveToken(authToken);
          isConnected = true;
          reconnectAttempts = 0;
          return true;
        }
      }

      console.log(`[HLS Bridge] Pair not yet approved (attempt ${attempt + 1}/${MAX_PAIR_RETRIES}), status: ${pairResponse.status}`);
    } catch (err) {
      console.warn(`[HLS Bridge] Pair attempt ${attempt + 1} failed:`, err.message);
    }
  }

  console.warn('[HLS Bridge] Pairing timeout — user did not approve within timeframe');
  isConnected = false;
  return false;
}

/** Initialize connection on extension load. */
async function initConnection() {
  // Load stored token
  const savedToken = await loadToken();
  authToken = savedToken;
  console.log('[HLS Bridge] Extension loaded. Auth token:', !!authToken ? 'already stored' : 'not stored');

  // Attempt auto-discovery
  if (!authToken) {
    console.log('[HLS Bridge] No stored token, attempting auto-discovery...');
    await autoDiscoverAndAuth();
  } else {
    // Verify the token is still valid by checking the health endpoint
    await verifyTokenValidity();
  }

  // Listen for storage changes (credential updates from pairing flow)
  if (typeof chrome !== 'undefined' && chrome.storage) {
    chrome.storage.onChanged.addListener((changes, namespace) => {
      if (changes[AUTH_KEY]) {
        authToken = changes[AUTH_KEY].newValue || '';
        console.log('[HLS Bridge] Auth token updated from storage');
        // Reset connection state to re-verify
        isConnected = false;
        reconnectAttempts = 0;
      }
      if (changes['bb_pairing_nonce']) {
        pairingNonce = changes['bb_pairing_nonce'].newValue || '';
        console.log('[HLS Bridge] Pairing nonce updated');
      }
    });
  }
}

/** Verify that the stored token is still valid. Returns true if connected. */
async function verifyTokenValidity() {
  if (!authToken) return false;

  try {
    const response = await fetch(`${_activeBaseUrl}/health`, {
      method: 'GET',
      credentials: 'omit',
    });
    // /health doesn't require auth, so we can always reach it
    // If the server is running, the token may still be valid
    isConnected = true;
    reconnectAttempts = 0;
    console.log('[HLS Bridge] Token verified, connection active');
    return true;
  } catch (err) {
    console.warn('[HLS Bridge] Token verification failed, attempting re-auth:', err.message);
    // Token may be invalid, try auto-discovery
    authToken = '';
    const reconnected = await autoDiscoverAndAuth();
    return reconnected;
  }
}

/** Exponential backoff reconnection. */
function scheduleReconnect() {
  if (reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) {
    console.warn('[HLS Bridge] Max reconnection attempts reached, giving up');
    return;
  }

  const delay = Math.min(
    INITIAL_RECONNECT_DELAY_MS * Math.pow(2, reconnectAttempts),
    MAX_RECONNECT_DELAY_MS
  );

  console.log(`[HLS Bridge] Scheduling reconnection in ${delay}ms (attempt ${reconnectAttempts + 1})`);
  reconnectAttempts++;

  setTimeout(async () => {
    await autoDiscoverAndAuth();
    if (authToken) {
      // Try to notify about any pending detections
      console.log('[HLS Bridge] Reconnected successfully');
    } else {
      scheduleReconnect(); // Try again
    }
  }, delay);
}

// ── Background listeners ─────────────────────────────────────────────────────────

// Early detection: catch .m3u8 requests immediately on request initiation.
chrome.webRequest.onBeforeRequest.addListener(
  (detail) => {
    if (detail.url && !detail.url.startsWith(BRIDGE_BASE_URL) && !detail.url.startsWith(_activeBaseUrl) && /\.m3u8(?:[?#]|$)/i.test(detail.url)) {
      notifyAndroid(detail);
    }
  },
  { urls: ['<all_urls>'], types: HLS_RESOURCE_TYPES }
);

// Detect from response Content-Type and URL.
chrome.webRequest.onHeadersReceived.addListener(
  (detail) => {
    if (detail.url && (detail.url.startsWith(BRIDGE_BASE_URL) || detail.url.startsWith(_activeBaseUrl))) return;
    notifyAndroid(detail);
  },
  { urls: ['<all_urls>'], types: HLS_RESOURCE_TYPES },
  ['responseHeaders']
);

// Handle network connectivity changes
if (typeof window !== 'undefined' && window.addEventListener) {
  window.addEventListener('online', async () => {
    console.log('[HLS Bridge] Network online, re-establishing connection');
    await autoDiscoverAndAuth();
  });
}

// ── Init ──────────────────────────────────────────────────────────────────────────

// Initial connection setup
initConnection().then(() => {
  console.log('[HLS Bridge] Initial connection setup complete');
}).catch(err => {
  console.error('[HLS Bridge] Initial connection setup failed:', err.message);
});

// ── Popup message handlers ───────────────────────────────────────────────────────

if (typeof chrome !== 'undefined' && chrome.runtime && chrome.runtime.onMessage) {
  chrome.runtime.onMessage.addListener((request, sender, sendResponse) => {
    // Allow responses to persist beyond the listener scope (required for async replies)
    let sent = false;
    const wrapSend = (resp) => {
      if (!sent) { sent = true; sendResponse(resp); }
    };

    if (request.type === 'find_server') {
      // Probe the known server port and return the reachable URL
      verifyTokenValidity()
        .then(valid => {
          if (valid) {
            wrapSend({ ok: true, body: { url: _activeBaseUrl } });
          } else {
            autoDiscoverAndAuth().then(reconnected => {
              wrapSend({
                ok: !!reconnected,
                body: reconnected ? { url: _activeBaseUrl } : { url: null }
              });
            }).catch(() => wrapSend({ ok: false, body: { url: null } }));
          }
        })
        .catch(err => wrapSend({ ok: false, body: { message: err.message } }));
      return true; // async
    }

    if (request.type === 'health_check') {
      verifyTokenValidity().then(valid => {
        if (valid) {
          wrapSend({ ok: true, body: { status: 'running', port: 8765 } });
        } else {
          autoDiscoverAndAuth().then(reconnected => {
            wrapSend({ ok: !!reconnected, body: { message: !reconnected ? 'Server unreachable' : 'Re-connected' } });
          }).catch(() => wrapSend({ ok: false, body: { message: 'Connection failed' } }));
        }
      }).catch(err => wrapSend({ ok: false, body: { message: err.message } }));
      return true; // async
    }

    if (request.type === 'get_stream_count') {
      // Query all content scripts for their known HLS URLs first.
      // Falls back to server only when no content scripts respond.
      chrome.tabs.query({}, tabs => {
        const results = [];
        let done = false;

        function sendToTab(tabId) {
          chrome.tabs.sendMessage(tabId, { type: 'get_video_urls' }, resp => {
            if (chrome.runtime.lastError) return; // tab not ready or no CS installed
            if (resp && Array.isArray(resp.urls)) {
              results.push(...resp.urls);
            }
            if (results.length > 0 || tabs.every(t => t.id === tabId)) {
              done = true;
              wrapSend({ ok: true, body: { detectedStreams: results } });
            }
          });
        }

        tabs.forEach(sendToTab);

        // Fallback: ask the Android server after a short delay if no tabs responded
        setTimeout(() => {
          if (!done) {
            getFromBridge('/status')
              .then(r => wrapSend(r))
              .catch(() => wrapSend({ ok: false, body: { detectedStreams: [] } }));
          }
        }, 800);
      });
      return true; // async
    }

    if (request.type === 'credential_provisioned') {
      authToken = request.credential;
      saveToken(authToken).then(() => {
        isConnected = true;
        reconnectAttempts = 0;
      });
      wrapSend({ success: true });
      return true;
    }

    if (request.type === 'download_hls') {
      // Open the HLS stream URL directly in a new tab — no POST to Android needed.
      const url = request.url || '';
      if (!url) {
        wrapSend({ ok: false, error: 'No URL provided' });
        return true;
      }
      chrome.tabs.create({ url, active: true }, tab => {
        if (chrome.runtime.lastError) {
          wrapSend({ ok: false, error: chrome.runtime.lastError.message });
        } else {
          console.log('[HLS Bridge] Opened stream in new tab:', url);
          wrapSend({ ok: true });
        }
      });
      return true;
    }

    // ── Get recently detected HLS streams for popup display ─────────────────────
    if (request.type === 'get_recent_streams') {
      const now = Date.now();
      const streams = lastDetectedStreams
        .filter(s => now - s.ts <= STREAM_DISPLAY_TTL_MS)
        .map(s => ({ url: s.url, ts: s.ts }));
      wrapSend({ ok: true, body: { streams } });
      return true;
    }

    return false;
  });
}