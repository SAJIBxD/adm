'use strict';

// Regression tests for HLS stream deduplication + grouping (grouping.js).
// Run: node test/grouping.test.js
//
// The fixture data mirrors the two real devices captured during testing:
//   Case 1 — Ooyala-style CDN (edge1-vienna-sprintcdn.oiphbf24.com):
//     master lang/ur1set/master.m3u8 (1280x720 @ 1.2 Mbps, 29 subtitle
//     renditions, audio rendition index-v1-a1.m3u8) plus separately
//     captured child audio + subtitle playlists.
//   Case 2 — mux.dev test stream: master x36xhzz.m3u8 with 5 media
//     renditions, plus separately captured child media playlists
//     url_0/… and url_6/…
//
// Before this work each captured playlist became its own card on the
// streams page; after, each case must collapse to exactly one entry.

const assert = require('node:assert');
const { groupStreams, relationSet } = require('../grouping.js');

// ── Case 1: Ooyala-style master + audio rendition + subtitle rendition ───────

const ooyalaMaster = {
  url: 'https://edge1-vienna-sprintcdn.oiphbf24.com/v/…/lang/ur1set/master.m3u8',
  pageUrl: 'https://example-video-site/watch/4712',
  status: 'analyzed',
  detectedAt: 1000,
  variants: [
    { url: 'https://edge1-vienna-sprintcdn.oiphbf24.com/v/…/lang/ur1set/idx-1280x720.m3u8',
      bandwidth: 1_200_000, resolution: '1280x720', averageBandwidth: 1_150_000 },
  ],
  audioTracks: [
    { name: 'English', language: 'eng', default: true, url: 'https://edge1-vienna-sprintcdn.oiphbf24.com/v/…/index-v1-a1.m3u8' },
  ],
  subtitleTracks: Array.from({ length: 29 }, (_, i) => ({
    name: `Sub${i + 1}`,
    language: i === 0 ? 'eng' : '',
    default: i === 0,
    url: `https://edge1-vienna-sprintcdn.oiphbf24.com/v/…/lang/${['eng', 'fra', 'deu'][i % 3]}/sub_${i}_vkf83fvj8.m3u8`,
  })),
};

const ooyalaAudio = {
  url: 'https://edge1-vienna-sprintcdn.oiphbf24.com/v/…/index-v1-a1.m3u8',
  pageUrl: 'https://example-video-site/watch/4712',
  status: 'analyzed',
  detectedAt: 1001,
  variants: [
    { url: 'https://edge1-vienna-sprintcdn.oiphbf24.com/v/…/seg/index-v1-a1-00001.ts',
      bandwidth: 0, resolution: '', averageBandwidth: 0 },
  ],
  audioTracks: [],
  subtitleTracks: [],
};

const ooyalaSubtitle = {
  url: 'https://edge1-vienna-sprintcdn.oiphbf24.com/v/…/lang/eng/sub_0_vkf83fvj8.m3u8',
  pageUrl: 'https://example-video-site/watch/4712',
  status: 'analyzed',
  detectedAt: 1002,
  variants: [
    { url: 'https://edge1-vienna-sprintcdn.oiphbf24.com/v/…/sub0/en.vtt',
      bandwidth: 0, resolution: '', averageBandwidth: 0 },
  ],
  audioTracks: [],
  subtitleTracks: [],
};

function case1() {
  const groups = groupStreams([ooyalaMaster, ooyalaAudio, ooyalaSubtitle]);
  assert.strictEqual(groups.length, 1, 'case 1: all 3 playlists must collapse to one entry');
  const g = groups[0];
  assert.strictEqual(g.url, ooyalaMaster.url, 'case 1: primary must be the master');
  assert.strictEqual(g.memberCount, 3);
  assert.strictEqual(g.variants.length, 1, 'case 1: exactly one quality rendition (children\'s segment URLs dropped)');
  assert.strictEqual(g.variants[0].resolution, '1280x720');
  assert.strictEqual(g.audioTracks.length, 1, 'case 1: master\'s audio rendition');
  assert.strictEqual(g.subtitleTracks.length, 29, 'case 1: all 29 subtitle renditions aggregated');
  assert.strictEqual(g.status, 'analyzed');
  console.log('✓ case 1: oiphbf24 master + audio + subtitle playlist → 1 entry');
}

