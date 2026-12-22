// Computer ↔ computer sync: this computer joins another computer's hub exactly like a phone does
// (same protocol, same rules: the phone engine ported to JS), with this computer's library as the local side.
const http = require('node:http');
const fs = require('node:fs');
const fsp = require('node:fs/promises');
const path = require('node:path');
const crypto = require('node:crypto');
const zlib = require('node:zlib');
const { pipeline } = require('node:stream/promises');
const P = require('./parse');
const S = require('./syncCore');
const { deviceIdFor, verifyProof } = require('./sync');

const sha256 = (s) => crypto.createHash('sha256').update(s).digest('hex');
/** Songs sent or received at once (one at a time, every song waits a round trip or more for the last one). */
const PARALLEL = 4;
// kept-open connections: a new connection per song costs a round trip and a slow start
const agent = new http.Agent({ keepAlive: true, maxSockets: PARALLEL + 2 });

class SyncError extends Error { constructor(msg, status = 0) { super(msg); this.status = status; } }

/** HTTP client for a Pulse hub (another computer, or a phone hosting a session). */
class SyncApi {
  constructor({ host, port, token = null }) { Object.assign(this, { host, port, token }); }

  request(method, p, { body = null, headers = {}, timeout = 15000, out = null } = {}) {
    return new Promise((resolve, reject) => {
      const req = http.request({
        host: this.host, port: this.port, method, path: `/api/${p}`, agent, timeout,
        headers: { 'Accept-Encoding': 'gzip', ...(this.token && { Authorization: `Bearer ${this.token}` }), ...headers },
      }, async (res) => {
        try {
          if (res.statusCode < 200 || res.statusCode > 299) {
            const text = await readAll(res);
            let msg = null; try { msg = JSON.parse(text).error; } catch {}
            return reject(new SyncError(msg || `HTTP ${res.statusCode}`, res.statusCode));
          }
          if (out) { await pipeline(res, fs.createWriteStream(out)); return resolve(res.headers); }
          const text = await readAll(res);
          resolve(text ? JSON.parse(text) : {});
        } catch (e) { reject(e); }
      });
      req.on('timeout', () => req.destroy(new SyncError('timed out')));
      req.on('error', reject);
      if (body && typeof body.pipe === 'function') body.pipe(req);
      else req.end(body);
    });
  }
  json(method, p, obj, { gzip = false, timeout } = {}) {
    let body = Buffer.from(JSON.stringify(obj));
    const headers = { 'Content-Type': 'application/json' };
    if (gzip && body.length > 2048) { body = zlib.gzipSync(body); headers['Content-Encoding'] = 'gzip'; }
    headers['Content-Length'] = body.length;
    return this.request(method, p, { body, headers, timeout });
  }

  async hello() {
    const h = await this.request('GET', 'hello', { timeout: 5000 });
    if (h.app !== 'pulse') throw new SyncError("That isn't Pulse");
    return h;
  }
  /** Asks the other computer to prove it holds our pairing, without sending the token. Returns its name. */
  async verify(token) {
    const nonce = crypto.randomBytes(16).toString('hex');
    const probe = new SyncApi({ host: this.host, port: this.port });
    const r = await probe.json('POST', 'verify', { id: deviceIdFor(sha256(token)), nonce }, { timeout: 5000 });
    if (r.proof !== verifyProof(sha256(token), nonce)) throw new SyncError("That isn't the computer this one paired with");
    return r.name;
  }
  async pair(code, device) { const r = await this.json('POST', 'pair', { code: String(code).replace(/\D/g, ''), device }); return { token: r.token, name: r.name }; }
  manifest(lite = false) { return this.request('GET', lite ? 'manifest?lite=1' : 'manifest', { timeout: 120000 }); }
  download(key, dest) { return this.request('GET', `file/${encodeURIComponent(key)}`, { out: dest, timeout: 60000 }); }
  async downloadArt(key, dest) { try { await this.request('GET', `art/${encodeURIComponent(key)}`, { out: dest }); return true; } catch { return false; } }
  async upload(t, file) {
    const size = (await fsp.stat(file)).size;
    const meta = Buffer.from(JSON.stringify({ title: t.title, artist: t.artist, album: t.album || null, durationMs: t.durationMs, ext: t.ext, hash: t.hash || null })).toString('base64');
    return this.request('PUT', `file/${encodeURIComponent(t.key)}`, {
      body: fs.createReadStream(file), timeout: 120000,
      headers: { 'Content-Type': 'application/octet-stream', 'Content-Length': size, 'X-Pulse-Meta': meta },
    });
  }
  uploadArt(key, buf, mime, artAt = 0) {
    return this.request('PUT', `art/${encodeURIComponent(key)}`, { body: buf, headers: { 'Content-Type': mime, 'Content-Length': buf.length, ...(artAt > 0 && { 'X-Pulse-Art-At': String(artAt) }) } });
  }
  merge(tracks, playlists, removed, gzip) { return this.json('POST', 'merge', { tracks, playlists, removed }, { gzip, timeout: 120000 }); }
}

