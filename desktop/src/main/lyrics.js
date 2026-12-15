'use strict';
// LRCLIB (free, open, synced lyrics). Retries network errors; never marks "not found" on a failure.
const fs = require('node:fs');
const path = require('node:path');
const { EventEmitter } = require('node:events');
const { norm } = require('./store');

const BASE = 'https://lrclib.net/api';
const UA = 'Pulse Desktop 1.0 (https://github.com/your-name/pulse)';
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function get(url, attempts = 3) {
  let last;
  for (let i = 0; i < attempts; i++) {
    if (i) await sleep(1000 * 2 ** (i - 1) + Math.random() * 400);
    try {
      const res = await fetch(url, { headers: { 'User-Agent': UA }, signal: AbortSignal.timeout(20000) });
      if (res.status === 404) return null;
      if (res.ok) return await res.json();
      last = new Error(`HTTP ${res.status}`);
      if (res.status !== 429 && res.status < 500) throw last;
    } catch (e) { last = e; if (/HTTP 4\d\d/.test(e.message) && !/429/.test(e.message)) throw e; }
  }
  throw last;
}

const pick = (o) => ({
  synced: o.syncedLyrics || null,
  plain: o.plainLyrics || (o.instrumental ? '♪ Instrumental ♪' : null),
});

async function find(title, artist, durationSec) {
  if (artist) {
    const q = new URLSearchParams({ track_name: title, artist_name: artist });
    if (durationSec > 0) q.set('duration', String(durationSec));
    const exact = await get(`${BASE}/get?${q}`);
    if (exact && (exact.syncedLyrics || exact.plainLyrics || exact.instrumental)) return pick(exact);
  }
  const q = artist ? new URLSearchParams({ track_name: title, artist_name: artist }) : new URLSearchParams({ q: title });
  const list = (await get(`${BASE}/search?${q}`)) || [];
  const close = (o) => !durationSec || Math.abs((o.duration || 0) - durationSec) < 8;
  const best = list.filter(close).sort((a, b) => (!!b.syncedLyrics - !!a.syncedLyrics))[0];
  return best ? pick(best) : null;
}

class Lyrics extends EventEmitter {
  constructor(store) { super(); this.store = store; this.job = null; }

  /** 'found' | 'notfound' | 'failed' */
  async fetch(id) {
    const t = this.store.track(id);
    if (!t) return 'failed';
    let r;
    try { r = await find(t.title, t.artist === 'Unknown artist' ? '' : t.artist, Math.round((t.durationMs || 0) / 1000)); }
    catch { return 'failed'; }
    if (!r || (!r.synced && !r.plain)) { this.store.patch(id, { lyricsState: 2 }); return 'notfound'; }
    this.store.patch(id, { lyricsSynced: r.synced, lyricsPlain: r.plain, lyricsState: 1, lyricsAt: Date.now() });
    this.writeLrc(id);
    return 'found';
  }

  /** Keeps a .lrc next to songs in the Pulse folder, so other players (and the phone app) see them too. */
  writeLrc(id) {
    const t = this.store.track(id);
    const s = this.store.settings;
    if (!t?.lyricsSynced || !t.path || !s.writeLrc) return;
    if (!norm(t.path).startsWith(norm(path.resolve(s.musicDir)))) return;  // never write into the user's other folders
    try { fs.writeFileSync(t.path.replace(/\.[^.\\/]+$/, '.lrc'), t.lyricsSynced); } catch {}
  }

  /** Batch with 3 in flight, then a slower second pass for anything that hit a network error. */
  async fetchMany({ ids, all = false } = {}) {
    if (this.job) return this.job.promise;
    const tracks = Object.values(this.store.tracks);
    const todo = ids ? ids : tracks.filter((t) => t.lyricsState !== 1 && (all || t.lyricsState !== 2)).map((t) => t.id);
    const job = { done: 0, total: todo.length, found: 0, notFound: 0, failed: 0 };
    this.job = job;
    this.emit('job', { ...job });
    const run = async () => {
      const failed = [];
      let i = 0;
      const worker = async () => {
        while (i < todo.length) {
          const id = todo[i++];
          const r = await this.fetch(id);
          if (r === 'found') job.found++; else if (r === 'notfound') job.notFound++; else failed.push(id);
          job.done++;
          this.emit('job', { ...job });
        }
      };
      await Promise.all([worker(), worker(), worker()]);
      if (failed.length) {
        await sleep(2000);
        for (const id of failed) {
          const r = await this.fetch(id);
          if (r === 'found') job.found++; else if (r === 'notfound') job.notFound++; else job.failed++;
          await sleep(300);
        }
      }
      this.job = null;
      this.emit('job', { ...job, finished: true });
      return job;
    };
    job.promise = run();
    return job.promise;
  }
}

module.exports = { Lyrics, find };
