'use strict';
// Wi-Fi sync hub. The phone connects to this over the local network: no cloud, no accounts.
// Pair once with a 6-digit code; after that a per-device token authorises every request.
const http = require('node:http');
const fs = require('node:fs');
const fsp = require('node:fs/promises');
const path = require('node:path');
const os = require('node:os');
const crypto = require('node:crypto');
const { EventEmitter } = require('node:events');
const { pipeline } = require('node:stream/promises');
const zlib = require('node:zlib');
/** What this hub understands beyond protocol 1: gzip'd JSON both ways, and "lite" metadata (lyrics only when they changed). */
const FEATURES = ['gzip', 'lite'];
const P = require('./parse');
const S = require('./syncCore');

const sniffImage = (b) => (b[0] === 0xff && b[1] === 0xd8 ? 'jpg' : b[0] === 0x89 && b[1] === 0x50 ? 'png' : b.slice(8, 12).toString() === 'WEBP' ? 'webp' : null);
const sha256 = (s) => crypto.createHash('sha256').update(s).digest('hex');
/** Non-secret id a phone derives from its token: first 32 hex of sha256(sha256(token)). */
const deviceIdFor = (tokenHash) => sha256(tokenHash).slice(0, 32);
const verifyProof = (tokenHash, nonce) => crypto.createHmac('sha256', tokenHash).update(`pulse-verify:${nonce}`).digest('hex');
/** 'tailscale' for 100.64.0.0/10 (Tailscale's CGNAT range), 'lan' for private ranges, else 'other'. */
function addressKind(ip) {
  const [a, b] = ip.split('.').map(Number);
  if (a === 100 && b >= 64 && b <= 127) return 'tailscale';
  if (a === 10 || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168) || (a === 169 && b === 254)) return 'lan';
  return 'other';
}
const PROTOCOL = 1;

class SyncServer extends EventEmitter {
  /** remote (optional): {add(text, opts), jobs(), search(q, source)} — lets a phone use this computer's downloader. */
  constructor({ store, artDir, tmpDir, version = '1.0.0', remote = null, name = null, remove = null }) {
    super();
    Object.assign(this, { store, artDir, tmpDir, version, remote, fixedName: name });
    this.removeTracks = remove || ((ids) => store.remove(ids));   // main.js passes one that also deletes Pulse's own files
    this.incoming = new Set();   // keys being received right now: a retried upload must not save the song twice
    this.server = null; this.port = null; this.pairing = null; this.bonjour = null; this.active = new Map();
    fs.mkdirSync(tmpDir, { recursive: true });
  }

  get name() { return this.fixedName || `Pulse on ${os.hostname().replace(/\.local$/, '')}`; }
  addresses() {
    return Object.values(os.networkInterfaces()).flat().filter((i) => i && i.family === 'IPv4' && !i.internal).map((i) => i.address);
  }
  /** Every address a phone could reach this computer on, labelled (Tailscale/VPN addresses work away from home). */
  reachable() {
    return this.addresses().map((host) => ({ host, port: this.port, kind: addressKind(host) }));
  }
  status() {
    return {
      running: !!this.server, port: this.port, name: this.name, addresses: this.addresses(), reachable: this.reachable(),
      pairing: this.pairing && this.pairing.expires > Date.now() ? { code: this.pairing.code, expires: this.pairing.expires } : null,
      devices: (this.store.settings.syncDevices || []).map(({ tokenHash, ...d }) => d),
      active: [...this.active.values()],
    };
  }
  changed() { this.emit('status', this.status()); }

