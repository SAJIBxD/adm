'use strict';

// ── Detected Streams page ─────────────────────────────────────────────────────────
// Opened by the floating button (or the popup) for one browser tab. Lists the
// HLS streams the extension detected for that tab, plus the quality renditions
// Android's HlsAnalyzer found (from /status detectedStreams[].variants).
// The quality section is informational; Android picks the best variant on download.
// Each stream has a single "Download best quality" button that queues the job.

const streamList = document.getElementById('streamList');
const pageSubtitle = document.getElementById('pageSubtitle');
const responseArea = document.getElementById('responseArea');

const POLL_MS = 3000;
const MAX_POLLS = 20; // ~60 s of analysis wait

const params = new URLSearchParams(location.search);
const tabIdParam = params.get('tabId');
const pageUrlParam = params.get('pageUrl') || '';
const tabId = tabIdParam !== null && tabIdParam !== '' ? Number(tabIdParam) : null;

let pollTimer = null;
let pollCount = 0;
/** url → 'queued' | 'working' | 'done' | 'failed' */
const jobState = new Map();

// ── Messaging ─────────────────────────────────────────────────────────────────

function sendToBackground(request, timeoutMs = 6000) {
  return new Promise((resolve) => {
    const timer = setTimeout(() => {
      resolve({ ok: false, error: 'Request timed out' });
    }, timeoutMs);
    try {
      chrome.runtime.sendMessage(request, (response) => {
        clearTimeout(timer);
        if (chrome.runtime.lastError) {
          resolve({ ok: false, error: chrome.runtime.lastError.message });
        } else {
          resolve(response || { ok: false, error: 'No response' });
        }
      });
    } catch (err) {
      clearTimeout(timer);
      resolve({ ok: false, error: err.message });
    }
  });
}

// ── Helpers ───────────────────────────────────────────────────────────────────

function fmtTime(ts) {
  if (!ts) return '';
  const diff = Date.now() - ts;
  if (diff < 5000) return 'just now';
  if (diff < 60_000) return `${Math.floor(diff / 1000)}s ago`;
  if (diff < 3600_000) return `${Math.floor(diff / 60_000)}m ago`;
  return new Date(ts).toLocaleTimeString();
}

function fmtBitrate(bps) {
  if (!bps) return '';
  if (bps >= 1_000_000) return (bps / 1_000_000).toFixed(1) + ' Mbps';
  return Math.round(bps / 1000) + ' kbps';
}

function qualityLabel(v, index, total) {
  if (v.resolution) return v.resolution;
  const rate = v.averageBandwidth || v.bandwidth;
  if (rate) return fmtBitrate(rate);
  return total > 1 ? `Quality ${index + 1}` : 'Default quality';
}

function setResponse(text, mode = '') {
  responseArea.textContent = text || '';
  responseArea.className = 'response-area' + (mode ? ' ' + mode : '');
}

// ── Rendering ─────────────────────────────────────────────────────────────────

function buildPill(text, cls) {
  const span = document.createElement('span');
  span.className = 'pill' + (cls ? ' ' + cls : '');
  span.textContent = text;
  return span;
}

function downloadButton(streamUrl, label) {
  const btn = document.createElement('button');
  btn.className = 'btn btn-download';
  const state = jobState.get(streamUrl);
  if (state === 'done') {
    btn.disabled = true;
    btn.textContent = '✓ Queued';
  } else {
    btn.textContent = label;
  }
  btn.addEventListener('click', () => queueDownload(btn, streamUrl));
  return btn;
}

function queueDownload(btn, streamUrl) {
  btn.disabled = true;
  btn.textContent = 'Queuing…';
  setResponse('');
  sendToBackground({
    type: 'download_hls',
    url: streamUrl,
    pageUrl: pageUrlParam || location.href,
  }).then((resp) => {
    if (resp && resp.ok) {
      jobState.set(streamUrl, 'done');
      btn.textContent = '✓ Queued';
      setResponse('Download queued on your Android device.', 'success');
    } else {
      jobState.set(streamUrl, 'failed');
      btn.disabled = false;
      btn.textContent = '⬇ Retry';
      setResponse('Download failed: ' + (resp?.error || 'unknown error'), 'error');
    }
  });
}

