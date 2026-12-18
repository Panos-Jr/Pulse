import XCTest
@testable import Pulse

/// Phone ↔ phone on the simulator: PhoneHost on one library, the normal SyncEngine on another, over loopback.
@MainActor
final class PhoneHostTests: XCTestCase {
    private func phone(_ name: String, songs: [(String, String, Bool)]) async throws -> Library {
        let lib = Library(root: FileManager.default.temporaryDirectory.appendingPathComponent("\(name)-\(UUID().uuidString)"))
        for s in songs {
            let file = "\(s.1) - \(s.0).wav"
            // a different tone per title, so every song has its own content key
            try Demo.wav(freq: 180 + Double(s.0.unicodeScalars.reduce(0) { $0 + Int($1.value) } % 600), seconds: 1).write(to: lib.musicDir.appendingPathComponent(file))
            let added = await Importer(library: lib).add(existing: file)
            XCTAssertTrue(added)
            if s.2, let t = lib.tracks.first(where: { $0.title == s.0 }) { lib.toggleLike(t.id) }
        }
        return lib
    }

    private func start(_ host: PhoneHost) async throws -> Int {
        try host.start(advertise: false)
        for _ in 0..<50 where host.port == 0 { try await Task.sleep(nanoseconds: 100_000_000) }
        XCTAssertGreaterThan(host.port, 0)
        return host.port
    }

    /// One merge session: `host` hosts, `guest` runs the normal engine.
    private func session(_ host: Library, _ guest: Library, confirm: Bool = false) async throws -> SyncResult {
        let h = PhoneHost(local: IOSSyncLocal(library: host), name: "Host", mode: .merge) { _ in }
        let port = try await start(h)
        defer { h.stop() }
        let (token, _) = try await SyncAPI(host: "127.0.0.1", port: port, token: nil).pair(code: h.code, device: "Guest")
        return try await SyncEngine(api: SyncAPI(host: "127.0.0.1", port: port, token: token), local: IOSSyncLocal(library: guest)).run(confirmRemovals: confirm)
    }

    func testARemovedSongStaysRemovedOnBothSides() async throws {
        let a = try await phone("a", songs: [("A One", "Ann", false), ("A Two", "Ann", false)])
        let b = try await phone("b", songs: [("B One", "Bob", false)])
        _ = try await session(a, b)
        XCTAssertEqual(b.tracks.count, 3)
        b.remove([b.tracks.first { $0.title == "A Two" }!.id])          // removed on the guest…
        let r = try await session(a, b)
        XCTAssertEqual(r.received, 0, "…isn't sent back to it")
        XCTAssertFalse(a.tracks.contains { $0.title == "A Two" }, "…and is removed on the host too")
        a.remove([a.tracks.first { $0.title == "B One" }!.id])          // the other way round
        _ = try await session(a, b)
        XCTAssertFalse(b.tracks.contains { $0.title == "B One" })
        XCTAssertEqual(Set(a.removed.map(\.key)), Set(b.removed.map(\.key)))
        XCTAssertEqual(a.removed.count, 2)
    }

    func testRemovalsFromTheOtherSideWaitForYourChoice() async throws {
        let a = try await phone("a", songs: [("A One", "Ann", false), ("A Two", "Ann", false)])
        let b = try await phone("b", songs: [])
        _ = try await session(a, b)
        a.remove([a.tracks.first { $0.title == "A Two" }!.id])            // removed on the "computer"
        let r = try await session(a, b, confirm: true)
        XCTAssertEqual(r.held.map(\.title), ["A Two"], "the phone asks")
        XCTAssertTrue(b.tracks.contains { $0.title == "A Two" }, "and keeps it meanwhile")
        XCTAssertFalse(a.tracks.contains { $0.title == "A Two" }, "without sending it back unasked")
        try await Task.sleep(nanoseconds: 5_000_000)
        b.touchAdded([b.tracks.first { $0.title == "A Two" }!.id])        // "Keep & send back"
        let r2 = try await session(a, b, confirm: true)
        XCTAssertTrue(r2.held.isEmpty); XCTAssertEqual(r2.sent, 1)
        XCTAssertTrue(a.tracks.contains { $0.title == "A Two" })
        XCTAssertFalse(a.removed.contains { $0.key == b.tracks.first { $0.title == "A Two" }!.syncKey })
    }

