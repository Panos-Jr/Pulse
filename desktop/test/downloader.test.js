// The downloader's job logic with a fake engine (no network, no yt-dlp): what a Spotify match counts as.
const test = require('node:test');
const assert = require('node:assert/strict');
const Module = require('node:module');
const os = require('node:os');
const path = require('node:path');

// downloader.js needs Electron's app and net: give it stand-ins
const fs = require('node:fs');
const EMBED = fs.readFileSync(path.join(__dirname, 'fixtures', 'spotify-embed-album.html'), 'utf8');
const SPOTIFY_PAGE = '<meta property="og:title" content="Mrs. Hollywood"/><meta property="og:description" content="Go-Jo · Song · 2023"/><meta name="music:duration" content="145"/>';
const realLoad = Module._load;
Module._load = function (req, ...rest) {
  if (req === 'electron') return { app: { getPath: () => os.tmpdir() }, net: { fetch: async (u) => ({ ok: true, url: u, text: async () => (u.includes('/embed/') ? EMBED : SPOTIFY_PAGE) }) } };
  return realLoad.call(this, req, ...rest);
};
const { Downloader } = require('../src/main/downloader');

test('a Spotify link is one song: the 6 search results are not a playlist, and nothing is downloaded twice', async () => {
  const calls = [];
  const engine = {
    ready: async () => {}, update: async () => { calls.push('update'); },
    // yt-dlp searching 6 results, saving the first that fits the length, then stopping (exit 101 = max downloads)
    spawn: (args, { onLine }) => {
      calls.push(args.at(-1));
      onLine('[download] Downloading item 1 of 6');
      onLine('[download]  50.0% of 2.00MiB at 1.00MiB/s ETA 00:01');
      onLine('@@PULSE@@saved');
      onLine('ERROR: [youtube] abc: HTTP Error 403: Forbidden (a thumbnail of another result)');
      return { child: { kill() {} }, done: Promise.resolve({ code: 101, err: 'HTTP Error 403: Forbidden' }) };
    },
  };
  const store = { settings: { autoLyrics: false, musicDir: os.tmpdir() }, data: { playlists: [] }, track: () => null, createPlaylist: () => { throw new Error('no playlist for one song'); } };
  const d = new Downloader({ store, engine, lyrics: {}, artDir: path.join(os.tmpdir(), 'art') });
  d.save = async (j, line) => { if (line.startsWith('@@PULSE@@')) j.saved++; };
  const finished = new Promise((r) => d.on('finished', r));
  d.add('https://open.spotify.com/track/2YKQsUFqpLgqffVJelfNLY?si=x');
  const j = await finished;
  assert.equal(j.total, 1);
  assert.equal(j.saved, 1);
  assert.equal(j.status, '1 saved');
  assert.deepEqual(calls.filter((c) => c === 'update'), [], 'no retry once the song is saved');
  assert.equal(calls.length, 1);
  assert.match(calls[0], /^ytsearch6:/);
});

function fakeStore() {
  const tracks = {}; const playlists = [];
  return {
    tracks, settings: { autoLyrics: false, musicDir: os.tmpdir() }, data: { playlists },
    track: (id) => tracks[id], save() {}, patch: (id, p) => Object.assign(tracks[id], p),
    createPlaylist: (name, ids, extra) => { const p = { id: `pl${playlists.length}`, name, trackIds: [...ids], ...extra }; playlists.push(p); return p; },
    playlist: (id) => playlists.find((p) => p.id === id),
  };
}

test('a Spotify album: each song matched on its own, a playlist in Spotify order, misses listed, and nothing fetched twice', async () => {
  const store = fakeStore();
  const searched = [];
  const engine = {
    ready: async () => {}, update: async () => {},
    spawn: (args, { onLine }) => {
      const q = args.at(-1); searched.push(q);
      if (!/On the Run/.test(q)) onLine('@@PULSE@@' + q);   // "On the Run" isn't on YouTube
      return { child: { kill() {} }, done: Promise.resolve({ code: 0 }) };
    },
  };
  const d = new Downloader({ store, engine, lyrics: {}, artDir: path.join(os.tmpdir(), 'art') });
  // stand-in for save(): one library song per search, keyed by the search, remembering the Spotify id like the real one
  d.save = async (j, line) => {
    const key = 'Youtube_' + Buffer.from(line).toString('hex').slice(-16);
    store.tracks[key] = { id: key, path: __filename, spotifyId: j.source.spotifyId };
    j.saved++; j.lastKey = key;
  };
  const run = (url) => new Promise((r) => { d.once('finished', r); d.once('jobs', () => {}); d.add(url); });
  const j = await run('https://open.spotify.com/album/4LH4d3cOWNNsVw41Gqt2kv?si=abc');
  assert.equal(j.total, 4);
  assert.equal(j.saved, 3);
  assert.deepEqual(j.missing, ['Pink Floyd – On the Run']);
  assert.equal(j.status, '3 saved · 1 not found');
  const p = store.data.playlists[0];
  assert.equal(p.name, 'The Dark Side of the Moon');
  assert.equal(p.trackIds.length, 3);
  assert.ok(searched.some((q) => q.startsWith('ytsearch6:Pink Floyd - Speak to Me')));
  assert.ok(searched.some((q) => q.startsWith('ytsearch1:Pink Floyd - On the Run')), 'no length match: top hit tried too');
  // the same album again (shared with a different ?si=): only the missing song is looked for, same playlist
  searched.length = 0;
  const j2 = await run('https://open.spotify.com/album/4LH4d3cOWNNsVw41Gqt2kv?si=other');
  assert.equal(j2.already, 3);
  assert.ok(searched.every((q) => /On the Run/.test(q)));
  assert.equal(store.data.playlists.length, 1);
});
