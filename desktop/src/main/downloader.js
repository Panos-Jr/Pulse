'use strict';
// Download queue. Audio only, no re-encode, no ffmpeg needed. Playlists become Pulse playlists.
const { app, net } = require('electron');
const fs = require('node:fs');
const fsp = require('node:fs/promises');
const path = require('node:path');
const { EventEmitter } = require('node:events');
const P = require('./parse');

const URL_RE = /https?:\/\/\S+/;
const SPOTIFY_TRACK = /open\.spotify\.com\/(?:intl-[\w-]+\/)?track\/[A-Za-z0-9]+/;
const SPOTIFY_ANY = /(?:open\.spotify\.com|spotify\.link)\//;
const IMG = ['jpg', 'jpeg', 'webp', 'png'];

class Downloader extends EventEmitter {
  constructor({ store, engine, lyrics, artDir }) {
    super();
    Object.assign(this, { store, engine, lyrics, artDir });
    this.jobs = [];
    this.running = 0;
    this.maxParallel = 2;
    this.tmp = path.join(app.getPath('userData'), 'incoming');
    fs.mkdirSync(this.tmp, { recursive: true });
  }

  publicJobs() {
    return this.jobs.map(({ child, source, archive, newIds, lastKey, ...j }) => j);
  }
  changed() { this.emit('jobs', this.publicJobs()); }

  /** text can be a pasted message; the first URL in it is used. Search hits pass {url, title}. */
  add(text, { label, from } = {}) {
    const url = (URL_RE.exec(text || '') || [])[0]?.replace(/[)\].,'"]+$/, '');
    if (!url) return { ok: false, error: "That doesn't look like a link" };
    if (this.jobs.some((j) => j.url === url && ['queued', 'running'].includes(j.state))) return { ok: true, duplicate: true };
    const job = {
      id: `dl_${Date.now().toString(36)}${Math.random().toString(36).slice(2, 5)}`, url, label: label || null,
      state: 'queued', status: 'Waiting', progress: -1, item: 0, total: 1, saved: 0, already: 0, error: null,
      playlistId: null, createdAt: Date.now(), newIds: [], from: from || null,
    };
    this.jobs.unshift(job);
    this.changed();
    this.pump();
    return { ok: true, id: job.id };
  }

  cancel(id) {
    const j = this.jobs.find((x) => x.id === id);
    if (!j) return;
    if (j.state === 'running') { j.canceled = true; j.child?.kill(); }
    j.state = 'canceled';
    this.changed();
  }
  clearFinished() { this.jobs = this.jobs.filter((j) => ['queued', 'running'].includes(j.state)); this.changed(); }
  retry(id) {
    const j = this.jobs.find((x) => x.id === id);
    if (j && ['failed', 'canceled'].includes(j.state)) { Object.assign(j, { state: 'queued', error: null, status: 'Waiting', progress: -1, canceled: false }); this.changed(); this.pump(); }
  }

  pump() {
    while (this.running < this.maxParallel) {
      const next = [...this.jobs].reverse().find((j) => j.state === 'queued');
      if (!next) return;
      this.running++;
      this.run(next).catch((e) => this.fail(next, e.message)).finally(() => { this.running--; this.changed(); this.pump(); });
    }
  }

  fail(j, msg) { if (j.state !== 'canceled') { j.state = 'failed'; j.error = msg; j.status = 'Failed'; } this.changed(); }

