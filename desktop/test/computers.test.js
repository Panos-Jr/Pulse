// Computer ↔ computer: one computer syncs with another's hub through syncClient (the phone engine in JS).
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const crypto = require('node:crypto');
const { Store } = require('../src/main/store');
const { SyncServer } = require('../src/main/sync');
const { SyncApi, DesktopLocal, runSync } = require('../src/main/syncClient');

/** A computer: its library (songs named → random bytes) and its hub. */
async function computer(name, songs) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), `pc-${name}-`));
  const music = path.join(dir, 'music'); fs.mkdirSync(music);
  const store = new Store(path.join(dir, 'lib.json'));
  store.setSettings({ musicDir: music });
  for (const [i, s] of songs.entries()) {
    const f = path.join(music, `${s}.mp3`); fs.writeFileSync(f, crypto.randomBytes(20000 + i));
    store.upsert({ id: `Youtube_${name}${i}`, origin: 'download', path: f, title: s, artist: name, durationMs: 1000, addedAt: 1000 });
  }
  const removed = [];
  const hub = new SyncServer({ store, artDir: path.join(dir, 'art'), tmpDir: path.join(dir, 'tmp'), name: `Pulse on ${name}`,
    remove: async (ids) => { removed.push(...ids); store.remove(ids); } });
  fs.mkdirSync(path.join(dir, 'art'));
  const { port } = await hub.start(0);
  return { store, hub, port, local: new DesktopLocal(hub), titles: () => Object.values(store.tracks).map((t) => t.title).sort() };
}

test('two computers end up with the same songs, likes and lyrics; removals wait for a choice; nothing twice', async () => {
  const a = await computer('desk', ['One', 'Two', 'Three']);
  const b = await computer('laptop', ['Four']);
  try {
    a.store.patch('Youtube_desk0', { liked: true, likedAt: 50, lyricsSynced: '[00:01.00]hello', lyricsAt: 60 });
    // the laptop pairs with the desktop with its code, like a phone
    const { code } = a.hub.startPairing();
    const { token, name } = await new SyncApi({ host: '127.0.0.1', port: a.port }).pair(code, 'Pulse on laptop');
    assert.equal(name, 'Pulse on desk');
    const api = new SyncApi({ host: '127.0.0.1', port: a.port, token });
    assert.equal(await api.verify(token), 'Pulse on desk');
    let r = await runSync(api, b.local, { confirmRemovals: true });
    assert.equal(r.received, 3); assert.equal(r.sent, 1);
    assert.deepEqual(a.titles(), ['Four', 'One', 'Three', 'Two']);
    assert.deepEqual(b.titles(), ['Four', 'One', 'Three', 'Two']);
    const one = Object.values(b.store.tracks).find((t) => t.title === 'One');
    assert.equal(one.liked, true); assert.equal(one.lyricsSynced, '[00:01.00]hello');   // lite: lyrics came with the merge
    // nothing changed: nothing moves
    r = await runSync(api, b.local, { confirmRemovals: true });
    assert.equal(r.received + r.sent, 0);
    // removed on the desktop: the laptop holds it until you choose, and doesn't send it back
    const twoKey = 'Youtube_desk1';
    a.store.data.removedSongs = [{ key: twoKey, at: Date.now() + 1000 }]; a.store.remove([twoKey]);
    r = await runSync(api, b.local, { confirmRemovals: true });
    assert.deepEqual(r.held.map((t) => t.title), ['Two']);
    assert.ok(b.titles().includes('Two')); assert.ok(!a.titles().includes('Two'));
    // removed on the laptop (made there): goes through
    const four = Object.values(b.store.tracks).find((t) => t.title === 'Four');
    b.store.data.removedSongs = [{ key: four.syncKey || four.id, at: Date.now() + 2000 }]; b.store.remove([four.id]);
    r = await runSync(api, b.local, { confirmRemovals: true });
    assert.ok(!a.titles().includes('Four'));
    // every file once in each music folder
    for (const pc of [a, b]) {
      const files = fs.readdirSync(pc.store.settings.musicDir);
      assert.equal(new Set(files.map((f) => f.replace(/ \(\d+\)/, ''))).size, files.length, files.join(', '));
    }
  } finally { await a.hub.stop(); await b.hub.stop(); }
});