async function readAll(res) {
  const chunks = []; for await (const c of res) chunks.push(c);
  let buf = Buffer.concat(chunks);
  if (/gzip/.test(res.headers['content-encoding'] || '')) buf = zlib.gunzipSync(buf);
  return buf.toString('utf8');
}

/**
 * This computer's library as the "phone" side of a sync. Built on the hub (SyncServer), which already knows how to
 * describe, match and update the library.
 */
class DesktopLocal {
  constructor(hub) { this.hub = hub; this.store = hub.store; }
  tracks() { const map = this.hub.byKey(); return [...map.entries()].map(([k, t]) => this.hub.wireTrack(k, t)); }
  playlists() { return this.hub.wirePlaylists(this.hub.byKey()); }
  removed() { return this.hub.removedList(this.hub.byKey()); }
  /** The merged list replaces ours; songs it names are removed unless ours was added after. */
  async applyRemoved(all) {
    const map = this.hub.byKey();
    const keep = all.filter((r) => { const t = map.get(r.key); return !t || (t.addedAt || 0) <= r.at; });
    const ids = keep.map((r) => map.get(r.key)?.id).filter(Boolean);
    this.store.data.removedSongs = S.mergeRemoved(keep);
    if (ids.length) await this.hub.removeTracks(ids, { record: false }); else this.store.save();
  }
  adoptKey(mine, theirs) { const t = this.hub.byKey().get(mine); if (t) this.store.patch(t.id, { syncKey: theirs }); }
  filePath(key) { return this.hub.byKey().get(key)?.path || null; }
  async art(key) {
    const f = this.hub.byKey().get(key)?.art;
    if (!f || !fs.existsSync(f)) return null;
    const buf = await fsp.readFile(f);
    return [buf, P.mime(P.ext(f)) || 'image/jpeg'];
  }
  tempFile(ext) { fs.mkdirSync(this.hub.tmpDir, { recursive: true }); return path.join(this.hub.tmpDir, `in-${crypto.randomBytes(6).toString('hex')}.${ext}`); }
  /** A song from the other computer: into the Pulse folder, with its likes, lyrics and cover. */
  async saveIncoming(t, audio, art) {
    const id = S.idForKey(t.key);
    if (this.store.track(id) || this.hub.byKey().has(t.key)) return;   // a retried transfer: never a second copy
    const fresh = this.hub.indexFresh();
    this.hub.forgetRemoval(t.key);
    const dir = this.store.settings.musicDir; await fsp.mkdir(dir, { recursive: true });
    const ext = /^[a-z0-9]{1,5}$/i.test(t.ext || '') ? t.ext.toLowerCase() : 'm4a';
    const dest = uniqueFile(path.join(dir, P.fileName(t.artist, t.title, ext)));
    this.store.upsert({
      id, syncKey: t.key, path: dest, origin: 'sync', title: t.title, artist: t.artist, album: t.album || null, durationMs: t.durationMs || 0,
      addedAt: Date.now(), liked: !!t.liked, likedAt: t.likedAt || 0, plays: t.plays || 0,
      lyricsSynced: t.lyricsSynced || null, lyricsPlain: t.lyricsPlain || null, lyricsOffsetMs: t.lyricsOffsetMs || 0, lyricsAt: t.lyricsAt || 0,
      lyricsState: t.lyricsSynced || t.lyricsPlain ? 1 : 0,
    });
    try { await fsp.rename(audio, dest); } catch { await fsp.copyFile(audio, dest); }
    if (fresh) this.hub.indexAdd(t.key, this.store.track(id));
    if (art) await this.attachArt(t.key, art, t.artAt || 0, id);
    this.hub.emit('received', id);
  }
  async attachArt(key, file, artAt = 0, id = null) {
    const t = id ? this.store.track(id) : this.hub.byKey().get(key);
    if (!t) return;
    if (t.art && artAt && artAt <= (t.artAt || 0)) return;   // ours is newer
    const buf = await fsp.readFile(file);
    const kind = buf[0] === 0xff && buf[1] === 0xd8 ? 'jpg' : buf[0] === 0x89 && buf[1] === 0x50 ? 'png' : buf.slice(8, 12).toString() === 'WEBP' ? 'webp' : null;
    if (!kind) return;   // not an image
    const dest = path.join(this.hub.artDir, `${t.id.replace(/[^\w-]/g, '_')}-${artAt || Date.now()}.${kind}`);
    await fsp.mkdir(this.hub.artDir, { recursive: true });
    await fsp.writeFile(dest, buf);
    const old = t.art;
    this.store.patch(t.id, { art: dest, artAt });
    if (old && old !== dest && path.dirname(path.resolve(old)) === path.resolve(this.hub.artDir)) fsp.rm(old, { force: true }).catch(() => {});
  }
  /** Likes, plays and lyrics after the merge (lyricsSame: ours are still the newest, the text was left out). */
  applyMeta(merged) {
    const map = this.hub.byKey();
    for (const m of merged) {
      const t = map.get(m.key); if (!t) continue;
      const synced = m.lyricsSame ? t.lyricsSynced || null : m.lyricsSynced || null;
      const plain = m.lyricsSame ? t.lyricsPlain || null : m.lyricsPlain || null;
      const same = !!t.liked === !!m.liked && (t.likedAt || 0) === (m.likedAt || 0) && (t.plays || 0) >= (m.plays || 0)
        && (t.lyricsSynced || null) === synced && (t.lyricsPlain || null) === plain && (t.lyricsAt || 0) === (m.lyricsAt || 0) && (t.lyricsOffsetMs || 0) === (m.lyricsOffsetMs || 0);
      if (same) continue;
      this.store.patch(t.id, {
        liked: !!m.liked, likedAt: m.likedAt || 0, plays: Math.max(t.plays || 0, m.plays || 0), lyricsSynced: synced, lyricsPlain: plain,
        lyricsOffsetMs: m.lyricsOffsetMs || 0, lyricsAt: m.lyricsAt || 0, ...((synced || plain) && { lyricsState: 1 }),
      });
    }
  }
  applyPlaylists(merged) { this.hub.applyPlaylists(merged, this.hub.byKey()); }
}