// ── Case 2: mux.dev master + captured child media playlists ──────────────────

const muxMaster = {
  url: 'https://test-streams.mux.dev/x36xhzz.m3u8',
  pageUrl: 'https://mux.com/play/test',
  status: 'analyzed',
  detectedAt: 2000,
  variants: [
    { url: 'https://test-streams.mux.dev/x36xhzz/717960239.mp4', bandwidth: 6_200_000, resolution: '1920x1080', averageBandwidth: 6_000_000 },
    { url: 'https://test-streams.mux.dev/x36xhzz/305689913.mp4', bandwidth: 2_100_000, resolution: '1280x720', averageBandwidth: 2_000_000 },
    { url: 'https://test-streams.mux.dev/x36xhzz/83886076.mp4', bandwidth: 836_000, resolution: '848x480', averageBandwidth: 800_000 },
    { url: 'https://test-streams.mux.dev/x36xhzz/46099200.mp4', bandwidth: 461_000, resolution: '512x288', averageBandwidth: 440_000 },
    { url: 'https://test-streams.mux.dev/x36xhzz/24576000.mp4', bandwidth: 246_000, resolution: '320x184', averageBandwidth: 230_000 },
  ],
  audioTracks: [],
  subtitleTracks: [],
};

const muxChild6 = {
  url: 'https://test-streams.mux.dev/x36xhzz/717960239.mp4',
  pageUrl: 'https://mux.com/play/test',
  status: 'analyzed',
  detectedAt: 2001,
  variants: [
    // HlsAnalyzer's media-playlist path: one "variant" that is actually the
    // first segment URL.
    { url: 'https://test-streams.mux.dev/x36xhzz/717960239-00001.mp4',
      bandwidth: 0, resolution: '', averageBandwidth: 0 },
  ],
  audioTracks: [],
  subtitleTracks: [],
};

const muxChild0 = {
  url: 'https://test-streams.mux.dev/x36xhzz/24576000.mp4',
  pageUrl: 'https://mux.com/play/test',
  status: 'analyzed',
  detectedAt: 2002,
  variants: [
    { url: 'https://test-streams.mux.dev/x36xhzz/24576000-00001.mp4',
      bandwidth: 0, resolution: '', averageBandwidth: 0 },
  ],
  audioTracks: [],
  subtitleTracks: [],
};

function case2() {
  const groups = groupStreams([muxMaster, muxChild6, muxChild0]);
  assert.strictEqual(groups.length, 1, 'case 2: master + 2 child media playlists → 1 entry');
  const g = groups[0];
  assert.strictEqual(g.url, muxMaster.url, 'case 2: primary must be the master');
  assert.strictEqual(g.memberCount, 3);
  assert.strictEqual(g.variants.length, 5, 'case 2: all 5 qualities from the master kept');
  const resolutions = g.variants.map(v => v.resolution).sort();
  assert.deepStrictEqual(resolutions, ['1280x720', '1920x1080', '320x184', '512x288', '848x480'],
    'case 2: master resolutions intact');
  assert.strictEqual(g.audioTracks.length, 0);
  assert.strictEqual(g.subtitleTracks.length, 0);
  console.log('✓ case 2: mux.dev master + 2 child playlists → 1 entry, 5 qualities');
}

// ── Spec item 1: identical URL dedup ─────────────────────────────────────────

function dedup() {
  const dup = [
    { url: 'https://test-streams.mux.dev/x36xhzz.m3u8', pageUrl: '', status: 'analyzing',
      variants: [], audioTracks: [], subtitleTracks: [] },
    { url: 'https://test-streams.mux.dev/x36xhzz.m3u8', pageUrl: '', status: 'analyzing',
      variants: [], audioTracks: [], subtitleTracks: [] },
  ];
  const groups = groupStreams(dup);
  assert.strictEqual(groups.length, 1, 'duplicate URLs collapse to one entry');
  console.log('✓ identical URLs deduplicated');
}