  async start(port = 47800) {
    if (this.server) return this.status();
    for (let p = port; p < port + 10; p++) {
      try { await this._listen(p); this.port = this.server.address().port; break; } catch (e) { if (e.code !== 'EADDRINUSE') throw e; }   // port 0: any free one
    }
    if (!this.server) throw new Error('No free port for sync');
    try {
      const { Bonjour } = require('bonjour-service');
      // Without the error callback, a network with no multicast route (EHOSTUNREACH) throws and kills the process.
      this.bonjour = new Bonjour({}, (err) => { this.mdnsError = err?.message || String(err); });
      this.bonjour.publish({ name: this.name, type: 'pulse', port: this.port, txt: { v: String(PROTOCOL) } });
    } catch { this.bonjour = null; }   // discovery is a convenience; manual address still works
    this.changed();
    return this.status();
  }
  _listen(port) {
    return new Promise((resolve, reject) => {
      const srv = http.createServer((req, res) => this.handle(req, res).catch((e) => this.fail(res, 500, e.message)));
      srv.once('error', reject);
      srv.listen(port, '0.0.0.0', () => { this.server = srv; resolve(); });
    });
  }
  async stop() {
    try { this.bonjour?.unpublishAll(); this.bonjour?.destroy(); } catch {}
    this.bonjour = null;
    await new Promise((r) => (this.server ? this.server.close(() => r()) : r()));
    this.server = null; this.port = null; this.changed();
  }

  startPairing() {
    this.pairing = { code: String(crypto.randomInt(0, 1e6)).padStart(6, '0'), expires: Date.now() + 5 * 60 * 1000, tries: 0 };
    this.changed();
    return this.pairing;
  }
  forget(deviceId) {
    this.store.setSettings({ syncDevices: (this.store.settings.syncDevices || []).filter((d) => d.id !== deviceId) });
    this.changed();
  }

  // ── HTTP ─────────────────────────────────────────────────
  send(res, code, body) {
    let data = Buffer.from(JSON.stringify(body));
    const headers = { 'Content-Type': 'application/json' };
    // song lists with lyrics compress ~8x; anything small isn't worth it
    if (data.length > 2048 && /\bgzip\b/.test(res.req?.headers['accept-encoding'] || '')) { data = zlib.gzipSync(data, { level: 6 }); headers['Content-Encoding'] = 'gzip'; }
    headers['Content-Length'] = data.length;
    res.writeHead(code, headers);
    res.end(data);
  }
  fail(res, code, msg) { if (!res.headersSent) this.send(res, code, { error: msg }); else res.destroy(); }
  async json(req, limit = 64 * 1024 * 1024) {
    const chunks = []; let n = 0;
    for await (const c of req) { n += c.length; if (n > limit) throw new Error('Body too large'); chunks.push(c); }
    let buf = Buffer.concat(chunks);
    if (/gzip/.test(req.headers['content-encoding'] || '')) buf = zlib.gunzipSync(buf, { maxOutputLength: limit });
    return JSON.parse(buf.toString('utf8') || '{}');
  }
  device(req) {
    const m = /^Bearer (\S+)$/.exec(req.headers.authorization || '');
    if (!m) return null;
    const h = sha256(m[1]);
    return (this.store.settings.syncDevices || []).find((d) => d.tokenHash === h) || null;
  }

  async handle(req, res) {
    const u = new URL(req.url, 'http://x');
    const parts = u.pathname.split('/').filter(Boolean).map(decodeURIComponent);
    if (parts[0] !== 'api') return this.fail(res, 404, 'Not found');
    const route = `${req.method} ${parts[1] || ''}`;

    if (route === 'GET hello') return this.send(res, 200, { app: 'pulse', protocol: PROTOCOL, name: this.name, version: this.version, features: [...FEATURES, ...(this.remote ? ['download', 'search'] : [])] });
    if (route === 'POST pair') return this.pair(req, res);
    if (route === 'POST verify') return this.verify(req, res);

    const dev = this.device(req);
    if (!dev) return this.fail(res, 401, 'Not paired');
    const label = dev.name || 'phone';
    const isNew = !this.active.has(dev.id);
    this.active.set(dev.id, { device: label, since: Date.now() });
    clearTimeout(this._activeT); this._activeT = setTimeout(() => { this.active.clear(); this.changed(); }, 8000);
    if (isNew) this.changed();   // once per sync, not once per song

    switch (route) {
      case 'GET manifest': return this.send(res, 200, this.manifest({ lite: u.searchParams.get('lite') === '1' }));
      case 'GET file': return this.sendFile(res, parts[2], 'path');
      case 'GET art': return this.sendFile(res, parts[2], 'art');
      case 'PUT file': return this.receiveFile(req, res, parts[2]);
      case 'PUT art': return this.receiveArt(req, res, parts[2]);
      case 'POST merge': return this.merge(req, res, dev);
      case 'POST download': return this.remoteDownload(req, res, dev);
      case 'GET jobs': return this.remoteJobs(res);
      case 'POST search': return this.remoteSearch(req, res);
      default: return this.fail(res, 404, 'Unknown route');
    }
  }

