'use strict';

// ── Stream row metadata helpers ────────────────────────────────────────────────
// Pure formatters + a small playlist-meta fetcher for the Detected Streams
// page rows: approximate download size, part (segment) count, and duration.
// Loaded as a plain script before streams.js; the pure parts are also
// required from the Node test (test/stream-meta.test.js). No DOM, no
// chrome APIs.
//
// Duration + part count are not carried by Android's /status analysis: every
// rendition of one video shares the same segment count and total duration,
// so the row fetches ONE playlist (the highest-bandwidth variant's media
// playlist, or the group URL for a bare media playlist) and reads its
// EXTINF lines. Size is then duration × that rendition's bitrate.

// playlist URL → { ts, meta: {durationSeconds, parts} | null, promise? }
const metaCache = new Map();
const META_FAIL_TTL_MS = 30_000;
const META_FETCH_TIMEOUT_MS = 6_000;

/** Highest-bandwidth variant of the group (the quality the size column shows), or null. */
function highestVariant(group) {
  let best = null;
  for (const v of (group && group.variants) || []) {
    const rate = (v && (v.averageBandwidth || v.bandwidth)) || 0;
    if (!rate) continue;
    if (!best || rate > ((best.averageBandwidth || best.bandwidth) || 0)) best = v;
  }
  return best;
}

/**
 * Which playlist to read for a group's duration/parts: the best variant's
 * media playlist when its quality is known, otherwise the group URL itself.
 * All variants of a video have the same total duration and segment count.
 */
function pickMetaPlaylist(group) {
  const v = highestVariant(group);
  return (v && v.url) || (group && group.url) || '';
}

/**
 * Parse EXTINF durations and the segment count out of raw playlist text.
 * @returns {{durationSeconds: number, parts: number} | null} — null when the
 *   text carries no EXTINF tags (unknown duration, e.g. a live playlist).
 */
function parsePlaylistMeta(text) {
  let duration = 0;
  let parts = 0;
  let sawExtinf = false;
  for (const raw of String(text || '').split(/\r?\n/)) {
    const line = raw.trim();
    if (line.startsWith('#EXTINF:')) {
      const n = parseFloat(line.slice(8).split(',')[0].trim());
      if (Number.isFinite(n)) { duration += n; sawExtinf = true; }
    } else if (line && !line.startsWith('#')) {
      parts += 1;
    }
  }
  if (!sawExtinf) return null;
  return { durationSeconds: duration, parts };
}

/**
 * Fetch + parse one playlist's duration/part count. Successful results are
 * cached per URL (VOD playlists don't change); failures are retried after
 * META_FAIL_TTL_MS. Concurrent callers share one in-flight request.
 */
function fetchHlsMeta(group) {
  const target = pickMetaPlaylist(group);
  if (!target) return Promise.resolve(null);
  const cached = metaCache.get(target);
  if (cached) {
    if (cached.promise) return cached.promise;
    // Valid meta is cached permanently; null (failed/no EXTINF) retries after the TTL.
    if (cached.meta !== null || Date.now() - cached.ts < META_FAIL_TTL_MS) {
      return Promise.resolve(cached.meta);
    }
  }
  const promise = (async () => {
    try {
      const ctrl = typeof AbortController !== 'undefined' ? new AbortController() : null;
      const timer = ctrl ? setTimeout(() => ctrl.abort(), META_FETCH_TIMEOUT_MS) : null;
      let res;
      try {
        res = await fetch(target, { credentials: 'omit', signal: ctrl ? ctrl.signal : undefined });
      } finally {
        if (timer) clearTimeout(timer);
      }
      if (!res || !res.ok) throw new Error('HTTP ' + (res && res.status || 'network error'));
      const meta = parsePlaylistMeta(await res.text());
      metaCache.set(target, { ts: Date.now(), meta });
      return meta;
    } catch (_) {
      metaCache.set(target, { ts: Date.now(), meta: null });
      return null;
    }
  })();
  metaCache.set(target, { ts: Date.now(), meta: null, promise });
  return promise;
}

/**
 * Approximate download size in bytes for one rendition: the video's shared
 * total duration × this rendition's bitrate. Null when either is unknown.
 */
function variantBytes(meta, variant) {
  if (!meta || !meta.durationSeconds) return null;
  const bps = (variant && (variant.averageBandwidth || variant.bandwidth)) || 0;
  return bps ? Math.round(meta.durationSeconds * bps / 8) : null;
}

/** URL basename with query/fragment stripped — the bold filename line. */
function baseName(url) {
  if (!url) return '';
  const clean = String(url).split('?')[0].split('#')[0];
  return clean.split('/').pop() || clean;
}

/**
 * Truncate a playlist URL for the row: origin + first two path segments,
 * "…" when more remain — e.g.
 * https://test-streams.mux.dev/x36xhzz/url_2/…
 */
function formatTruncatedUrl(url) {
  if (!url) return '';
  const clean = String(url).split('?')[0].split('#')[0];
  const parts = clean.split('/');
  const origin = parts.slice(0, 3).join('/'); // scheme://host
  const path = parts.slice(3);
  if (!path.length) return origin;
  const shown = path.slice(0, 2).join('/');
  return origin + '/' + shown + (path.length > 2 ? '/' : '') + (path.length > 2 ? '…' : '');
}

/** "10m35s" / "1h2m3s" / "45s"; empty for missing/zero. */
function formatDuration(totalSeconds) {
  if (totalSeconds == null || !isFinite(totalSeconds) || totalSeconds <= 0) return '';
  const s = Math.round(totalSeconds);
  const h = Math.floor(s / 3600);
  const m = Math.floor((s % 3600) / 60);
  const r = s % 60;
  if (h) return `${h}h${m ? m + 'm' : ''}${r ? r + 's' : ''}`;
  if (m) return `${m}m${r}s`;
  return `${r}s`;
}

/** "≈ 376.5 MB" / "≈ 1.8 GB"; empty for unknown. */
function formatApproxSize(bytes) {
  if (bytes == null || !isFinite(bytes)) return '';
  const mb = bytes / 1048576;
  if (mb >= 1024) return '≈ ' + (mb / 1024).toFixed(1) + ' GB';
  return '≈ ' + mb.toFixed(1) + ' MB';
}

// Node test runner access; a no-op inside the extension (no module global).
if (typeof module !== 'undefined' && module.exports) {
  module.exports = {
    highestVariant,
    pickMetaPlaylist,
    parsePlaylistMeta,
    fetchHlsMeta,
    variantBytes,
    baseName,
    formatTruncatedUrl,
    formatDuration,
    formatApproxSize,
  };
}
