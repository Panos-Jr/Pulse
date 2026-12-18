'use strict';
// Lyrics from LRCLIB (free, open, synced lyrics). Retries network errors; never marks "not found" on a failure.
const fs = require('node:fs');
const path = require('node:path');
const { EventEmitter } = require('node:events');
const { norm } = require('./store');

const { findLyrics } = require('./lookup');
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
/** Lyrics lookup (see lookup.js): exact match, then "Artist - Title" from the title, then title only with a matching length. */
const find = (title, artist, durationSec) => findLyrics(title, artist, durationSec);

class Lyrics extends EventEmitter {
  constructor(store) { super(); this.store = store; this.job = null; this.running = null; }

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

  /** Progress for the window; a listener that fails never stops the job. */
  tell(j) { try { this.emit('job', j); } catch {} }

  /** Batch with 3 in flight, then a slower second pass for anything that hit a network error. */
  async fetchMany({ ids, all = false } = {}) {
    if (this.running) return this.running;
    const tracks = Object.values(this.store.tracks);
    const todo = ids ? ids : tracks.filter((t) => t.lyricsState !== 1 && (all || t.lyricsState !== 2)).map((t) => t.id);
    const job = { done: 0, total: todo.length, found: 0, notFound: 0, failed: 0 };
    this.job = job;
    this.tell({ ...job });
    const run = async () => {
      const failed = [];
      let i = 0;
      const worker = async () => {
        while (i < todo.length) {
          const id = todo[i++];
          const r = await this.fetch(id);
          if (r === 'found') job.found++; else if (r === 'notfound') job.notFound++; else failed.push(id);
          job.done++;
          this.tell({ ...job });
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
      return job;
    };
    // the job object is sent to the window as is, so it holds only numbers (a promise in it can't be sent,
    // which left "Finding lyrics 0 / 1" on screen for good and blocked every later search)
    this.running = run().finally(() => {
      this.job = null; this.running = null;
      this.tell({ ...job, finished: true });
    });
    return this.running;
  }
}

module.exports = { Lyrics, find };