  /**
   * Proves this is the computer a phone paired with, without the phone revealing its token first.
   * The phone sends a non-secret device id (derived from its token) and a random nonce; only the real hub,
   * which stores sha256(token), can answer with HMAC(sha256(token), nonce). Lets a phone try any address
   * (Tailscale, a new IP) safely, with no new pairing code.
   */
  async verify(req, res) {
    const { id, nonce } = await this.json(req, 4096);
    if (typeof nonce !== 'string' || nonce.length < 16 || nonce.length > 128 || typeof id !== 'string') return this.fail(res, 400, 'Bad request');
    const dev = (this.store.settings.syncDevices || []).find((d) => deviceIdFor(d.tokenHash) === id);
    if (!dev) return this.fail(res, 404, 'This phone is not paired with this computer');
    return this.send(res, 200, { name: this.name, proof: verifyProof(dev.tokenHash, nonce) });
  }

  async pair(req, res) {
    const { code, device } = await this.json(req, 4096);
    const p = this.pairing;
    if (!p || p.expires < Date.now()) return this.fail(res, 403, 'Pairing is not open. Click "Pair a phone" on your computer.');
    if (++p.tries > 8) { this.pairing = null; this.changed(); return this.fail(res, 429, 'Too many attempts. Start pairing again.'); }
    if (String(code) !== p.code) return this.fail(res, 403, 'Wrong code');
    const token = crypto.randomBytes(32).toString('hex');
    const dev = { id: crypto.randomUUID(), name: String(device || 'Phone').slice(0, 60), tokenHash: sha256(token), pairedAt: Date.now(), lastSync: null };
    // the same phone pairing again (after a reinstall it has lost its old token): replace its old entry
    const others = (this.store.settings.syncDevices || []).filter((d) => d.name !== dev.name);
    this.store.setSettings({ syncDevices: [...others, dev] });
    this.pairing = null;
    this.changed();
    this.emit('paired', dev.name);
    return this.send(res, 200, { token, name: this.name });
  }

