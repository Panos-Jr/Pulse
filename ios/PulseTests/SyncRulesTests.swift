import XCTest
@testable import Pulse

/// Same fixtures and expected keys as desktop test/sync.test.js and Android SyncTest.kt: all three apps must agree.
final class SyncRulesTests: XCTestCase {
    private func fixture(_ name: String) -> URL {
        Bundle(for: Self.self).url(forResource: name, withExtension: "bin")!
    }

    func testContentKeysMatchDesktopAndAndroid() throws {
        XCTAssertEqual(try SyncRules.contentKey(fixture("small")), "C_27814271f7dda2c1889bf6cb")
        XCTAssertEqual(try SyncRules.contentKey(fixture("large")), "C_9f2ea2f6f5c73b995baff4f7")
    }

    func testKeys() {
        XCTAssertTrue(SyncRules.isSourceKey("Youtube_dQw4w9WgXcQ"))
        XCTAssertTrue(SyncRules.isSourceKey("Soundcloud_123"))
        XCTAssertFalse(SyncRules.isSourceKey("C_abc"))
        XCTAssertFalse(SyncRules.isSourceKey("Local_abc"))
        XCTAssertFalse(SyncRules.isSourceKey("Sync_C_abc"))
        XCTAssertEqual(SyncRules.idForKey("C_ab"), "Sync_C_ab")
        XCTAssertEqual(SyncRules.idForKey("Youtube_x"), "Youtube_x")
    }

    func testMergeMetaNewestWins() {
        let a = WireMeta(key: "k", liked: true, likedAt: 100, lyricsSynced: "[00:01.00]a", lyricsAt: 50, plays: 3)
        let b = WireMeta(key: "k", liked: false, likedAt: 200, lyricsSynced: "[00:01.00]b", lyricsAt: 40, plays: 7)
        let m = SyncRules.mergeMeta(a, b)
        XCTAssertFalse(m.liked); XCTAssertEqual(m.likedAt, 200)
        XCTAssertEqual(m.lyricsSynced, "[00:01.00]a"); XCTAssertEqual(m.plays, 7)
    }

    func testUnstampedEmptyNeverBeatsLyrics() {
        let has = WireMeta(key: "k", lyricsPlain: "words", lyricsAt: 0)
        let empty = WireMeta(key: "k")
        XCTAssertEqual(SyncRules.mergeMeta(empty, has).lyricsPlain, "words")
        XCTAssertEqual(SyncRules.mergeMeta(has, empty).lyricsPlain, "words")
    }

    func testPlaylistsNewestChangeWinsWithTombstones() {
        let local = [WirePlaylist(id: "a", name: "Old", keys: ["1"], createdAt: 1, updatedAt: 10),
                     WirePlaylist(id: "b", name: "Keep", keys: [], createdAt: 2, updatedAt: 10)]
        let remote = [WirePlaylist(id: "a", name: "New", keys: ["1", "2"], createdAt: 1, updatedAt: 20),
                      WirePlaylist(id: "b", name: "", keys: [], createdAt: 0, updatedAt: 0, deletedAt: 5),
                      WirePlaylist(id: "c", name: "Fresh", keys: [], createdAt: 3, updatedAt: 3)]
        let m = SyncRules.mergePlaylists(local, remote)
        XCTAssertEqual(m.first { $0.id == "a" }?.name, "New")
        XCTAssertNil(m.first { $0.id == "b" }?.deletedAt, "an older deletion loses to a newer edit")
        XCTAssertEqual(m.map(\.id).sorted(), ["a", "b", "c"])
    }

    /// Same vector as desktop test/syncserver.test.js: the hub and the phone must compute identical ids and proofs.
    func testRemovalsMergeAndStopCountingOnceAddedAgain() {
        let m = SyncRules.mergeRemoved([Removal(key: "a", at: 5), Removal(key: "b", at: 9)], [Removal(key: "a", at: 7), Removal(key: "", at: 1), Removal(key: "c", at: 0)])
        XCTAssertEqual(m, [Removal(key: "b", at: 9), Removal(key: "a", at: 7)])
        XCTAssertTrue(SyncRules.stillRemoved(Removal(key: "a", at: 7), [WireTrack(key: "a", title: "", artist: "", ext: "", addedAt: 6)]))
        XCTAssertFalse(SyncRules.stillRemoved(Removal(key: "a", at: 7), [WireTrack(key: "a", title: "", artist: "", ext: "", addedAt: 8)]))
    }

