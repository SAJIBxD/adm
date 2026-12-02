'use strict';

// ── Configuration ─────────────────────────────────────────────────────────────────
const BRIDGE_URL = 'http://127.0.0.1:8765/message';
const AUTH_KEY = 'bb_auth_token';
const DETECTION_THROTTLE_MS = 3000; // Minimum seconds between detections of same URL
const TIMEOUT_MS = 5000;

// ── State ─────────────────────────────────────────────────────────────────────────
let authToken = '';
const recentlyDetected = new Set();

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
  const timer = setTimeout(() => controller.abort(), TIMEOUT_MS);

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

  // Detect by URL extension
  const isM3u8 = /\.m3u8(\?.*)?$/i.test(url);

  // Detect by Content-Type
  const isHlsContentType = /(?:application|video)\/(x-mpegurl|vnd\.apple\.mpegurl|mpegurl)/i.test(contentType);

  return isM3u8 || isHlsContentType;
}

/** Try to extract the stream URL from a response. */
function detectHlsStream(detail) {
  const url = detail.url || '';
  const contentType = (detail.responseHeaders || [])
    .find(h => h.name.toLowerCase() === 'content-type')?.value || '';

  // If URL ends with .m3u8, use it directly
  if (/\.m3u8(\?.*)?$/i.test(url)) {
    return { url, reason: 'URL contains .m3u8' };
  }

  // If Content-Type indicates HLS, use the URL
  if (/(?:application|video)\/(?:x-mpegurl|vnd\.apple\.mpegurl|mpegurl)/i.test(contentType)) {
    return { url, reason: 'Content-Type is HLS' };
  }

  return null;
}

/** Filter to only keep useful headers for the request. */
function getRequestHeaders(headers) {
  const useful = ['User-Agent', 'Referer', 'Accept', 'Origin'];
  const result = {};
  for (const h of headers) {
    const lowerName = h.name.toLowerCase();
    if (useful.some(u => u.toLowerCase() === lowerName)) {
      result[h.name] = h.value;
    }
  }
  // Always include Referer if available
  const referer = (headers || []).find(h => h.name.toLowerCase() === 'referer');
  if (referer) result['Referer'] = referer.value;
  return result;
}

/** Throttle: avoid re-detecting the same stream URL within DETECTION_THROTTLE_MS. */
function shouldDetect(url) {
  const now = Date.now();
  // Clean old entries
  for (const key of recentlyDetected.keys()) {
    if (now - key > DETECTION_THROTTLE_MS * 1000) {
      recentlyDetected.delete(key);
    }
  }
  if (recentlyDetected.has(url)) return false;
  recentlyDetected.add(url);
  return true;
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

  const requestHeaders = getRequestHeaders(detail.requestHeaders || []);

  const message = {
    id: `hls_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`,
    type: 'analyze_hls',
    timestamp: Date.now(),
    payload: {
      url: url,
      pageUrl: detail.pageUrl || '',
      referer: requestHeaders.Referer || '',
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

// Listen for responses to check HLS Content-Type
chrome.webRequest.onHeadersReceived.addListener(
  (detail) => {
    if (detail.tabId < 0) return; // Ignore background requests without tab context
    notifyAndroid(detail);
  },
  {
    urls: ['<all_urls>'],
    types: ['main_frame', 'sub_frame', 'stylesheet', 'script', 'image', 'font', 'object', 'xhr', 'fetch', 'other']
  },
  ['responseHeaders']
);

// Also listen for requests matching .m3u8 in URL
chrome.webRequest.onBeforeRequest.addListener(
  (detail) => {
    if (detail.tabId < 0) return;
    const url = detail.url || '';
    if (/\.m3u8(\?.*)?$/i.test(url)) {
      notifyAndroid(detail);
    }
    // Return cancel to block the request (we want to analyze, not play)
    // Actually: do NOT cancel — let the page load normally, we just report.
    return {};
  },
  {
    urls: ['<all_urls>'],
    types: ['media', 'script', 'xmlhttprequest', 'fetch', 'other']
  },
  ['blocking']
);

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
    if (changes.bb_auth_token) {
      authToken = changes.bb_auth_token.newValue || '';
      console.log('[HLS Bridge] Auth token updated');
    }
    if (changes.authToken) {
      authToken = changes.authToken.newValue || '';
      console.log('[HLS Bridge] Auth token updated via storage');
    }
  });
}
