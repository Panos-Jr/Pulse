// Updates: version order, how each kind of install updates, latest.json checks, verified downloads,
// and a full AppImage self-update with a fake release served locally.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const http = require('node:http');
const crypto = require('node:crypto');
const { Updater, compareVersions, installKind } = require('../src/main/updater');

test('version order', () => {
  assert.equal(compareVersions('1.3.0', '1.2.0'), 1);
  assert.equal(compareVersions('1.10.0', '1.9.9'), 1);
  assert.equal(compareVersions('v1.2.0', '1.2.0'), 0);
  assert.equal(compareVersions('1.2', '1.2.0'), 0);
  assert.equal(compareVersions('1.3.0-beta.1', '1.3.0'), -1);
  assert.equal(compareVersions('1.2.9', '1.3.0'), -1);
});

test('which file updates which install', () => {
  const yes = () => true, no = () => false;
  assert.deepEqual(installKind({ platform: 'win32', execPath: 'C:\\Users\\a\\AppData\\Local\\Programs\\Pulse\\Pulse.exe', exists: (p) => p.endsWith('Uninstall Pulse.exe') }), { kind: 'auto', asset: 'windows-setup' });
  assert.deepEqual(installKind({ platform: 'win32', execPath: 'D:\\Apps\\Pulse\\Pulse.exe', exists: no }), { kind: 'manual', asset: 'windows-zip' });
  assert.equal(installKind({ platform: 'darwin', execPath: '/Applications/Pulse.app/Contents/MacOS/Pulse', writable: yes }).kind, 'auto');
  assert.equal(installKind({ platform: 'darwin', execPath: '/Volumes/Pulse/Pulse.app/Contents/MacOS/Pulse', writable: yes }).kind, 'manual');
  assert.deepEqual(installKind({ platform: 'linux', env: { APPIMAGE: '/home/a/Apps/Pulse.AppImage' }, writable: yes }), { kind: 'auto', asset: 'linux-appimage', appImage: '/home/a/Apps/Pulse.AppImage' });
  assert.deepEqual(installKind({ platform: 'linux', env: {}, writable: yes }), { kind: 'manual', asset: 'linux-deb' });
});

async function releaseServer(files) {
  const srv = http.createServer((req, res) => {
    let f = files[new URL(req.url, 'http://x').pathname];
    if (typeof f === 'function') f = Buffer.from(JSON.stringify(f()));
    if (!f) { res.writeHead(404); return res.end(); }
    res.writeHead(200, { 'Content-Length': f.length }); res.end(f);
  });
  await new Promise((r) => srv.listen(0, '127.0.0.1', r));
  return { srv, base: `http://127.0.0.1:${srv.address().port}` };
}
const sha = (b) => crypto.createHash('sha256').update(b).digest('hex');

test('check: newer, same, and no file for this install', async () => {
  let info = null;
  const { srv, base } = await releaseServer({ '/latest.json': () => info });
  const latest = (v, assets) => { info = { version: v, notes: '- Cover art\n- Updates', assets }; };
  try {
    latest('1.3.0', { 'linux-appimage': { url: `${base}/a`, size: 1 } });
    let u = new Updater({ version: '1.2.0', url: `${base}/latest.json`, kind: { kind: 'auto', asset: 'linux-appimage' } });
    let s = await u.check();
    assert.equal(s.status, 'available'); assert.equal(s.version, '1.3.0'); assert.equal(s.kind, 'auto'); assert.match(s.notes, /Cover art/);
    u = new Updater({ version: '1.3.0', url: `${base}/latest.json`, kind: { kind: 'auto', asset: 'linux-appimage' } });
    assert.equal((await u.check()).status, 'current');
    u = new Updater({ version: '1.2.0', url: `${base}/latest.json`, kind: { kind: 'auto', asset: 'mac-zip' } });
    assert.equal((await u.check()).kind, 'manual', 'no mac file in this release: send to the download page');
    u = new Updater({ version: '1.2.0', url: `${base}/missing.json`, kind: { kind: 'auto', asset: 'linux-appimage' } });
    assert.equal((await u.check()).status, 'error');
  } finally { srv.close(); }
});

test('downloads are checked against the release checksum', async () => {
  const good = Buffer.from('the real update'); const evil = Buffer.from('something else!');
  const { srv, base } = await releaseServer({ '/good': good, '/evil': evil });
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-'));
  try {
    const u = new Updater({ version: '1.0.0', url: `${base}/x`, kind: { kind: 'auto', asset: 'linux-appimage' } });
    await u.download({ url: `${base}/good`, size: good.length, sha256: sha(good) }, path.join(dir, 'a'));
    assert.deepEqual(fs.readFileSync(path.join(dir, 'a')), good);
    await assert.rejects(u.download({ url: `${base}/evil`, size: evil.length, sha256: sha(good) }, path.join(dir, 'b')), /checksum/);
    await assert.rejects(u.download({ url: `${base}/good`, size: 999, sha256: sha(good) }, path.join(dir, 'c')), /incomplete/);
  } finally { srv.close(); }
});

test('AppImage updates itself: replaces the file, starts the new one, quits', { skip: process.platform === 'win32' }, async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'upd-'));
  const appImage = path.join(dir, 'Pulse.AppImage');
  const marker = path.join(dir, 'started');
  fs.writeFileSync(appImage, '#!/bin/sh\necho old\n', { mode: 0o755 });
  const next = Buffer.from(`#!/bin/sh\necho started > "${marker}"\n`);
  const assets = { 'linux-appimage': { url: '', size: next.length, sha256: sha(next) } };
  const { srv, base } = await releaseServer({ '/Pulse-1.3.0-x86_64.AppImage': next, '/latest.json': () => ({ version: '1.3.0', assets }) });
  assets['linux-appimage'].url = `${base}/Pulse-1.3.0-x86_64.AppImage`;
  let quit = 0;
  try {
    const u = new Updater({ version: '1.2.0', url: `${base}/latest.json`, quit: () => quit++, kind: { kind: 'auto', asset: 'linux-appimage', appImage } });
    const states = []; u.on('state', (s) => states.push(s.status));
    await u.install();
    assert.equal(quit, 1);
    assert.deepEqual(fs.readFileSync(appImage), next);
    assert.ok(fs.statSync(appImage).mode & 0o100, 'still executable');
    for (let i = 0; i < 50 && !fs.existsSync(marker); i++) await new Promise((r) => setTimeout(r, 100));
    assert.ok(fs.existsSync(marker), 'the new version was started');
    assert.ok(states.includes('downloading') && states.includes('installing'));
  } finally { srv.close(); }
});
