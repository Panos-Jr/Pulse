'use strict';
// Library + settings, kept in one JSON file (fast, no native modules, easy to back up).
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const { EventEmitter } = require('node:events');

const DEFAULT_SETTINGS = () => ({
  musicDir: path.join(os.homedir(), 'Music', 'Pulse'),
  watchFolders: [],
  closeToTray: true,
  autoLyrics: true,
  writeLrc: true,
  autoUpdate: true,
  accentFromArt: true,
  volume: 0.8,
  speed: 1,
  crossfade: 0,
  syncEnabled: false,
  syncDevices: [],
  eq: { enabled: false, preset: 'Flat', preamp: 0, bands: [0, 0, 0, 0, 0, 0, 0, 0, 0, 0] },
  queue: { ids: [], index: 0, position: 0, shuffle: false, repeat: 'off' },
  lastEngineUpdate: 0,
  overlay: { locked: false, fontSize: 34, bounds: null },
  mini: { bounds: null },
  window: { bounds: null, maximized: false },
});

class Store extends EventEmitter {
  constructor(file) {
    super();
    this.file = file;
    this.data = { version: 1, tracks: {}, playlists: [], playlistTombstones: {}, settings: DEFAULT_SETTINGS() };
    try {
      const raw = JSON.parse(fs.readFileSync(file, 'utf8'));
      this.data = { ...this.data, ...raw, settings: { ...DEFAULT_SETTINGS(), ...(raw.settings || {}) } };
    } catch (e) {
      if (e.code !== 'ENOENT') {           // corrupt file: keep a copy, start fresh rather than crash
        try { fs.copyFileSync(file, `${file}.broken-${Date.now()}`); } catch {}
      }
    }
    this._timer = null;
  }

  // ── persistence ──
  save() {
    clearTimeout(this._timer);
    this._timer = setTimeout(() => this.flush(), 400);
    this.emit('change');
  }
  flush() {
    clearTimeout(this._timer);
    const tmp = `${this.file}.tmp`;
    fs.mkdirSync(path.dirname(this.file), { recursive: true });
    fs.writeFileSync(tmp, JSON.stringify(this.data));
    fs.renameSync(tmp, this.file);         // atomic: never leaves a half-written library
  }

  // ── tracks ──
  get tracks() { return this.data.tracks; }
  track(id) { return this.data.tracks[id]; }
  /** Goes up whenever songs are added, removed or moved (not for likes, plays or lyrics): sync caches its index on it. */
  shape = 0;
  upsert(t) {
    this.shape++;
    const prev = this.data.tracks[t.id] || {};
    this.data.tracks[t.id] = { plays: 0, liked: false, lyricsState: 0, lyricsOffsetMs: 0, addedAt: Date.now(), ...prev, ...t };
    this.save();
    return this.data.tracks[t.id];
  }
  patch(id, patch) {
    if (!this.data.tracks[id]) return null;
    if ('path' in patch) this.shape++;
    Object.assign(this.data.tracks[id], patch);
    this.save();
    return this.data.tracks[id];
  }
  remove(ids) {
    this.shape++;
    const set = new Set(ids);
    for (const id of ids) delete this.data.tracks[id];
    for (const p of this.data.playlists) { const n = p.trackIds.length; p.trackIds = p.trackIds.filter((x) => !set.has(x)); if (p.trackIds.length !== n) p.updatedAt = Date.now(); }
    this.save();
  }
  knownPaths() {
    const s = new Set();
    for (const t of Object.values(this.data.tracks)) if (t.path) s.add(norm(t.path));
    return s;
  }

  /** Library as sent to the UI: lyrics text stays here (fetched per song), only a flag goes over. */
  publicState() {
    const tracks = Object.values(this.data.tracks).map(({ lyricsSynced, lyricsPlain, ...t }) => ({
      ...t, hasLyrics: !!(lyricsSynced || lyricsPlain), synced: !!lyricsSynced,
    }));
    return { tracks, playlists: this.data.playlists, settings: this.data.settings };
  }

  // ── playlists ──
  createPlaylist(name, ids = [], extra = {}) {
    const p = { id: `pl_${Date.now().toString(36)}${Math.random().toString(36).slice(2, 6)}`, name, trackIds: [...ids], createdAt: Date.now(), updatedAt: Date.now(), ...extra };
    this.data.playlists.push(p);
    this.save();
    return p;
  }
  playlist(id) { return this.data.playlists.find((p) => p.id === id); }
  updatePlaylist(id, patch) { const p = this.playlist(id); if (p) { Object.assign(p, patch, { updatedAt: Date.now() }); this.save(); } return p; }
  deletePlaylist(id) {
    this.data.playlists = this.data.playlists.filter((p) => p.id !== id);
    (this.data.playlistTombstones ||= {})[id] = Date.now();   // so the deletion reaches your phone too
    this.save();
  }
  addToPlaylist(id, ids, atIndex) {
    const p = this.playlist(id); if (!p) return;
    const fresh = ids.filter((x) => !p.trackIds.includes(x));
    if (atIndex == null) p.trackIds.push(...fresh); else p.trackIds.splice(atIndex, 0, ...fresh);
    if (fresh.length) p.updatedAt = Date.now();
    this.save();
    return fresh.length;
  }

  // ── settings ──
  get settings() { return this.data.settings; }
  setSettings(patch) { Object.assign(this.data.settings, patch); this.save(); }
}

const norm = (p) => (process.platform === 'win32' ? p.toLowerCase() : p);

module.exports = { Store, norm };
