// The sync hub over real HTTP: pairing, auth, manifest, uploads, merge, and remote downloads/search.
const crypto = require('node:crypto');
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { Store } = require('../src/main/store');
const { SyncServer } = require('../src/main/sync');

async function hub() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'hub-'));
  const music = path.join(dir, 'music'); fs.mkdirSync(music);
  fs.writeFileSync(path.join(music, 'a.mp3'), Buffer.alloc(4000, 7));
  const store = new Store(path.join(dir, 'lib.json'));
  store.setSettings({ musicDir: music });
  store.upsert({ id: 'Youtube_a', origin: 'download', path: path.join(music, 'a.mp3'), title: 'A', artist: 'X', durationMs: 1000, liked: true, likedAt: 10 });
  const added = [];
  const remote = {
    add: (t, o) => (/^https?:/.test(t) ? (added.push([t, o]), { ok: true, id: 'dl_1' }) : { ok: false, error: "That doesn't look like a link" }),
    jobs: () => [{ id: 'dl_1', url: 'https://x', label: 'Song', state: 'running', status: 'Downloading', progress: 42, error: null, newIds: ['secret'] }],
    search: async (q, s) => [{ id: '1', key: 'Youtube_1', title: q, artist: s, durationSec: 100, url: 'https://y', thumbnail: null, source: s }],
  };
  const sync = new SyncServer({ store, artDir: path.join(dir, 'art'), tmpDir: path.join(dir, 'tmp'), remote });
  fs.mkdirSync(path.join(dir, 'art'));
  // port 0 = a free port picked by the OS (a fixed range can collide with something already on 127.0.0.1)
  const { port } = await sync.start(0);
  const base = `http://127.0.0.1:${port}/api`;
  return { sync, store, base, added, dir };
}
const j = (r) => r.json();

test('pairing, auth and remote downloads', async () => {
  const { sync, base, added } = await hub();
  try {
    const hello = await fetch(`${base}/hello`).then(j);
    assert.deepEqual(hello.features, ['gzip', 'lite', 'download', 'search']);
    assert.equal((await fetch(`${base}/manifest`)).status, 401);
    assert.equal((await fetch(`${base}/pair`, { method: 'POST', body: JSON.stringify({ code: '1', device: 'x' }) })).status, 403);   // not open
    const { code } = sync.startPairing();
    assert.equal((await fetch(`${base}/pair`, { method: 'POST', body: JSON.stringify({ code: 'nope', device: 'x' }) })).status, 403);
    const { token } = await fetch(`${base}/pair`, { method: 'POST', body: JSON.stringify({ code, device: 'iPhone' }) }).then(j);
    const auth = { Authorization: `Bearer ${token}` };

    const m = await fetch(`${base}/manifest`, { headers: auth }).then(j);
    assert.deepEqual(m.tracks.map((t) => [t.key, t.liked]), [['Youtube_a', true]]);

    const bad = await fetch(`${base}/download`, { method: 'POST', headers: auth, body: JSON.stringify({ url: 'hello' }) });
    assert.equal(bad.status, 400);
    const ok = await fetch(`${base}/download`, { method: 'POST', headers: auth, body: JSON.stringify({ url: 'https://youtu.be/x', label: 'Song' }) }).then(j);
    assert.equal(ok.id, 'dl_1');
    assert.deepEqual(added[0], ['https://youtu.be/x', { label: 'Song', from: 'iPhone' }]);

    const jobs = await fetch(`${base}/jobs`, { headers: auth }).then(j);
    assert.equal(jobs.jobs[0].progress, 42); assert.equal(jobs.jobs[0].newIds, undefined);   // internal fields stay private

    const s = await fetch(`${base}/search`, { method: 'POST', headers: auth, body: JSON.stringify({ q: 'odesza', source: 'soundcloud' }) }).then(j);
    assert.equal(s.results[0].title, 'odesza'); assert.equal(s.results[0].source, 'soundcloud');
    assert.equal((await fetch(`${base}/search`, { method: 'POST', body: '{}' })).status, 401);
  } finally { await sync.stop(); }
});

