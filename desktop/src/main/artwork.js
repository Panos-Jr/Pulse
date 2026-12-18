'use strict';
// Cover art: find it online (iTunes Search, Deezer), pick your own image, or fill in every missing one.
// Every change stamps `artAt`, so phones pick up the new cover at the next sync (newest wins).
const fs = require('node:fs');
const fsp = require('node:fs/promises');
const path = require('node:path');
const { EventEmitter } = require('node:events');
const { findArtwork } = require('./lookup');

const MAX = 15 * 1024 * 1024;
const EXT = { 'image/jpeg': 'jpg', 'image/png': 'png', 'image/webp': 'webp' };
const sniff = (b) => (b[0] === 0xff && b[1] === 0xd8 ? 'jpg' : b[0] === 0x89 && b[1] === 0x50 ? 'png' : b.slice(8, 12).toString() === 'WEBP' ? 'webp' : null);
const safe = (id) => String(id).replace(/[^\w-]/g, '_').slice(0, 80);

class Artwork extends EventEmitter {
  constructor(store, artDir) { super(); this.store = store; this.artDir = artDir; this.job = null; }

  /** Cover candidates for one song, best first. */
  async search(id) {
    const t = this.store.track(id);
    if (!t) return [];
    return findArtwork(t.title, t.artist, Math.round((t.durationMs || 0) / 1000));
  }

  /** Saves image bytes as the song's cover (replacing the old file) and stamps artAt. */
  async set(id, buf, artAt = Date.now()) {
    const t = this.store.track(id);
    const ext = sniff(buf);
    if (!t || !ext) throw new Error("That isn't a JPEG, PNG or WebP image");
    await fsp.mkdir(this.artDir, { recursive: true });
    const file = path.join(this.artDir, `${safe(id)}-${artAt}.${ext}`);   // new name each time: no stale caches
    await fsp.writeFile(file, buf);
    const old = t.art;
    this.store.patch(id, { art: file, artAt });
    if (old && old !== file && path.dirname(path.resolve(old)) === path.resolve(this.artDir)) fsp.rm(old, { force: true }).catch(() => {});
    return true;
  }

  /** Downloads a cover from a search result (https only, images only, ≤ 15 MB). */
  async apply(id, url) {
    if (!/^https:\/\//i.test(url)) throw new Error('Not a secure image link');
    const res = await fetch(url, { signal: AbortSignal.timeout(30000) });
    if (!res.ok) throw new Error(`Couldn't download the image (${res.status})`);
    if (!EXT[(res.headers.get('content-type') || '').split(';')[0]]) throw new Error("That link isn't an image");
    const buf = Buffer.from(await res.arrayBuffer());
    if (buf.length > MAX) throw new Error('Image is too large');
    return this.set(id, buf);
  }

  /** Uses an image file from disk. */
  async fromFile(id, file) {
    const st = await fsp.stat(file);
    if (st.size > MAX) throw new Error('Image is too large');
    return this.set(id, await fsp.readFile(file));
  }

  /** Gives every song without a cover the best match found online. */
  async findMissing() {
    if (this.running) return this.running;
    const todo = Object.values(this.store.tracks).filter((t) => !t.art || !fs.existsSync(t.art)).map((t) => t.id);
    const job = { done: 0, total: todo.length, found: 0, notFound: 0, failed: 0 };
    this.job = job; this.emit('job', { ...job });
    // (like lyrics: the job object goes to the window, so no promise inside it)
    this.running = (async () => {
      let i = 0;
      const worker = async () => {
        while (i < todo.length) {
          const id = todo[i++];
          try {
            const [best] = await this.search(id);
            if (best) { await this.apply(id, best.url); job.found++; } else job.notFound++;
          } catch { job.failed++; }
          job.done++; this.emit('job', { ...job });
        }
      };
      await Promise.all([worker(), worker()]);
      return { ...job };
    })().finally(() => { this.job = null; this.running = null; try { this.emit('job', { ...job, finished: true }); } catch {} });
    return this.running;
  }
}

module.exports = { Artwork, sniff };
