// Runs the real desktop sync hub with a small seeded library (for the phone app's integration test).
// Prints one JSON line {port, code, dir} and keeps running until killed.
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const { Store } = require('../src/main/store');
const { SyncServer } = require('../src/main/sync');

const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'pulse-sync-'));
const music = path.join(dir, 'music'); const art = path.join(dir, 'art');
fs.mkdirSync(music, { recursive: true }); fs.mkdirSync(art, { recursive: true });
const store = new Store(path.join(dir, 'library.json'));
store.setSettings({ musicDir: music });
const src = process.argv[2];   // a folder with a few audio files
const files = fs.readdirSync(src).filter((f) => /\.(mp3|m4a)$/.test(f)).slice(0, 2);
files.forEach((f, i) => {
  const dest = path.join(music, f); fs.copyFileSync(path.join(src, f), dest);
  if (i === 0) store.upsert({ id: 'Youtube_desk1', origin: 'download', path: dest, title: 'Desk Song', artist: 'Desk Artist', durationMs: 40000,
    liked: true, likedAt: 1000, lyricsSynced: '[00:01.00]from the desktop', lyricsAt: 1000, lyricsState: 1 });
  else store.upsert({ id: 'Local_desk2', origin: 'import', path: dest, title: 'Imported On Desktop', artist: 'Someone', durationMs: 30000 });
});
store.createPlaylist('Desk Mix', ['Youtube_desk1', 'Local_desk2']);
store.flush();
const sync = new SyncServer({ store, artDir: art, tmpDir: path.join(dir, 'tmp') });
sync.start(+process.env.PORT || 47850).then((s) => {
  const p = sync.startPairing();
  console.log(JSON.stringify({ port: s.port, code: p.code, dir }));
});
process.on('SIGTERM', () => { store.flush(); process.exit(0); });