test('upload + merge round trip', async () => {
  const { sync, store, base } = await hub();
  try {
    const { code } = sync.startPairing();
    const { token } = await fetch(`${base}/pair`, { method: 'POST', body: JSON.stringify({ code, device: 'p' }) }).then(j);
    const auth = { Authorization: `Bearer ${token}` };
    const meta = Buffer.from(JSON.stringify({ title: 'Up', artist: 'Phone', ext: 'mp3', durationMs: 5 })).toString('base64');
    const up = await fetch(`${base}/file/C_abc123`, { method: 'PUT', headers: { ...auth, 'X-Pulse-Meta': meta }, body: Buffer.alloc(3000, 1) }).then(j);
    assert.ok(up.ok);
    assert.ok(fs.existsSync(store.track('Sync_C_abc123').path));
    const merged = await fetch(`${base}/merge`, { method: 'POST', headers: auth, body: JSON.stringify({
      tracks: [{ key: 'Youtube_a', liked: false, likedAt: 99 }],
      playlists: [{ id: 'p1', name: 'Mix', keys: ['Youtube_a', 'C_abc123'], createdAt: 1, updatedAt: 5, deletedAt: null }],
    }) }).then(j);
    assert.equal(merged.tracks[0].liked, false);
    assert.equal(store.track('Youtube_a').liked, false);
    assert.deepEqual(store.playlist('p1').trackIds, ['Youtube_a', 'Sync_C_abc123']);
  } finally { await sync.stop(); }
});

test('verify proves the hub knows the token without the phone sending it', async () => {
  const crypto = require('node:crypto');
  const { deviceIdFor, verifyProof, addressKind } = require('../src/main/sync');
  const sha = (s) => crypto.createHash('sha256').update(s).digest('hex');
  const { sync, base } = await hub();
  try {
    const { code } = sync.startPairing();
    const { token } = await fetch(`${base}/pair`, { method: 'POST', body: JSON.stringify({ code, device: 'iPhone' }) }).then(j);
    const id = deviceIdFor(sha(token));
    const nonce = crypto.randomBytes(16).toString('hex');
    const r = await fetch(`${base}/verify`, { method: 'POST', body: JSON.stringify({ id, nonce }) }).then(j);
    assert.equal(r.proof, verifyProof(sha(token), nonce));
    assert.notEqual(r.proof, verifyProof(sha('other'), nonce));
    assert.equal((await fetch(`${base}/verify`, { method: 'POST', body: JSON.stringify({ id: 'f'.repeat(32), nonce }) })).status, 404);
    assert.equal((await fetch(`${base}/verify`, { method: 'POST', body: JSON.stringify({ id, nonce: 'short' }) })).status, 400);
    const m = await fetch(`${base}/manifest`, { headers: { Authorization: `Bearer ${token}` } }).then(j);
    assert.ok(Array.isArray(m.addresses));
    assert.equal(addressKind('100.101.2.3'), 'tailscale');
    assert.equal(addressKind('192.168.1.4'), 'lan');
    assert.equal(addressKind('8.8.8.8'), 'other');
    // a known vector so the Swift and Kotlin ports can check against it
    assert.equal(deviceIdFor(sha('abc')), sha(sha('abc')).slice(0, 32));
    console.log('vector', JSON.stringify({ token: 'abc', id: deviceIdFor(sha('abc')), nonce: '0123456789abcdef', proof: verifyProof(sha('abc'), '0123456789abcdef') }));
  } finally { await sync.stop(); }
});

