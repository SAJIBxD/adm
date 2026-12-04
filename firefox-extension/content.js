// ── HLS Bridge Content Script ─────────────────────────────────────────────────────
// Two responsibilities:
//   1. Intercept fetch/XHR in every frame to capture HLS playlist URLs (covers
//      blob/MSE players whose playlist is never a <video src>).
//   2. In the top frame only, render ONE small floating download button inside a
//      Shadow DOM host. It appears only while this tab has detected streams and
//      shows the stream count as a badge. Tapping it opens the extension's
//      dedicated streams page (streams.html) — there is no in-page panel.
//
// The Shadow DOM keeps the button's styles and class names completely isolated
// from the host page's CSS. The button is position:fixed and never touches the
// page's own DOM beyond the single host element appended to <body>.

(function () {
  'use strict';

  const IS_TOP = window.top === window;
  const HOST_ID = 'hls-bridge-floating-host';
  const POS_KEY = 'bb_button_pos';
  const FLOAT_KEY = 'bb_floating_button_enabled';
  const DETECT_KEY = 'bb_detection_enabled';
  const BUTTON_SIZE = 44;
  const EDGE_MARGIN = 12;
  const DRAG_THRESHOLD_PX = 6;
  const COUNT_REFRESH_MS = 15000;

  // ── Shared messaging helper (used by all frames) ───────────────────────────
  function sendMsg(request, onResponse) {
    try {
      chrome.runtime.sendMessage(request, (resp) => {
        if (typeof onResponse === 'function') {
          try { onResponse(resp); } catch (_) {}
        }
      });
    } catch (_) {}
  }

  // ── HLS URL capture from fetch / XHR (every frame) ─────────────────────────
  const capturedM3u8 = new Set();
  let lastCapturedM3u8 = '';

  function rememberUrl(url) {
    if (typeof url !== 'string' || !url) return;
    if (!/^https?:\/\//i.test(url) || !/\.m3u8(?:[?#]|$)/i.test(url)) return;
    capturedM3u8.add(url);
    lastCapturedM3u8 = url;
  }

  try {
    const _origFetch = window.fetch;
    if (typeof _origFetch === 'function') {
      window.fetch = function (...args) {
        try {
          const url = typeof args[0] === 'string' ? args[0]
                    : args[0] && typeof args[0].url === 'string' ? args[0].url
                    : '';
          rememberUrl(url);
        } catch (_) {}
        return _origFetch.apply(this, args);
      };
    }
  } catch (e) { console.warn('[HLS Bridge CS] fetch intercept skipped:', e.message); }

  try {
    const _origXHR = XMLHttpRequest.prototype.open;
    XMLHttpRequest.prototype.open = function (method, url, ...rest) {
      try { rememberUrl(url); } catch (_) {}
      return _origXHR.call(this, method, url, ...rest);
    };
  } catch (e) { console.warn('[HLS Bridge CS] XHR intercept skipped:', e.message); }

  setInterval(() => {
    if (capturedM3u8.size === 0) return;
    try { sendMsg({ type: 'hls_urls_captured', urls: [...capturedM3u8] }); } catch (_) {}
    capturedM3u8.clear();
  }, 3000);

  if (!IS_TOP) return; // the floating button lives only in the top frame

  // ── Floating button state ──────────────────────────────────────────────────
  let hostEl = null;
  let shadow = null;
  let btn = null;
  let badgeEl = null;
  let floatingEnabled = true;
  let detectionEnabled = true;
  let count = 0;
  /** Button top-left in viewport pixels. */
  let pos = null; // {x, y}
  let drag = null; // {startX, startY, originX, originY, pointerId, moved}

  // ── Storage ────────────────────────────────────────────────────────────────
  function readStored(callback) {
    try {
      chrome.storage.local.get([FLOAT_KEY, DETECT_KEY, POS_KEY], (result) => {
        floatingEnabled = result[FLOAT_KEY] !== false;
        detectionEnabled = result[DETECT_KEY] !== false;
        const saved = result[POS_KEY];
        if (saved && typeof saved.x === 'number' && typeof saved.y === 'number') {
          pos = { x: saved.x, y: saved.y };
        }
        callback();
      });
    } catch (_) { callback(); }
  }

  function savePosition() {
    if (!pos) return;
    try { chrome.storage.local.set({ [POS_KEY]: { x: pos.x, y: pos.y } }); } catch (_) {}
  }

  try {
    chrome.storage.onChanged.addListener((changes, area) => {
      if (area !== 'local') return;
      let touched = false;
      if (FLOAT_KEY in changes) { floatingEnabled = changes[FLOAT_KEY].newValue !== false; touched = true; }
      if (DETECT_KEY in changes) { detectionEnabled = changes[DETECT_KEY].newValue !== false; touched = true; }
      if (touched) render();
    });
  } catch (_) { /* storage unavailable */ }

  // ── Shadow DOM host + button ───────────────────────────────────────────────
  function clampToViewport(x, y) {
    const maxX = Math.max(EDGE_MARGIN, window.innerWidth - BUTTON_SIZE - EDGE_MARGIN);
    const maxY = Math.max(EDGE_MARGIN, window.innerHeight - BUTTON_SIZE - EDGE_MARGIN);
    return {
      x: Math.min(Math.max(EDGE_MARGIN, x), maxX),
      y: Math.min(Math.max(EDGE_MARGIN, y), maxY),
    };
  }

  function defaultPos() {
    return clampToViewport(
      window.innerWidth - BUTTON_SIZE - EDGE_MARGIN,
      window.innerHeight - BUTTON_SIZE - EDGE_MARGIN
    );
  }

  function ensureButton() {
    if (hostEl && hostEl.isConnected) return;
    try {
      hostEl = document.createElement('div');
      hostEl.id = HOST_ID;
      // The host itself is inert: zero-size, no layout impact, fixed stacking.
      hostEl.style.cssText =
        'all: initial; position: fixed; top: 0; left: 0; width: 0; height: 0;' +
        'z-index: 2147483647; pointer-events: none; display: none;';
      shadow = hostEl.attachShadow({ mode: 'open' });

      const style = document.createElement('style');
      style.textContent = `
        .hls-fab {
          position: fixed; box-sizing: border-box;
          width: ${BUTTON_SIZE}px; height: ${BUTTON_SIZE}px;
          padding: 0; margin: 0; border: 1px solid rgba(255,255,255,.22);
          border-radius: 50%;
          background: rgba(28,30,38,.92); color: #fff;
          display: flex; align-items: center; justify-content: center;
          cursor: pointer; pointer-events: auto; touch-action: none;
          box-shadow: 0 2px 12px rgba(0,0,0,.45);
          font: 600 18px/1 -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif;
          -webkit-tap-highlight-color: transparent;
        }
        .hls-fab:hover { background: rgba(42,46,56,.97); }
        .hls-fab:active { transform: scale(.95); }
        .hls-icon { margin-top: -1px; }
        .hls-badge {
          position: absolute; top: -4px; right: -4px;
          min-width: 17px; height: 17px; padding: 0 4px;
          box-sizing: border-box; border-radius: 9px;
          background: #e53e3e; color: #fff;
          font: 700 10px/17px -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif;
          text-align: center; border: 1px solid rgba(255,255,255,.55);
        }
        .hls-badge[hidden] { display: none; }
      `;
      shadow.appendChild(style);

      btn = document.createElement('button');
      btn.className = 'hls-fab';
      btn.type = 'button';
      btn.title = 'Download detected streams';
      btn.setAttribute('aria-label', 'Download detected streams');

      const icon = document.createElement('span');
      icon.className = 'hls-icon';
      icon.textContent = '⬇';
      badgeEl = document.createElement('span');
      badgeEl.className = 'hls-badge';
      badgeEl.hidden = true;

      btn.appendChild(icon);
      btn.appendChild(badgeEl);
      shadow.appendChild(btn);

      attachDragHandlers();

      (document.body || document.documentElement).appendChild(hostEl);
    } catch (e) {
      console.warn('[HLS Bridge CS] Floating button unavailable:', e.message);
      hostEl = null;
    }
  }

  function applyPosition() {
    if (!btn || !pos) return;
    btn.style.left = pos.x + 'px';
    btn.style.top = pos.y + 'px';
  }

  // ── Drag + tap ─────────────────────────────────────────────────────────────
  function attachDragHandlers() {
    btn.addEventListener('pointerdown', (e) => {
      if (e.button != null && e.button !== 0) return;
      drag = {
        startX: e.clientX, startY: e.clientY,
        originX: pos.x, originY: pos.y,
        pointerId: e.pointerId, moved: false,
      };
      try { btn.setPointerCapture(e.pointerId); } catch (_) {}
      e.preventDefault();
    });

    btn.addEventListener('pointermove', (e) => {
      if (!drag || e.pointerId !== drag.pointerId) return;
      const dx = e.clientX - drag.startX;
      const dy = e.clientY - drag.startY;
      if (!drag.moved && Math.hypot(dx, dy) > DRAG_THRESHOLD_PX) drag.moved = true;
      if (!drag.moved) return;
      pos = clampToViewport(drag.originX + dx, drag.originY + dy);
      applyPosition();
    });

    const finish = (e) => {
      if (!drag || (e && e.pointerId !== drag.pointerId)) return;
      const wasDrag = drag.moved;
      drag = null;
      if (wasDrag) {
        savePosition();
      } else {
        openStreamsPage();
      }
    };
    btn.addEventListener('pointerup', finish);
    btn.addEventListener('pointercancel', (e) => {
      if (!drag || (e && e.pointerId !== drag.pointerId)) return;
      if (drag.moved) savePosition();
      drag = null;
    });

    btn.addEventListener('keydown', (e) => {
      if (e.key === 'Enter' || e.key === ' ') {
        e.preventDefault();
        openStreamsPage();
      }
    });

    window.addEventListener('resize', () => {
      if (!pos) return;
      const clamped = clampToViewport(pos.x, pos.y);
      if (clamped.x !== pos.x || clamped.y !== pos.y) {
        pos = clamped;
        applyPosition();
        savePosition();
      }
    });
  }

  function openStreamsPage() {
    sendMsg({ type: 'open_streams_page', pageUrl: location.href }, (resp) => {
      if (resp && resp.ok === false) {
        console.warn('[HLS Bridge CS] Could not open streams page:', resp.error);
      }
    });
  }

  // ── Render show/hide + badge ───────────────────────────────────────────────
  function render() {
    if (!hostEl || !btn) return;
    const visible = floatingEnabled && count > 0;
    hostEl.style.display = visible ? 'block' : 'none';
    if (!visible) return;
    if (!pos) pos = defaultPos();
    applyPosition();
    if (badgeEl) {
      badgeEl.hidden = count <= 0;
      badgeEl.textContent = count > 9 ? '9+' : String(count);
    }
  }

  function setCount(next) {
    const value = Math.max(0, Number(next) || 0);
    if (value === count) return;
    count = value;
    render();
  }

  // ── Background messages ────────────────────────────────────────────────────
  chrome.runtime.onMessage.addListener((request) => {
    if (request && request.type === 'stream_count') {
      setCount(request.count);
    }
  });

  // ── Initial load + light refresh (TTL on the background side is 60 s) ──────
  function refreshCount() {
    sendMsg({ type: 'get_tab_stream_count' }, (resp) => {
      if (resp && resp.ok && resp.body) setCount(resp.body.count);
    });
  }

  readStored(() => {
    ensureButton();
    // If a playlist was already captured in this frame or a subframe before
    // storage finished loading, ask the background — its push may have arrived
    // earlier and been ignored because the button did not exist yet.
    render();
    refreshCount();
    setInterval(refreshCount, COUNT_REFRESH_MS);
    document.addEventListener('visibilitychange', () => {
      if (!document.hidden) refreshCount();
    });
  });

  sendMsg({ type: 'cs_ready' });
  console.log('[HLS Bridge CS] Injected ✅ floating button host ready');
})();
