'use strict';

// Regression tests for the streams-page row helpers (stream-meta.js):
// playlist meta parsing (duration/parts), per-rendition size math, and the
// URL/duration/size formatters shown in the row. Run:
//   node test/stream-meta.test.js
//
// The VOD playlist text below is the shape of a real media playlist
// (#EXTINF lines + segment URIs); the mux.dev fixtures mirror the captured
// device test stream.

const assert = require('node:assert');
const {
  highestVariant,
  pickMetaPlaylist,
  parsePlaylistMeta,
  fetchHlsMeta,
  variantBytes,
  baseName,
  formatTruncatedUrl,
  formatDuration,
  formatApproxSize,
} = require('../stream-meta.js');

// ── parsePlaylistMeta ─────────────────────────────────────────────────────────

const vodText = [
  '#EXTM3U',
  '#EXT-X-VERSION:3',
  '#EXT-X-TARGETDURATION:10',
  '#EXT-X-PLAYLIST-TYPE:VOD',
  '#EXTINF:9.987,',
  'seg/a-00001.ts',
  '#EXTINF:9.987,',
  'seg/a-00002.ts',
  '#EXTINF:10.0,',
  'seg/a-00003.ts',
  '#EXT-X-ENDLIST',
  '',
].join('\n');

assert.deepStrictEqual(parsePlaylistMeta(vodText), { durationSeconds: 29.974, parts: 3 });

// CRLF line endings (some CDNs) must parse the same way.
assert.deepStrictEqual(
  parsePlaylistMeta(vodText.replace(/\n/g, '\r\n')),
  { durationSeconds: 29.974, parts: 3 },
);

// Live playlists carry no EXTINF durations → unknown, not zero.
const liveText = '#EXTM3U\n#EXT-X-TARGETDURATION:6\nseg/live-00001.ts\n';
assert.strictEqual(parsePlaylistMeta(liveText), null);

// Non-playlist garbage → null (never NaN numbers).
assert.strictEqual(parsePlaylistMeta('<html>404 page</html>'), null);
assert.strictEqual(parsePlaylistMeta(''), null);
assert.strictEqual(parsePlaylistMeta(null), null);

// ── highestVariant / pickMetaPlaylist ────────────────────────────────────────

const group = {
  url: 'https://test-streams.mux.dev/x36xhzz.m3u8',
  variants: [
    { url: 'https://test-streams.mux.dev/x36xhzz/url_6/193039199_mp4_h264_aac_ld_8.m3u8', bandwidth: 8_000_000, resolution: '1920x1080', averageBandwidth: 8_060_000 },
    { url: 'https://test-streams.mux.dev/x36xhzz/url_0/193039199_mp4_h264_aac_ld_0.m3u8', bandwidth: 300_000, resolution: '320x184', averageBandwidth: 278_000 },
    // Rate 0 must be skipped even though it sorts after nothing.
    { url: 'https://test-streams.mux.dev/x36xhzz/seg/fallback.ts', bandwidth: 0, resolution: '', averageBandwidth: 0 },
  ],
};

assert.strictEqual(highestVariant(group).url, group.variants[0].url);
assert.strictEqual(highestVariant({}), null);
assert.strictEqual(highestVariant({ variants: [] }), null);
assert.strictEqual(highestVariant(null), null);
assert.strictEqual(
  pickMetaPlaylist(group),
  'https://test-streams.mux.dev/x36xhzz/url_6/193039199_mp4_h264_aac_ld_8.m3u8',
);
// Bare media playlist (single pseudo-variant with rate 0) → read the group URL.
assert.strictEqual(
  pickMetaPlaylist({ url: 'https://ex.com/a.m3u8', variants: [{ url: 'https://ex.com/seg-00001.ts', bandwidth: 0 }] }),
  'https://ex.com/a.m3u8',
);
assert.strictEqual(pickMetaPlaylist({}), '');

// ── variantBytes ──────────────────────────────────────────────────────────────

const meta = { durationSeconds: 635, parts: 64 };
assert.strictEqual(variantBytes(meta, { bandwidth: 8_000_000 }), Math.round((635 * 8_000_000) / 8));
// averageBandwidth wins when present (real mux.dev data).
assert.strictEqual(
  variantBytes(meta, { bandwidth: 8_000_000, averageBandwidth: 8_060_000 }),
  Math.round((635 * 8_060_000) / 8),
);
assert.strictEqual(variantBytes(null, { bandwidth: 8_000_000 }), null);
assert.strictEqual(variantBytes(meta, {}), null);
assert.strictEqual(variantBytes(meta, null), null);