  // ── Library as seen by the other device ─────────────────
  keyOf(t) {
    if (t.syncKey) return t.syncKey;
    let key = null;
    if (t.origin === 'download' && S.isSourceKey(t.id)) key = t.id;
    else if (t.path && fs.existsSync(t.path)) { try { key = S.contentKey(t.path); } catch {} }
    if (key) this.store.patch(t.id, { syncKey: key });   // cached: hashing happens once per file
    return key;
  }
  /** Content fingerprint of the file itself, so the same file matches on every device whatever its key. Cached until the file changes. */
  hashOf(t) {
    if (!t.path) return null;
    let st; try { st = fs.statSync(t.path); } catch { return null; }
    const sig = `${st.size}:${Math.round(st.mtimeMs)}`;
    if (t.hash && t.hashSig === sig) return t.hash;
    let hash = null; try { hash = S.contentKey(t.path); } catch { return null; }
    this.store.patch(t.id, { hash, hashSig: sig });
    return hash;
  }
  /**
   * key → track (first copy wins); this.hashes: content hash → track. Cached until the library changes (or 30 s pass,
   * for files deleted behind Pulse's back): a sync asks for it on every song, and rebuilding it checks every file.
   */
  byKey() {
    if (this._index && this._indexVer === this.store.shape && Date.now() - this._indexAt < 30000) { this.hashes = this._hashes; return this._index; }
    const m = new Map(); const h = new Map();
    for (const t of Object.values(this.store.tracks)) {
      if (!t.path || !fs.existsSync(t.path)) continue;
      const k = this.keyOf(t); if (k && !m.has(k)) m.set(k, t);
      const x = this.hashOf(t); if (x && !h.has(x)) h.set(x, t);
    }
    this.hashes = h;
    Object.assign(this, { _index: m, _hashes: h, _indexVer: this.store.shape, _indexAt: Date.now() });
    return m;
  }
  /**
   * A song just added by sync (its upsert was the one change after `before`): into the cached index, instead of
   * rebuilding it (which checks every file) per song. If anything else changed meanwhile (songs arriving in parallel),
   * the index is dropped and rebuilt next time; marking it current would hide those songs.
   */
  indexAdd(key, t, before) {
    if (!this._index || !t) return;
    if (this._indexVer !== before || this.store.shape !== before + 1) { this._index = null; return; }
    this._index.set(key, t);
    const h = this.hashOf(t); if (h && !this._hashes.has(h)) this._hashes.set(h, t);
    this._indexVer = this.store.shape;
  }
  /** The song a key (or, failing that, a content hash) refers to. */
  find(map, key, hash) { return map.get(key) || (hash && this.hashes?.get(hash)) || null; }
  wireTrack(key, t, lite = false) {
    let size = 0; try { size = fs.statSync(t.path).size; } catch {}
    return {
      key, hash: this.hashOf(t), addedAt: t.addedAt || 0,
      title: t.title, artist: t.artist, album: t.album || null, durationMs: t.durationMs || 0, ext: P.ext(t.path), size, hasArt: !!t.art, artAt: t.artAt || 0,
      liked: !!t.liked, likedAt: t.likedAt || 0, plays: t.plays || 0,
      lyricsSynced: lite ? null : t.lyricsSynced || null, lyricsPlain: lite ? null : t.lyricsPlain || null,
      lyricsOffsetMs: t.lyricsOffsetMs || 0, lyricsAt: t.lyricsAt || 0, ...(lite && { hasLyrics: !!(t.lyricsSynced || t.lyricsPlain) }),
    };
  }
  /** Songs removed on any device; a removal stops counting once this computer has a copy added after it. */
  removedList(map) {
    const copies = [...map.entries()].map(([key, t]) => ({ key, addedAt: t.addedAt || 0 }));
    return S.mergeRemoved(this.store.data.removedSongs || []).filter((r) => S.stillRemoved(r, copies));
  }
  wirePlaylists(map) {
    const idToKey = new Map([...map.entries()].map(([k, t]) => [t.id, k]));
    const live = this.store.data.playlists.map((p) => ({ id: p.id, name: p.name, keys: p.trackIds.map((id) => idToKey.get(id)).filter(Boolean), createdAt: p.createdAt || 0, updatedAt: p.updatedAt || p.createdAt || 0, deletedAt: null }));
    const dead = Object.entries(this.store.data.playlistTombstones || {}).map(([id, at]) => ({ id, name: '', keys: [], createdAt: 0, updatedAt: 0, deletedAt: at }));
    return [...live, ...dead];
  }
  /** lite: lyrics text left out (lyricsAt tells the phone whether it needs them; the merge answer carries the ones it lacks). */
  manifest({ lite = false } = {}) {
    const map = this.byKey();
    const tracks = [...map.entries()].map(([k, t]) => this.wireTrack(k, t, lite));
    return { name: this.name, protocol: PROTOCOL, features: FEATURES, addresses: this.reachable(), tracks, playlists: this.wirePlaylists(map), removed: this.removedList(map) };
  }

  async sendFile(res, key, field) {
    const t = this.byKey().get(key);
    const file = t?.[field];
    if (!file || !fs.existsSync(file)) return this.fail(res, 404, 'No such file');
    const size = (await fsp.stat(file)).size;
    res.writeHead(200, { 'Content-Type': P.mime(P.ext(file)), 'Content-Length': size, 'X-Pulse-Ext': P.ext(file) });
    await pipeline(fs.createReadStream(file), res);
  }

