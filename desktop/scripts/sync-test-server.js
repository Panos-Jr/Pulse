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
// A folder with a few audio files; without one (CI), two stand-in files are generated (the hub only moves bytes).
let src = process.argv[2];
if (!src) {
  src = path.join(dir, 'seed'); fs.mkdirSync(src);
  fs.writeFileSync(path.join(src, 'a.m4a'), require('node:crypto').randomBytes(600 * 1024));
  fs.writeFileSync(path.join(src, 'b.m4a'), require('node:crypto').randomBytes(90 * 1024));
}
// TAG gives a second hub its own songs and name (multi-computer tests run two at once)
const TAG = process.env.TAG || 'desk'; const Tag = TAG[0].toUpperCase() + TAG.slice(1);
const files = fs.readdirSync(src).filter((f) => /\.(mp3|m4a)$/.test(f)).sort().slice(0, 2);
files.forEach((f, i) => {
  const dest = path.join(music, f); fs.copyFileSync(path.join(src, f), dest);
  if (i === 0) store.upsert({ id: `Youtube_${TAG}1`, origin: 'download', path: dest, title: `${Tag} Song`, artist: `${Tag} Artist`, durationMs: 40000,
    liked: true, likedAt: 1000, lyricsSynced: '[00:01.00]from the desktop', lyricsAt: 1000, lyricsState: 1 });
  else store.upsert({ id: `Local_${TAG}2`, origin: 'import', path: dest, title: TAG === 'desk' ? 'Imported On Desktop' : `Imported On ${Tag}`, artist: 'Someone', durationMs: 30000 });
});
store.createPlaylist(`${Tag} Mix`, [`Youtube_${TAG}1`, `Local_${TAG}2`]);
// Benchmarks (android SyncBench): BENCH_SONGS songs of BENCH_KB each, with BENCH_LYRICS characters of synced lyrics
const benchN = +process.env.BENCH_SONGS || 0;
for (let i = 0; i < benchN; i++) {
  const dest = path.join(music, `bench-${i}.m4a`);
  fs.writeFileSync(dest, require('node:crypto').randomBytes((+process.env.BENCH_KB || 1) * 1024));
  const words = Array.from({ length: Math.ceil((+process.env.BENCH_LYRICS || 0) / 40) }, (_, l) => `[00:${String(l % 60).padStart(2, '0')}.00]line ${l} of song ${i} la la la`).join('\n');
  store.upsert({ id: `Youtube_bench${i}`, origin: 'download', path: dest, title: `Bench Song ${i}`, artist: 'Bench Artist', durationMs: 200000,
    plays: i % 7, ...(words && { lyricsSynced: words, lyricsAt: 1000 + i, lyricsState: 1 }) });
}
store.flush();
// Stand-in downloader so phone apps can test remote download / search against this hub
const remote = {
  add: (t) => (/^https?:/.test(t) ? { ok: true, id: 'dl_test' } : { ok: false, error: "That doesn't look like a link" }),
  jobs: () => [{ id: 'dl_test', url: 'https://example.com/song', label: 'Test Song', state: 'done', status: '1 saved', progress: 100, error: null, saved: 1, createdAt: Date.now() }],
  search: async (q, source) => [{ id: 'x1', key: 'Youtube_x1', title: `${q} (result)`, artist: 'Someone', durationSec: 200, url: 'https://www.youtube.com/watch?v=x1', thumbnail: null, source }],
};
const sync = new SyncServer({ store, artDir: art, tmpDir: path.join(dir, 'tmp'), remote, name: process.env.TAG ? `Pulse on ${Tag}` : undefined });
sync.start(+process.env.PORT || 47850).then((s) => {
  const p = sync.startPairing();
  p.expires = Number.MAX_SAFE_INTEGER;   // CI starts the hub before a long build; keep the code valid until used
  sync.server.on('request', (req) => console.error(new Date().toISOString(), req.method, req.url, req.socket.remoteAddress));
  process.on('exit', (c) => console.error('hub exiting', c));
  console.log(JSON.stringify({ port: s.port, code: p.code, dir }));
});
process.on('SIGTERM', () => { store.flush(); process.exit(0); });