    func testTheSameFileUnderAnotherKeyIsOneSong() async throws {
        let a = try await phone("a", songs: [("Faint", "Linkin Park", false)])
        let b = try await phone("b", songs: [("Faint", "Linkin Park", false)])   // same title → same tone → same file
        a.setSyncKey(a.tracks[0].id, "Youtube_abc")                              // a download on A; B knows it only by content
        let r = try await session(a, b)
        XCTAssertEqual(r.received, 0); XCTAssertEqual(r.sent, 0)
        XCTAssertEqual(b.tracks.count, 1); XCTAssertEqual(b.tracks[0].syncKey, "Youtube_abc")
        XCTAssertEqual(a.tracks.count, 1)
    }

    func testMergeSessionGivesBothPhonesEverything() async throws {
        let a = try await phone("a", songs: [("A One", "Ann", true), ("A Two", "Ann", false)])
        let b = try await phone("b", songs: [("B One", "Bob", true)])
        a.createPlaylist("Road trip", ids: [a.tracks.first { $0.title == "A One" }!.id])
        b.createPlaylist("Gym", ids: [b.tracks[0].id])
        var events: [PhoneHost.Event] = []
        let host = PhoneHost(local: IOSSyncLocal(library: a), name: "Ann's iPhone", mode: .merge) { events.append($0) }
        let port = try await start(host)
        defer { host.stop() }

        let pub = SyncAPI(host: "127.0.0.1", port: port, token: nil)
        let hello = try await pub.hello()
        XCTAssertEqual(hello.kind, "phone"); XCTAssertEqual(hello.mode, "merge")
        do { _ = try await pub.pair(code: host.code == "111111" ? "222222" : "111111", device: "x"); XCTFail("wrong code") }
        catch let e as SyncError { XCTAssertEqual(e.status, 403) }
        let (token, name) = try await pub.pair(code: host.code, device: "Bob's Pixel")
        XCTAssertEqual(name, "Ann's iPhone")
        do { _ = try await pub.pair(code: host.code, device: "third"); XCTFail("second guest") } catch let e as SyncError { XCTAssertEqual(e.status, 409) }

        let api = SyncAPI(host: "127.0.0.1", port: port, token: token)
        let r = try await SyncEngine(api: api, local: IOSSyncLocal(library: b)).run()
        XCTAssertEqual(r.received, 2); XCTAssertEqual(r.sent, 1); XCTAssertEqual(r.failed, 0)
        await api.done(received: r.received, sent: r.sent)

        XCTAssertEqual(Set(a.tracks.map(\.title)), ["A One", "A Two", "B One"])
        XCTAssertEqual(Set(b.tracks.map(\.title)), ["A One", "A Two", "B One"])
        XCTAssertTrue(b.tracks.first { $0.title == "A One" }!.liked, "likes merged")
        XCTAssertTrue(a.tracks.first { $0.title == "B One" }!.liked)
        let bOnA = a.tracks.first { $0.title == "B One" }!, bOnB = b.tracks.first { $0.title == "B One" }!
        XCTAssertEqual(try Data(contentsOf: a.url(of: bOnA)), try Data(contentsOf: b.url(of: bOnB)), "song arrived byte for byte")
        XCTAssertEqual(Set(a.livePlaylists.map(\.name)), ["Road trip", "Gym"])
        XCTAssertEqual(Set(b.livePlaylists.map(\.name)), ["Road trip", "Gym"])
        XCTAssertEqual(events.last, .finished(received: 1, sent: 2))
        XCTAssertTrue(events.contains(.joined("Bob's Pixel")))
        do { _ = try await api.manifest(); XCTFail("session over") } catch let e as SyncError { XCTAssertEqual(e.status, 410) }
    }

