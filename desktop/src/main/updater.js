'use strict';
// Updates: every release publishes latest.json (version, notes, each file's URL, size and SHA-256) at a fixed link.
// Pulse checks it, downloads the right file for this install, verifies the hash, then installs and restarts:
//   Windows installer → runs the new setup silently (it relaunches Pulse)
//   macOS             → swaps the app bundle with the new one and reopens it
//   Linux AppImage    → replaces the AppImage file and restarts it
// Installs it can't update in place (portable zip, .deb, read-only locations) get a download link instead.
const fs = require('node:fs');
const fsp = require('node:fs/promises');
const os = require('node:os');
const path = require('node:path');
const crypto = require('node:crypto');
const { spawn } = require('node:child_process');
const { EventEmitter } = require('node:events');

const LATEST_URL = 'https://github.com/Panos-Jr/Pulse/releases/latest/download/latest.json';
const RELEASES_URL = 'https://github.com/Panos-Jr/Pulse/releases/latest';

/** 1 if a > b, -1 if a < b, 0 if equal ("1.10.0" > "1.9.2"; a pre-release is older than its release). */
function compareVersions(a, b) {
  const parse = (v) => { const [main, pre] = String(v).replace(/^v/, '').split('-'); return [main.split('.').map((n) => parseInt(n, 10) || 0), pre || null]; };
  const [x, xp] = parse(a), [y, yp] = parse(b);
  for (let i = 0; i < 3; i++) if ((x[i] || 0) !== (y[i] || 0)) return (x[i] || 0) > (y[i] || 0) ? 1 : -1;
  if (xp === yp) return 0;
  if (!xp) return 1; if (!yp) return -1;
  return xp > yp ? 1 : -1;
}

/**
 * How this copy of Pulse can be updated: { kind: 'auto' | 'manual', asset } where asset is a key in latest.json.
 * env/paths are injectable for tests.
 */
function installKind({ platform = process.platform, execPath = process.execPath, env = process.env, exists = fs.existsSync, writable = canWrite } = {}) {
  if (platform === 'win32') {
    // the NSIS installer puts "Uninstall Pulse.exe" beside Pulse.exe; the portable zip doesn't
    const dir = path.win32.dirname(execPath);
    return exists(path.win32.join(dir, 'Uninstall Pulse.exe')) ? { kind: 'auto', asset: 'windows-setup' } : { kind: 'manual', asset: 'windows-zip' };
  }
  if (platform === 'darwin') {
    const bundle = path.posix.resolve(execPath, '../../..');
    return bundle.endsWith('.app') && writable(path.posix.dirname(bundle)) && !bundle.startsWith('/Volumes/')
      ? { kind: 'auto', asset: 'mac-zip', bundle } : { kind: 'manual', asset: 'mac-dmg' };
  }
  if (env.APPIMAGE && writable(path.posix.dirname(env.APPIMAGE))) return { kind: 'auto', asset: 'linux-appimage', appImage: env.APPIMAGE };
  return { kind: 'manual', asset: env.APPIMAGE ? 'linux-appimage' : 'linux-deb' };
}
function canWrite(dir) { try { fs.accessSync(dir, fs.constants.W_OK); return true; } catch { return false; } }

class Updater extends EventEmitter {
  constructor({ version, url = process.env.PULSE_UPDATE_URL || LATEST_URL, quit = () => {}, kind = installKind() } = {}) {
    super();
    Object.assign(this, { version, url, quit, kind });
    this.state = { status: 'idle', current: version, kind: kind.kind };
    this.timer = null;
  }
  set(patch) { this.state = { ...this.state, ...patch }; this.emit('state', this.state); }

  /** Fetches latest.json; returns the state (status 'available' when a newer version exists). */
  async check({ quiet = false } = {}) {
    if (['downloading', 'installing'].includes(this.state.status)) return this.state;
    if (!quiet) this.set({ status: 'checking', error: null });
    try {
      const res = await fetch(`${this.url}${this.url.includes('?') ? '&' : '?'}t=${Date.now()}`, { signal: AbortSignal.timeout(20000), headers: { 'Cache-Control': 'no-cache' } });
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      const info = await res.json();
      if (!info?.version) throw new Error('Bad update info');
      this.latest = info;
      const newer = compareVersions(info.version, this.version) > 0;
      const asset = info.assets?.[this.kind.asset];
      this.set({
        status: newer ? 'available' : 'current', version: info.version, notes: info.notes || '', date: info.date || null,
        kind: newer && asset && this.kind.kind === 'auto' ? 'auto' : 'manual', downloadUrl: asset?.url || info.page || RELEASES_URL, checkedAt: Date.now(), error: null,
      });
    } catch (e) {
      this.set({ status: quiet && this.state.status === 'available' ? 'available' : 'error', error: `Couldn't check for updates (${e.message})`, checkedAt: Date.now() });
    }
    return this.state;
  }

