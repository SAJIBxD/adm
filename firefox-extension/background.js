'use strict';

// ── Configuration ─────────────────────────────────────────────────────────────────
const BRIDGE_BASE_URL = 'http://127.0.0.1:8765';
let _activeBaseUrl = BRIDGE_BASE_URL;
const AUTH_KEY = 'bb_auth_token';
const BOOTSTRAP_PATH = '/bootstrap';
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
/** requestId → filtered request headers captured in onBeforeSendHeaders */
const pendingRequestHeaders = new Map();
const MAX_PENDING_REQUESTS = 500;
// Track connection state
let isConnected = false;
let reconnectAttempts = 0;
/** Stream entry TTL for popup display (60 s) — longer than throttle window */
const STREAM_DISPLAY_TTL_MS = 60_000;
/** Recently detected streams for popup display — kept for STREAM_DISPLAY_TTL_MS */
const displayedStreams = [];

// ── Settings (chrome.storage.local, toggled from the popup) ─────────────────────
const SETTINGS_DETECTION = 'bb_detection_enabled';
const SETTINGS_FLOATING = 'bb_floating_button_enabled';
/** Stream detection is on unless the user explicitly turned it off. */
let detectionEnabled = true;
/** Floating button preference (read by content.js too; kept here for messages). */
let floatingButtonEnabled = true;

function loadSettings() {
  return new Promise(resolve => {
    try {
      if (typeof chrome === 'undefined' || !chrome.storage || !chrome.storage.local) {
        resolve();
        return;
      }
      chrome.storage.local.get([SETTINGS_DETECTION, SETTINGS_FLOATING], result => {
        detectionEnabled = result[SETTINGS_DETECTION] !== false;
        floatingButtonEnabled = result[SETTINGS_FLOATING] !== false;
        resolve();
      });
    } catch (_) { resolve(); }
  });
}

// Keep the in-memory flags in sync when the popup toggles a setting. Content
// scripts read storage directly, so no tab broadcast is needed here.
try {
  if (typeof chrome !== 'undefined' && chrome.storage && chrome.storage.onChanged) {
    chrome.storage.onChanged.addListener((changes, area) => {
      if (area !== 'local') return;
      if (SETTINGS_DETECTION in changes) detectionEnabled = changes[SETTINGS_DETECTION].newValue !== false;
      if (SETTINGS_FLOATING in changes) floatingButtonEnabled = changes[SETTINGS_FLOATING].newValue !== false;
    });
  }
} catch (_) { /* storage unavailable — keep defaults */ }

// ── Safe headers to forward (exclude Authorization, Cookie, credentials) ──────────
const SAFE_REQUEST_HEADERS = new Set([
  'user-agent',
  'referer',
  'accept',
  'accept-language',
  'origin',
]);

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