// ── baseName ──────────────────────────────────────────────────────────────────

assert.strictEqual(
  baseName('https://test-streams.mux.dev/x36xhzz/url_2/193039199_mp4_h264_aac_ld_7.mp4?hdnts=1'),
  '193039199_mp4_h264_aac_ld_7.mp4',
);
assert.strictEqual(baseName('https://ex.com/a/b#frag'), 'b');
assert.strictEqual(baseName(''), '');
assert.strictEqual(baseName(null), '');

// ── formatTruncatedUrl ────────────────────────────────────────────────────────

// The reference shape from the design: origin + first two path segments + "/…"
assert.strictEqual(
  formatTruncatedUrl('https://test-streams.mux.dev/x36xhzz/url_2/193039199_mp4_h264_aac_ld_7.mp4'),
  'https://test-streams.mux.dev/x36xhzz/url_2/…',
);
assert.strictEqual(
  formatTruncatedUrl('https://test-streams.mux.dev/x36xhzz/url_0'),
  'https://test-streams.mux.dev/x36xhzz/url_0',
);
assert.strictEqual(
  formatTruncatedUrl('https://ex.com/one'),
  'https://ex.com/one',
);
// Query string is part of no displayed URL.
assert.strictEqual(
  formatTruncatedUrl('https://ex.com/a/b/c?x=1'),
  'https://ex.com/a/b/…',
);
assert.strictEqual(formatTruncatedUrl(''), '');

// ── formatDuration ────────────────────────────────────────────────────────────

assert.strictEqual(formatDuration(635), '10m35s');
assert.strictEqual(formatDuration(3735), '1h2m15s');
assert.strictEqual(formatDuration(60), '1m0s');
assert.strictEqual(formatDuration(45), '45s');
assert.strictEqual(formatDuration(0), '');
assert.strictEqual(formatDuration(null), '');
assert.strictEqual(formatDuration(NaN), '');

// ── formatApproxSize ──────────────────────────────────────────────────────────

assert.strictEqual(formatApproxSize(50_600_000), '≈ 48.3 MB');
assert.strictEqual(formatApproxSize(376_500_000), '≈ 359.1 MB');
assert.strictEqual(formatApproxSize(2_000_000_000), '≈ 1.9 GB');
assert.strictEqual(formatApproxSize(null), '');

// ── fetchHlsMeta: caching + concurrent sharing ───────────────────────────────

(async () => {
  let originalFetch = globalThis.fetch;

  // Successful playlist is cached: the second call must not re-fetch.
  {
    let calls = 0;
    globalThis.fetch = async (url) => {
      calls += 1;
      assert.strictEqual(url, 'https://cache-test-1.example.com/m.m3u8');
      return { ok: true, text: async () => vodText };
    };
    const g = { url: 'https://cache-test-1.example.com/m.m3u8', variants: [] };
    assert.deepStrictEqual(await fetchHlsMeta(g), { durationSeconds: 29.974, parts: 3 });
    assert.deepStrictEqual(await fetchHlsMeta(g), { durationSeconds: 29.974, parts: 3 });
    assert.strictEqual(calls, 1);
  }

  // Failed fetch caches null (no hammering within the fail TTL) but resolves null.
  {
    let calls = 0;
    globalThis.fetch = async () => {
      calls += 1;
      return { ok: false, status: 403 };
    };
    const g = { url: 'https://cache-test-2.example.com/m.m3u8', variants: [] };
    assert.strictEqual(await fetchHlsMeta(g), null);
    assert.strictEqual(await fetchHlsMeta(g), null);
    assert.strictEqual(calls, 1);
  }

  // Concurrent callers share one in-flight request.
  {
    let calls = 0;
    globalThis.fetch = async () => {
      calls += 1;
      return { ok: true, text: async () => vodText };
    };
    const g = { url: 'https://cache-test-3.example.com/m.m3u8', variants: [] };
    const [a, b] = await Promise.all([fetchHlsMeta(g), fetchHlsMeta(g)]);
    assert.strictEqual(calls, 1);
    assert.deepStrictEqual(a, b);
    assert.strictEqual(a.parts, 3);
  }

  // No target URL at all → immediate null, no fetch.
  {
    globalThis.fetch = async () => { throw new Error('must not be called'); };
    assert.strictEqual(await fetchHlsMeta({}), null);
    assert.strictEqual(await fetchHlsMeta(null), null);
  }

  globalThis.fetch = originalFetch;

  console.log('stream-meta: all assertions passed');
})().catch((err) => {
  console.error(err);
  process.exit(1);
});