  async receiveFile(req, res, key) {
    if (!key || !/^[\w-]{3,120}$/.test(key)) return this.fail(res, 400, 'Bad key');
    let meta = {};
    try { meta = JSON.parse(Buffer.from(req.headers['x-pulse-meta'] || '', 'base64').toString('utf8') || '{}'); } catch {}
    const have = this.find(this.byKey(), key, typeof meta.hash === 'string' ? meta.hash : null);
    if (have || this.incoming.has(key)) { req.resume(); return this.send(res, 200, { ok: true, already: true }); }
    this.incoming.add(key);
    try { return await this.saveFile(req, res, key, meta); } finally { this.incoming.delete(key); }
  }
  async saveFile(req, res, key, meta) {
    const ext = /^[a-z0-9]{1,5}$/i.test(meta.ext || '') ? meta.ext.toLowerCase() : 'm4a';
    if (!P.isAudio(`x.${ext}`)) { req.resume(); return this.fail(res, 400, 'Not an audio file'); }
    const tmp = path.join(this.tmpDir, `${key}.${ext}.part`);
    await pipeline(req, fs.createWriteStream(tmp));
    const title = String(meta.title || 'Unknown').slice(0, 300); const artist = String(meta.artist || 'Unknown artist').slice(0, 300);
    const dir = this.store.settings.musicDir; await fsp.mkdir(dir, { recursive: true });
    const dest = unique(path.join(dir, P.fileName(artist, title, ext)));
    const id = S.idForKey(key);
    const before = this.store.shape;   // to keep the cached index current instead of rebuilding it per song
    this.store.upsert({   // registered before the move so the folder watcher doesn't import it twice
      id, syncKey: key, path: dest, origin: 'sync', title, artist, album: meta.album || null,
      durationMs: +meta.durationMs || 0, addedAt: Date.now(), lyricsState: 0,
    });
    try { await fsp.rename(tmp, dest); } catch { await fsp.copyFile(tmp, dest); await fsp.rm(tmp, { force: true }); }
    this.indexAdd(key, this.store.track(id), before);
    this.forgetRemoval(key);   // sent again on purpose (re-added after it was removed)
    this.emit('received', id);
    return this.send(res, 200, { ok: true });
  }

  /** A phone sends cover art: for a song it just uploaded, or a cover it changed (X-Pulse-Art-At = when). */
  forgetRemoval(key) {
    const list = this.store.data.removedSongs || [];
    if (list.some((r) => r.key === key)) { this.store.data.removedSongs = list.filter((r) => r.key !== key); this.store.save(); }
  }

  async receiveArt(req, res, key) {
    const t = this.byKey().get(key);
    if (!t) { req.resume(); return this.fail(res, 404, 'Unknown song'); }
    const artAt = Math.max(0, Math.min(Number(req.headers['x-pulse-art-at']) || 0, Date.now() + 60_000));
    if (t.art && artAt && artAt <= (t.artAt || 0)) { req.resume(); return this.send(res, 200, { ok: true, kept: true }); }   // ours is newer
    const chunks = []; let size = 0;
    for await (const c of req) { size += c.length; if (size > 15 * 1024 * 1024) return this.fail(res, 413, 'Image too large'); chunks.push(c); }
    const buf = Buffer.concat(chunks);
    const ext = sniffImage(buf);
    if (!ext) return this.fail(res, 400, 'Not an image');
    const file = path.join(this.artDir, `${t.id.replace(/[^\w-]/g, '_')}-${artAt || Date.now()}.${ext}`);
    await fsp.writeFile(file, buf);
    const old = t.art;
    this.store.patch(t.id, { art: file, artAt });
    if (old && old !== file && path.dirname(path.resolve(old)) === path.resolve(this.artDir)) fsp.rm(old, { force: true }).catch(() => {});
    return this.send(res, 200, { ok: true });
  }

  /** The phone sends its likes/lyrics/playlists; both sides end up with the newest of each. */
  async merge(req, res, dev) {
    const body = await this.json(req);
    let map = this.byKey();
    // songs removed on the phone (or on another computer it synced with) are removed here too
    const removed = await this.applyRemoved(map, body.removed || []);
    if (removed.length) map = this.byKey();
    const out = [];
    for (const r of body.tracks || []) {
      const t = this.find(map, r.key, r.hash);
      if (!t) continue;
      const m = S.mergeMeta(this.wireTrack(r.key, t), r);
      const patch = { liked: m.liked, likedAt: m.likedAt, plays: m.plays, lyricsSynced: m.lyricsSynced, lyricsPlain: m.lyricsPlain, lyricsOffsetMs: m.lyricsOffsetMs, lyricsAt: m.lyricsAt };
      if (m.lyricsSynced || m.lyricsPlain) patch.lyricsState = 1;
      this.store.patch(t.id, patch);
      // lite phones say which lyrics they have (lyricsKnownAt): when that's still the newest, don't send the text back
      if (r.lyricsKnownAt != null && m.lyricsAt === r.lyricsKnownAt) out.push({ key: r.key, ...m, lyricsSynced: null, lyricsPlain: null, lyricsSame: true });
      else out.push({ key: r.key, ...m });
    }
    const merged = S.mergePlaylists(this.wirePlaylists(map), body.playlists || []);
    this.applyPlaylists(merged, map);
    const devices = (this.store.settings.syncDevices || []).map((d) => (d.id === dev.id ? { ...d, lastSync: Date.now() } : d));
    this.store.setSettings({ syncDevices: devices });
    this.emit('synced', { device: dev.name, tracks: out.length, playlists: merged.filter((p) => !p.deletedAt).length, removed: removed.length });
    this.changed();
    return this.send(res, 200, { tracks: out, playlists: merged, removed: this.removedList(map) });
  }

