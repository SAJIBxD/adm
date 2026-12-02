'use strict';

// ── Configuration ─────────────────────────────────────────────────────────────────
const BRIDGE_URL = 'http://127.0.0.1:8765/message';
const AUTH_KEY = 'bb_auth_token';
const DETECTION_THROTTLE_MS = 3000;
const REQUEST_TIMEOUT_MS = 5000;
const MAX_PENDING_REQUESTS = 500;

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
/** url → timestamp of last notification */
const recentlyDetected = new Map();
/** requestId → filtered request headers captured in onBeforeSendHeaders */
const pendingRequestHeaders = new Map();

// ── Helpers ───────────────────────────────────────────────────────────────────────

/** Load stored auth token. */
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

/** Send POST to Android server with auth. */
async function postToBridge(data) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), REQUEST_TIMEOUT_MS);

  try {
    const response = await fetch(BRIDGE_URL, {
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
  const url = detail.url || '';
  const contentType = (detail.responseHeaders || [])
    .find(h => h.name.toLowerCase() === 'content-type')?.value || '';

  const isM3u8 = /\.m3u8(\?.*)?$/i.test(url);
  const isHlsContentType = /(?:application|video)\/(x-mpegurl|vnd\.apple\.mpegurl|mpegurl)/i.test(contentType);

  return isM3u8 || isHlsContentType;
}

/** Try to extract the stream URL from a response. */
function detectHlsStream(detail) {
  const url = detail.url || '';
  const contentType = (detail.responseHeaders || [])
    .find(h => h.name.toLowerCase() === 'content-type')?.value || '';

  if (/\.m3u8(\?.*)?$/i.test(url)) {
    return { url, reason: 'URL contains .m3u8' };
  }

  if (/(?:application|video)\/(?:x-mpegurl|vnd\.apple\.mpegurl|mpegurl)/i.test(contentType)) {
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
  if (!authToken) {
    console.warn('[HLS Bridge] No auth token available, skipping notification.');
    return;
  }

  const streamInfo = detectHlsStream(detail);
  if (!streamInfo) return;

  const { url } = streamInfo;

  if (!shouldDetect(url)) {
    console.log('[HLS Bridge] Throttled duplicate detection for:', url);
    return;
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
  } else {
    console.warn('[HLS Bridge] Failed to notify Android:', result.error || result.status);
  }
}

// ── Background listeners ─────────────────────────────────────────────────────────

// Capture request headers (User-Agent, Referer, Accept, …) keyed by requestId.
chrome.webRequest.onBeforeSendHeaders.addListener(
  (detail) => {
    if (detail.tabId < 0) return;
    storeRequestHeaders(detail.requestId, filterRequestHeaders(detail.requestHeaders));
  },
  { urls: ['<all_urls>'], types: HLS_RESOURCE_TYPES },
  ['requestHeaders']
);

// Detect from response Content-Type, correlating with the captured headers.
chrome.webRequest.onHeadersReceived.addListener(
  (detail) => {
    if (detail.tabId < 0) return;
    notifyAndroid(detail);
  },
  { urls: ['<all_urls>'], types: HLS_RESOURCE_TYPES },
  ['responseHeaders']
);

// Rely on onHeadersReceived, which fires after onBeforeSendHeaders and therefore
// can correlate the captured headers before analysis starts. Running detection
// from onBeforeRequest would race that capture and the URL throttle would suppress
// the later, header-rich response event.

// Clean up captured headers when a request completes or errors out.
function forgetRequest(detail) {
  pendingRequestHeaders.delete(detail.requestId);
}
chrome.webRequest.onCompleted.addListener(forgetRequest, { urls: ['<all_urls>'] });
chrome.webRequest.onErrorOccurred.addListener(forgetRequest, { urls: ['<all_urls>'] });

// ── Init ──────────────────────────────────────────────────────────────────────────
loadToken().then(token => {
  authToken = token;
  console.log('[HLS Bridge] Extension loaded. Auth token loaded:', !!authToken);
}).catch(err => {
  console.error('[HLS Bridge] Failed to load token:', err);
});

// Watch for token changes from popup
if (typeof chrome !== 'undefined' && chrome.storage) {
  chrome.storage.onChanged.addListener((changes, namespace) => {
    if (changes[AUTH_KEY]) {
      authToken = changes[AUTH_KEY].newValue || '';
      console.log('[HLS Bridge] Auth token updated');
    }
  });
}
