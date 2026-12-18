'use strict';
// Import files/folders (linked in place), watch the Pulse folder, read tags + cover art.
const fs = require('node:fs');
const fsp = require('node:fs/promises');
const path = require('node:path');
const { EventEmitter } = require('node:events');
const P = require('./parse');
const { norm } = require('./store');

let mm;  // music-metadata is ESM-only
const meta = async () => (mm ||= await import('music-metadata'));

const IGNORE = /\.(part|ytdl|temp|tmp)$|(^|[\\/])\./i;

class Importer extends EventEmitter {
  constructor(store, artDir) {
    super();
    this.store = store; this.artDir = artDir;
    this.status = null; this.watcher = null; this._queue = Promise.resolve(); this._t = null;
  }
  setStatus(s) { this.status = s; this.emit('status', s); }
  serial(fn) { const p = this._queue.then(fn, fn); this._queue = p.catch(() => {}); return p; }

  async walk(dir, out = [], depth = 0) {
    if (depth > 12) return out;
    let entries; try { entries = await fsp.readdir(dir, { withFileTypes: true }); } catch { return out; }
    for (const e of entries) {
      const full = path.join(dir, e.name);
      if (IGNORE.test(e.name)) continue;
      if (e.isDirectory()) await this.walk(full, out, depth + 1);
      else if (e.isFile() && P.isAudio(e.name)) out.push(full);
    }
    return out;
  }

  async readTrack(file, origin) {
    const id = P.localId(file);
    const guess = P.guessFromFileName(path.basename(file));
    let title = null; let artist = null; let album = null; let durationMs = 0; let art = null;
    try {
      const m = await (await meta()).parseFile(file, { duration: true, skipPostHeaders: true });
      title = m.common.title || null; artist = m.common.artist || m.common.albumartist || null; album = m.common.album || null;
      durationMs = Math.round((m.format.duration || 0) * 1000);
      const pic = m.common.picture?.[0];
      if (pic) {
        art = path.join(this.artDir, `${id}.${pic.format.includes('png') ? 'png' : 'jpg'}`);
        await fsp.writeFile(art, pic.data);
      }
    } catch {}
    let lyricsSynced = null;
    try {
      const lrc = await fsp.readFile(file.replace(/\.[^.\\/]+$/, '.lrc'), 'utf8');
      if (/\[\d{1,2}:\d{2}/.test(lrc)) lyricsSynced = lrc;
    } catch {}
    return {
      id, path: file, origin, title: title || guess.title, artist: artist || guess.artist || 'Unknown artist', album,
      durationMs, art, lyricsSynced, lyricsState: lyricsSynced ? 1 : 0, lyricsAt: lyricsSynced ? 1 : 0, addedAt: Date.now(),
    };
  }

  async addFiles(files, origin, quiet) {
    const known = this.store.knownPaths();
    const ignored = new Set(this.store.data.ignoredPaths || []);   // songs you removed: a rescan leaves them out
    const fresh = [...new Set(files)].filter((f) => !known.has(norm(f)) && !ignored.has(norm(f)) && !IGNORE.test(f));
    const added = [];
    for (let i = 0; i < fresh.length; i++) {
      if (!quiet) this.setStatus(`Importing ${i + 1} / ${fresh.length}`);
      try { added.push(this.store.upsert(await this.readTrack(fresh[i], origin)).id); } catch {}
    }
    this.setStatus(null);
    if (added.length) this.emit('added', added);
    return added;
  }

  /** Files and/or folders from a picker or drag-and-drop. Folders are remembered for rescans. */
  importPaths(paths) {
    return this.serial(async () => {
      this.setStatus('Scanning…');
      const files = [];
      const musicDir = norm(path.resolve(this.store.settings.musicDir));
      for (const p of paths) {
        let st; try { st = await fsp.stat(p); } catch { continue; }
        if (st.isDirectory()) {
          await this.walk(p, files);
          const folders = this.store.settings.watchFolders;
          if (!norm(path.resolve(p)).startsWith(musicDir) && !folders.includes(p)) this.store.setSettings({ watchFolders: [...folders, p] });
        } else if (P.isAudio(p)) files.push(p);
      }
      // importing a file by hand brings it back even if you removed it before
      const picked = new Set(files.map(norm));
      if ((this.store.data.ignoredPaths || []).some((p) => picked.has(p))) this.store.data.ignoredPaths = this.store.data.ignoredPaths.filter((p) => !picked.has(p));
      return this.addFiles(files, 'import');
    });
  }

  /** Adds anything new in the Pulse folder + remembered folders; drops songs whose file is gone. */
  rescan({ quiet = false, prune = true } = {}) {
    return this.serial(async () => {
      if (!quiet) this.setStatus('Rescanning…');
      const s = this.store.settings;
      fs.mkdirSync(s.musicDir, { recursive: true });
      const files = await this.walk(s.musicDir);
      for (const f of s.watchFolders) await this.walk(f, files);
      const added = await this.addFiles(files, 'folder', quiet);
      let removed = 0;
      if (prune) {
        const gone = Object.values(this.store.tracks).filter((t) => t.path && !fs.existsSync(t.path)).map((t) => t.id);
        if (gone.length) this.store.remove(gone);
        removed = gone.length;
      }
      this.setStatus(null);
      return { added: added.length, removed };
    });
  }

  /** Live: drop files into the Pulse folder and they appear. */
  watch() {
    this.watcher?.close();
    const dir = this.store.settings.musicDir;
    fs.mkdirSync(dir, { recursive: true });
    try {
      this.watcher = fs.watch(dir, { recursive: true }, (_, f) => {
        if (f && (IGNORE.test(f) || !(P.isAudio(f) || f.endsWith('.lrc')))) return;
        clearTimeout(this._t);
        this._t = setTimeout(() => this.rescan({ quiet: true, prune: true }), 1500);
      });
    } catch {}
  }
}

module.exports = { Importer };
