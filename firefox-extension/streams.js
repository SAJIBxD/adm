'use strict';

// ── Detected Streams page ─────────────────────────────────────────────────────────
// Opened by the floating button (or the popup) for one browser tab. Lists the
// HLS videos the extension detected for that tab. The background script groups
// related playlists (master + its child media playlists + audio/subtitle
// renditions) into one entry per video.
//
// Each video is one card of rows — one row per quality rendition. A row shows
// exactly: the rendition's approximate total size and part count, its playlist
// URL (truncated) with the file name, resolution, duration, and a download
// button that queues that rendition on the Android device.
//
// Duration + part count are shared across every rendition of a video; they are
// read from ONE media playlist (see stream-meta.js). A rendition's size is
// that duration × the rendition's bitrate.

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

function fmtBitrate(bps) {
  if (!bps) return '';
  if (bps >= 1_000_000) return (bps / 1_000_000).toFixed(1) + ' Mbps';
  return Math.round(bps / 1000) + ' kbps';
}

function setResponse(text, mode = '') {
  responseArea.textContent = text || '';
  responseArea.className = 'response-area' + (mode ? ' ' + mode : '');
}

// ── Downloads ─────────────────────────────────────────────────────────────────

function downloadButton(streamUrl) {
  const btn = document.createElement('button');
  btn.className = 'btn btn-download';
  btn.title = 'Download this quality';
  const state = jobState.get(streamUrl);
  if (state === 'done') {
    btn.disabled = true;
    btn.textContent = '✓ Queued';
  } else {
    btn.textContent = '⬇';
  }
  btn.addEventListener('click', () => queueDownload(btn, streamUrl));
  return btn;
}

function queueDownload(btn, streamUrl) {
  btn.disabled = true;
  btn.textContent = '…';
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
      btn.textContent = '⬇';
      setResponse('Download failed: ' + (resp?.error || 'unknown error'), 'error');
    }
  });
}

// ── Row rendering ─────────────────────────────────────────────────────────────

function filmIcon() {
  // Static SVG built via DOM (no innerHTML) — film reel with play triangle.
  const svgNS = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(svgNS, 'svg');
  svg.setAttribute('viewBox', '0 0 16 16');
  svg.setAttribute('width', '16');
  svg.setAttribute('height', '16');
  svg.setAttribute('aria-hidden', 'true');
  const ring = document.createElementNS(svgNS, 'circle');
  ring.setAttribute('cx', '8');
  ring.setAttribute('cy', '8');
  ring.setAttribute('r', '7');
  ring.setAttribute('fill', 'none');
  ring.setAttribute('stroke', 'currentColor');
  ring.setAttribute('stroke-width', '1.5');
  const play = document.createElementNS(svgNS, 'path');
  play.setAttribute('d', 'M6.4 5.1l4.8 2.9-4.8 2.9z');
  play.setAttribute('fill', 'currentColor');
  svg.appendChild(ring);
  svg.appendChild(play);
  return svg;
}

function buildRow(variant, total) {
  const row = document.createElement('div');
  row.className = 'q-row';

  const icon = document.createElement('span');
  icon.className = 'q-icon';
  icon.appendChild(filmIcon());
  row.appendChild(icon);

  // Column 2 — approximate size + part count (shared across renditions).
  const summary = document.createElement('div');
  summary.className = 'q-summary';
  const sizeEl = document.createElement('div');
  sizeEl.className = 'q-size';
  sizeEl.textContent = '—';
  const partsEl = document.createElement('div');
  partsEl.className = 'q-parts';
  partsEl.textContent = '…';
  summary.appendChild(sizeEl);
  summary.appendChild(partsEl);
  row.appendChild(summary);

  // Column 3 — truncated playlist URL, file name below it.
  const idEl = document.createElement('div');
  idEl.className = 'q-id';
  const urlEl = document.createElement('div');
  urlEl.className = 'q-url';
  urlEl.textContent = formatTruncatedUrl(variant.url);
  urlEl.title = variant.url;
  const nameEl = document.createElement('div');
  nameEl.className = 'q-name';
  nameEl.textContent = baseName(variant.url) || 'stream';
  idEl.appendChild(urlEl);
  idEl.appendChild(nameEl);
  row.appendChild(idEl);

  // Column 4 — resolution + duration facts.
  const facts = document.createElement('div');
  facts.className = 'q-facts';
  const rate = variant.averageBandwidth || variant.bandwidth;
  if (variant.resolution || rate) {
    const resLine = document.createElement('div');
    resLine.textContent = 'Resolution: ' +
      (variant.resolution || (rate ? fmtBitrate(rate) : '—'));
    facts.appendChild(resLine);
  }
  const durLine = document.createElement('div');
  durLine.textContent = 'Duration: …';
  facts.appendChild(durLine);
  row.appendChild(facts);

  // Column 5 — download this rendition.
  // A master rendition's URL is that quality's media playlist, so posting it
  // makes Android download exactly this quality. For a bare media playlist
  // the single row downloads the stream itself.
  if (variant.url && (variant.resolution || variant.bandwidth || variant.averageBandwidth || total === 1)) {
    row.appendChild(downloadButton(variant.url));
  }

  return { row, sizeEl, partsEl, durationEl: durLine };
}

function fillRowMeta(parts, meta, variant) {
  const sizeText = meta ? formatApproxSize(variantBytes(meta, variant)) : '';
  parts.sizeEl.textContent = sizeText || '—';
  parts.partsEl.textContent = meta ? `${meta.parts} parts` : '—';
  const dur = meta ? formatDuration(meta.durationSeconds) : '';
  parts.durationEl.textContent = dur ? `Duration: ${dur}` : 'Duration: —';
  if (!dur) parts.durationEl.classList.add('q-unknown');
}

function renderGroup(stream) {
  const card = document.createElement('div');
  card.className = 'stream-card';

  const variants = (Array.isArray(stream.variants) ? stream.variants : [])
    .filter(v => v && v.url);
  const rows = variants.map(v => buildRow(v, variants.length));
  for (const r of rows) card.appendChild(r.row);

  if (variants.length === 0) {
    const note = document.createElement('div');
    note.className = 'q-note';
    note.textContent = stream.status === 'analyzing'
      ? 'Analyzing qualities on your Android device…'
      : (stream.status === 'failed' ? 'No qualities found for this stream.' : 'Waiting for stream details…');
    card.appendChild(note);
  }
  if (stream.error) {
    const err = document.createElement('div');
    err.className = 'q-note error';
    err.textContent = stream.error;
    card.appendChild(err);
  }

  // One playlist fetch per video supplies the shared duration + part count;
  // each row's size is then duration × that rendition's bitrate.
  fetchHlsMeta(stream).then(meta => {
    variants.forEach((v, i) => fillRowMeta(rows[i], meta, v));
  });

  return card;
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
  for (const stream of streams) streamList.appendChild(renderGroup(stream));
}

// ── Load + polling ────────────────────────────────────────────────────────────

function needsPolling(streams) {
  // Keep polling while any video entry is still analyzing. A grouped entry
  // whose manifest relationships are all resolved (or whose members all
  // failed) needs no further polls.
  return (streams || []).some(s => s.status === 'analyzing');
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
    ? `${streams.length} video${streams.length === 1 ? '' : 's'} detected for this tab`
    : 'No videos yet';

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
