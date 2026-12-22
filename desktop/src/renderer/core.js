// App state + actions. Components re-render from `A` via useApp(); position updates are separate (usePosition).
import { useState, useEffect } from '../../node_modules/htm/preact/standalone.module.js';
import { Player, EQ_PRESETS } from './player.js';
import { parseLrc, activeIndex } from './lrc.js';

const api = window.pulse;
export const call = (ch, ...a) => api.call(ch, ...a);

export const A = {
  lib: { tracks: [], playlists: [], settings: {} },
  byId: new Map(),
  downloads: [], engineStatus: null, importStatus: null, lyricsJob: null,
  view: { name: 'library' }, sort: { key: 'addedAt', dir: -1 }, filter: '',
  sel: new Set(), anchor: null,
  menu: null, dialog: null, palette: false, queueOpen: false, np: false, eqOpen: null, toasts: [],
  search: { q: '', source: 'youtube', loading: false, results: [], error: null, done: false },
  lyrics: { id: null, lines: [], plain: null, offset: 0, state: 0, loading: false },
  overlayVisible: false, maximized: false, dragging: false, info: {},
  sync: { running: false, devices: [], addresses: [], active: [] },
};

const listeners = new Set();
let queued = false;
export function bump() {
  if (queued) return;
  queued = true;
  requestAnimationFrame(() => { queued = false; listeners.forEach((f) => f()); });
}
export function useApp() {
  const [, set] = useState(0);
  useEffect(() => { const f = () => set((x) => x + 1); listeners.add(f); return () => listeners.delete(f); }, []);
  return A;
}

// ── Player ────────────────────────────────────────────────────
export const player = new Player({
  getTrack: (id) => A.byId.get(id),
  onPlayed: (id) => call('track:played', id),
});
player.subscribe(() => { onTrackMaybeChanged(); bump(); });

/** Smooth position for progress bars and lyrics (rAF while visible). */
export function usePosition(active = true) {
  const [pos, setPos] = useState(player.audio.currentTime * 1000);
  useEffect(() => {
    if (!active) return;
    let raf; let last = -1;
    const tick = () => {
      const p = player.audio.currentTime * 1000;
      if (Math.abs(p - last) > 30) { last = p; setPos(p); }
      raf = requestAnimationFrame(tick);
    };
    raf = requestAnimationFrame(tick);
    return () => cancelAnimationFrame(raf);
  }, [active]);
  return pos;
}

// ── Library ───────────────────────────────────────────────────
export function setLibrary(state) {
  const prevIds = new Set(A.byId.keys());
  A.lib = state;
  A.byId = new Map(state.tracks.map((t) => [t.id, t]));
  for (const id of prevIds) if (!A.byId.has(id)) { player.dropTrack(id); A.sel.delete(id); }
  // Lyrics for the current song changed (fetched in the background / edited)?
  const cur = player.track;
  if (cur && A.lyrics.id === cur.id && (cur.lyricsState !== A.lyrics.state || cur.synced !== !!A.lyrics.lines.length)) loadLyrics(cur.id);
  if (A.view.name === 'playlist' && !state.playlists.some((p) => p.id === A.view.id)) A.view = { name: 'library' };
  player.updateMetadata();
  bump();
}
export const tracks = () => A.lib.tracks;
export const playlist = (id) => A.lib.playlists.find((p) => p.id === id);

const SORTS = {
  title: (a, b) => a.title.localeCompare(b.title, undefined, { sensitivity: 'base' }),
  artist: (a, b) => a.artist.localeCompare(b.artist, undefined, { sensitivity: 'base' }) || SORTS.title(a, b),
  durationMs: (a, b) => (a.durationMs || 0) - (b.durationMs || 0),
  addedAt: (a, b) => (a.addedAt || 0) - (b.addedAt || 0),
  plays: (a, b) => (a.plays || 0) - (b.plays || 0),
};
const matches = (t, q) => !q || `${t.title} ${t.artist} ${t.album || ''}`.toLowerCase().includes(q);

