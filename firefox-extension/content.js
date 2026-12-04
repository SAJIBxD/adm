// ── HLS Bridge Content Script ─────────────────────────────────────────────────────
// Injects a floating "Download" button over every visible <video> element.
// The button lives in a dedicated top-level layer on document.body and is
// position:fixed, tracked to each video's bounding rect — the host page's own
// DOM is never modified (no re-parenting, no style changes on player elements),
// so the site's player layout and playback behaviour are untouched.
// Also intercepts fetch/XHR to capture HLS URLs (even blob-based players).
// Communicates with background.js via chrome.runtime.sendMessage only.

(function () {
  'use strict';

  const OVERLAY_CLASS = 'hls-bridge-overlay';
  const BTN_CLASS     = 'hls-bridge-btn';
  const LAYER_ID      = 'hls-bridge-layer';

  /** video element -> { overlay, btn, rectKey, visible } */
  const tracked = new Map();
  const listened = new WeakSet();
  let layer = null;
  let fallback = null;   // { overlay, btn } — shown when an HLS playlist was captured
                          // but no reachable <video> element was found in this frame
  let fallbackProbe = false; // guards the async get_tab_stream probe against overlap

  // ── CSS (injected once into page head) ───────────────────────────────────────────
  function ensureStyles() {
    if (document.getElementById('hls-bridge-styles')) return;
    try {
      const style = document.createElement('style');
      style.id = 'hls-bridge-styles';
      style.textContent = `
        #hls-bridge-layer { display: contents; }
        .hls-bridge-overlay {
          position: fixed; top: 0; left: 0; z-index: 2147483647;
          pointer-events: none; display: none;
        }
        .hls-bridge-btn {
          position: absolute; top: 10px; right: 10px;
          display: inline-flex; align-items: center; height: 34px; padding: 0 11px;
          border-radius: 17px; border: 1px solid rgba(255,255,255,.18);
          background: rgba(28,30,38,.88); color: #fff; cursor: pointer;
          box-shadow: 0 2px 10px rgba(0,0,0,.4); white-space: nowrap;
          pointer-events: auto;
          font: 600 13px/1 -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif;
          transition: background .15s;
        }
        .hls-bridge-btn:hover { background: rgba(42,46,56,.95); }
        .hls-bridge-btn.active { background: #2f855a; border-color: rgba(255,255,255,.25); }
        .hls-bridge-btn.active:hover { background: #38a169; }
        .hls-bridge-btn .hls-bridge-icon { font-size: 15px; }
        .hls-bridge-btn .hls-bridge-label {
          max-width: 0; opacity: 0; overflow: hidden;
          transition: max-width .18s ease, opacity .14s ease;
        }
        .hls-bridge-btn:hover .hls-bridge-label,
        .hls-bridge-btn.queued .hls-bridge-label {
          max-width: 90px; opacity: 1; padding-left: 7px;
        }
        /* Page-level fallback button: fixed to the viewport corner, label always shown */
        .hls-bridge-overlay.fallback { display: block; }
        .hls-bridge-overlay.fallback .hls-bridge-btn {
          position: fixed; top: auto; left: auto; right: 16px; bottom: 16px;
        }
        .hls-bridge-overlay.fallback .hls-bridge-label {
          max-width: 90px; opacity: 1; padding-left: 7px;
        }
      `;
      document.head.appendChild(style);
    } catch (e) { /* CSP may block style injection — continue anyway */ }
  }

  // ── Shared top-level layer that hosts the floating buttons ───────────────────────
  // display:contents gives it no box, so it can never affect the page's layout.
  function ensureLayer() {
    if (layer && layer.isConnected) return layer;
    try {
      layer = document.getElementById(LAYER_ID);
      if (!layer) {
        layer = document.createElement('div');
        layer.id = LAYER_ID;
        (document.body || document.documentElement).appendChild(layer);
      }
    } catch (_) { layer = null; }
    return layer;
  }

  // ── Build one floating button; state is tracked per video ────────────────────────
  function buildOverlay(video) {
    const host = ensureLayer();
    if (!host) return null;
    const overlay = document.createElement('div');
    overlay.className = OVERLAY_CLASS;

    const btn = document.createElement('button');
    btn.className = BTN_CLASS;
    btn.type = 'button';
    btn.title = 'Download this video with the Android app';
    btn.innerHTML = '<span class="hls-bridge-icon">⬇</span><span class="hls-bridge-label">Download</span>';
    btn.addEventListener('click', () => startDownload(video, btn));

    overlay.appendChild(btn);
    host.appendChild(overlay);
    return { overlay, btn, rectKey: '', visible: false };
  }

  // ── Keep the button glued to the video's on-screen rect (reads only, no writes) ──
  function positionOverlay(video, state) {
    const r = video.getBoundingClientRect();
    const visible = r.width > 60 && r.height > 40 &&
      r.bottom > 0 && r.top < window.innerHeight &&
      r.right > 0 && r.left < window.innerWidth;
    const key = Math.round(r.left) + ',' + Math.round(r.top) + ',' +
                Math.round(r.width) + ',' + Math.round(r.height);
    if (key === state.rectKey && visible === state.visible) return; // skip redundant writes
    state.rectKey = key;
    state.visible = visible;
    if (visible) {
      state.overlay.style.display = 'block';
      state.overlay.style.left   = Math.round(r.left) + 'px';
      state.overlay.style.top    = Math.round(r.top) + 'px';
      state.overlay.style.width  = Math.round(r.width) + 'px';
      state.overlay.style.height = Math.round(r.height) + 'px';
    } else {
      state.overlay.style.display = 'none';
    }
  }

  // ── Per-frame tracking loop (cheap: rect reads only, skips unchanged writes) ─────
  function tick() {
    if (!document.hidden && tracked.size > 0) {
      tracked.forEach((state, video) => {
        if (!video.isConnected || !state.overlay.isConnected) {
          state.overlay.remove();
          tracked.delete(video);
          if (video.isConnected) setupVideo(video); // layer wiped by page — rebuild
          return;
        }
        positionOverlay(video, state);
      });
    }
    requestAnimationFrame(tick);
  }

  // ── Download action: queue a download job on the Android app ─────────────────────
  /** Shared queue logic for both the per-video button and the page-level fallback. */
  function queueDownload(target, btn, onSettle) {
    const label = btn.querySelector('.hls-bridge-label');
    const flash = (text, cls, ms = 1500) => {
      btn.classList.remove('queued');
      if (cls) btn.classList.add(cls);
      if (label) label.textContent = text;
      setTimeout(() => { btn.classList.remove(cls); if (onSettle) onSettle(); }, ms);
    };

    if (!target) {
      btn.title = 'No downloadable stream detected on this page yet';
      flash('No stream', null);
      return;
    }
    sendMsg({ type: 'download_hls', url: target, pageUrl: location.href }, (resp) => {
      if (resp && resp.ok) {
        flash('Queued ✓', 'queued');
      } else {
        flash('Failed', 'queued');
        btn.title = `Download failed: ${resp?.error || 'no response'}`;
      }
    });
  }

  function startDownload(video, btn) {
    queueDownload(downloadableUrlFor(video), btn, () => updateBadge(video));
  }

  /** Page-level fallback button: an HLS stream was detected for this tab but no
   *  reachable <video> exists in the top frame (closed shadow root, cross-origin
   *  player, or a playlist only visible to the background's webRequest). */
  function buildFallback() {
    const host = ensureLayer();
    if (!host) return;
    const overlay = document.createElement('div');
    overlay.className = OVERLAY_CLASS + ' fallback';

    const btn = document.createElement('button');
    btn.className = BTN_CLASS + ' active';
    btn.type = 'button';
    btn.title = 'HLS stream detected on this page — tap to queue the download';
    btn.innerHTML = '<span class="hls-bridge-icon">⬇</span><span class="hls-bridge-label">Download</span>';
    btn.addEventListener('click', () => {
      const local = lastCapturedM3u8 || null;
      if (local) { queueDownload(local, btn); return; }
      // Ask background for the URL it detected for this tab (webRequest-captured)
      sendMsg({ type: 'get_tab_stream' }, (resp) => {
        const url = resp && resp.body && resp.body.url;
        if (url) queueDownload(url, btn);
        else { btn.title = 'No downloadable stream detected on this page yet';
               queueDownload(null, btn); }
      });
    });

    overlay.appendChild(btn);
    host.appendChild(overlay);
    fallback = { overlay, btn };
  }

  function dropFallback() {
    if (fallback) { fallback.overlay.remove(); fallback = null; }
  }

  /** True when some reachable video is large enough to be the real player. Used
   *  instead of `tracked.size === 0` so pages that keep a hidden/zero-size
   *  <video> (ads, MSE scaffolding) still get the page-level fallback button. */
  function hasSubstantialPlayer() {
    for (const video of tracked.keys()) {
      if (video.isConnected && video.clientWidth >= 240 && video.clientHeight >= 135) return true;
    }
    return false;
  }

  /**
   * Best downloadable URL for this video:
   * 1. Most recent captured .m3u8 (covers blob/MSE players whose playlist is
   *    loaded via fetch/XHR, not visible as video.src)
   * 2. The video's own http(s) source (src / currentSrc / <source>)
   */
  function downloadableUrlFor(video) {
    const recent = lastCapturedM3u8;
    if (recent) return recent;
    return collectVideoUrls(video).find(u => /^https?:\/\//i.test(u)) || null;
  }

  // ── Collect candidate URLs ────────────────────────────────────────────────────────
  function collectVideoUrls(video) {
    const urls = [];
    if (video.currentSrc) urls.push(video.currentSrc);
    if (video.src && video.src !== video.currentSrc) urls.push(video.src);
    video.querySelectorAll('source').forEach(s => { if (s.src) urls.push(s.src); });
    return urls;
  }

  /** Most downloadable candidate: .m3u8 playlist first, then blob (MSE), then anything. */
  function bestVideoUrl(video) {
    const urls = collectVideoUrls(video);
    if (urls.length === 0) return null;
    return urls.find(u => /\.m3u8(?:[?#]|$)/i.test(u))
        || urls.find(u => u.startsWith('blob:'))
        || urls[0];
  }

  // ── Update button state based on what the video is actually streaming ────────────
  function updateBadge(video) {
    const state = tracked.get(video);
    if (!state) return;
    const btn = state.btn;
    const url = bestVideoUrl(video);
    const cls = btn.className.split(' ').filter(c => c !== 'active');
    if (url && /\.m3u8(?:[?#]|$)/i.test(url)) {
      cls.push('active');
      btn.title = 'HLS stream detected — tap to queue the download';
    } else if (url) {
      cls.push('active');
      btn.title = url.startsWith('blob:')
        ? 'MSE stream — tap to queue the download'
        : 'Video source detected — tap to queue the download';
    } else {
      btn.title = 'No stream detected on this video yet';
    }
    btn.className = cls.join(' ');
  }

  // ── Set up one video ──────────────────────────────────────────────────────────────
  function setupVideo(video) {
    if (tracked.has(video)) return;
    const state = buildOverlay(video);
    if (!state) return;
    tracked.set(video, state);
    positionOverlay(video, state);
    if (!listened.has(video)) {
      listened.add(video);
      ['playing', 'canplay', 'timeupdate'].forEach(evt => {
        video.addEventListener(evt, () => updateBadge(video), true);
      });
    }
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

  // ── Discovery timer: players that mount late (after document_idle, or inside
  // shadow roots created after startup) are still found by a periodic re-scan.
  // Also surfaces the page-level fallback button when a playlist was captured
  // but no reachable <video> exists in this frame. ───────────────────────────────
  const DISCOVERY_INTERVAL_MS = 1500;
  const DISCOVERY_MAX_MS = 120000;
  const discoveryStart = Date.now();

  function discoveryTick() {
    const root = document.body || document.documentElement;
    if (root) scanContainer(root); // idempotent — setupVideo guards on `tracked`
    if (fallback) {
      // A substantial, reachable player was found → its corner button supersedes
      // the fallback. Small/absent/hidden videos keep the fallback visible.
      if (hasSubstantialPlayer()) dropFallback();
    } else if (window.top === window && !hasSubstantialPlayer() && !document.hidden) {
      // Top frame only (fallback lives in the page, not per-iframe). Show it when
      // either this frame captured a playlist or background saw one for this tab
      // (third-party players that the content script cannot observe).
      if (lastCapturedM3u8) {
        buildFallback();
      } else if (!fallbackProbe) {
        fallbackProbe = true;
        sendMsg({ type: 'get_tab_stream' }, (resp) => {
          fallbackProbe = false;
          const url = resp && resp.body && resp.body.url;
          if (!fallback && window.top === window && !hasSubstantialPlayer() && !document.hidden && url) {
            console.log('[HLS Bridge CS] Showing fallback button for background-detected stream:', url);
            buildFallback();
          }
        });
      }
    }
    if (tracked.size > 0 || Date.now() - discoveryStart < DISCOVERY_MAX_MS) {
      setTimeout(discoveryTick, DISCOVERY_INTERVAL_MS);
    }
  }

  // ── Intercept fetch / XHR ─────────────────────────────────────────────────────────
  const capturedM3u8 = new Set();
  /** Most recent .m3u8 URL seen in this page (survives the flush-to-background). */
  let lastCapturedM3u8 = '';

  function rememberUrl(url) {
    if (typeof url !== 'string' || !url) return;
    capturedM3u8.add(url);
    if (/^https?:\/\//i.test(url) && /\.m3u8(?:[?#]|$)/i.test(url)) {
      lastCapturedM3u8 = url;
      // Playlist captured but no substantial <video> in the top frame yet → show
      // the fallback button now rather than waiting for the discovery tick.
      if (window.top === window && !fallback && !document.hidden && !hasSubstantialPlayer()) {
        buildFallback();
      }
    }
  }

  try {
    const _origFetch = window.fetch;
    if (typeof _origFetch === 'function') {
      window.fetch = function (...args) {
        try {
          const url = typeof args[0] === 'string' ? args[0]
                    : args[0] && typeof args[0].url  === 'string' ? args[0].url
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
      try {
        rememberUrl(url);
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
  /** Send to background; optional callback receives the response (if any). */
  function sendMsg(request, onResponse) {
    try {
      chrome.runtime.sendMessage(request, (resp) => {
        if (typeof onResponse === 'function') {
          try { onResponse(resp); } catch (_) {}
        }
      });
    } catch (_) {}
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
  discoveryTick(); // keep finding late-mount / shadow-DOM players + surface fallback
  requestAnimationFrame(tick);
  sendMsg({ type: 'cs_ready' });
  console.log('[HLS Bridge CS] Injected ✅ floating download buttons watching video elements & shadow DOM');
})();
