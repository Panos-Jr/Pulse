'use strict';
// Finding the real song behind a title. Downloads often come from channels that aren't the artist
// ("Lofi Beats Channel", "XYZ VEVO", "HYMN"), and titles carry noise ("(Official Video)", "[Lyrics]", "| 4K").
// lookupPlan() turns a title + artist into an ordered list of searches; lyrics and artwork both use it.
// Same rules and test cases as the Android and iPhone apps (test/fixtures/lookup-cases.json).

const NOISE = /\s*[(\[](?:[^)\]]*?\b(?:official|video|audio|lyrics?|lyric\s*video|visuali[sz]er|hd|hq|4k|mv|m\/v|free\s*(?:download|dl)|prod\.?|produced|remaster(?:ed)?|explicit|clean|live|full\s*album|ost)\b[^)\]]*?)[)\]]/gi;
const FEAT = /\s*[(\[]?\s*\b(?:feat\.?|ft\.?|featuring)\s+[^)\]]*[)\]]?/gi;
const TAIL = /\s*(?:\||\/\/|•)\s.*$/;                          // "Song | Channel promo"
const BARE = /\s+(?:official\s+(?:music\s+)?(?:video|audio)|(?:official\s+)?lyrics?(?:\s+video)?|full\s+album|ost|soundtrack)$/i;   // unbracketed noise at the end
const CHANNEL = /\s*(?:-\s*Topic|VEVO|Official(?:\s+(?:Channel|Music))?|Music|Records|TV)$/i;
const UNKNOWN = /^(?:unknown(?: artist)?|various artists?|na|)$/i;

/** Index of the first " - " (or en/em dash) outside (…)/[…], or -1. */
function dashIndex(t) {
  let depth = 0;
  for (let i = 1; i < t.length - 1; i++) {
    const c = t[i];
    if (c === '(' || c === '[') depth++;
    else if (c === ')' || c === ']') depth = Math.max(0, depth - 1);
    else if (depth === 0 && '-–—'.includes(c) && /\s/.test(t[i - 1]) && /\s/.test(t[i + 1])) return i;
  }
  return -1;
}

