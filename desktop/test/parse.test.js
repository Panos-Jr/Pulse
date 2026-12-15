const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const P = require('../src/main/parse');
const { MARK: M, SEP: S } = P;

test('title cleanup', () => {
  assert.deepEqual(P.cleanMeta('The Weeknd - Blinding Lights (Official Video)', 'x'), { title: 'Blinding Lights', artist: 'The Weeknd' });
  assert.deepEqual(P.cleanMeta('Artist – Song [Official Audio] (Lyrics)', 'x'), { title: 'Song', artist: 'Artist' });
  assert.deepEqual(P.cleanMeta('Artist - Song (feat. Audiomachine)', 'x'), { title: 'Song (feat. Audiomachine)', artist: 'Artist' });
  assert.deepEqual(P.cleanMeta('Song (Official Music Video)', 'Artist - Topic'), { title: 'Song', artist: 'Artist' });
  assert.deepEqual(P.cleanMeta('Hip-Hop Song', 'Uploader'), { title: 'Hip-Hop Song', artist: 'Uploader' });
  // real SoundCloud title: dashes inside [ ] are not an artist separator; "(Free download)" is noise
  assert.deepEqual(P.cleanMeta('Bicycles (Free download) Lofi Hip Hop Beat ~ FREE [ Happy - Travel - Vlog ]', 'Scandinavianz'),
    { title: 'Bicycles Lofi Hip Hop Beat ~ FREE [ Happy - Travel - Vlog ]', artist: 'Scandinavianz' });
  assert.deepEqual(P.cleanMeta('Raindrop Dreams - Forest Frequency Flights - Lofi Beat', 'x'), { title: 'Forest Frequency Flights - Lofi Beat', artist: 'Raindrop Dreams' });
});

test('download line incl. playlist fields', () => {
  const line = `${M}/t/Soundcloud_1.m4a${S}1${S}Soundcloud${S}ODESZA - Say My Name (LUCKY REMIX)${S}LUCKY${S}NA${S}178.332${S}https://sc/x${S}Chill Mix${S}3${S}NA`;
  const d = P.parseDownload(line);
  assert.equal(d.key, 'Soundcloud_1'); assert.equal(d.title, 'Say My Name (LUCKY REMIX)'); assert.equal(d.artist, 'ODESZA');
  assert.equal(d.durationMs, 178332); assert.equal(d.playlist, 'Chill Mix'); assert.equal(d.playlistIndex, 3); assert.equal(d.album, null);
  assert.equal(P.parseDownload('[download] 50%'), null);
});

test('search lines', () => {
  const yt = P.parseSearch(`${M}QMss${S}Say My Name${S}ODESZA${S}263${S}https://www.youtube.com/watch?v=QMss${S}NA`, 'youtube');
  assert.equal(yt.thumbnail, 'https://i.ytimg.com/vi/QMss/mqdefault.jpg'); assert.equal(yt.key, 'Youtube_QMss');
  const sc = P.parseSearch(`${M}16${S}Song${S}ODESZA${S}263.002${S}https://soundcloud.com/a/b${S}https://i1.sndcdn.com/artworks-abc-0-original.png`, 'soundcloud');
  assert.equal(sc.thumbnail, 'https://i1.sndcdn.com/artworks-abc-0-t300x300.png'); assert.equal(sc.durationSec, 263);
});

test('progress lines (captured from yt-dlp 2026.12.12)', () => {
  assert.deepEqual(P.parseItem('[download] Downloading item 3 of 25'), [3, 25]);
  assert.equal(P.parsePercent('[download]   6.7% of ~  11.21KiB at    3.40KiB/s ETA Unknown (frag 0/15)'), 6.7);
  assert.equal(P.parsePercent('[download] 100% of    3.43MiB in 00:00:01'), 100);
});

test('spotify real page', () => {
  assert.deepEqual(P.parseSpotify(fs.readFileSync(__dirname + '/spotify_track.html', 'utf8')), { title: 'One More Time', artist: 'Daft Punk', durationSec: 320 });
});

test('errors', () => {
  const e403 = 'WARNING: No supported JavaScript runtime\nERROR: unable to download video data: HTTP Error 403: Forbidden';
  assert.ok(P.isYoutubeBlock(e403)); assert.match(P.friendlyError(e403), /refused/);
  assert.ok(!P.isYoutubeBlock('ERROR: [soundcloud] 1: This video is DRM protected'));
  assert.match(P.friendlyError('ERROR: [soundcloud] 1: This video is DRM protected'), /DRM/);
  assert.equal(P.friendlyError('ERROR: [generic] abc: Something odd happened'), 'Something odd happened');
});

test('lrc parsing', () => {
  const l = P.parseLrc('[ar:X]\n[00:12.34]Hello\n[01:02.5]World\n[00:00]Start\r\n[offset:+500]');
  assert.deepEqual(l.map((x) => x.t), [0, 11840, 62000]);
  assert.equal(P.parseLrc('[00:10.00][00:40.00]Chorus').length, 2);
  assert.equal(P.parseLrc('[00:05.123]a')[0].t, 5123);
});

test('file names', () => {
  assert.equal(P.fileName('AC/DC', 'What? Why?', 'webm'), 'AC_DC - What_ Why_.webm');
  assert.equal(P.fileName('', '...', 'mp3'), 'Track.mp3');
  assert.deepEqual(P.guessFromFileName('03 - Daft Punk - One More Time.mp3'), { title: 'One More Time', artist: 'Daft Punk' });
  assert.ok(P.isAudio('x.FLAC') && !P.isAudio('cover.jpg'));
  assert.equal(P.localId('/a/b.mp3'), P.localId('/a/b.mp3'));
  assert.notEqual(P.localId('/a/b.mp3'), P.localId('/a/c.mp3'));
});
