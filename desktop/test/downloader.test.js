// The downloader's job logic with a fake engine (no network, no yt-dlp): what a Spotify match counts as.
const test = require('node:test');
const assert = require('node:assert/strict');
const Module = require('node:module');
const os = require('node:os');
const path = require('node:path');

// downloader.js needs Electron's app and net: give it stand-ins
const SPOTIFY_PAGE = '<meta property="og:title" content="Mrs. Hollywood"/><meta property="og:description" content="Go-Jo · Song · 2023"/><meta name="music:duration" content="145"/>';
const realLoad = Module._load;
Module._load = function (req, ...rest) {
  if (req === 'electron') return { app: { getPath: () => os.tmpdir() }, net: { fetch: async () => ({ ok: true, text: async () => SPOTIFY_PAGE }) } };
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