const squash = (s) => s.replace(/["“”]/g, '').replace(/\s+/g, ' ').trim();
/** Title without video noise, features or promo tails. */
const cleanTitle = (t) => squash(String(t || '').replace(NOISE, '').replace(FEAT, '').replace(TAIL, '')).replace(BARE, '');
/** Artist without channel suffixes; '' when it's unknown. */
const cleanArtist = (a) => { const s = squash(String(a || '').replace(FEAT, '').replace(CHANNEL, '')); return UNKNOWN.test(s) ? '' : s; };

/**
 * Ordered searches for a song:
 *  withArtist: [title, artist] pairs, most likely first ("Artist - Title" in the title beats the uploader)
 *  titleOnly:  titles to search on their own; only trusted when the duration matches
 */
function lookupPlan(title, artist) {
  const t = cleanTitle(title), a = cleanArtist(artist);
  const withArtist = [], titleOnly = [];
  const add = (tt, aa) => {
    tt = squash(tt); aa = cleanArtist(aa);
    if (tt && aa && !withArtist.some(([x, y]) => x.toLowerCase() === tt.toLowerCase() && y.toLowerCase() === aa.toLowerCase())) withArtist.push([tt, aa]);
  };
  const only = (tt) => { tt = squash(tt); if (tt && !titleOnly.some((x) => x.toLowerCase() === tt.toLowerCase())) titleOnly.push(tt); };
  const i = dashIndex(t);
  if (i > 0) { const left = t.slice(0, i).trim(), right = t.slice(i + 1).trim(); add(right, left); add(right, a); only(right); }
  add(t, a);
  only(t);
  return { withArtist, titleOnly };
}

const norm = (s) => String(s || '').toLowerCase().normalize('NFKD').replace(/[\u0300-\u036f]/g, '').replace(/[^\p{L}\p{N}]+/gu, ' ').trim();
/** Loose title match: same words, or one contains the other (for "Song" vs "Song (Remastered 2011)"). */
function sameTitle(a, b) {
  const x = norm(cleanTitle(a)), y = norm(cleanTitle(b));
  return !!x && !!y && (x === y || x.includes(y) || y.includes(x));
}
const closeDuration = (a, b, tol = 8) => !a || !b || Math.abs(a - b) <= tol;

// ── lyrics (LRCLIB) ──────────────────────────────────────────
const LRCLIB = 'https://lrclib.net/api';
const UA = 'Pulse (https://github.com/Panos-Jr/Pulse)';
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function getJson(url, attempts = 3, headers = {}) {
  let last;
  for (let i = 0; i < attempts; i++) {
    if (i) await sleep(1000 * 2 ** (i - 1) + Math.random() * 400);
    try {
      const res = await fetch(url, { headers: { 'User-Agent': UA, ...headers }, signal: AbortSignal.timeout(20000) });
      if (res.status === 404) return null;
      if (res.ok) return await res.json();
      last = new Error(`HTTP ${res.status}`);
      if (res.status !== 429 && res.status < 500) throw last;
    } catch (e) { last = e; if (/HTTP 4\d\d/.test(e.message) && !/429/.test(e.message)) throw e; }
  }
  throw last;
}

const pickLyrics = (o) => ({ synced: o.syncedLyrics || null, plain: o.plainLyrics || (o.instrumental ? '♪ Instrumental ♪' : null) });
const hasLyrics = (o) => o && (o.syncedLyrics || o.plainLyrics || o.instrumental);

/** Lyrics for a song, following lookupPlan. Throws on network failure (so nothing is marked "not found" by mistake). */
async function findLyrics(title, artist, durationSec, get = getJson) {
  const plan = lookupPlan(title, artist);
  const bySynced = (a, b) => !!b.syncedLyrics - !!a.syncedLyrics;
  for (const [t, a] of plan.withArtist) {
    const q = new URLSearchParams({ track_name: t, artist_name: a });
    if (durationSec > 0) q.set('duration', String(durationSec));
    const exact = await get(`${LRCLIB}/get?${q}`);
    if (hasLyrics(exact)) return pickLyrics(exact);
    const list = (await get(`${LRCLIB}/search?${new URLSearchParams({ track_name: t, artist_name: a })}`)) || [];
    const best = list.filter((o) => hasLyrics(o) && closeDuration(o.duration, durationSec)).sort(bySynced)[0];
    if (best) return pickLyrics(best);
  }
  // Title only: the uploader probably isn't the artist. Trust it only with a matching length (or an exact title when the length is unknown).
  for (const t of plan.titleOnly) {
    const list = (await get(`${LRCLIB}/search?${new URLSearchParams({ q: t })}`)) || [];
    const ok = list.filter((o) => hasLyrics(o) && sameTitle(o.trackName || o.name, t) &&
      (durationSec > 0 ? closeDuration(o.duration, durationSec, 5) : norm(o.trackName || o.name) === norm(t)));
    const best = ok.sort(bySynced)[0];
    if (best) return pickLyrics(best);
  }
  return null;
}

// ── artwork (iTunes Search, then Deezer) ─────────────────────
const big = (url) => url.replace(/\/\d+x\d+(bb)?\.(jpg|png)$/i, '/1200x1200bb.$2');

/** Up to `limit` cover candidates [{ url, thumb, title, artist, album, source }], best first. */
async function findArtwork(title, artist, durationSec, { limit = 8, get = getJson } = {}) {
  const plan = lookupPlan(title, artist);
  const out = [];
  const push = (c) => { if (c.url && !out.some((o) => o.url === c.url)) out.push(c); };
  const want = cleanTitle(title).toLowerCase();
  const VARIANT = /\b(remix|instrumental|karaoke|acoustic|live|edit|version|cover|sped up|slowed|8d)\b/i;
  // best first: exact title, then the right artist, then the closest length; remixes etc. last unless the song is one
  const score = (c, d) => (norm(cleanTitle(c.title)) === norm(plan.titleOnly[0] || want) ? 4 : 0)
    + (plan.withArtist.some(([, a]) => norm(c.artist).includes(norm(a))) ? 2 : 0)
    + (durationSec > 0 && d ? Math.max(0, 1 - Math.abs(d - durationSec) / 10) : 0)
    - (VARIANT.test(c.title || '') && !VARIANT.test(want) ? 3 : 0);
  const fromItunes = (r) => ({ url: big(r.artworkUrl100 || ''), thumb: (r.artworkUrl100 || '').replace(/100x100/, '300x300'), title: r.trackName, artist: r.artistName, album: r.collectionName, source: 'Apple Music' });
  const fromDeezer = (r) => ({ url: r.album?.cover_xl, thumb: r.album?.cover_medium, title: r.title, artist: r.artist?.name, album: r.album?.title, source: 'Deezer' });
  const tryAll = async (term, accept) => {
    const it = await get(`https://itunes.apple.com/search?${new URLSearchParams({ term, entity: 'song', limit: '15' })}`).catch(() => null);
    for (const r of it?.results || []) { const d = (r.trackTimeMillis || 0) / 1000; if (accept(r.trackName, r.artistName, d)) { const c = fromItunes(r); c.score = score(c, d); push(c); } }
    const dz = await get(`https://api.deezer.com/search?${new URLSearchParams({ q: term, limit: '15' })}`).catch(() => null);
    for (const r of dz?.data || []) if (accept(r.title, r.artist?.name, r.duration || 0)) { const c = fromDeezer(r); c.score = score(c, r.duration || 0); push(c); }
  };
  for (const [t, a] of plan.withArtist) {
    if (out.length >= limit * 2) break;
    await tryAll(`${a} ${t}`, (rt, ra, d) => sameTitle(rt, t) && (norm(ra).includes(norm(a)) || norm(a).includes(norm(ra)) || (durationSec > 0 && closeDuration(d, durationSec, 4))));
  }
  for (const t of plan.titleOnly) {
    if (out.length >= limit) break;
    await tryAll(t, (rt, _ra, d) => sameTitle(rt, t) && (durationSec > 0 ? closeDuration(d, durationSec, 5) : norm(rt) === norm(t)));
  }
  // one tile per album: Apple Music and Deezer often have the same cover
  const seen = new Set();
  return out.sort((a, b) => b.score - a.score)
    .filter((c) => { const k = `${norm(c.album || c.title)}|${norm(c.artist).split(' ')[0]}`; return seen.has(k) ? false : seen.add(k); })
    .slice(0, limit).map(({ score, ...c }) => c);
}

module.exports = { lookupPlan, cleanTitle, cleanArtist, sameTitle, findLyrics, findArtwork, getJson, dashIndex };