  async run(j) {
    j.state = 'running'; j.status = 'Preparing'; this.changed();
    try { await this.engine.ready(); } catch (e) { return this.fail(j, `Download engine unavailable: ${e.message}`); }

    // spotify.link/… short links: find out where they point first
    if (/^https?:\/\/spotify\.link\//.test(j.url)) {
      const r = await net.fetch(j.url, { headers: { 'User-Agent': 'Mozilla/5.0' } }).catch(() => null);
      const m = r && (/open\.spotify\.com\/[^"'<>\s]+/.exec(r.url) || /open\.spotify\.com\/[^"'<>\s]+/.exec(await r.text().catch(() => '')));
      if (m) j.resolved = `https://${m[0].replace(/&amp;/g, '&')}`;
    }
    const link = j.resolved || j.url;
    // Spotify audio is DRM-protected: read title/artist/length and match it on YouTube instead
    if (SPOTIFY_TRACK.test(link)) {
      const res = await net.fetch(link, { headers: { 'User-Agent': 'facebookexternalhit/1.1' } }).catch(() => null);
      const m = res?.ok ? P.parseSpotify(await res.text()) : null;
      if (!m) return this.fail(j, "Couldn't read that Spotify track");
      j.source = { type: 'match', ...m };
      j.label ||= [m.artist, m.title].filter(Boolean).join(' – ');
      j.source.spotifyId = /track\/([A-Za-z0-9]+)/.exec(link)?.[1] || null;
    } else if (P.spotifyList(link)) {
      return this.runSpotifyList(j, P.spotifyList(link));
    } else if (SPOTIFY_ANY.test(link)) {
      return this.fail(j, 'That Spotify link isn\'t a song, playlist or album');
    } else j.source = { type: 'direct' };

    j.archive = path.join(this.tmp, `${j.id}.archive`);
    if (j.source.type === 'match') { j.total = 1; j.item = 1; }   // one song, whatever the search returns
    const enough = () => j.saved + j.already >= j.total;
    let a = await this.attempt(j, false);
    if (j.canceled) return;
    if (!enough() && P.isYoutubeBlock(a.error)) {
      j.status = 'Updating engine & retrying'; j.progress = -1; this.changed();
      await this.engine.update({ force: true, channel: 'nightly' });
      a = await this.attempt(j, true);
    }
    if (j.saved + j.already === 0 && j.source.type === 'match' && j.source.durationSec && !P.isYoutubeBlock(a.error)) {
      j.source.durationSec = 0;                         // nothing matched the length: take the top hit
      a = await this.attempt(j, true);
    }
    fsp.rm(j.archive, { force: true }).catch(() => {});
    if (j.canceled) return;

    if (j.newIds.length && this.store.settings.autoLyrics) this.lyrics.fetchMany({ ids: j.newIds }).catch(() => {});
    if (j.saved + j.already > 0) {
      j.state = 'done'; j.progress = 100;
      const missing = Math.max(0, j.total - j.saved - j.already);
      j.status = [`${j.saved} saved`, j.already && `${j.already} already in library`, missing && `${missing} unavailable`].filter(Boolean).join(' · ');
      this.emit('finished', j);
      this.changed();
    } else this.fail(j, P.friendlyError(a.error || 'Nothing was downloaded'));
  }

  /**
   * A Spotify playlist or album: read its songs from Spotify's embed page, match each one on YouTube like a single
   * Spotify link, and collect them in a playlist with Spotify's name and order. Songs already downloaded from this
   * (or any) Spotify link are skipped, so pasting the link again only fetches what's new.
   */
  async runSpotifyList(j, ref) {
    const res = await net.fetch(`https://open.spotify.com/embed/${ref.type}/${ref.id}`, { headers: { 'User-Agent': 'Mozilla/5.0' } }).catch(() => null);
    const list = res?.ok ? P.parseSpotifyList(await res.text()) : null;
    if (!list?.tracks.length) return this.fail(j, `Couldn't read that Spotify ${ref.type}. Spotify may have changed its page; single songs still work.`);
    j.label ||= list.name; j.playlistName = list.name; j.total = list.tracks.length; j.missing = [];
    const key = `https://open.spotify.com/${ref.type}/${ref.id}`;   // the same list whatever ?si=… the share added
    const same = this.store.data.playlists.find((p) => p.sourceUrl === key);
    j.playlistId = (same || this.store.createPlaylist(list.name, [], { sourceUrl: key })).id;
    j.archive = path.join(this.tmp, `${j.id}.archive`);
    let updated = false;
    for (const t of list.tracks) {
      if (j.canceled) break;
      j.item = t.index; j.current = [t.artist, t.title].filter(Boolean).join(' – ');
      j.status = `Song ${j.item} of ${j.total} · ${j.current}`; j.progress = (j.item - 1) / j.total * 100; this.changed();
      const have = t.spotifyId && Object.values(this.store.tracks).find((x) => x.spotifyId === t.spotifyId && x.path && fs.existsSync(x.path));
      if (have) { j.already++; this.addToList(j, have.id, t.index); continue; }
      j.source = { type: 'match', ...t };
      const before = j.saved + j.already; j.lastKey = null;
      let a = await this.attempt(j, updated);
      if (j.canceled) break;
      if (j.saved + j.already === before && !updated && P.isYoutubeBlock(a.error)) {
        j.status = 'Updating engine & retrying'; this.changed();
        await this.engine.update({ force: true, channel: 'nightly' }); updated = true;
        a = await this.attempt(j, true);
      }
      if (j.saved + j.already === before && t.durationSec && !P.isYoutubeBlock(a.error)) {
        j.source = { ...j.source, durationSec: 0 };   // nothing had the right length: take the top hit
        a = await this.attempt(j, true);
      }
      if (j.lastKey) this.addToList(j, j.lastKey, t.index); else j.missing.push(j.current);
    }
    fsp.rm(j.archive, { force: true }).catch(() => {});
    if (j.canceled) return;
    if (j.newIds.length && this.store.settings.autoLyrics) this.lyrics.fetchMany({ ids: j.newIds }).catch(() => {});
    if (j.saved + j.already === 0) return this.fail(j, `None of the ${j.total} songs could be found on YouTube`);
    j.state = 'done'; j.progress = 100;
    j.status = [`${j.saved} saved`, j.already && `${j.already} already in library`, j.missing.length && `${j.missing.length} not found`,
      list.maybeMore && 'Spotify only shares the first 100 songs of a playlist'].filter(Boolean).join(' · ');
    this.emit('finished', j);
    this.changed();
  }

  /** Puts a song in the job's playlist at its place in the original order. */
  addToList(j, id, index) {
    const p = this.store.playlist(j.playlistId);
    if (!p || p.trackIds.includes(id)) return;
    p.order ||= {};
    p.order[id] = index;
    p.trackIds.push(id);
    p.trackIds.sort((a, b) => (p.order[a] ?? 9999) - (p.order[b] ?? 9999));
    p.updatedAt = Date.now();
    this.store.save();
  }

  args(j, retry) {
    const s = j.source;
    const target = s.type === 'match' ? `ytsearch${s.durationSec ? 6 : 1}:${[s.artist, s.title].filter(Boolean).join(' - ')}` : j.url;
    const a = [
      // Audio only. Prefer plain HTTP streams so no ffmpeg is needed to stitch fragments.
      '-f', 'bestaudio[ext=m4a][protocol^=http]/bestaudio[protocol^=http]/bestaudio/best',
      '--write-thumbnail', '--no-playlist', '--no-mtime', '-i', '--no-colors',
      '--retries', '5', '--fragment-retries', '5',
      '-P', this.tmp, '-o', '%(extractor_key)s_%(id)s.%(ext)s',
      '--no-simulate', '--no-quiet', '--newline',
      '--print', `after_move:${P.template(P.DOWNLOAD_FIELDS)}`,
      '--print', `before_dl:${P.NOW}%(title)s`,
      '--download-archive', j.archive,
    ];
    if (s.type === 'match' && s.durationSec) a.push('--match-filter', `duration>=${s.durationSec - 15} & duration<=${s.durationSec + 15}`, '--max-downloads', '1');
    if (retry) a.push('-4', '--rm-cache-dir');
    a.push('--', target);
    return a;
  }

  async attempt(j, retry) {
    const pending = [];
    const { child, done } = this.engine.spawn(this.args(j, retry), {
      onLine: (line) => {
        if (line.startsWith(P.MARK)) { pending.push(this.save(j, line)); return; }
        if (line.startsWith(P.NOW)) { j.current = line.slice(P.NOW.length).trim(); return; }
        const it = P.parseItem(line);
        // a Spotify match searches the top results ("item 1 of 6") for one song: that's not a playlist
        if (it) { if (j.source.type !== 'match') [j.item, j.total] = [it[0], Math.max(j.total, it[1])]; return; }
        const pct = P.parsePercent(line);
        if (pct != null) {
          j.progress = j.total > 1 ? ((j.item - 1) + pct / 100) / j.total * 100 : pct;
          j.status = j.total > 1 ? `Song ${j.item} of ${j.total}${j.current ? ` · ${j.current}` : ''}` : 'Downloading';
          this.throttledChange();
        }
      },
    });
    j.child = child;
    const r = await done;
    await Promise.all(pending);
    return { error: r.code === 0 ? null : r.err || r.out };
  }

  throttledChange() {
    const now = Date.now();
    if (now - (this._last || 0) > 250) { this._last = now; this.changed(); }
  }

  /** Moves one finished song into the music folder and adds it to the library (and its playlist). */
  async save(j, line) {
    const d = P.parseDownload(line);
    if (!d || !fs.existsSync(d.path)) return;
    const base = d.path.replace(/\.[^.\\/]+$/, '');
    const thumb = IMG.map((e) => `${base}.${e}`).find((f) => fs.existsSync(f));
    let title = d.title; let artist = d.artist;
    if (j.source.type === 'match' && j.source.title) { title = j.source.title; artist = j.source.artist || artist; }

    const sid = j.source.spotifyId || null;   // remembered, so the same Spotify song is never fetched twice
    j.lastKey = d.key;
    const existing = this.store.track(d.key);
    if (existing?.path && fs.existsSync(existing.path)) {
      await fsp.rm(d.path, { force: true }); if (thumb) await fsp.rm(thumb, { force: true });
      if (sid && !existing.spotifyId) this.store.patch(d.key, { spotifyId: sid });
      j.already++;
      this.addToJobPlaylist(j, d, d.key);
      return;
    }
    let art = null;
    if (thumb) { art = path.join(this.artDir, `${d.key}.${P.ext(thumb)}`); await move(thumb, art); }
    const dir = this.store.settings.musicDir;
    await fsp.mkdir(dir, { recursive: true });
    const dest = unique(path.join(dir, P.fileName(artist, title, P.ext(d.path))));
    // Register first so the folder watcher recognises the file instead of importing it twice
    this.store.upsert({
      id: d.key, title, artist, album: d.album, durationMs: d.durationMs, path: dest, art,
      origin: 'download', sourceUrl: d.pageUrl || j.url, addedAt: Date.now(), ...(sid && { spotifyId: sid }),
    });
    await move(d.path, dest);
    j.saved++; j.newIds.push(d.key);
    this.addToJobPlaylist(j, d, d.key);
    this.changed();
  }

  addToJobPlaylist(j, d, id) {
    if (!d.playlist || j.total < 2 || j.source?.type === 'match') return;
    if (!j.playlistId) {
      const same = this.store.data.playlists.find((p) => p.sourceUrl === j.url);
      j.playlistId = (same || this.store.createPlaylist(d.playlist, [], { sourceUrl: j.url })).id;
      j.playlistName = d.playlist;
    }
    const p = this.store.playlist(j.playlistId);
    if (!p || p.trackIds.includes(id)) return;
    p.order ||= {};
    p.order[id] = d.playlistIndex || 9999;
    p.trackIds.push(id);
    p.trackIds.sort((a, b) => (p.order[a] ?? 9999) - (p.order[b] ?? 9999));   // keep the original order
    p.updatedAt = Date.now();
    this.store.save();
  }
}

function unique(file) {
  if (!fs.existsSync(file)) return file;
  const ext = path.extname(file); const base = file.slice(0, -ext.length);
  for (let i = 2; ; i++) { const f = `${base} (${i})${ext}`; if (!fs.existsSync(f)) return f; }
}
async function move(from, to) {
  try { await fsp.rename(from, to); } catch { await fsp.copyFile(from, to); await fsp.rm(from, { force: true }); }
}

/** Online search through yt-dlp (metadata only, fast). */
async function search(engine, query, source) {
  await engine.ready();
  const s = P.SOURCES[source];
  const r = await engine.exec([
    '--flat-playlist', '-i', '--no-colors', '--match-filter', 'duration>?40 & duration<?1200',
    '--print', P.template(P.SEARCH_FIELDS), '--', s.prefix + query.trim(),
  ]);
  const hits = r.out.split(/\r?\n/).map((l) => P.parseSearch(l.trim(), source)).filter(Boolean);
  if (!hits.length && r.code !== 0) throw new Error(P.friendlyError(r.err));
  const seen = new Set();
  return hits.filter((h) => !seen.has(h.id) && seen.add(h.id));
}

module.exports = { Downloader, search };