  /** Checks now and then every `hours`. */
  schedule(hours = 6) {
    clearInterval(this.timer);
    setTimeout(() => this.check({ quiet: true }), 8000);
    this.timer = setInterval(() => this.check({ quiet: true }), hours * 3600 * 1000);
    this.timer.unref?.();
  }

  /** Downloads a release file to `dest`, reporting progress, and checks its size and SHA-256. */
  async download(asset, dest) {
    const res = await fetch(asset.url, { signal: AbortSignal.timeout(30 * 60 * 1000) });
    if (!res.ok || !res.body) throw new Error(`Download failed (HTTP ${res.status})`);
    const total = asset.size || Number(res.headers.get('content-length')) || 0;
    const hash = crypto.createHash('sha256');
    const out = fs.createWriteStream(dest);
    let got = 0, last = 0;
    try {
      for await (const chunk of res.body) {
        hash.update(chunk); got += chunk.length;
        if (!out.write(chunk)) await new Promise((r) => out.once('drain', r));
        if (Date.now() - last > 250) { last = Date.now(); this.set({ progress: total ? got / total : 0 }); }
      }
    } finally { await new Promise((r) => out.end(r)); }
    if (asset.size && got !== asset.size) throw new Error('Download was incomplete');
    if (asset.sha256 && hash.digest('hex') !== asset.sha256.toLowerCase()) throw new Error("The download didn't match the release (checksum). Try again.");
    return dest;
  }

  /** Downloads, verifies and installs the update, then quits Pulse (the new version starts on its own). */
  async install() {
    if (this.state.status !== 'available' || !this.latest) await this.check();
    if (this.state.status !== 'available') return this.state;
    const asset = this.latest.assets?.[this.kind.asset];
    if (this.kind.kind !== 'auto' || !asset) { this.emit('open', this.state.downloadUrl); return this.state; }
    const dir = await fsp.mkdtemp(path.join(os.tmpdir(), 'pulse-update-'));
    const file = path.join(dir, path.basename(new URL(asset.url).pathname));
    try {
      this.set({ status: 'downloading', progress: 0, error: null });
      await this.download(asset, file);
      this.set({ status: 'installing', progress: 1 });
      await this.apply(file, dir);
    } catch (e) {
      this.set({ status: 'available', error: e.message, progress: 0 });
    }
    return this.state;
  }

  async apply(file, dir) {
    const k = this.kind;
    if (k.asset === 'windows-setup') {
      // electron-builder's installer: /S = silent, keeps the install folder; --force-run starts Pulse when done
      spawn(file, ['/S', '--force-run', '--updated'], { detached: true, stdio: 'ignore' }).unref();
      return this.quit();
    }
    if (k.asset === 'linux-appimage') {
      const next = `${k.appImage}.update`;
      await fsp.copyFile(file, next); await fsp.chmod(next, 0o755);
      await fsp.rename(next, k.appImage);   // fine while running: the old file stays open until we exit
      spawn(k.appImage, [], { detached: true, stdio: 'ignore', env: { ...process.env, APPIMAGE: undefined, APPDIR: undefined } }).unref();
      return this.quit();
    }
    if (k.asset === 'mac-zip') {
      const unpacked = path.join(dir, 'new');
      await run('/usr/bin/ditto', ['-x', '-k', file, unpacked]);
      const app = fs.readdirSync(unpacked).find((n) => n.endsWith('.app'));
      if (!app) throw new Error('The update file has no app inside');
      // swap after Pulse exits, then reopen it
      const script = path.join(dir, 'swap.sh');
      fs.writeFileSync(script, [
        '#!/bin/sh',
        `while kill -0 ${process.pid} 2>/dev/null; do sleep 0.3; done`,
        `rm -rf "${k.bundle}.old" && mv "${k.bundle}" "${k.bundle}.old" && mv "${path.join(unpacked, app)}" "${k.bundle}" && rm -rf "${k.bundle}.old"`,
        `xattr -dr com.apple.quarantine "${k.bundle}" 2>/dev/null`,
        `open "${k.bundle}"`,
      ].join('\n'), { mode: 0o755 });
      spawn('/bin/sh', [script], { detached: true, stdio: 'ignore' }).unref();
      return this.quit();
    }
    throw new Error('This copy of Pulse can’t update itself');
  }
}

function run(cmd, args) {
  return new Promise((resolve, reject) => {
    const p = spawn(cmd, args, { stdio: 'ignore' });
    p.on('error', reject); p.on('exit', (c) => (c === 0 ? resolve() : reject(new Error(`${path.basename(cmd)} failed (${c})`))));
  });
}

module.exports = { Updater, compareVersions, installKind, LATEST_URL, RELEASES_URL };