/** The songs shown by the current view, in order. */
export function viewTracks(view = A.view) {
  const q = A.filter.trim().toLowerCase();
  let list; let sortable = true;
  switch (view.name) {
    case 'liked': list = tracks().filter((t) => t.liked); break;
    case 'recent': list = [...tracks()].sort((a, b) => (b.addedAt || 0) - (a.addedAt || 0)).slice(0, 300); sortable = false; break;
    case 'top': list = tracks().filter((t) => t.plays > 0).sort((a, b) => b.plays - a.plays || (b.lastPlayed || 0) - (a.lastPlayed || 0)).slice(0, 100); sortable = false; break;
    case 'playlist': list = (playlist(view.id)?.trackIds || []).map((id) => A.byId.get(id)).filter(Boolean); sortable = false; break;
    case 'artist': list = tracks().filter((t) => t.artist === view.id); break;
    default: list = tracks();
  }
  list = list.filter((t) => matches(t, q));
  if (sortable && A.sort.key) { const f = SORTS[A.sort.key]; list = [...list].sort((a, b) => f(a, b) * A.sort.dir); }
  return list;
}

// ── Lyrics for the current song ───────────────────────────────
let lastTrackId = null;
function onTrackMaybeChanged() {
  const id = player.current;
  if (id === lastTrackId) return;
  lastTrackId = id;
  if (id) { loadLyrics(id); applyAccent(id); }
  broadcast(true);
}
export async function loadLyrics(id) {
  A.lyrics = { ...A.lyrics, id, loading: true };
  const r = await call('track:lyrics', id);
  if (player.current !== id) return;
  A.lyrics = { id, lines: parseLrc(r?.synced), plain: r?.plain || null, offset: r?.offset || 0, state: r?.state || 0, loading: false };
  bump();
}
export async function findLyrics(id) {
  A.lyrics = { ...A.lyrics, loading: id === A.lyrics.id ? true : A.lyrics.loading };
  bump();
  const r = await call('lyrics:fetch', id);
  toast(r === 'found' ? 'Lyrics saved for offline' : r === 'notfound' ? 'No lyrics found online for this song' : "Couldn't reach the lyrics server", r === 'failed' ? 'error' : 'ok');
  if (id === player.current) loadLyrics(id);
}
export function setLyricsOffset(ms) {
  const id = player.current; if (!id) return;
  A.lyrics.offset = ms; bump();
  call('track:update', id, { lyricsOffsetMs: ms });
}
export const currentLineIndex = (posMs) => activeIndex(A.lyrics.lines, posMs + 150 + (A.lyrics.offset || 0));

// ── Mini player / desktop lyrics feed ─────────────────────────
let lastLine = -2; let lastSent = 0;
export function broadcast(force = false) {
  const t = player.track; const a = player.audio;
  const pos = a.currentTime * 1000;
  const i = currentLineIndex(pos);
  if (!force && i === lastLine && Date.now() - lastSent < 500) return;
  lastLine = i; lastSent = Date.now();
  const L = A.lyrics.lines;
  api.sendState({
    id: t?.id || null, title: t?.title || '', artist: t?.artist || '', art: t?.art ? `pulse://art/${encodeURIComponent(t.id)}?v=${t.artAt || 0}` : null,
    playing: !a.paused, position: pos, duration: (a.duration || 0) * 1000, liked: !!t?.liked, accent: A.accent, volume: a.volume,
    line: i >= 0 ? L[i]?.text : (L[0] ? '' : A.lyrics.plain ? '' : ''), next: L[i + 1]?.text || '', hasSynced: L.length > 0,
    lineStart: i >= 0 ? L[i].t : 0, lineEnd: L[i + 1]?.t ?? (a.duration || 0) * 1000,
  });
}
setInterval(() => broadcast(), 100);

