'use strict';

// ── Configuration ─────────────────────────────────────────────────────────────────
const BRIDGE_BASE_URL = 'http://127.0.0.1:8765';
const SERVER_IP_ENDPOINT = 'http://127.0.0.1:8765/server-ip';
let _activeBaseUrl = BRIDGE_BASE_URL; // may be updated to LAN IP if localhost fails
const AUTH_KEY = 'bb_auth_token';
const BOOTSTRAP_PATH = '/bootstrap';
const PAIRING_PATH = '/message';
const DETECTION_THROTTLE_MS = 3000;
const REQUEST_TIMEOUT_MS = 5000;
const MAX_PENDING_REQUESTS = 500;
const MAX_RECONNECT_ATTEMPTS = 10;
const INITIAL_RECONNECT_DELAY_MS = 2000;
const MAX_RECONNECT_DELAY_MS = 30000;

// Headers considered safe and useful to forward to the Android bridge.
// Authorization, Cookie and other sensitive headers are deliberately excluded.
const USEFUL_REQUEST_HEADERS = new Set([
  'user-agent',
  'referer',
  'accept',
  'accept-language',
  'origin',
]);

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
/** requestId → filtered request headers captured in onBeforeSendHeaders */
const pendingRequestHeaders = new Map();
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

/** Send POST to Android server with auth. */
async function postToBridge(data) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), REQUEST_TIMEOUT_MS);

  try {
    const response = await fetch(`${_activeBaseUrl}/message`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'Authorization': `Bearer ${authToken}`,
      },
      body: JSON.stringify(data),
      signal: controller.signal,
      credentials: 'omit',
    });
    clearTimeout(timer);
    const text = await response.text();
    try {
      return { ok: response.ok, status: response.status, body: JSON.parse(text) };
    } catch {
      return { ok: response.ok, status: response.status, body: text };
    }
  } catch (err) {
    clearTimeout(timer);
    console.error('[HLS Bridge] POST failed:', err.message);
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

/** Keep only useful, non-sensitive request headers. */
function filterRequestHeaders(headers) {
  const result = {};
  for (const h of headers || []) {
    const lowerName = h.name.toLowerCase();
    if (USEFUL_REQUEST_HEADERS.has(lowerName)) {
      result[h.name] = h.value;
    }
  }
  return result;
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

/** Remember captured headers and bound the map's size. */
function storeRequestHeaders(requestId, headers) {
  if (!requestId) return;
  pendingRequestHeaders.set(requestId, headers);
  if (pendingRequestHeaders.size > MAX_PENDING_REQUESTS) {
    // Map preserves insertion order; drop the oldest entries.
    const excess = pendingRequestHeaders.size - MAX_PENDING_REQUESTS;
    let i = 0;
    for (const key of pendingRequestHeaders.keys()) {
      if (i++ >= excess) break;
      pendingRequestHeaders.delete(key);
    }
  }
}

/** Notify Android about a detected HLS stream. */
async function notifyAndroid(detail) {
  // Ignore requests directly to the Bridge server to prevent loop
  if (detail.url && (detail.url.startsWith(BRIDGE_BASE_URL) || detail.url.startsWith(_activeBaseUrl))) return;

  const streamInfo = detectHlsStream(detail);
  if (!streamInfo) return;

  const { url } = streamInfo;

  if (!shouldDetect(url)) {
    console.log('[HLS Bridge] Throttled duplicate detection for:', url);
    return;
  }

  if (!authToken) {
    // Try to auto-discover and obtain auth token
    await autoDiscoverAndAuth();
    if (!authToken) {
      console.warn('[HLS Bridge] No auth token available, skipping notification.');
      return;
    }
  }

  // Headers were captured earlier in onBeforeSendHeaders for this requestId.
  const requestHeaders = pendingRequestHeaders.get(detail.requestId) || {};
  pendingRequestHeaders.delete(detail.requestId);

  const message = {
    id: `hls_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`,
    type: 'analyze_hls',
    timestamp: Date.now(),
    payload: {
      url,
      pageUrl: detail.originUrl || detail.documentUrl || '',
      referer: requestHeaders.Referer || requestHeaders.referer || '',
      headers: requestHeaders,
      detectedBy: streamInfo.reason,
    },
  };

  console.log('[HLS Bridge] Detected HLS stream:', url, '→ sending to Android');
  const result = await postToBridge(message);
  if (result.ok) {
    console.log('[HLS Bridge] Success:', JSON.stringify(result.body));
    // Show browser notification for successful detection
    showDetectionNotification(url, result.body?.status || 'analyzing');
  } else {
    console.warn('[HLS Bridge] Failed to notify Android:', result.error || result.status);
    // If auth failed, try to re-authenticate
    if (result.status === 401 || result.status === 403) {
      console.log('[HLS Bridge] Auth failed, attempting re-authentication...');
      await autoDiscoverAndAuth();
      // Retry with new token
      const retryResult = await postToBridge(message);
      if (retryResult.ok) {
        console.log('[HLS Bridge] Retry success after re-auth:', JSON.stringify(retryResult.body));
        showDetectionNotification(url, retryResult.body?.status || 'analyzing');
      } else {
        console.warn('[HLS Bridge] Retry also failed:', retryResult.error || retryResult.status);
      }
    }
  }
}

/** Show a native browser notification when an HLS stream is detected. */
function showDetectionNotification(url, status) {
  const filename = url.split('/').pop() || url;
  const title = 'HLS Stream Detected';
  // Omit icon to avoid silent failures when icon file is missing
  const options = {
    type: 'basic',
    title: title,
    message: `${filename}\nStatus: ${status}`,
    silent: false,
    requireInteraction: false,
  };

  chrome.notifications.create(`notif_${Date.now()}`, options, (notificationId) => {
    if (chrome.runtime.lastError) {
      console.warn('[HLS Bridge] Notification creation failed:', chrome.runtime.lastError.message);
    } else {
      console.log('[HLS Bridge] Notification shown:', notificationId);
    }
  });
}

/**
 * Get the LAN IP address of the Android device from the server's /server-ip endpoint.
 * Returns null if unreachable.
 */
async function getServerIpFromEndpoint() {
  try {
    const resp = await fetch(SERVER_IP_ENDPOINT, { method: 'GET', credentials: 'omit' });
    if (!resp.ok) return null;
    const data = await resp.json();
    return data.localIP || null;
  } catch (e) {
    console.log('[HLS Bridge] Could not query /server-ip:', e.message);
    return null;
  }
}

/**
 * Try switching from localhost to the device's LAN IP address.
 * Firefox for Android blocks extensions from accessing 127.0.0.1 via restrictedDomains.
 * Returns true if the fallback URL works.
 */
async function tryLanIpFallback() {
  // First, ask the server for its actual LAN IP
  const lanIp = await getServerIpFromEndpoint();
  if (lanIp) {
    const newUrl = `http://${lanIp}:8765`;
    console.log('[HLS Bridge] Server reports LAN IP:', lanIp, '— retrying with', newUrl);
    _activeBaseUrl = newUrl;
    // Verify connectivity
    const testResp = await fetch(`${_activeBaseUrl}${BOOTSTRAP_PATH}`, {
      method: 'GET',
      credentials: 'omit',
    });
    if (testResp.ok) {
      console.log('[HLS Bridge] LAN IP fallback successful');
      return true;
    }
  }
  console.warn('[HLS Bridge] LAN IP fallback failed — no valid local network path found');
  return false;
}

/**
 * Automatic server discovery and authentication.
 * - Discovers the Android server via bootstrap endpoint
 * - Obtains credential through pairing mechanism
 * - Stores token in browser.storage.local
 * - Handles expired/invalid credentials
 * - Automatic reconnection after service restarts
 * - Falls back to device LAN IP if 127.0.0.1 is blocked by Firefox for Android
 */
async function autoDiscoverAndAuth() {
  console.log('[HLS Bridge] Attempting automatic server discovery and authentication...');
  console.log('[HLS Bridge] Connecting via:', _activeBaseUrl);

  let bootstrapResponse;
  let reachedServer = false;

  // Step 1: Try bootstrap endpoint
  try {
    bootstrapResponse = await fetch(`${_activeBaseUrl}${BOOTSTRAP_PATH}`, {
      method: 'GET',
      credentials: 'omit',
    });
    if (bootstrapResponse.ok) reachedServer = true;
  } catch (err) {
    console.log('[HLS Bridge] Localhost connection failed:', err.message);
    reachedServer = false;
  }

  // Fallback: if localhost failed and we haven't tried LAN IP yet
  if (!reachedServer && _activeBaseUrl === BRIDGE_BASE_URL) {
    console.log('[HLS Bridge] Trying LAN IP fallback...');
    const lanOk = await tryLanIpFallback();
    if (!lanOk) {
      console.error('[HLS Bridge] Auto-discovery failed: both localhost and LAN IP unreachable');
      isConnected = false;
      return false;
    }
    // Retry bootstrap with LAN URL
    try {
      bootstrapResponse = await fetch(`${_activeBaseUrl}${BOOTSTRAP_PATH}`, {
        method: 'GET',
        credentials: 'omit',
      });
      if (bootstrapResponse.ok) reachedServer = true;
    } catch (e) {
      console.error('[HLS Bridge] LAN IP request also failed:', e.message);
      isConnected = false;
      return false;
    }
  }

  if (!reachedServer || !bootstrapResponse.ok) {
    console.warn('[HLS Bridge] Bootstrap endpoint not available, status:', bootstrapResponse?.status);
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

  // Step 3: Send pairing request to Android
  const pairResponse = await fetch(`${_activeBaseUrl}/pair`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ clientNonce: pairingNonce }),
    credentials: 'omit',
  });

  if (!pairResponse.ok) {
    console.warn('[HLS Bridge] Pairing failed, status:', pairResponse.status);
    isConnected = false;
    return false;
  }

  const pairData = await pairResponse.json();
  if (!pairData.success || !pairData.credential) {
    console.warn('[HLS Bridge] Pairing response missing credential');
    isConnected = false;
    return false;
  }

  // Step 4: Store the paired credential
  authToken = pairData.credential;
  await saveToken(authToken);
  isConnected = true;
  reconnectAttempts = 0;
  console.log('[HLS Bridge] Paired successfully, auth token stored');
  return true;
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

// Capture request headers (User-Agent, Referer, Accept, …) keyed by requestId.
chrome.webRequest.onBeforeSendHeaders.addListener(
  (detail) => {
    if (detail.url && (detail.url.startsWith(BRIDGE_BASE_URL) || detail.url.startsWith(_activeBaseUrl))) return;
    storeRequestHeaders(detail.requestId, filterRequestHeaders(detail.requestHeaders));
  },
  { urls: ['<all_urls>'], types: HLS_RESOURCE_TYPES },
  ['requestHeaders']
);

// Detect from response Content-Type and URL, correlating with the captured headers.
chrome.webRequest.onHeadersReceived.addListener(
  (detail) => {
    if (detail.url && (detail.url.startsWith(BRIDGE_BASE_URL) || detail.url.startsWith(_activeBaseUrl))) return;
    notifyAndroid(detail);
  },
  { urls: ['<all_urls>'], types: HLS_RESOURCE_TYPES },
  ['responseHeaders']
);

// Clean up captured headers when a request completes or errors out.
function forgetRequest(detail) {
  pendingRequestHeaders.delete(detail.requestId);
}
chrome.webRequest.onCompleted.addListener(forgetRequest, { urls: ['<all_urls>'] });
chrome.webRequest.onErrorOccurred.addListener(forgetRequest, { urls: ['<all_urls>'] });

// Handle network connectivity changes
if (typeof window !== 'undefined' && window.addEventListener) {
  window.addEventListener('online', async () => {
    console.log('[HLS Bridge] Network online, re-establishing connection');
    await autoDiscoverAndAuth();
  });
}

// ── Init ──────────────────────────────────────────────────────────────────────────

// Initialize connection on extension load
initTokenChangeListener();

// Initial connection setup
initConnection().then(() => {
  console.log('[HLS Bridge] Initial connection setup complete');
}).catch(err => {
  console.error('[HLS Bridge] Initial connection setup failed:', err.message);
});

// ── Popup message handlers ───────────────────────────────────────────────────────

if (typeof chrome !== 'undefined' && chrome.runtime && chrome.runtime.onMessage) {
  chrome.runtime.onMessage.addListener((request, sender, sendResponse) => {
    if (request.type === 'health_check') {
      verifyTokenValidity().then(valid => {
        if (valid) {
          sendResponse({ ok: true, body: { status: 'running', port: 8765 } });
        } else {
          // Try auto-discover once more
          autoDiscoverAndAuth().then(reconnected => {
            sendResponse({ ok: !!reconnected, body: { message: !reconnected ? 'Server unreachable' : 'Re-connected' } });
          }).catch(() => sendResponse({ ok: false, body: { message: 'Connection failed' } }));
        }
      }).catch(err => sendResponse({ ok: false, body: { message: err.message } }));
      return true; // Async response
    }

    if (request.type === 'get_stream_count') {
      if (authToken) {
        fetch(`${_activeBaseUrl}/status`, {
          method: 'GET',
          headers: { 'Authorization': `Bearer ${authToken}` },
          credentials: 'omit',
        })
          .then(res => res.json())
          .then(data => sendResponse({ ok: true, body: data }))
          .catch(err => sendResponse({ ok: false, body: { message: err.message } }));
      } else {
        // No token — try auto-discover then retry
        autoDiscoverAndAuth().then(success => {
          if (success && authToken) {
            fetch(`${_activeBaseUrl}/status`, {
              method: 'GET',
              headers: { 'Authorization': `Bearer ${authToken}` },
              credentials: 'omit',
            })
              .then(res => res.json())
              .then(data => sendResponse({ ok: true, body: data }))
              .catch(err => sendResponse({ ok: false, body: { message: err.message } }));
          } else {
            sendResponse({ ok: false, body: { message: 'No auth token — server unreachable' } });
          }
        }).catch(() => sendResponse({ ok: false, body: { message: 'Auto-discovery failed' } }));
      }
      return true; // Async response
    }

    if (request.type === 'send_test_message') {
      const sendMsg = () => {
        fetch(`${_activeBaseUrl}/message`, {
          method: 'POST',
          headers: {
            'Content-Type': 'application/json',
            'Authorization': `Bearer ${authToken}`,
          },
          body: JSON.stringify({
            id: `test_${Date.now()}`,
            type: 'test',
            timestamp: Date.now(),
            payload: { message: 'Test ping from extension' }
          }),
          credentials: 'omit',
        })
          .then(res => res.json())
          .then(data => sendResponse({ ok: true, body: data }))
          .catch(err => sendResponse({ ok: false, body: { message: err.message } }));
      };
      if (authToken) {
        sendMsg();
      } else {
        autoDiscoverAndAuth().then(success => {
          if (success) sendMsg();
          else sendResponse({ ok: false, body: { message: 'No auth token' } });
        }).catch(() => sendResponse({ ok: false, body: { message: 'Auto-discovery failed' } }));
      }
      return true; // Async response
    }

    return false;
  });
}

/** Listen for token changes from pairing flow or storage. */
function initTokenChangeListener() {
  // Listen for token changes from the pairing flow or other sources
  if (typeof chrome !== 'undefined' && chrome.runtime && chrome.runtime.onMessage) {
    chrome.runtime.onMessage.addListener((request, sender, sendResponse) => {
      if (request.type === 'credential_provisioned') {
        // Credential was provisioned via the pairing flow
        authToken = request.credential;
        saveToken(authToken).then(() => {
          console.log('[HLS Bridge] Credential stored in browser.storage.local');
          isConnected = true;
          reconnectAttempts = 0;
        });
        sendResponse({ success: true });
        return true; // Keep message channel open
      }
      return false;
    });
  }
}