test('cover art changes travel with artAt: newer replaces, older is ignored', async () => {
  const { sync, store, base } = await hub();
  try {
    const { code } = sync.startPairing();
    const { token } = await fetch(`${base}/pair`, { method: 'POST', body: JSON.stringify({ code, device: 'p' }) }).then(j);
    const auth = { Authorization: `Bearer ${token}` };
    const png = (n) => Buffer.concat([Buffer.from([0x89, 0x50, 0x4e, 0x47]), Buffer.alloc(30, n)]);
    let r = await fetch(`${base}/art/Youtube_a`, { method: 'PUT', headers: { ...auth, 'Content-Type': 'image/png', 'X-Pulse-Art-At': '5000' }, body: png(1) }).then(j);
    assert.ok(r.ok && !r.kept);
    assert.equal(store.track('Youtube_a').artAt, 5000);
    let m = await fetch(`${base}/manifest`, { headers: auth }).then(j);
    assert.equal(m.tracks[0].artAt, 5000); assert.equal(m.tracks[0].hasArt, true);
    r = await fetch(`${base}/art/Youtube_a`, { method: 'PUT', headers: { ...auth, 'X-Pulse-Art-At': '4000' }, body: png(2) }).then(j);
    assert.ok(r.kept, 'an older cover does not replace a newer one');
    const got = Buffer.from(await (await fetch(`${base}/art/Youtube_a`, { headers: auth })).arrayBuffer());
    assert.deepEqual(got, png(1));
    assert.equal((await fetch(`${base}/art/Youtube_a`, { method: 'PUT', headers: { ...auth, 'X-Pulse-Art-At': '9000' }, body: Buffer.from('<html>') })).status, 400);
  } finally { await sync.stop(); }
});

async function paired(h) {
  const { code } = h.sync.startPairing();
  const { token } = await fetch(`${h.base}/pair`, { method: 'POST', body: JSON.stringify({ code, device: 'p' }) }).then(j);
  return { Authorization: `Bearer ${token}` };
}

test('a song removed on the phone is removed here and stays out of the manifest', async () => {
  const h = await hub();
  try {
    const auth = await paired(h);
    const removedAt = Date.now() + 1000;   // after the song was added here
    const merged = await fetch(`${h.base}/merge`, { method: 'POST', headers: auth, body: JSON.stringify({ tracks: [], playlists: [], removed: [{ key: 'Youtube_a', at: removedAt }] }) }).then(j);
    assert.equal(h.store.track('Youtube_a'), undefined);
    assert.deepEqual(merged.removed, [{ key: 'Youtube_a', at: removedAt }]);
    const m = await fetch(`${h.base}/manifest`, { headers: auth }).then(j);
    assert.deepEqual(m.tracks, []);
    assert.deepEqual(m.removed, [{ key: 'Youtube_a', at: removedAt }]);
  } finally { await h.sync.stop(); }
});

test('a removal older than our copy does not delete it (the song was added again since)', async () => {
  const h = await hub();
  try {
    const auth = await paired(h);
    const merged = await fetch(`${h.base}/merge`, { method: 'POST', headers: auth, body: JSON.stringify({ tracks: [], playlists: [], removed: [{ key: 'Youtube_a', at: 5 }] }) }).then(j);
    assert.ok(h.store.track('Youtube_a'));
    assert.deepEqual(merged.removed, []);
  } finally { await h.sync.stop(); }
});

test('the same file under another key is recognised, and a retried upload is saved once', async () => {
  const h = await hub();
  try {
    const auth = await paired(h);
    const m = await fetch(`${h.base}/manifest`, { headers: auth }).then(j);
    const hash = m.tracks[0].hash;
    assert.match(hash, /^C_[0-9a-f]{24}$/);
    const meta = (o) => Buffer.from(JSON.stringify({ title: 'A', artist: 'X', ext: 'mp3', ...o })).toString('base64');
    // the phone lost the download id (reinstall) and knows this file only by its content
    const same = await fetch(`${h.base}/file/${hash}`, { method: 'PUT', headers: { ...auth, 'X-Pulse-Meta': meta({ hash }) }, body: Buffer.alloc(4000, 7) }).then(j);
    assert.equal(same.already, true);
    // two uploads of a new song at once (a timed-out request retried): one copy
    const body = Buffer.alloc(300000, 3);
    await Promise.all([1, 2].map(() => fetch(`${h.base}/file/C_new`, { method: 'PUT', headers: { ...auth, 'X-Pulse-Meta': meta({ title: 'New' }) }, body })));
    const files = fs.readdirSync(h.store.settings.musicDir).filter((f) => f.includes('New'));
    assert.equal(files.length, 1, files.join(', '));
    assert.equal(Object.keys(h.store.tracks).length, 2);
  } finally { await h.sync.stop(); }
});