function renderVariant(variant, index, total) {
  const row = document.createElement('div');
  row.className = 'variant-row';

  const label = document.createElement('div');
  label.className = 'variant-label';
  label.textContent = qualityLabel(variant, index, total);

  const details = [];
  if (variant.resolution && (variant.averageBandwidth || variant.bandwidth)) {
    details.push(fmtBitrate(variant.averageBandwidth || variant.bandwidth));
  }
  if (details.length) {
    const detailEl = document.createElement('div');
    detailEl.className = 'variant-detail';
    detailEl.textContent = details.join(' · ');
    label.appendChild(detailEl);
  }

  row.appendChild(label);
  return row;
}

function renderStreams(streams) {
  streamList.innerHTML = '';
  if (!streams || streams.length === 0) {
    const empty = document.createElement('div');
    empty.className = 'empty';
    empty.textContent = 'No streams detected for this tab yet. Start playback on the page, then reload this list.';
    streamList.appendChild(empty);
    return;
  }

  for (const stream of streams) {
    const card = document.createElement('div');
    card.className = 'stream-card';

    // Head: URL + status pills
    const head = document.createElement('div');
    head.className = 'stream-head';
    const info = document.createElement('div');
    info.className = 'stream-info';

    const urlEl = document.createElement('div');
    urlEl.className = 'stream-url';
    urlEl.textContent = stream.url;
    info.appendChild(urlEl);

    const meta = document.createElement('div');
    meta.className = 'stream-meta';
    meta.appendChild(buildPill('HLS', 'hls'));
    if (stream.status === 'analyzed') meta.appendChild(buildPill('Analyzed', 'ok'));
    else if (stream.status === 'failed') meta.appendChild(buildPill('Analysis failed', 'bad'));
    else if (stream.status) meta.appendChild(buildPill(stream.status));
    if (stream.detectedAt) meta.appendChild(buildPill(fmtTime(stream.detectedAt)));
    if (stream.audioTracks) meta.appendChild(buildPill(`${stream.audioTracks} audio`));
    if (stream.subtitleTracks) meta.appendChild(buildPill(`${stream.subtitleTracks} subtitles`));
    info.appendChild(meta);
    head.appendChild(info);
    card.appendChild(head);

    if (stream.error) {
      const err = document.createElement('div');
      err.className = 'pill bad';
      err.style.alignSelf = 'flex-start';
      err.textContent = stream.error;
      card.appendChild(err);
    }

    // Quality options
    const variants = Array.isArray(stream.variants) ? stream.variants.filter(v => v && v.url) : [];
    if (variants.length > 0) {
      const section = document.createElement('div');
      section.className = 'variants';
      const label = document.createElement('div');
      label.className = 'variants-label';
      label.textContent = 'Quality';
      section.appendChild(label);
      variants.forEach((v, i) => section.appendChild(renderVariant(v, i, variants.length)));
      card.appendChild(section);
    } else if (stream.status === 'analyzing') {
      const note = document.createElement('div');
      note.className = 'variant-detail';
      note.textContent = 'Analyzing qualities on your Android device…';
      card.appendChild(note);
    }

    // Default download (whole stream / highest quality)
    const row = document.createElement('div');
    row.className = 'default-download-row';
    row.appendChild(downloadButton(stream.url, '⬇ Download best quality'));
    card.appendChild(row);

    streamList.appendChild(card);
  }
}

// ── Load + polling ────────────────────────────────────────────────────────────

function needsPolling(streams) {
  return (streams || []).some(s => s.status === 'analyzing' || (s.status !== 'failed' && (!s.variants || s.variants.length === 0)));
}

async function refresh() {
  const resp = await sendToBackground({ type: 'get_tab_streams', tabId, pageUrl: pageUrlParam });
  if (!resp || !resp.ok || !resp.body) {
    pageSubtitle.textContent = 'Could not load detected streams';
    setResponse(resp?.error || 'Background script unavailable.', 'error');
    return;
  }
  const streams = resp.body.streams || [];
  renderStreams(streams);
  pageSubtitle.textContent = streams.length > 0
    ? `${streams.length} stream${streams.length === 1 ? '' : 's'} detected for this tab`
    : 'No streams yet';

  if (!needsPolling(streams)) {
    stopPolling();
    return;
  }
  if (pollCount++ >= MAX_POLLS) {
    stopPolling();
    setResponse('Quality analysis is taking longer than expected. Check your Android device.', '');
    return;
  }
  if (!pollTimer) pollTimer = setInterval(refresh, POLL_MS);
}

function stopPolling() {
  if (pollTimer) { clearInterval(pollTimer); pollTimer = null; }
}

document.addEventListener('visibilitychange', () => {
  if (document.hidden) stopPolling();
  else { pollCount = 0; refresh(); }
});

refresh();