/** Send POST to Android server with Bearer auth and JSON body. Returns {ok, status?, error?}. */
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
  // Guard against bridge traffic on localhost only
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
    if (SAFE_REQUEST_HEADERS.has(lowerName)) {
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

/** Remember captured headers keyed by requestId, cap map size. */
function storeRequestHeaders(requestId, headers) {
  if (!requestId) return;
  pendingRequestHeaders.set(requestId, headers);
  if (pendingRequestHeaders.size > MAX_PENDING_REQUESTS) {
    const excess = pendingRequestHeaders.size - MAX_PENDING_REQUESTS;
    let i = 0;
    for (const key of pendingRequestHeaders.keys()) {
      if (i++ >= excess) break;
      pendingRequestHeaders.delete(key);
    }
  }
}

/** Show a native browser notification when an HLS stream is detected. */
function showDetectionNotification(url, status) {
  if (typeof chrome.notifications?.create !== 'function') return; // unavailable on some platforms
  const filename = url.split('/').pop() || url;
  const options = {
    type: 'basic',
    title: 'HLS Stream Detected',
    message: `${filename}\nStatus: ${status}`,
  };
  try {
    const created = chrome.notifications.create(`notif_${Date.now()}`, options, (notificationId) => {
      if (chrome.runtime.lastError) {
        console.warn('[HLS Bridge] Notification creation failed:', chrome.runtime.lastError.message);
      } else {
        console.log('[HLS Bridge] Notification shown:', notificationId);
      }
    });
    if (created && typeof created.catch === 'function') {
      created.catch(err => console.warn('[HLS Bridge] Notification creation failed:', err.message));
    }
  } catch (err) {
    console.warn('[HLS Bridge] Notification skipped:', err.message);
  }
}

/**
 * Send an analyze_hls request to Android and record the result for the popup.
 * Shared by webRequest-driven detection and content-script captured URLs.
 * Returns true when Android accepted the request.
 */
async function reportHlsUrl(url, payloadExtras) {
  if (!authToken) {
    // Try to auto-discover and obtain auth token before sending
    const connected = await autoDiscoverAndAuth();
    if (!connected) {
      console.warn('[HLS Bridge] No auth token — cannot notify Android');
      return false;
    }
  }

  const message = {
    id: `hls_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`,
    type: 'analyze_hls',
    timestamp: Date.now(),
    payload: {
      url,
      pageUrl: payloadExtras.pageUrl || '',
      referer: payloadExtras.referer || '',
      headers: payloadExtras.headers || {},
      detectedBy: payloadExtras.detectedBy || 'unknown',
    },
  };

  console.log('[HLS Bridge] Detected HLS stream:', url, '→ analyzing via Android');
  let result = await postToBridge(message);
  // If auth failed, re-authenticate and retry once
  if (!result.ok && (result.status === 401 || result.status === 403)) {
    console.log('[HLS Bridge] Auth failed, attempting re-authentication...');
    if (await autoDiscoverAndAuth()) {
      result = await postToBridge(message);
    }
  }
  if (!result.ok) {
    console.warn('[HLS Bridge] Failed to notify Android:', result.error || result.status);
    return false;
  }

  console.log('[HLS Bridge] Analyze result:', JSON.stringify(result.body));
  showDetectionNotification(url, result.body?.status || 'analyzing');
  groupedCountCache.clear(); // a new detection changes the grouped count
  // One entry per URL: a playlist captured from multiple sources (webRequest
  // + content-script fetch/XHR) must not appear as duplicate detections.
  const existing = displayedStreams.find(s => s.url === url);
  if (existing) {
    existing.ts = Date.now();
    if (existing.tabId == null && payloadExtras.tabId != null) existing.tabId = payloadExtras.tabId;
  } else {
    displayedStreams.push({ url, ts: Date.now(), tabId: payloadExtras.tabId });
  }
  while (displayedStreams.length > 0 && Date.now() - displayedStreams[0].ts > STREAM_DISPLAY_TTL_MS) {
    displayedStreams.shift();
  }
  notifyTabStreamCount(payloadExtras.tabId);
  return true;
}

/** Live detected streams for a tab (pruned to TTL), newest last. */
function streamsForTab(tabId) {
  const now = Date.now();
  while (displayedStreams.length > 0 && now - displayedStreams[0].ts > STREAM_DISPLAY_TTL_MS) {
    displayedStreams.shift();
  }
  if (tabId == null) return [];
  return displayedStreams.filter(s => s.tabId === tabId);
}

/**
 * Per-stream entries for a tab, merging Android's /status detections (the
 * source of quality/track metadata) with the locally captured URLs (so
 * detection still shows up while the bridge is unreachable). Shared by
 * get_tab_streams and the badge count.
 * @returns {Promise<{out: object[], bridgeOk: boolean}>}
 */
async function collectTabStreamEntries(tabId, pageUrl) {
  const local = streamsForTab(tabId).map(s => ({ url: s.url, ts: s.ts }));
  const localUrls = new Set(local.map(s => s.url));
  // Android persists detections in Room; the extension's local TTL is only
  // 60 s. Also match Android streams by the page URL (fragment-insensitive)
  // so they stay listed on the streams page past that window.
  const samePage = (a, b) => a && b &&
    a.replace(/#.*$/, '') === b.replace(/#.*$/, '');
  let r = { ok: false };
  try { r = await getFromBridge('/status'); } catch (_) { /* bridge error */ }
  const out = [];
  const seen = new Set();
  const detected = (r.ok && r.body && Array.isArray(r.body.detectedStreams)) ? r.body.detectedStreams : [];
  for (const s of detected) {
    if (!s || typeof s.url !== 'string') continue;
    const streamPage = s.pageUrl || '';
    if (!localUrls.has(s.url) && !samePage(streamPage, pageUrl)) continue;
    if (seen.has(s.url)) continue;
    seen.add(s.url);
    out.push({
      url: s.url,
      pageUrl: streamPage,
      status: s.status || 'analyzing',
      error: s.error || null,
      detectedAt: s.detectedAt || (local.find(l => l.url === s.url) || {}).ts || 0,
      variants: Array.isArray(s.variants) ? s.variants.map(v => ({
        url: v.url || '',
        bandwidth: v.bandwidth || 0,
        resolution: v.resolution || '',
        averageBandwidth: v.averageBandwidth || 0,
      })) : [],
      // Full track arrays — the extension needs rendition URLs to
      // relate captured audio/subtitle playlists back to the master.
      audioTracks: Array.isArray(s.audioTracks) ? s.audioTracks.map(a => ({
        name: a.name || '',
        language: a.language || '',
        default: !!a.default,
        url: a.url || '',
      })) : [],
      subtitleTracks: Array.isArray(s.subtitleTracks) ? s.subtitleTracks.map(t => ({
        name: t.name || '',
        language: t.language || '',
        default: !!t.default,
        url: t.url || '',
      })) : [],
    });
  }
  // Local detections Android hasn't analyzed yet (or unreachable bridge):
  // still list them so the user can download immediately.
  for (const l of local) {
    if (seen.has(l.url)) continue;
    seen.add(l.url);
    out.push({ url: l.url, pageUrl: '', status: r.ok ? 'analyzing' : 'unknown',
               error: null, detectedAt: l.ts, variants: [],
               audioTracks: [], subtitleTracks: [] });
  }
  return { out, bridgeOk: r.ok };
}

/** Number of grouped video entries for a tab — the same data the streams page renders. */
const groupedCountCache = new Map(); // "tabId|pageUrl" → { ts, count }
const GROUPED_COUNT_TTL_MS = 3000;
function tabGroupedCount(tabId, pageUrl) {
  const key = `${tabId}|${pageUrl || ''}`;
  const cached = groupedCountCache.get(key);
  if (cached && Date.now() - cached.ts < GROUPED_COUNT_TTL_MS) return Promise.resolve(cached.count);
  return collectTabStreamEntries(tabId, pageUrl || '')
    .then(({ out }) => {
      const count = groupStreams(out).length;
      groupedCountCache.set(key, { ts: Date.now(), count });
      return count;
    });
}

/**
 * Push the current grouped stream count to a tab's content script so the
 * floating button can show its badge. Counts video entries (master + its
 * child media/audio/subtitle playlists grouped), not raw playlist URLs.
 * Entries with tabId -1 (webRequest could not attribute a subframe) are
 * not counted per-tab; the content script falls back to a page-level
 * detection when its own capture sees a playlist.
 */
function notifyTabStreamCount(tabId) {
  if (tabId == null || tabId < 0 || typeof chrome.tabs?.sendMessage !== 'function') return;
  tabGroupedCount(tabId).catch(() => streamsForTab(tabId).length).then(count => {
    try {
      chrome.tabs.sendMessage(tabId, { type: 'stream_count', count }, () => {
        if (chrome.runtime.lastError) { /* tab closed or no content script */ }
      });
    } catch (_) {}
  });
}

/**
 * Notify Android about a detected HLS stream (webRequest detail).
 * Posts analyze_hls request to Android server with page context headers.
 */
async function notifyAndroid(detail) {
  // Ignore requests directly to the Bridge server to prevent loop
  if (detail.url && (detail.url.startsWith(BRIDGE_BASE_URL) || detail.url.startsWith(_activeBaseUrl))) return;
  if (!detectionEnabled) return; // user turned stream detection off

  const streamInfo = detectHlsStream(detail);
  if (!streamInfo) return;

  const { url } = streamInfo;

  if (!shouldDetect(url)) {
    console.log('[HLS Bridge] Throttled duplicate detection for:', url);
    return;
  }

  // Headers captured earlier in onBeforeSendHeaders for this requestId.
  const requestHeaders = pendingRequestHeaders.get(detail.requestId) || {};
  pendingRequestHeaders.delete(detail.requestId);

  await reportHlsUrl(url, {
    pageUrl: detail.originUrl || detail.documentUrl || '',
    referer: requestHeaders.Referer || requestHeaders.referer || '',
    headers: requestHeaders,
    detectedBy: streamInfo.reason,
    tabId: detail.tabId,
  });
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

  // Step 4: Poll /pair until the user approves on the Android notification.
  // The nonce stays pending for 5 minutes server-side (PairingManager
  // DEFAULT_NONCE_EXPIRY_MS), so poll for the same window — a human often
  // takes longer than 30s to notice and tap Approve. 401 means "not yet
  // approved" (or expired, indistinguishable client-side), so keep polling
  // until success or the window closes.
  const MAX_PAIR_RETRIES = 60; // 60 × 5s = 5 min, matching server nonce expiry
  const PAIR_POLL_INTERVAL_MS = 5000;
  for (let attempt = 0; attempt < MAX_PAIR_RETRIES; attempt++) {
    await new Promise(r => setTimeout(r, PAIR_POLL_INTERVAL_MS));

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

  // Verify the token against the AUTHENTICATED /status endpoint. /health takes
  // no credentials, so a 200 there says nothing about the token — an invalid
  // token used to be reported as "verified". 401 here means the server no
  // longer recognizes the credential (e.g. server data cleared): re-pair.
  const result = await getFromBridge('/status');
  if (result.ok) {
    isConnected = true;
    reconnectAttempts = 0;
    console.log('[HLS Bridge] Token verified, connection active');
    return true;
  }
  if (result.status === 401 || result.status === 403) {
    console.warn('[HLS Bridge] Stored token rejected (' + result.status + '), re-pairing');
    authToken = '';
    const reconnected = await autoDiscoverAndAuth();
    return reconnected;
  }
  // Server unreachable (network error / 5xx) — keep the token; retry later.
  console.warn('[HLS Bridge] Bridge unreachable during token check:', result.error || result.status);
  isConnected = false;
  return false;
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

// Initial connection setup
loadSettings().then(() => {
  return initConnection();
}).then(() => {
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

    // ── Content-script messages (content.js) ─────────────────────────────────────
    if (request.type === 'cs_ready') {
      console.log('[HLS Bridge] Content script ready in tab', sender.tab && sender.tab.id);
      wrapSend({ ok: true });
      return false;
    }

    if (request.type === 'get_tab_stream_count') {
      const tabId = (sender.tab && sender.tab.id != null) ? sender.tab.id : request.tabId;
      const pageUrl = (sender.tab && (sender.tab.url || sender.tab.pendingUrl)) || '';
      // Badge shows grouped video entries, not raw playlist URLs — the same
      // data the streams page renders (master + its renditions = one video).
      tabGroupedCount(tabId, pageUrl).catch(() => streamsForTab(tabId).length)
        .then(count => wrapSend({ ok: true, body: { count } }));
      return true; // async
    }

    if (request.type === 'hls_urls_captured') {
      if (!detectionEnabled) return false; // user turned stream detection off
      // URLs intercepted in page context (fetch/XHR) — includes blob-player HLS
      // segments that webRequest may only see as opaque media requests.
      const senderUrl = (sender.tab && (sender.tab.url || sender.tab.pendingUrl)) || '';
      const senderTabId = sender.tab && sender.tab.id;
      const urls = Array.isArray(request.urls) ? request.urls : [];
      urls.forEach(u => {
        if (typeof u !== 'string' || !u) return;
        if (u.startsWith(BRIDGE_BASE_URL) || u.startsWith(_activeBaseUrl)) return;
        if (!detectHlsStream({ url: u })) return; // keep only HLS-looking URLs
        if (!shouldDetect(u)) return;
        reportHlsUrl(u, {
          pageUrl: senderUrl,
          referer: senderUrl,
          headers: {},
          detectedBy: 'content-script capture',
          tabId: senderTabId,
        }).catch(err => console.warn('[HLS Bridge] content-script report failed:', err.message));
      });
      return false;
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
      // Queue a real download job on Android (Phase 3): the bridge validates,
      // enqueues into the Room-backed DownloadManager, and returns 202 with a
      // jobId. Progress is observable via /status's downloadJobs array.
      const url = request.url || '';
      if (!url) {
        wrapSend({ ok: false, error: 'No URL provided' });
        return true;
      }
      const message = {
        id: `dl_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`,
        type: 'download_hls',
        timestamp: Date.now(),
        payload: {
          url,
          pageUrl: request.pageUrl || '',
          headers: request.headers || {},
        },
      };
      postToBridge(message).then(result => {
        if (result.ok) {
          wrapSend({ ok: true, body: result.body });
        } else if (result.status === 409) {
          // Android already has an active job for this stream.
          wrapSend({ ok: false, error: 'Download already in progress for this stream' });
        } else if (result.status === 503) {
          wrapSend({ ok: false, error: 'Download queue on Android is full — try again later' });
        } else {
          wrapSend({ ok: false, error: result.error || `status ${result.status}` });
        }
      }).catch(err => {
        wrapSend({ ok: false, error: err.message });
      });
      return true; // async
    }

    // ── Dedicated streams page: streams + quality variants for one tab ──────────
    // The extension only records URLs; quality metadata (renditions, bandwidth,
    // resolution) lives in Android's /status `detectedStreams[].variants`.
    // Related playlists (master + child media + audio/subtitle renditions) are
    // grouped into one entry per video before being sent to the page.
    if (request.type === 'get_tab_streams') {
      const tabId = request.tabId != null ? request.tabId : (sender.tab && sender.tab.id);
      const pageUrl = request.pageUrl || '';
      collectTabStreamEntries(tabId, pageUrl).then(({ out, bridgeOk }) => {
        wrapSend({ ok: true, body: { streams: groupStreams(out), tabId } });
      }).catch(err => {
        wrapSend({ ok: true, body: {
          streams: groupStreams([]), tabId, error: err.message,
        } });
      });
      return true;
    }

    // ── Open the dedicated streams page for a tab (floating button click) ───────
    if (request.type === 'open_streams_page') {
      const tabId = request.tabId != null ? request.tabId : (sender.tab && sender.tab.id);
      const pageUrl = request.pageUrl || (sender.tab && sender.tab.url) || '';
      const url = chrome.runtime.getURL(
        `streams.html?tabId=${encodeURIComponent(tabId != null ? tabId : '')}` +
        `&pageUrl=${encodeURIComponent(pageUrl)}`
      );
      if (typeof chrome.tabs?.create === 'function') {
        chrome.tabs.create({ url }, () => {
          if (chrome.runtime.lastError) {
            wrapSend({ ok: false, error: chrome.runtime.lastError.message });
          } else {
            wrapSend({ ok: true });
          }
        });
      } else {
        wrapSend({ ok: false, error: 'tabs.create unavailable' });
      }
      return true;
    }

    return false;
  });
}
