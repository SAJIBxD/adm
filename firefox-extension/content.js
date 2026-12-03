// ── HLS Bridge Content Script ─────────────────────────────────────────────────────
// Injects a "Download" button above every <video> element as soon as it becomes visible.
// Also intercepts fetch/XHR to capture HLS URLs (even blob-based players).
// Communicates with background.js via chrome.runtime.sendMessage only.

(function () {
  'use strict';

  const OVERLAY_CLASS = 'hls-bridge-overlay';
  const BTN_CLASS     = 'hls-bridge-btn';
  const BADGE_CLASS   = 'hls-bridge-badge';

  // ── Safety wrapper: runs callback, catches ANY error without breaking the script ─
  function safe(fn) {
    try { return fn(); } catch (e) { console.warn('[HLS Bridge CS] safe guard:', e.message); }
  }

  // ── CSS (injected once into page head) ───────────────────────────────────────────
  function ensureStyles() {
    if (document.getElementById('hls-bridge-styles')) return;
    try {
      const style = document.createElement('style');
      style.id = 'hls-bridge-styles';
      style.textContent = `
        .hls-bridge-overlay {
          position: absolute; top: 8px; right: 8px; z-index: 2147483647;
          display: flex; gap: 6px; align-items: center; pointer-events: auto;
        }
        .hls-bridge-btn {
          display: inline-flex; align-items: center; gap: 5px; padding: 5px 10px;
          border-radius: 6px; border: none; cursor: pointer; font-size: 12px;
          font-weight: 600; font-family: -apple-system, BlinkMacSystemFont, sans-serif;
          transition: transform .1s; box-shadow: 0 2px 8px rgba(0,0,0,.35); white-space: nowrap;
        }
        .hls-bridge-btn:hover { transform: scale(1.05); }
        .hls-bridge-btn.active   { background: #38a169; color: #fff; }
        .hls-bridge-btn.inactive { background: #4a5568; color: #fff; }
        .hls-bridge-badge {
          font-size: 10px; padding: 2px 6px; border-radius: 4px;
          background: rgba(0,0,0,.55); color: #fff; white-space: nowrap;
          max-width: 120px; overflow: hidden; text-overflow: ellipsis;
        }
      `;
      document.head.appendChild(style);
    } catch (e) { /* CSP may block style injection — continue anyway */ }
  }

  // ── Build overlay DOM ─────────────────────────────────────────────────────────────
  function buildOverlay(video) {
    if (video.closest('.hls-bridge-wrapped')) return;

    let wrap = video.parentElement;
    if (!wrap || wrap.classList.contains('hls-bridge-wrapped')) return;

    // Try wrapping; if CSP forbids, attach to body as fallback
    try {
      const w = document.createElement('div');
      w.className = 'hls-bridge-wrapped';
      w.style.position = 'relative';
      wrap.insertBefore(w, video);
      w.appendChild(video);
      wrap = w;
    } catch (_) {}

    const overlay = document.createElement('div');
    overlay.className = OVERLAY_CLASS;

    const badge = document.createElement('span');
    badge.className = BADGE_CLASS;
    badge.textContent = '⏳ Ready';
    overlay.appendChild(badge);

    const btn = document.createElement('button');
    btn.className = `${BTN_CLASS} inactive`;
    btn.title = 'Open stream URL in new tab';
    btn.innerHTML = '⬇ Download';

    btn.addEventListener('click', () => {
      const urls = collectVideoUrls(video);
      if (urls.length > 0) window.open(urls[0], '_blank');
    });
    overlay.appendChild(btn);
    wrap.appendChild(overlay);

    function reposition() {
      try {
        const rect = video.getBoundingClientRect();
        if (rect.height === 0) return;
        overlay.style.top     = (rect.top  + window.scrollY) + 'px';
        overlay.style.right   = (window.innerWidth - rect.right + window.scrollX) + 'px';
      } catch (_) {}
    }
    window.addEventListener('resize', reposition, true);
    window.addEventListener('scroll',   reposition, true);
    requestAnimationFrame(reposition);
  }

  // ── Collect candidate URLs ────────────────────────────────────────────────────────
  function collectVideoUrls(video) {
    const urls = [];
    if (video.src) urls.push(video.src);
    video.querySelectorAll('source').forEach(s => { if (s.src) urls.push(s.src); });
    return urls;
  }

  // ── Update badge based on state ───────────────────────────────────────────────────
  function updateBadge(video) {
    const wrap  = video.closest('.hls-bridge-wrapped');
    if (!wrap) return;
    const ovl  = wrap.querySelector(`.${OVERLAY_CLASS}`);
    if (!ovl) return;
    const badge = ovl.querySelector(`.${BADGE_CLASS}`);
    const btn   = ovl.querySelector(`.${BTN_CLASS}`);
    const urls  = collectVideoUrls(video);
    const m3u8  = urls.find(u => /\.m3u8(?:[?#]|$)/i.test(u));
    const blob  = urls.find(u => u.startsWith('blob:'));

    if      (m3u8)  { badge.textContent = '🍒 HLS'; btn.className = `${BTN_CLASS} active`; }
    else if (blob)  { badge.textContent = '▶ MSE';  btn.className = `${BTN_CLASS} active`; }
    else if (urls.length) { badge.textContent = '▶ Video'; btn.className = `${BTN_CLASS} active`; }
    else                { badge.textContent = '▶ Idle';  btn.className = `${BTN_CLASS} inactive`; }
  }

  // ── Set up one video ──────────────────────────────────────────────────────────────
  function setupVideo(video) {
    if (video.dataset.hlsBridgeInstalled) return;
    video.dataset.hlsBridgeInstalled = '1';
    buildOverlay(video);
    setTimeout(() => updateBadge(video), 50);
    ['playing', 'canplay', 'timeupdate'].forEach(evt => {
      video.addEventListener(evt, () => updateBadge(video), true);
    });
    // Cleanup when removed from DOM
    try {
      new MutationObserver(mutations => {
        mutations.forEach(m => {
          if (!m.target.parentElement && m.target === video) {
            delete video.dataset.hlsBridgeInstalled;
            mo.disconnect();
          }
        });
      }).observe(document.body || document.documentElement, { childList: true, subtree: true });
    } catch (_) {}
  }

  // ── Walk a container (including shadow roots) ─────────────────────────────────────
  function scanContainer(container) {
    try {
      container.querySelectorAll('video').forEach(setupVideo);
      container.querySelectorAll('*').forEach(el => {
        try { if (el.shadowRoot) scanContainer(el.shadowRoot); } catch (_) {}
      });
    } catch (_) {}
  }

  // ── Observe DOM mutations ─────────────────────────────────────────────────────────
  function observeAll() {
    try {
      const obs = new MutationObserver(mutations => {
        mutations.forEach(m => {
          m.addedNodes.forEach(node => {
            if (node.nodeType !== 1) return;
            if (node.tagName === 'VIDEO')       setupVideo(node);
            else node.querySelectorAll('video').forEach(setupVideo);
            try { if (node.shadowRoot) scanContainer(node.shadowRoot); } catch (_) {}
          });
        });
      });
      obs.observe(document.body || document.documentElement, { childList: true, subtree: true });
      // Initial sweep
      scanContainer(document.body || document.documentElement);
    } catch (e) { console.error('[HLS Bridge CS] observer error:', e); }
  }

  // ── Intercept fetch / XHR ─────────────────────────────────────────────────────────
  const capturedM3u8 = new Set();

  try {
    const _origFetch = window.fetch;
    if (typeof _origFetch === 'function') {
      window.fetch = function (...args) {
        try {
          const url = typeof args[0] === 'string' ? args[0]
                    : args[0] && typeof args[0].url  === 'string' ? args[0].url
                    : '';
          if (url) capturedM3u8.add(url);
        } catch (_) {}
        return _origFetch.apply(this, args);
      };
    }
  } catch (e) { console.warn('[HLS Bridge CS] fetch intercept skipped:', e.message); }

  try {
    const _origXHR = XMLHttpRequest.prototype.open;
    XMLHttpRequest.prototype.open = function (method, url, ...rest) {
      try {
        if (typeof url === 'string') capturedM3u8.add(url);
      } catch (_) {}
      return _origXHR.call(this, method, url, ...rest);
    };
  } catch (e) { console.warn('[HLS Bridge CS] XHR intercept skipped:', e.message); }

  setInterval(() => {
    if (capturedM3u8.size > 0) {
      try { sendMsg({ type: 'hls_urls_captured', urls: [...capturedM3u8] }); } catch (_) {}
      capturedM3u8.clear();
    }
  }, 3000);

  // ── Background comms ──────────────────────────────────────────────────────────────
  function sendMsg(request) {
    try { chrome.runtime.sendMessage(request); } catch (_) {}
  }

  chrome.runtime.onMessage.addListener((request, sender, sendResponse) => {
    if (request.type === 'get_video_urls') {
      const urls = [];
      document.querySelectorAll('video').forEach(v => urls.push(...collectVideoUrls(v)));
      sendResponse({ urls });
    }
  });

  // ── Start ─────────────────────────────────────────────────────────────────────────
  observeAll();
  sendMsg({ type: 'cs_ready' });
  console.log('[HLS Bridge CS] Injected ✅ watching video elements & shadow DOM');
})();