    func testSendSessionSharesOnlyTheSelection() async throws {
        let a = try await phone("a", songs: [("A One", "Ann", true), ("A Two", "Ann", false), ("Private", "Ann", false)])
        let b = try await phone("b", songs: [("B One", "Bob", false)])
        let one = a.tracks.first { $0.title == "A One" }!, two = a.tracks.first { $0.title == "A Two" }!
        let pl = a.createPlaylist("Road trip", ids: [one.id])
        let local = IOSSyncLocal(library: a)
        let twoKey = await local.key(of: two)!
        _ = await local.key(of: one)
        let host = PhoneHost(local: local, name: "Ann's iPhone", mode: .send, selection: .init(keys: [twoKey], playlistIds: [pl.id]))
        let port = try await start(host)
        defer { host.stop() }
        let pub = SyncAPI(host: "127.0.0.1", port: port, token: nil)
        let hello = try await pub.hello()
        XCTAssertEqual(hello.mode, "send")
        let (token, _) = try await pub.pair(code: host.code, device: "Bob's Pixel")
        let api = SyncAPI(host: "127.0.0.1", port: port, token: token)
        let r = try await SyncEngine(api: api, local: IOSSyncLocal(library: b)).run(receiveOnly: true)
        XCTAssertEqual(r.received, 2); XCTAssertEqual(r.sent, 0)
        XCTAssertEqual(Set(b.tracks.map(\.title)), ["A One", "A Two", "B One"], "the chosen song and the playlist's song, not Private")
        XCTAssertFalse(b.tracks.first { $0.title == "A One" }!.liked, "the sender's likes stay theirs")
        XCTAssertEqual(b.livePlaylists.map(\.name), ["Road trip"])
        XCTAssertEqual(Set(a.tracks.map(\.title)), ["A One", "A Two", "Private"], "nothing came back")
        let priv = await local.key(of: a.tracks.first { $0.title == "Private" }!)!
        do { try await api.download(priv, to: FileManager.default.temporaryDirectory.appendingPathComponent("x.wav")); XCTFail("unshared song served") }
        catch let e as SyncError { XCTAssertEqual(e.status, 404) }
    }

    /// Both phones have the same two songs with different covers: each newer cover crosses over.
    func testTheNewestCoverWinsBothWays() async throws {
        let a = try await phone("a", songs: [("Shared One", "Ann", false), ("Shared Two", "Ann", false)])
        let b = Library(root: FileManager.default.temporaryDirectory.appendingPathComponent("b-\(UUID().uuidString)"))
        for t in a.tracks {   // same files on B
            try FileManager.default.copyItem(at: a.url(of: t), to: b.musicDir.appendingPathComponent(t.file))
            let added = await Importer(library: b).add(existing: t.file); XCTAssertTrue(added)
        }
        let one = { (l: Library) in l.tracks.first { $0.title == "Shared One" }!.id }, two = { (l: Library) in l.tracks.first { $0.title == "Shared Two" }!.id }
        let img = { (n: UInt8) in Data([0x89, 0x50, 0x4E, 0x47] + [UInt8](repeating: n, count: 30)) }
        a.setArt(one(a), data: img(1), at: 2000); b.setArt(one(b), data: img(2), at: 1000)   // A changed song one later
        a.setArt(two(a), data: img(3), at: 500); b.setArt(two(b), data: img(4), at: 900)     // B changed song two later
        let host = PhoneHost(local: IOSSyncLocal(library: a), name: "A", mode: .merge)
        let port = try await start(host)
        defer { host.stop() }
        let (token, _) = try await SyncAPI(host: "127.0.0.1", port: port, token: nil).pair(code: host.code, device: "B")
        _ = try await SyncEngine(api: SyncAPI(host: "127.0.0.1", port: port, token: token), local: IOSSyncLocal(library: b)).run()
        let art = { (l: Library, id: String) in try Data(contentsOf: l.artURL(of: l.track(id)!)!) }
        XCTAssertEqual(try art(b, one(b)), img(1), "B took A's newer cover"); XCTAssertEqual(b.track(one(b))?.artAt, 2000)
        XCTAssertEqual(try art(a, two(a)), img(4), "A took B's newer cover"); XCTAssertEqual(a.track(two(a))?.artAt, 900)
    }
}