// ── Accent colour from cover art ──────────────────────────────
const accentCache = new Map();
export async function applyAccent(id) {
  const t = A.byId.get(id);
  if (!A.lib.settings.accentFromArt || !t?.art) return setAccent(null);
  if (accentCache.has(`${id}:${t.artAt || 0}`)) return setAccent(accentCache.get(`${id}:${t.artAt || 0}`));
  const img = new Image(); img.crossOrigin = 'anonymous';
  img.src = `pulse://art/${encodeURIComponent(id)}?v=${t.artAt || 0}`;
  try { await img.decode(); } catch { return setAccent(null); }
  const c = document.createElement('canvas'); c.width = c.height = 24;
  const g = c.getContext('2d'); g.drawImage(img, 0, 0, 24, 24);
  const d = g.getImageData(0, 0, 24, 24).data;
  let best = null; let score = -1;
  const buckets = new Map();
  for (let i = 0; i < d.length; i += 4) {
    const [h, s, l] = rgbToHsl(d[i], d[i + 1], d[i + 2]);
    if (l < 0.12 || l > 0.92 || s < 0.2) continue;
    const k = Math.round(h * 18);
    const b = buckets.get(k) || { n: 0, h: 0, s: 0 }; b.n++; b.h += h; b.s += s; buckets.set(k, b);
  }
  for (const b of buckets.values()) { const sc = b.n * (b.s / b.n); if (sc > score) { score = sc; best = b; } }
  const color = best ? `hsl(${Math.round(best.h / best.n * 360)} ${Math.round(Math.min(1, Math.max(0.55, best.s / best.n)) * 100)}% 72%)` : null;
  accentCache.set(id, color);
  if (player.current === id) setAccent(color);
}
function setAccent(color) {
  A.accent = color;
  document.documentElement.style.setProperty('--accent', color || '#9d8cff');
}
function rgbToHsl(r, g, b) {
  r /= 255; g /= 255; b /= 255;
  const max = Math.max(r, g, b); const min = Math.min(r, g, b); const l = (max + min) / 2;
  if (max === min) return [0, 0, l];
  const d = max - min; const s = l > 0.5 ? d / (2 - max - min) : d / (max + min);
  const h = max === r ? (g - b) / d + (g < b ? 6 : 0) : max === g ? (b - r) / d + 2 : (r - g) / d + 4;
  return [h / 6, s, l];
}

// ── UI helpers ────────────────────────────────────────────────
let toastId = 0;
export function toast(text, kind = 'ok') {
  const id = ++toastId;
  A.toasts = [...A.toasts.slice(-3), { id, text, kind }];
  bump();
  setTimeout(() => { A.toasts = A.toasts.filter((t) => t.id !== id); bump(); }, kind === 'error' ? 6000 : 3200);
}
export function go(view) { A.view = view; A.sel = new Set(); A.np = false; A.filter = ''; bump(); }
export function openMenu(e, items) { e.preventDefault(); e.stopPropagation(); A.menu = { x: e.clientX, y: e.clientY, items }; bump(); }
export function closeAll() { A.menu = null; A.palette = false; A.eqOpen = null; bump(); }
export function ask(dialog) { return new Promise((resolve) => { A.dialog = { ...dialog, resolve }; bump(); }); }