test('gzip both ways, and lite metadata: lyrics only travel when the other side lacks them', async () => {
  const zlib = require('node:zlib');
  const h = await hub();
  try {
    const auth = await paired(h);
    h.store.patch('Youtube_a', { lyricsSynced: '[00:01.00]' + 'la '.repeat(1000), lyricsAt: 50 });
    // the full manifest is compressed when asked for
    const raw = await new Promise((ok) => require('node:http').get(`${h.base}/manifest`, { headers: { ...auth, 'Accept-Encoding': 'gzip' } }, (r) => {
      const c = []; r.on('data', (d) => c.push(d)); r.on('end', () => ok({ enc: r.headers['content-encoding'], body: Buffer.concat(c) }));
    }));
    assert.equal(raw.enc, 'gzip');
    const full = JSON.parse(zlib.gunzipSync(raw.body));
    assert.match(full.tracks[0].lyricsSynced, /^\[00:01/);
    assert.ok(full.features.includes('lite'));
    // lite: no lyrics text, just whether there are some and how new they are
    const lite = await fetch(`${h.base}/manifest?lite=1`, { headers: auth }).then(j);
    assert.equal(lite.tracks[0].lyricsSynced, null);
    assert.equal(lite.tracks[0].hasLyrics, true);
    assert.equal(lite.tracks[0].lyricsAt, 50);
    const merge = (tracks) => fetch(`${h.base}/merge`, {   // fetch unzips the answer itself
      method: 'POST', headers: { ...auth, 'Content-Encoding': 'gzip' },
      body: zlib.gzipSync(JSON.stringify({ tracks, playlists: [] })),
    }).then(j);
    // a phone that already has these lyrics (and sent none): no text back, and the hub's lyrics are kept
    let r = await merge([{ key: 'Youtube_a', liked: true, likedAt: 99, lyricsAt: 0, lyricsKnownAt: 50 }]);
    assert.equal(r.tracks[0].lyricsSame, true); assert.equal(r.tracks[0].lyricsSynced, null); assert.equal(r.tracks[0].liked, true);
    assert.match(h.store.track('Youtube_a').lyricsSynced, /^\[00:01/);
    // a phone without them gets the text
    r = await merge([{ key: 'Youtube_a', lyricsAt: 0, lyricsKnownAt: 0 }]);
    assert.match(r.tracks[0].lyricsSynced, /^\[00:01/);
    // a phone with newer lyrics sends them and they win
    r = await merge([{ key: 'Youtube_a', lyricsSynced: '[00:02.00]new', lyricsAt: 80, lyricsKnownAt: 80 }]);
    assert.equal(r.tracks[0].lyricsSame, true);
    assert.equal(h.store.track('Youtube_a').lyricsSynced, '[00:02.00]new');
  } finally { await h.sync.stop(); }
});

test('songs uploaded at the same time are all listed right away', async () => {
  const h = await hub();
  try {
    const auth = await paired(h);
    await fetch(`${h.base}/manifest`, { headers: auth }).then(j);   // the index is built and cached
    const meta = (i) => Buffer.from(JSON.stringify({ title: `Par ${i}`, artist: 'X', ext: 'mp3' })).toString('base64');
    await Promise.all(Array.from({ length: 8 }, (_, i) => fetch(`${h.base}/file/C_par${i}`, {
      method: 'PUT', headers: { ...auth, 'X-Pulse-Meta': meta(i) }, body: crypto.randomBytes(50000 + i * 1000),
    }).then(j)));
    const m = await fetch(`${h.base}/manifest`, { headers: auth }).then(j);
    assert.equal(m.tracks.filter((t) => t.title.startsWith('Par ')).length, 8);
  } finally { await h.sync.stop(); }
});
