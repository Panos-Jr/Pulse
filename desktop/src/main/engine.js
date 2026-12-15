'use strict';
// yt-dlp management: install, keep updated, run. Electron's own Node solves YouTube's JS challenge.
const { app, net } = require('electron');
const { spawn } = require('node:child_process');
const fs = require('node:fs');
const path = require('node:path');
const { EventEmitter } = require('node:events');

const ASSET = process.platform === 'win32' ? 'yt-dlp.exe' : process.platform === 'darwin' ? 'yt-dlp_macos' : 'yt-dlp_linux';
const UPDATE_EVERY = 12 * 3600 * 1000;

class Engine extends EventEmitter {
  constructor(store) {
    super();
    this.store = store;
    this.status = null;
    this.version = null;
    this.bin = path.join(app.getPath('userData'), 'bin', process.platform === 'win32' ? 'yt-dlp.exe' : 'yt-dlp');
    this._ready = null;
    this._lock = Promise.resolve();
  }

  setStatus(s) { this.status = s; this.emit('status', s); }

  ready() { return (this._ready ||= this._install().then(() => this.update())); }

  async _install() {
    if (fs.existsSync(this.bin)) return;
    fs.mkdirSync(path.dirname(this.bin), { recursive: true });
    const bundled = path.join(process.resourcesPath || '', 'bin', ASSET);
    if (app.isPackaged && fs.existsSync(bundled)) {
      fs.copyFileSync(bundled, this.bin);   // copied out so it can update itself
    } else {
      this.setStatus('Downloading download engine…');
      const res = await net.fetch(`https://github.com/yt-dlp/yt-dlp/releases/latest/download/${ASSET}`);
      if (!res.ok) { this.setStatus(null); throw new Error(`Couldn't download yt-dlp (HTTP ${res.status})`); }
      fs.writeFileSync(`${this.bin}.part`, Buffer.from(await res.arrayBuffer()));
      fs.renameSync(`${this.bin}.part`, this.bin);
    }
    fs.chmodSync(this.bin, 0o755);
    this.store.setSettings({ lastEngineUpdate: 0 });
    this.setStatus(null);
  }

  /** Updates at most every 12h unless forced. channel: 'stable' | 'nightly'. */
  update({ force = false, channel = 'stable' } = {}) {
    const run = async () => {
      if (!force && Date.now() - (this.store.settings.lastEngineUpdate || 0) < UPDATE_EVERY) return this.getVersion();
      this.setStatus('Updating download engine…');
      try {
        const args = channel === 'nightly' ? ['--update-to', 'nightly'] : ['-U'];
        const r = await this.exec(args, { noRuntime: true });
        this.store.setSettings({ lastEngineUpdate: Date.now() });
        this.version = null;
        return { ok: r.code === 0, output: (r.out + r.err).trim().split('\n').pop(), version: await this.getVersion() };
      } catch (e) {
        return { ok: false, output: e.message };
      } finally { this.setStatus(null); }
    };
    const p = this._lock.then(run, run);
    this._lock = p.catch(() => {});
    return p;
  }

  async getVersion() {
    if (this.version) return this.version;
    try { this.version = (await this.exec(['--version'], { noRuntime: true })).out.trim(); } catch {}
    return this.version;
  }

  /** Spawns yt-dlp. onLine gets every stdout line as it arrives. Returns {code,out,err,child}. */
  spawn(args, { onLine, noRuntime = false } = {}) {
    const fullArgs = noRuntime ? args : ['--js-runtimes', `node:${process.execPath}`, ...args];
    const child = spawn(this.bin, fullArgs, {
      env: { ...process.env, ELECTRON_RUN_AS_NODE: '1', PYTHONUTF8: '1', PYTHONIOENCODING: 'utf-8' },
      windowsHide: true,
    });
    let out = ''; let err = ''; let buf = '';
    child.stdout.setEncoding('utf8');
    child.stderr.setEncoding('utf8');
    child.stdout.on('data', (d) => {
      out += d; buf += d;
      let i;
      while ((i = buf.search(/\r?\n|\r/)) >= 0) {
        const line = buf.slice(0, i); buf = buf.slice(i + (buf[i] === '\r' && buf[i + 1] === '\n' ? 2 : 1));
        if (line && onLine) onLine(line);
      }
    });
    child.stderr.on('data', (d) => { err += d; });
    const done = new Promise((resolve, reject) => {
      child.on('error', reject);
      child.on('close', (code) => { if (buf && onLine) onLine(buf); resolve({ code, out, err }); });
    });
    return { child, done };
  }

  exec(args, opts) { return this.spawn(args, opts).done; }
}

module.exports = { Engine };