// ── Unrelated streams stay separate ──────────────────────────────────────────

function independent() {
  const groups = groupStreams([
    { url: 'https://a.example/m1.m3u8', pageUrl: '', status: 'analyzed',
      variants: [{ url: 'https://a.example/hd.m3u8', bandwidth: 5_000_000, resolution: '1280x720' }],
      audioTracks: [], subtitleTracks: [] },
    { url: 'https://b.example/m2.m3u8', pageUrl: '', status: 'analyzed',
      variants: [{ url: 'https://b.example/hd.m3u8', bandwidth: 5_000_000, resolution: '1280x720' }],
      audioTracks: [], subtitleTracks: [] },
  ]);
  assert.strictEqual(groups.length, 2, 'unrelated masters must not be merged');
  console.log('✓ unrelated masters remain separate');
}

// ── Download primary = master (Android picks highest-bandwidth rendition) ────

function primaryIsMaster() {
  const groups = groupStreams([muxChild6, muxMaster]);
  assert.strictEqual(groups[0].url, muxMaster.url,
    'group primary must be the master so Android can pick the best variant');
  console.log('✓ master selected as group primary (download URL)');
}

// ── Bare media playlist (no master seen) keeps its own single rendition ──────

function bareMedia() {
  const groups = groupStreams([muxChild6]);
  assert.strictEqual(groups.length, 1);
  assert.strictEqual(groups[0].url, muxChild6.url, 'standalone child is its own entry');
  assert.strictEqual(groups[0].variants.length, 1, 'standalone child keeps its segment variant');
  console.log('✓ standalone media playlist renders as its own entry');
}

// ── Status aggregation: one failed member does not poison the group ─────────

function statusAggregation() {
  const groups = groupStreams([
    { url: muxMaster.url, pageUrl: '', status: 'analyzed',
      variants: muxMaster.variants, audioTracks: [], subtitleTracks: [] },
    { url: muxChild6.url, pageUrl: '', status: 'failed', error: 'timeout',
      variants: [], audioTracks: [], subtitleTracks: [] },
  ]);
  assert.strictEqual(groups.length, 1);
  assert.strictEqual(groups[0].status, 'analyzed', 'analyzed member wins over a failed child');
  assert.strictEqual(groups[0].error, null);
  console.log('✓ status aggregation prefers the analyzed member');
}

function analyzingWins() {
  const groups = groupStreams([
    { url: muxMaster.url, pageUrl: '', status: 'analyzing',
      variants: [], audioTracks: [], subtitleTracks: [] },
    { url: muxChild6.url, pageUrl: '', status: 'analyzed',
      variants: muxChild6.variants, audioTracks: [], subtitleTracks: [] },
  ]);
  assert.strictEqual(groups[0].status, 'analyzing', 'any analyzing member keeps polling');
  console.log('✓ analyzing status keeps the group polling');
}

// ── Relation set sanity ───────────────────────────────────────────────────────

function relationSetShape() {
  const set = relationSet(ooyalaMaster);
  assert.ok(set.has(ooyalaMaster.url));
  assert.ok(set.has('https://edge1-vienna-sprintcdn.oiphbf24.com/v/…/index-v1-a1.m3u8'),
    'audio rendition URL in master relation set');
  assert.strictEqual(set.size, 1 + ooyalaMaster.variants.length + ooyalaMaster.audioTracks.length + ooyalaMaster.subtitleTracks.length);
  console.log('✓ relation set = self + variants + audio + subtitle renditions');
}

[case1, case2, dedup, independent, primaryIsMaster, bareMedia,
 statusAggregation, analyzingWins, relationSetShape].forEach(fn => fn());
console.log('\nAll HLS grouping tests passed ✓');
