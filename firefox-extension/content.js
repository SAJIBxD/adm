// ── HLS Bridge Content Script ─────────────────────────────────────────────────────
// Injects a "Download" button above every <video> element as soon as it becomes visible.
// Also intercepts fetch/XHR to capture HLS URLs (even blob-based players).
// Communicates with background.js via chrome.runtime.sendMessage only.

(function () {
  'use strict';

  const OVERLAY_CLASS = 'hls-bridge-overlay';
  const BTN_CLASS     = 'hls-bridge-btn';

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
          position: absolute; top: 10px; right: 10px; z-index: 2147483647;
          pointer-events: auto;
        }
        .hls-bridge-btn {
          display: inline-flex; align-items: center; height: 34px; padding: 0 11px;
          border-radius: 17px; border: 1px solid rgba(255,255,255,.18);
          background: rgba(28,30,38,.88); color: #fff; cursor: pointer;
          box-shadow: 0 2px 10px rgba(0,0,0,.4); white-space: nowrap;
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
      `;
      document.head.appendChild(style);
    } catch (e) { /* CSP may block style injection — continue anyway */ }
  }

  // ── Build overlay DOM: a single compact corner button on the video ───────────────
  // The button anchors to the video's EXISTING parent — never re-parent the <video>,
  // because host sites size the video from its original parent and moving it
  // collapses the player (video shrinks to a thin strip).
  function buildOverlay(video) {
    const host = video.parentElement;
    if (!host) return;
    if (host.querySelector(':scope > .' + OVERLAY_CLASS)) return; // already installed

    // Make the host the positioning reference, but only when it is static, so we
    // don't disturb an already-positioned player container.
    try {
      if (getComputedStyle(host).position === 'static') host.style.position = 'relative';
    } catch (_) {}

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
  }

  // ── Download action: queue a download job on the Android app ─────────────────────
  function startDownload(video, btn) {
    const label = btn.querySelector('.hls-bridge-label');
    const flash = (text, cls, ms = 1500) => {
      btn.classList.remove('queued');
      if (cls) btn.classList.add(cls);
      if (label) label.textContent = text;
      setTimeout(() => { btn.classList.remove(cls); updateBadge(video); }, ms);
    };

    const target = downloadableUrlFor(video);
    if (!target) {
      btn.title = 'No downloadable stream detected on this video yet';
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
    const host = video.parentElement;
    if (!host) return;
    const btn = host.querySelector(`:scope > .${BTN_CLASS}`);
    if (!btn) return;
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
  /** Most recent .m3u8 URL seen in this page (survives the flush-to-background). */
  let lastCapturedM3u8 = '';

  function rememberUrl(url) {
    if (typeof url !== 'string' || !url) return;
    capturedM3u8.add(url);
    if (/^https?:\/\//i.test(url) && /\.m3u8(?:[?#]|$)/i.test(url)) lastCapturedM3u8 = url;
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
  sendMsg({ type: 'cs_ready' });
  console.log('[HLS Bridge CS] Injected ✅ watching video elements & shadow DOM');
})();
