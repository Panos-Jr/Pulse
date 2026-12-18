// Finding the real song behind a title (shared cases with Android and iPhone), lyrics and artwork fallbacks, cover art files.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const L = require('../src/main/lookup');
const { Artwork, sniff } = require('../src/main/artwork');
const { Store } = require('../src/main/store');

test('lookup plans match the shared cases', () => {
  for (const c of require('./fixtures/lookup-cases.json')) {
    assert.deepEqual(L.lookupPlan(c.title, c.artist), { withArtist: c.withArtist, titleOnly: c.titleOnly }, c.title);
  }
});

/** A fake web: LRCLIB/iTunes/Deezer answers keyed by URL substrings. */
const fakeWeb = (routes, log = []) => async (url) => { log.push(url); for (const [k, v] of routes) if (url.includes(k)) return typeof v === 'function' ? v(url) : v; return null; };

test('lyrics: the uploader isn\'t the artist, so the title alone finds them (only with a matching length)', async () => {
  const log = [];
  const web = fakeWeb([
    ['/get?', null],
    ['artist_name=', []],
    ['/search?q=Mr.+Brightside', [{ trackName: 'Mr. Brightside', artistName: 'The Killers', duration: 222, syncedLyrics: '[00:11.34]Coming out of my cage' },
                                    { trackName: 'Mr. Brightside', artistName: 'Cover Band', duration: 300, syncedLyrics: '[00:01.00]wrong' }]],
  ], log);
  const r = await L.findLyrics('Mr. Brightside (Official Music Video)', 'RandomUploader123', 223, web);
  assert.equal(r.synced, '[00:11.34]Coming out of my cage');
  assert.ok(log[0].includes('/get?') && log[0].includes('RandomUploader123'), 'tries the uploader first');
  assert.equal(await L.findLyrics('Mr. Brightside', 'RandomUploader123', 400, web), null, 'a different length is not trusted');
});

test('lyrics: "Artist - Title" in the title beats the channel name', async () => {
  const log = [];
  const web = fakeWeb([['/get?', (u) => (u.includes('artist_name=Daft+Punk') ? { syncedLyrics: '[00:35.11]Like the legend of the phoenix' } : null)]], log);
  const r = await L.findLyrics('Daft Punk - Get Lucky (Official Video)', 'DaftPunkVEVO', 248, web);
  assert.match(r.synced, /phoenix/);
  assert.equal(log.length, 1);
});

test('artwork: originals first, remixes last, wrong songs dropped', async () => {
  const web = fakeWeb([
    ['itunes.apple.com', { results: [
      { trackName: 'Blinding Lights (Remix)', artistName: 'The Weeknd', trackTimeMillis: 200000, artworkUrl100: 'https://img/remix/100x100bb.jpg' },
      { trackName: 'Blinding Lights', artistName: 'The Weeknd', trackTimeMillis: 200000, artworkUrl100: 'https://img/orig/100x100bb.jpg', collectionName: 'After Hours' },
      { trackName: 'Save Your Tears', artistName: 'The Weeknd', trackTimeMillis: 215000, artworkUrl100: 'https://img/other/100x100bb.jpg' },
    ] }],
    ['api.deezer.com', { data: [] }],
  ]);
  const r = await L.findArtwork('Blinding Lights', 'The Weeknd - Topic', 200, { get: web });
  assert.equal(r[0].url, 'https://img/orig/1200x1200bb.jpg'); assert.equal(r[0].album, 'After Hours');
  assert.equal(r.at(-1).title, 'Blinding Lights (Remix)');
  assert.ok(!r.some((c) => c.title === 'Save Your Tears'));
});

test('cover art: set replaces the file and stamps artAt', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'art-'));
  const store = new Store(path.join(dir, 'lib.json'));
  store.upsert({ id: 'Youtube_x', title: 'X', artist: 'Y', path: path.join(dir, 'x.mp3') });
  const art = new Artwork(store, path.join(dir, 'art'));
  const png = Buffer.concat([Buffer.from([0x89, 0x50, 0x4e, 0x47]), Buffer.alloc(40)]);
  const jpg = Buffer.concat([Buffer.from([0xff, 0xd8, 0xff]), Buffer.alloc(40)]);
  assert.equal(sniff(png), 'png'); assert.equal(sniff(jpg), 'jpg'); assert.equal(sniff(Buffer.from('<html>')), null);
  await art.set('Youtube_x', png, 1000);
  const first = store.track('Youtube_x').art;
  assert.ok(first.endsWith('.png')); assert.equal(store.track('Youtube_x').artAt, 1000);
  await art.set('Youtube_x', jpg, 2000);
  assert.ok(store.track('Youtube_x').art.endsWith('-2000.jpg'));
  await new Promise((r) => setTimeout(r, 50));
  assert.ok(!fs.existsSync(first), 'old cover removed');
  await assert.rejects(art.set('Youtube_x', Buffer.from('not an image')), /isn't a JPEG/);
});

test('a lyrics job reports progress the window can receive, and always finishes', async () => {
  const v8 = require('node:v8');
  const { Lyrics } = require('../src/main/lyrics');
  const tracks = { a: { id: 'a', title: 'A', artist: 'X', lyricsState: 0 }, b: { id: 'b', title: 'B', artist: 'X', lyricsState: 0 } };
  const store = { tracks, settings: {}, track: (id) => tracks[id], patch: (id, p) => Object.assign(tracks[id], p) };
  const l = new Lyrics(store);
  l.fetch = async () => 'notfound';
  const seen = [];
  l.on('job', (j) => seen.push(v8.deserialize(v8.serialize(j))));   // what Electron's IPC does: throws on a promise
  await l.fetchMany({ ids: ['a', 'b'] });
  assert.deepEqual(seen.map((j) => j.done), [0, 1, 2, 2]);
  assert.equal(seen.at(-1).finished, true);
  assert.equal(l.job, null);
  await l.fetchMany({ ids: ['a'] });   // the next search isn't blocked
  assert.equal(seen.at(-1).total, 1);
});
