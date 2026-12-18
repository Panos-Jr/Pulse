const test = require('node:test');
const assert = require('node:assert/strict');
const S = require('../src/main/syncCore');
const crypto = require('node:crypto');
const fs = require('node:fs');

test('content key: whole small file, head+tail of large ones, size included', () => {
  const small = fs.readFileSync(`${__dirname}/fixtures/small.bin`);
  const exp = 'C_' + crypto.createHash('sha1').update(small).update('1000').digest('hex').slice(0, 24);
  assert.equal(S.contentKey(`${__dirname}/fixtures/small.bin`), exp);
  const big = fs.readFileSync(`${__dirname}/fixtures/large.bin`);
  const exp2 = 'C_' + crypto.createHash('sha1').update(big.subarray(0, S.CHUNK)).update(big.subarray(big.length - S.CHUNK)).update(String(big.length)).digest('hex').slice(0, 24);
  assert.equal(S.contentKey(`${__dirname}/fixtures/large.bin`), exp2);
  // shared with the Kotlin test (SyncRulesTest): if these change, both apps stop recognising each other's files
  assert.equal(S.contentKey(`${__dirname}/fixtures/small.bin`), 'C_' + exp.slice(2));
  console.log('fixture keys', S.contentKey(`${__dirname}/fixtures/small.bin`), S.contentKey(`${__dirname}/fixtures/large.bin`));
});

test('keys and ids', () => {
  assert.ok(S.isSourceKey('Youtube_dQw4w9WgXcQ')); assert.ok(S.isSourceKey('Soundcloud_123'));
  assert.ok(!S.isSourceKey('C_abc')); assert.ok(!S.isSourceKey('Local_abc'));
  assert.equal(S.idForKey('Youtube_x'), 'Youtube_x'); assert.equal(S.idForKey('C_ab12'), 'Sync_C_ab12');
});

test('meta merge: newest like and newest lyrics win independently', () => {
  const a = { liked: true, likedAt: 100, lyricsSynced: '[00:01.00]old', lyricsAt: 50, plays: 3 };
  const b = { liked: false, likedAt: 200, lyricsSynced: '[00:01.00]new', lyricsAt: 40, lyricsOffsetMs: 250, plays: 7 };
  const m = S.mergeMeta(a, b);
  assert.equal(m.liked, false); assert.equal(m.likedAt, 200);
  assert.equal(m.lyricsSynced, '[00:01.00]old'); assert.equal(m.lyricsOffsetMs, 0);
  assert.equal(m.plays, 7);
});

test('meta merge: lyrics are never lost to an unstamped empty side', () => {
  const m = S.mergeMeta({ lyricsPlain: 'words' }, {});
  assert.equal(m.lyricsPlain, 'words');
  const m2 = S.mergeMeta({}, { lyricsSynced: '[00:01.00]x' });
  assert.equal(m2.lyricsSynced, '[00:01.00]x');
});

test('playlists: newest wins, deletions travel, new ones are added', () => {
  const local = [{ id: 'p1', name: 'Gym', keys: ['a'], updatedAt: 10, createdAt: 1 }, { id: 'p2', name: 'Old', keys: [], updatedAt: 5, createdAt: 2 }];
  const remote = [{ id: 'p1', name: 'Gym!', keys: ['a', 'b'], updatedAt: 20, createdAt: 1 }, { id: 'p2', name: 'Old', keys: [], updatedAt: 5, deletedAt: 30, createdAt: 2 }, { id: 'p3', name: 'New', keys: ['c'], updatedAt: 1, createdAt: 3 }];
  const m = S.mergePlaylists(local, remote);
  assert.deepEqual(m.map((p) => [p.id, p.name, !!p.deletedAt]), [['p1', 'Gym!', false], ['p2', 'Old', true], ['p3', 'New', false]]);
  // a rename after the remote deletion brings it back
  const m2 = S.mergePlaylists([{ id: 'p2', name: 'Revived', keys: [], updatedAt: 40 }], remote);
  assert.equal(m2.find((p) => p.id === 'p2').name, 'Revived');
});

test('removals merge (newest per key) and stop counting once the song is added again', () => {
  const S = require('../src/main/syncCore');
  const m = S.mergeRemoved([{ key: 'a', at: 5 }, { key: 'b', at: 9 }], [{ key: 'a', at: 7 }, { key: '', at: 1 }, { key: 'c', at: 0 }]);
  assert.deepEqual(m, [{ key: 'b', at: 9 }, { key: 'a', at: 7 }]);
  assert.equal(S.stillRemoved({ key: 'a', at: 7 }, [{ key: 'a', addedAt: 6 }]), true);
  assert.equal(S.stillRemoved({ key: 'a', at: 7 }, [{ key: 'a', addedAt: 8 }]), false);
});
