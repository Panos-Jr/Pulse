import XCTest
@testable import Pulse

/// Same cases as desktop and Android (desktop/test/fixtures/lookup-cases.json), plus fallbacks, covers and updates.
final class LookupTests: XCTestCase {
    func testPlansMatchTheSharedCases() throws {
        let file = URL(fileURLWithPath: #filePath).deletingLastPathComponent().appendingPathComponent("../../desktop/test/fixtures/lookup-cases.json")
        struct Case: Decodable { let title: String; let artist: String; let withArtist: [[String]]; let titleOnly: [String] }
        let cases = try JSONDecoder().decode([Case].self, from: Data(contentsOf: file))
        XCTAssertFalse(cases.isEmpty)
        for c in cases {
            XCTAssertEqual(Lookup.plan(title: c.title, artist: c.artist), Lookup.Plan(withArtist: c.withArtist, titleOnly: c.titleOnly), c.title)
        }
    }

    func testLyricsFallBackToTheTitleWhenTheUploaderIsntTheArtist() async throws {
        var log: [String] = []
        let web: Lookup.Get = { url in
            let u = url.absoluteString; log.append(u)
            if u.contains("/get?") { return nil }
            if u.contains("artist_name=") { return Data("[]".utf8) }
            if u.contains("search?q=Mr.%20Brightside") || u.contains("search?q=Mr.+Brightside") {
                return Data(#"[{"trackName":"Mr. Brightside","duration":222,"syncedLyrics":"[00:11.34]Coming out of my cage"},{"trackName":"Mr. Brightside","duration":300,"syncedLyrics":"[00:01.00]wrong"}]"#.utf8)
            }
            return nil
        }
        let r = try await Lookup.findLyrics(title: "Mr. Brightside (Official Music Video)", artist: "RandomUploader123", durationSec: 223, get: web)
        XCTAssertEqual(r?.synced, "[00:11.34]Coming out of my cage")
        XCTAssertTrue(log.first?.contains("RandomUploader123") == true)
        let none = try await Lookup.findLyrics(title: "Mr. Brightside", artist: "RandomUploader123", durationSec: 400, get: web)
        XCTAssertNil(none, "a different length isn't trusted")
    }

    func testArtworkPrefersTheOriginal() async {
        let web: Lookup.Get = { url in
            if url.host == "itunes.apple.com" {
                return Data(#"{"results":[{"trackName":"Blinding Lights (Remix)","artistName":"The Weeknd","trackTimeMillis":200000,"artworkUrl100":"https://img/remix/100x100bb.jpg"},{"trackName":"Blinding Lights","artistName":"The Weeknd","trackTimeMillis":200000,"artworkUrl100":"https://img/orig/100x100bb.jpg","collectionName":"After Hours"},{"trackName":"Save Your Tears","artistName":"The Weeknd","trackTimeMillis":215000,"artworkUrl100":"https://img/other/100x100bb.jpg"}]}"#.utf8)
            }
            return Data(#"{"data":[]}"#.utf8)
        }
        let r = await Lookup.findArtwork(title: "Blinding Lights", artist: "The Weeknd - Topic", durationSec: 200, get: web)
        XCTAssertEqual(r.first?.url, "https://img/orig/1200x1200bb.jpg"); XCTAssertEqual(r.first?.album, "After Hours")
        XCTAssertEqual(r.last?.title, "Blinding Lights (Remix)")
        XCTAssertFalse(r.contains { $0.title == "Save Your Tears" })
    }

    func testUpdateInfo() {
        XCTAssertEqual(UpdateChecker.compare("1.3.0", "1.2.0"), 1)
        XCTAssertEqual(UpdateChecker.compare("1.10.0", "1.9.9"), 1)
        XCTAssertEqual(UpdateChecker.compare("v1.2.0", "1.2.0"), 0)
        XCTAssertEqual(UpdateChecker.compare("1.3.0-beta.1", "1.3.0"), -1)
        let r = UpdateChecker.parse(Data(#"{"version":"1.3.0","notes":"- Covers","page":"https://x/p","assets":{"ios-ipa":{"url":"https://x/Pulse-iOS.ipa","size":1,"sha256":"a"}}}"#.utf8))
        XCTAssertEqual(r?.version, "1.3.0"); XCTAssertEqual(r?.ipa?.absoluteString, "https://x/Pulse-iOS.ipa")
    }
}

@MainActor
final class CoverTests: XCTestCase {
    func testSetArtReplacesTheFileAndStamps() throws {
        let lib = Library(root: FileManager.default.temporaryDirectory.appendingPathComponent("cov-\(UUID().uuidString)"))
        lib.upsert(Track(id: "Youtube_x", title: "X", artist: "Y", file: "x.wav"))
        let png = Data([0x89, 0x50, 0x4E, 0x47] + [UInt8](repeating: 1, count: 40))
        let jpg = Data([0xFF, 0xD8, 0xFF] + [UInt8](repeating: 2, count: 40))
        XCTAssertFalse(lib.setArt("Youtube_x", data: Data("<html>".utf8)))
        XCTAssertTrue(lib.setArt("Youtube_x", data: png, at: 1000))
        let first = try XCTUnwrap(lib.track("Youtube_x")?.art)
        XCTAssertTrue(first.hasSuffix(".png")); XCTAssertEqual(lib.track("Youtube_x")?.artAt, 1000)
        XCTAssertTrue(lib.setArt("Youtube_x", data: jpg, at: 2000))
        XCTAssertEqual(lib.track("Youtube_x")?.art, "Youtube_x-2000.jpg")
        XCTAssertFalse(FileManager.default.fileExists(atPath: lib.artDir.appendingPathComponent(first).path), "old cover removed")
    }

    func testOldLibrariesStillLoad() throws {
        // a library.json written by Pulse 1.2 (no artAt) must decode
        let json = #"{"tracks":[{"id":"a","title":"T","artist":"A","durationMs":1,"file":"a.wav","addedAt":1,"origin":"imported","lyricsState":0,"lyricsAt":0,"lyricsOffsetMs":0,"liked":false,"likedAt":0,"plays":0}],"playlists":[]}"#
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("old-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: root.appendingPathComponent("support"), withIntermediateDirectories: true)
        try Data(json.utf8).write(to: root.appendingPathComponent("support/library.json"))
        let lib = Library(root: root)
        XCTAssertEqual(lib.tracks.count, 1); XCTAssertNil(lib.tracks[0].artAt)
    }
}