function uniqueFile(file) {
  if (!fs.existsSync(file)) return file;
  const ext = path.extname(file); const base = file.slice(0, -ext.length);
  for (let i = 2; ; i++) { const f = `${base} (${i})${ext}`; if (!fs.existsSync(f)) return f; }
}

/** Runs `fn` over items, `limit` at a time. */
async function pool(items, limit, fn) {
  let next = 0;
  await Promise.all(Array.from({ length: Math.min(limit, items.length) }, async () => { while (next < items.length) await fn(items[next++]); }));
}

/**
 * One sync with another hub; the same steps and rules as the phones' SyncEngine (Kotlin/Swift).
 * confirmRemovals: songs the other side removed aren't removed here straight away; they come back in `held`.
 */
async function runSync(api, local, { confirmRemovals = false, onProgress = () => {} } = {}) {
  onProgress({ phase: 'Comparing libraries', done: 0, total: 0 });
  const remote = await api.manifest(true);
  const features = new Set(remote.features || []);
  const lite = features.has('lite');
  // 1. removals on either side (a removal before a copy was added again doesn't count)
  let held = [];
  const removals = S.mergeRemoved(local.removed(), remote.removed || []).filter((r) => S.stillRemoved(r, remote.tracks));
  if (confirmRemovals) {
    const before = new Map(local.tracks().map((t) => [t.key, t]));
    held = removals.map((r) => before.get(r.key)).filter((t, i) => t && (t.addedAt || 0) <= removals[i].at);
  }
  const heldKeys = new Set(held.map((t) => t.key));
  if (remote.removed) await local.applyRemoved(removals.filter((r) => !heldKeys.has(r.key)));
  // 2. the same file under different keys: one song, using the other side's key
  let mine = local.tracks();
  const theirByHash = new Map(remote.tracks.filter((t) => t.hash).map((t) => [t.hash, t]));
  const theirKeys = new Set(remote.tracks.map((t) => t.key));
  const mineKeys0 = new Set(mine.map((t) => t.key));
  let adopted = false;
  for (const m of mine) {
    const r = m.hash && theirByHash.get(m.hash);
    if (r && !theirKeys.has(m.key) && r.key !== m.key && !mineKeys0.has(r.key)) { local.adoptKey(m.key, r.key); adopted = true; }
  }
  if (adopted) mine = local.tracks();
  const gone = new Set(local.removed().map((r) => r.key));
  const myKeys = new Set(mine.map((t) => t.key)); const myHashes = new Set(mine.map((t) => t.hash).filter(Boolean));
  const wanted = (t, keys, hashes) => !keys.has(t.key) && !(t.hash && hashes.has(t.hash)) && !gone.has(t.key) && !heldKeys.has(t.key);
  const toGet = remote.tracks.filter((t) => wanted(t, myKeys, myHashes));
  const toSend = mine.filter((t) => wanted(t, theirKeys, new Set(theirByHash.keys())));
  const total = toGet.length + toSend.length;
  let done = 0, got = 0, sent = 0, failed = 0;
  // 3. songs, several at a time
  const jobs = [...toGet.map((t) => ['get', t]), ...toSend.map((t) => ['send', t])];
  await pool(jobs, PARALLEL, async ([kind, t0]) => {
    if (kind === 'get') {
      const t = lite && !t0.lyricsSynced && !t0.lyricsPlain ? { ...t0, lyricsAt: 0 } : t0;   // lite: the text comes with the merge
      onProgress({ phase: `Receiving “${t.title}”`, done, total });
      const audio = local.tempFile(t.ext || 'm4a'); const art = t.hasArt ? local.tempFile('img') : null;
      try {
        await api.download(t.key, audio);
        const hasArt = art ? await api.downloadArt(t.key, art) : false;
        await local.saveIncoming(t, audio, hasArt ? art : null);
        got++;
      } catch { failed++; } finally { fsp.rm(audio, { force: true }).catch(() => {}); if (art) fsp.rm(art, { force: true }).catch(() => {}); }
    } else {
      onProgress({ phase: `Sending “${t0.title}”`, done, total });
      try {
        const file = local.filePath(t0.key); if (!file) throw new Error('missing file');
        await api.upload(t0, file);
        if (t0.hasArt) { const a = await local.art(t0.key); if (a) await api.uploadArt(t0.key, a[0], a[1], t0.artAt || 0).catch(() => {}); }
        sent++;
      } catch { failed++; }
    }
    done++;
  });
  // 4. covers changed since last time: the newest wins
  const theirs = new Map(remote.tracks.map((t) => [t.key, t]));
  for (const m of mine) {
    const r = theirs.get(m.key); if (!r) continue;
    try {
      if (r.hasArt && (r.artAt || 0) > (m.artAt || 0)) {
        const f = local.tempFile('img');
        try { if (await api.downloadArt(m.key, f)) await local.attachArt(m.key, f, r.artAt); } finally { fsp.rm(f, { force: true }).catch(() => {}); }
      } else if (m.hasArt && (m.artAt || 0) > (r.artAt || 0)) {
        const a = await local.art(m.key); if (a) await api.uploadArt(m.key, a[0], a[1], m.artAt);
      }
    } catch { /* a cover is never worth failing the sync over */ }
  }
  // 5. likes, lyrics, playlists, removals
  onProgress({ phase: 'Merging likes, lyrics & playlists', done, total });
  const remoteAt = new Map(remote.tracks.map((t) => [t.key, t.lyricsAt || 0]));
  const outgoing = local.tracks().map((m) => {
    const meta = { key: m.key, liked: m.liked, likedAt: m.likedAt, plays: m.plays, lyricsSynced: m.lyricsSynced, lyricsPlain: m.lyricsPlain, lyricsOffsetMs: m.lyricsOffsetMs, lyricsAt: m.lyricsAt, hash: m.hash };
    if (!lite) return meta;
    const newer = (m.lyricsAt || 0) > (remoteAt.has(m.key) ? remoteAt.get(m.key) : -1) && (m.lyricsSynced || m.lyricsPlain);
    return newer ? { ...meta, lyricsKnownAt: m.lyricsAt || 0 } : { ...meta, lyricsSynced: null, lyricsPlain: null, lyricsAt: 0, lyricsKnownAt: m.lyricsAt || 0 };
  });
  const merged = await api.merge(outgoing, local.playlists(), local.removed(), features.has('gzip'));
  if (merged.removed) await local.applyRemoved(merged.removed.filter((r) => !heldKeys.has(r.key)));
  local.applyMeta(merged.tracks || []);
  local.applyPlaylists(merged.playlists || []);
  return { received: got, sent, failed, playlists: (merged.playlists || []).filter((p) => !p.deletedAt).length, computer: remote.name, addresses: remote.addresses || [], held };
}

module.exports = { SyncApi, SyncError, DesktopLocal, runSync, PARALLEL };