    func testVerifyVectorMatchesDesktop() {
        XCTAssertEqual(SyncRules.deviceId(token: "abc"), "dfe7a23fefeea519e9bbfdd1a6be94c4")
        XCTAssertEqual(SyncRules.verifyProof(token: "abc", nonce: "0123456789abcdef"), "3ac216744eef962ee6f5c24decb5881b74d87fa3f64736ea4e27f4b6485bf7f9")
    }

    func testWireDecodingToleratesNullsAndMissingFields() throws {
        let json = #"{"tracks":[{"key":"Youtube_x","liked":true,"likedAt":5,"lyricsSynced":null,"lyricsPlain":null,"lyricsOffsetMs":0,"lyricsAt":0,"plays":2}],"playlists":[{"id":"p","name":"P","keys":["Youtube_x"],"createdAt":1,"updatedAt":2,"deletedAt":null}]}"#
        let r = try JSONDecoder().decode(MergeResult.self, from: Data(json.utf8))
        XCTAssertEqual(r.tracks.first?.plays, 2)
        XCTAssertNil(r.playlists.first?.deletedAt)
    }
}

final class LyricsTests: XCTestCase {
    func testParse() {
        let l = Lrc.parse("[ar:x]\n[00:01.50]one\n[00:03]two\n[00:05.123][00:07.1]both\n")
        XCTAssertEqual(l.map(\.t), [1500, 3000, 5123, 7100])
        XCTAssertEqual(l.map(\.text), ["one", "two", "both", "both"])
    }
    func testOffsetTag() {
        XCTAssertEqual(Lrc.parse("[offset:+500]\n[00:02.00]x").first?.t, 1500)
    }
    func testActiveIndex() {
        let l = Lrc.parse("[00:01.00]a\n[00:02.00]b\n[00:03.00]c")
        XCTAssertEqual(Lrc.activeIndex(l, 500), -1)
        XCTAssertEqual(Lrc.activeIndex(l, 1000), 0)
        XCTAssertEqual(Lrc.activeIndex(l, 2999), 1)
        XCTAssertEqual(Lrc.activeIndex(l, 99_000), 2)
    }
    func testSplitName() {
        XCTAssertEqual(Importer.splitName("Daft Punk - One More Time").0, "Daft Punk")
        XCTAssertEqual(Importer.splitName("Daft Punk - One More Time").1, "One More Time")
        XCTAssertNil(Importer.splitName("Song (Live - 2019)").0)
        XCTAssertEqual(Importer.splitName("Song (Live - 2019)").1, "Song (Live - 2019)")
    }
}

@MainActor
final class LibraryTests: XCTestCase {
    func testPersistsAndTombstones() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("lib-\(UUID().uuidString)")
        let lib = Library(root: root)
        let name = lib.uniqueFileName(artist: "A/B", title: "Song?", ext: "wav")
        XCTAssertEqual(name, "A_B - Song_.wav")
        try Demo.wav(freq: 440, seconds: 1).write(to: lib.musicDir.appendingPathComponent(name))
        let imp = Importer(library: lib)
        let added = await imp.add(existing: name)
        XCTAssertTrue(added)
        let id = try XCTUnwrap(lib.tracks.first?.id)
        XCTAssertEqual(lib.tracks.first?.artist, "A_B")
        let p = lib.createPlaylist("Mix", ids: [id])
        lib.toggleLike(id)
        lib.deletePlaylist(p.id)
        lib.flush()

        let again = Library(root: root)
        XCTAssertEqual(again.tracks.count, 1)
        XCTAssertTrue(again.tracks[0].liked)
        XCTAssertGreaterThan(again.tracks[0].likedAt, 0)
        XCTAssertNotNil(again.playlist(p.id)?.deletedAt, "deleted playlists stay as tombstones")
        XCTAssertTrue(again.livePlaylists.isEmpty)
        let rescanned = await imp.scanFolder()
        XCTAssertEqual(rescanned, 0, "known files aren't imported twice")
    }
}