// ── Actions ───────────────────────────────────────────────────
export function playIds(ids, startId, opts) { if (ids.length) player.playList(ids, startId, opts); }
export async function addDownload(text, label) {
  const r = await call('dl:add', text, { label });
  if (!r.ok) toast(r.error, 'error');
  else if (r.duplicate) toast('Already downloading that');
  else toast(label ? `Downloading “${label}”` : 'Added to downloads');
  return r.ok;
}
export async function newPlaylist(ids = [], suggested) {
  const name = await ask({ type: 'prompt', title: 'New playlist', label: 'Name', value: suggested || `Playlist ${A.lib.playlists.length + 1}`, ok: 'Create' });
  if (!name) return null;
  const p = await call('playlist:create', name, ids);
  toast(ids.length ? `Created “${name}” with ${ids.length} song${ids.length === 1 ? '' : 's'}` : `Created “${name}”`);
  return p;
}
export async function addToPlaylist(pid, ids) {
  const n = await call('playlist:add', pid, ids);
  const p = playlist(pid);
  toast(n ? `Added ${n} song${n === 1 ? '' : 's'} to “${p?.name}”` : `Already in “${p?.name}”`);
}
export async function removeTracks(ids) {
  if (!ids.length) return;
  const sample = A.byId.get(ids[0]);
  const ok = await ask({
    type: 'confirm', title: ids.length === 1 ? `Remove “${sample?.title}”?` : `Remove ${ids.length} songs?`,
    text: 'Songs in your Pulse folder are moved to the trash. Imported songs are only removed from the library; your files stay where they are. Your phone removes them too on its next sync, so they don\'t come back.',
    ok: 'Remove', danger: true,
  });
  if (ok) { await call('tracks:remove', ids); A.sel = new Set(); toast(`Removed ${ids.length} song${ids.length === 1 ? '' : 's'}`); }
}
export const toggleLike = (id) => { const t = A.byId.get(id); if (t) call('track:update', id, { liked: !t.liked }); };
/** Cover art picker: online matches (Apple Music, Deezer) or your own image. */
export async function changeArt(id) {
  const t = A.byId.get(id);
  if (!t) return;
  const d = { type: 'artwork', track: t, results: null, error: null };
  const p = ask(d);
  call('art:search', id).then((r) => { if (A.dialog === d || A.dialog?.track?.id === id) { A.dialog.results = r; bump(); } })
    .catch((e) => { if (A.dialog?.track?.id === id) { A.dialog.error = String(e.message || e); A.dialog.results = []; bump(); } });
  const choice = await p;
  if (!choice) return;
  try {
    if (choice === 'file') { if (await call('art:file', id)) toast('Cover art updated'); }
    else { await call('art:apply', id, choice.url); toast('Cover art updated'); }
  } catch (e) { toast(String(e.message || e).replace(/^Error invoking remote method '[^']+': (Error: )?/, ''), 'error'); }
}
/** Another computer removed songs this one still has: remove them here too, or keep them (they go back to it). */
export async function askHeld(h) {
  if (A.dialog) return;   // asked again after the next sync
  const n = h.songs.length;
  const choice = await ask({ type: 'held', title: `${n} song${n === 1 ? ' was' : 's were'} removed on ${h.from}`, songs: h.songs });
  if (choice === 'remove') { await call('peers:removeHeld', h.peerId); toast(`Removed ${n} song${n === 1 ? '' : 's'}`); }
  else if (choice === 'keep') { toast(`Keeping ${n} song${n === 1 ? '' : 's'} · sending ${n === 1 ? 'it' : 'them'} back`); await call('peers:keepHeld', h.peerId); }
}

/** Duplicate songs: same file twice, or same title, artist and length. The best copy of each is kept. */
export async function findDuplicates() {
  const groups = await call('tracks:duplicates');
  if (!groups.length) return toast('No duplicate songs found');
  const remove = new Set(groups.flatMap((g) => g.ids.slice(1)));
  const ids = await ask({ type: 'duplicates', groups, remove });
  if (!ids?.length) return;
  await call('tracks:remove', ids);
  toast(`Removed ${ids.length} duplicate${ids.length === 1 ? '' : 's'}`);
}
export function findMissingArt() { call('art:findMissing'); toast('Finding artwork in the background'); }

export async function editTrack(id) {
  const t = A.byId.get(id); if (!t) return;
  const ly = await call('track:lyrics', id);
  const r = await ask({ type: 'edit', track: t, lyrics: ly?.synced || ly?.plain || '' });
  if (!r) return;
  const patch = { title: r.title.trim() || t.title, artist: r.artist.trim() || t.artist, album: r.album.trim() || null };
  const text = r.lyrics.trim();
  if (text !== (ly?.synced || ly?.plain || '').trim()) {
    const synced = /\[\d{1,2}:\d{2}/.test(text);
    Object.assign(patch, { lyricsSynced: synced ? text : null, lyricsPlain: synced ? null : text || null });
  }
  await call('track:update', id, patch);
  toast('Saved');
}

/** Context-menu items for one or more songs. */
export function trackMenu(ids, { inPlaylist } = {}) {
  const one = ids.length === 1 ? A.byId.get(ids[0]) : null;
  const items = [
    { label: 'Play', icon: 'play', onClick: () => playIds(ids, ids[0]) },
    { label: 'Play next', icon: 'next', onClick: () => { player.playNext(ids); toast('Playing next'); } },
    { label: 'Add to queue', icon: 'queue', onClick: () => { player.addToQueue(ids); toast(`Added ${ids.length} to queue`); } },
    { sep: true },
    { header: 'Add to playlist' },
    { label: 'New playlist…', icon: 'add', onClick: () => newPlaylist(ids) },
    ...A.lib.playlists.filter((p) => p.id !== inPlaylist?.id).slice(0, 12).map((p) => ({ label: p.name, icon: 'playlist', onClick: () => addToPlaylist(p.id, ids) })),
    { sep: true },
  ];
  if (one) {
    items.push(
      { label: one.liked ? 'Unlike' : 'Like', icon: one.liked ? 'heart' : 'heartO', onClick: () => toggleLike(one.id) },
      { label: one.hasLyrics ? 'Re-download lyrics' : 'Find lyrics', icon: 'lyrics', onClick: () => findLyrics(one.id) },
      { label: 'Edit info & lyrics…', icon: 'edit', onClick: () => editTrack(one.id) },
      { label: one.art ? 'Change cover art…' : 'Find cover art…', icon: 'image', onClick: () => changeArt(one.id) },
      { label: 'More by this artist', icon: 'search', onClick: () => go({ name: 'artist', id: one.artist }) },
      { label: process.platform === 'darwin' ? 'Show in Finder' : 'Show in folder', icon: 'folder', onClick: () => call('track:reveal', one.id) },
    );
    if (one.sourceUrl) items.push({ label: 'Open source page', icon: 'link', onClick: () => call('open:url', one.sourceUrl) });
  } else {
    items.push({ label: `Find lyrics for ${ids.length} songs`, icon: 'lyrics', onClick: () => { call('lyrics:fetchAll', false); toast('Finding lyrics in the background'); } });
    items.push({ label: 'Find missing artwork', icon: 'image', onClick: findMissingArt });
    items.push({ label: 'Find duplicates', icon: 'copy', onClick: findDuplicates });
  }
  items.push({ sep: true });
  if (inPlaylist) items.push({ label: 'Remove from this playlist', icon: 'minus', onClick: () => call('playlist:update', inPlaylist.id, { trackIds: inPlaylist.trackIds.filter((x) => !ids.includes(x)) }) });
  items.push({ label: ids.length > 1 ? `Remove ${ids.length} songs…` : 'Remove from library…', icon: 'trash', danger: true, onClick: () => removeTracks(ids) });
  return items;
}
const process = { platform: api.platform };

// ── Persistence (debounced) ───────────────────────────────────
let saveT = null; let pending = {};
/** Applies a settings change now and saves it 400 ms later (changes in between are saved together). */
export function saveSettings(patch) {
  Object.assign(A.lib.settings, patch);
  pending = { ...pending, ...patch };
  clearTimeout(saveT);
  saveT = setTimeout(() => { const p = pending; pending = {}; saveT = null; call('settings:set', p); }, 400);
}
export const saveQueue = () => { if (player.original.length) call('settings:set', { queue: player.snapshot() }); };
setInterval(saveQueue, 15000);
window.addEventListener('beforeunload', saveQueue);
player.audio.addEventListener('pause', saveQueue);

export { EQ_PRESETS, api };
