'use strict';

// ── HLS stream grouping ─────────────────────────────────────────────────────────
// Pure, dependency-free logic that collapses related playlists into one video
// entry. A master playlist lists its child media (video) playlists, audio
// renditions and subtitle renditions in the manifest itself; the extension has
// to relate those captured playlists back to the master without URL-pattern
// guessing, using only the manifest relationships Android's HlsAnalyzer already
// extracted (variant URLs, EXT-X-MEDIA audio/subtitle rendition URLs).
//
// Loaded as a plain script before background.js (extension) and require'd from
// the Node test runner (test/grouping.test.js). No DOM, no chrome APIs.

/**
 * The set of playlist URLs a stream entry is related to: its own URL, the
 * URLs of its quality variants (a master lists its child media playlists),
 * and the URLs of its audio/subtitle renditions.
 * @param {object} stream - { url, variants[], audioTracks[], subtitleTracks[] }
 * @returns {Set<string>}
 */
function relationSet(stream) {
  const set = new Set();
  const s = stream || {};
  if (typeof s.url === 'string' && s.url) set.add(s.url);
  for (const v of s.variants || []) {
    if (v && typeof v.url === 'string' && v.url) set.add(v.url);
  }
  for (const a of s.audioTracks || []) {
    if (a && typeof a.url === 'string' && a.url) set.add(a.url);
  }
  for (const t of s.subtitleTracks || []) {
    if (t && typeof t.url === 'string' && t.url) set.add(t.url);
  }
  return set;
}

/**
 * Heuristic: does this analyzed stream describe a *master* playlist (i.e. a
 * manifest with quality/audio/subtitle relationships)? Android's HlsAnalyzer
 * reports a single "variant" for media playlists (whose URL is a segment),
 * while masters list child playlists and carry EXT-X-MEDIA tracks.
 * @param {object} stream
 * @returns {boolean}
 */
function looksLikeMaster(stream) {
  const s = stream || {};
  if ((s.subtitleTracks || []).length > 0) return true;
  if ((s.audioTracks || []).length > 0) return true;
  if ((s.variants || []).some(v => v && (v.resolution || v.bandwidth))) return true;
  return false;
}

/** Ordering score for picking a group's primary entry (the download URL). */
function primaryScore(stream) {
  let score = 0;
  if (looksLikeMaster(stream)) score += 100_000;
  score += relationSet(stream).size * 10;
  score += (stream.variants || []).length;
  return score;
}

/** Dedupe an array of track objects by URL, falling back to name+language. */
function dedupeTracks(tracks) {
  const seen = new Set();
  const out = [];
  for (const t of tracks) {
    if (!t) continue;
    const hasUrl = typeof t.url === 'string' && t.url !== '';
    // URL-bearing tracks dedupe by URL; URL-less tracks by name+language.
    // A URL-less "English" subtitle must not swallow a different one, but
    // two identical URL-less name:lang pairs are duplicates.
    const key = hasUrl ? 'u:' + t.url : 'n:' + (t.name || '') + ':' + (t.language || '');
    if (seen.has(key)) continue;
    seen.add(key);
    out.push(t);
  }
  return out;
}

/**
 * Group related streams into video entries.
 *
 * Two streams belong to one group when their relation sets intersect (one of
 * the playlists a stream relates to is the other stream's own playlist, or
 * they share an audio/subtitle rendition). Union-find keeps this stable in
 * O(n·k): a master linking to 29 subtitle playlists relates all of them to
 * each other through the master.
 *
 * @param {object[]} streams - stream entries in get_tab_streams shape
 *   ({ url, pageUrl?, status?, error?, detectedAt?, variants[], audioTracks[], subtitleTracks[] })
 * @returns {object[]} groups - one entry per video:
 *   { url (primary/download URL), pageUrl, status, error, detectedAt,
 *     variants[], audioTracks[], subtitleTracks[], members[], memberCount }
 */
function groupStreams(streams) {
  // Spec item 1: identical playlist URLs (captured from several sources) are
  // collapsed before grouping.
  const urlSeen = new Set();
  const entries = [];
  for (const s of streams || []) {
    if (!s || typeof s.url !== 'string' || s.url === '') continue;
    if (urlSeen.has(s.url)) continue;
    urlSeen.add(s.url);
    entries.push(s);
  }
  const parent = entries.map((_, i) => i);
  const find = i => {
    while (parent[i] !== i) { parent[i] = parent[parent[i]]; i = parent[i]; }
    return i;
  };
  const union = (a, b) => { const ra = find(a); const rb = find(b); if (ra !== rb) parent[ra] = rb; };

  const relSets = entries.map(relationSet);
  for (let i = 0; i < relSets.length; i++) {
    for (let j = i + 1; j < relSets.length; j++) {
      outer: for (const u of relSets[i]) {
        if (relSets[j].has(u)) { union(i, j); break outer; }
      }
    }
  }

  const byRoot = new Map();
  entries.forEach((s, i) => {
    const r = find(i);
    if (!byRoot.has(r)) byRoot.set(r, []);
    byRoot.get(r).push(s);
  });

  const groups = [];
  for (const members of byRoot.values()) {
    let primary = members[0];
    for (const m of members) {
      if (primaryScore(m) > primaryScore(primary)) primary = m;
    }
    // Primary first so its manifest order leads the merged lists.
    const ordered = [primary].concat(members.filter(m => m !== primary));

    const variantSeen = new Set();
    const variants = [];
    const audioTracks = [];
    const subtitleTracks = [];
    for (const m of ordered) {
      // A master's variants are its quality renditions (child playlists).
      // A bare media playlist's single "variant" is just a segment URL — only
      // keep it when the group has no master to supply real qualities.
      if (m.variants && m.variants.length && (looksLikeMaster(m) || !members.some(looksLikeMaster))) {
        for (const v of m.variants) {
          if (v && v.url && !variantSeen.has(v.url)) { variantSeen.add(v.url); variants.push(v); }
        }
      }
      audioTracks.push(...(m.audioTracks || []));
      subtitleTracks.push(...(m.subtitleTracks || []));
    }

    // Status: analyzing beats analyzed beats failed beats unknown — an
    // unresolved member keeps the card polling; a failure only wins when no
    // member succeeded or is still working.
    const status =
      members.some(m => m.status === 'analyzing') ? 'analyzing' :
      members.some(m => m.status === 'analyzed') ? 'analyzed' :
      members.some(m => m.status === 'failed') ? 'failed' :
      members.some(m => m.status === 'unknown') ? 'unknown' :
      primary.status;
    const failed = status === 'failed';
    const error = failed ? (members.find(m => m.error)?.error || primary.error) || null : null;
    const detectedAt = members.reduce((min, m) => (m.detectedAt && (min === 0 || m.detectedAt < min) ? m.detectedAt : min), 0);

    groups.push({
      url: primary.url,
      pageUrl: primary.pageUrl || '',
      status,
      error,
      detectedAt,
      variants,
      audioTracks: dedupeTracks(audioTracks),
      subtitleTracks: dedupeTracks(subtitleTracks),
      members: ordered.map(m => m.url),
      memberCount: members.length,
    });
  }
  return groups;
}

// Node test runner access; a no-op inside the extension (no module global).
if (typeof module !== 'undefined' && module.exports) {
  module.exports = { groupStreams, relationSet, looksLikeMaster, primaryScore };
}
