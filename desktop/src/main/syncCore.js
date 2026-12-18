'use strict';
// Sync rules shared with the Android app (same algorithm, same tests). No Electron here.
const fs = require('node:fs');
const crypto = require('node:crypto');

const CHUNK = 256 * 1024;

/** Content fingerprint for songs that weren't downloaded by Pulse (same file → same key on both devices). */
function contentKey(file) {
  const fd = fs.openSync(file, 'r');
  try {
    const size = fs.fstatSync(fd).size;
    const h = crypto.createHash('sha1');
    const read = (pos, len) => { const b = Buffer.alloc(len); const n = fs.readSync(fd, b, 0, len, pos); return b.subarray(0, n); };
    if (size <= 2 * CHUNK) h.update(read(0, size));
    else { h.update(read(0, CHUNK)); h.update(read(size - CHUNK, CHUNK)); }
    h.update(String(size), 'utf8');
    return `C_${h.digest('hex').slice(0, 24)}`;
  } finally { fs.closeSync(fd); }
}

/** Downloads are identified by their source id ("Youtube_abc"), everything else by content. */
const DOWNLOAD_KEY = /^(Youtube|Soundcloud|Bandcamp|Vimeo|Generic|[A-Z][A-Za-z]+)_[\w-]+$/;
const isSourceKey = (k) => !!k && !k.startsWith('C_') && !k.startsWith('Local_') && !k.startsWith('Sync_') && DOWNLOAD_KEY.test(k);

/** Local track id for a song received from the other device. */
const idForKey = (key) => (isSourceKey(key) ? key : `Sync_${key}`);

/** Newest wins per field group. Returns the merged meta (does not mutate). */
function mergeMeta(a = {}, b = {}) {
  const pick = (x, y, stamp) => ((y?.[stamp] || 0) > (x?.[stamp] || 0) ? y : x);
  const like = pick(a, b, 'likedAt');
  const hasLyr = (t) => !!(t?.lyricsSynced || t?.lyricsPlain);
  let lyr = pick(a, b, 'lyricsAt');
  if (!hasLyr(lyr) && hasLyr(lyr === a ? b : a) && !(lyr.lyricsAt > 0)) lyr = lyr === a ? b : a;   // never lose lyrics to "no stamp"
  return {
    liked: !!like.liked, likedAt: like.likedAt || 0,
    lyricsSynced: lyr.lyricsSynced || null, lyricsPlain: lyr.lyricsPlain || null,
    lyricsOffsetMs: lyr.lyricsOffsetMs || 0, lyricsAt: lyr.lyricsAt || 0,
    plays: Math.max(a.plays || 0, b.plays || 0),
  };
}

/** Playlists: {id, name, keys[], updatedAt, deletedAt}. Newest change wins; deletions are kept as tombstones. */
function mergePlaylists(local = [], remote = []) {
  const stamp = (p) => Math.max(p.updatedAt || 0, p.deletedAt || 0);
  const out = new Map(local.map((p) => [p.id, p]));
  for (const r of remote) {
    const l = out.get(r.id);
    if (!l || stamp(r) > stamp(l)) out.set(r.id, r);
  }
  return [...out.values()].sort((x, y) => (x.createdAt || 0) - (y.createdAt || 0));
}

/**
 * Removed songs: [{key, at}]. Every device keeps the list so a song you removed doesn't come back from
 * another device. Newest removal per key wins; at most MAX_REMOVED are kept (newest first).
 */
const MAX_REMOVED = 5000;
function mergeRemoved(a = [], b = []) {
  const m = new Map();
  for (const r of [...a, ...b]) if (r && typeof r.key === 'string' && r.key && r.at > 0) m.set(r.key, Math.max(m.get(r.key) || 0, r.at));
  return [...m.entries()].map(([key, at]) => ({ key, at })).sort((x, y) => y.at - x.at).slice(0, MAX_REMOVED);
}
/** A removal no longer counts once that song was added again later (downloaded or received after it). */
const stillRemoved = (r, copies) => !copies.some((t) => t && t.key === r.key && (t.addedAt || 0) > r.at);

module.exports = { contentKey, isSourceKey, idForKey, mergeMeta, mergePlaylists, mergeRemoved, stillRemoved, MAX_REMOVED, CHUNK };