  // ── Remote downloads: the iPhone can't run yt-dlp, so it asks this computer to ──
  async remoteDownload(req, res, dev) {
    if (!this.remote) return this.fail(res, 501, 'Downloads are not available on this computer');
    const { url, label } = await this.json(req, 64 * 1024);
    const r = this.remote.add(String(url || ''), { label: label ? String(label).slice(0, 200) : undefined, from: dev.name });
    return r.ok ? this.send(res, 200, { ok: true, id: r.id || null, duplicate: !!r.duplicate }) : this.fail(res, 400, r.error || 'Not a link');
  }
  remoteJobs(res) {
    if (!this.remote) return this.send(res, 200, { jobs: [] });
    const jobs = this.remote.jobs().slice(0, 50).map((j) => ({
      id: j.id, url: j.url, label: j.playlistName || j.label || null, state: j.state, status: j.status,
      progress: j.progress, error: j.error, saved: j.saved || 0, createdAt: j.createdAt,
    }));
    return this.send(res, 200, { jobs });
  }
  async remoteSearch(req, res) {
    if (!this.remote) return this.fail(res, 501, 'Search is not available on this computer');
    const { q, source } = await this.json(req, 16 * 1024);
    if (!q || !String(q).trim()) return this.send(res, 200, { results: [] });
    try {
      const results = await this.remote.search(String(q).slice(0, 200), source === 'soundcloud' ? 'soundcloud' : 'youtube');
      return this.send(res, 200, { results });
    } catch (e) { return this.fail(res, 502, e.message || 'Search failed'); }
  }

  /** Merges another device's removals into ours and removes the songs they name (unless ours was added after). Returns removed ids. */
  async applyRemoved(map, incoming) {
    const list = S.mergeRemoved(this.store.data.removedSongs || [], Array.isArray(incoming) ? incoming : []);
    const ids = [];
    const keep = [];
    for (const r of list) {
      const t = map.get(r.key);
      if (t && (t.addedAt || 0) > r.at) continue;   // added again after it was removed: the removal is over
      if (t) ids.push(t.id);
      keep.push(r);
    }
    this.store.data.removedSongs = keep;
    if (ids.length) await this.removeTracks(ids, { record: false }); else this.store.save();
    return ids;
  }

  applyPlaylists(merged, map) {
    const data = this.store.data;
    data.playlistTombstones ||= {};
    for (const p of merged) {
      if (p.deletedAt) {
        data.playlists = data.playlists.filter((x) => x.id !== p.id);
        data.playlistTombstones[p.id] = Math.max(p.deletedAt, data.playlistTombstones[p.id] || 0);
        continue;
      }
      const ids = p.keys.map((k) => map.get(k)?.id).filter(Boolean);
      const cur = data.playlists.find((x) => x.id === p.id);
      if (cur) Object.assign(cur, { name: p.name, trackIds: ids, updatedAt: p.updatedAt });
      else data.playlists.push({ id: p.id, name: p.name, trackIds: ids, createdAt: p.createdAt || Date.now(), updatedAt: p.updatedAt });
      delete data.playlistTombstones[p.id];
    }
    this.store.save();
  }
}

function unique(file) {
  if (!fs.existsSync(file)) return file;
  const ext = path.extname(file); const base = file.slice(0, -ext.length);
  for (let i = 2; ; i++) { const f = `${base} (${i})${ext}`; if (!fs.existsSync(f)) return f; }
}

module.exports = { deviceIdFor, verifyProof, addressKind, SyncServer, PROTOCOL };
