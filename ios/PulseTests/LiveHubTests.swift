import XCTest
@testable import Pulse

/// The real iOS sync code (SyncEngine + IOSSyncLocal + SyncAPI) against the desktop's actual Node hub.
/// CI starts `node desktop/scripts/sync-test-server.js` and passes TEST_RUNNER_PULSE_SYNC="port:code".
@MainActor
final class LiveHubTests: XCTestCase {
    func testFullSyncBothWaysAndRemoteDownloads() async throws {
        guard let env = ProcessInfo.processInfo.environment["PULSE_SYNC"] else {
            throw XCTSkip("set TEST_RUNNER_PULSE_SYNC=port:code to run against a live desktop hub")
        }
        let parts = env.split(separator: ":").map(String.init)
        let port = Int(parts[0])!, code = parts[1]
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("hub-\(UUID().uuidString)")
        let lib = Library(root: root)
        let local = IOSSyncLocal(library: lib)

        // a song that only the phone has, liked, in a phone-only playlist
        let name = "Phone Artist - Phone Song.wav"
        try Demo.wav(freq: 300, seconds: 2).write(to: lib.musicDir.appendingPathComponent(name))
        let added = await Importer(library: lib).add(existing: name)
        XCTAssertTrue(added)
        let mineId = try XCTUnwrap(lib.tracks.first?.id)
        lib.toggleLike(mineId)
        let pl = lib.createPlaylist("On The Go", ids: [mineId])

        // pairing: wrong code refused, unauthenticated requests refused
        let pub = SyncAPI(host: "127.0.0.1", port: port, token: nil)
        var hello: SyncAPI.Hello
        do { hello = try await pub.hello() } catch {
            print("hello failed once (\(error.localizedDescription)), retrying")
            try await Task.sleep(nanoseconds: 2_000_000_000)
            hello = try await pub.hello()
        }
        XCTAssertTrue(hello.name.hasPrefix("Pulse on"))
        XCTAssertEqual(Set(hello.features ?? []), ["download", "search", "gzip", "lite"])
        do { _ = try await pub.pair(code: code == "000000" ? "111111" : "000000", device: "x"); XCTFail("wrong code accepted") }
        catch let e as SyncError { XCTAssertEqual(e.status, 403) }
        let (token, computer) = try await pub.pair(code: code, device: "Test iPhone")
        do { _ = try await pub.manifest(); XCTFail("unauthenticated manifest") } catch let e as SyncError { XCTAssertEqual(e.status, 401) }
        let api = SyncAPI(host: "127.0.0.1", port: port, token: token)

        // verify: the hub proves it holds our pairing; a token it doesn't know gets nothing
        let verified = try await pub.verify(token: token)
        XCTAssertEqual(verified, computer)
        do { _ = try await pub.verify(token: "not-a-real-token"); XCTFail("unknown device verified") }
        catch let e as SyncError { XCTAssertEqual(e.status, 404) }

        // alternative addresses: paired address is dead (home IP while out), a typed one works
        let suite = UserDefaults(suiteName: "live-hub-\(UUID().uuidString)")!
        let slot = SyncManager.Computer(id: SyncRules.deviceId(token: token), host: "127.0.0.1", port: 9, name: computer)   // nothing listens on port 9
        suite.set(try JSONEncoder().encode([slot]), forKey: "sync.computers")
        let manager = SyncManager(library: Library(root: root.appendingPathComponent("m")), defaults: suite, tokens: [slot.id: token])
        XCTAssertFalse(manager.addAddress("not an address!", to: slot.id))
        XCTAssertTrue(manager.addAddress("http://127.0.0.1:\(port)/", to: slot.id))
        let connected = await manager.connect(slot.id, force: true)
        XCTAssertTrue(connected, "reached the computer through the added address")
        XCTAssertEqual(manager.computer(slot.id)?.port, port, "switched to the address that answered")
        XCTAssertEqual(manager.computer(slot.id)?.extra.map(\.id), ["127.0.0.1:9"], "the old address stays as an alternative")
        XCTAssertTrue(manager.canDownload)

        // first sync: 2 songs in, 1 out
        let r1 = try await SyncEngine(api: api, local: local).run()
        print("sync 1 with \(computer): \(r1.summary)")
        XCTAssertEqual(r1.received, 2); XCTAssertEqual(r1.sent, 1); XCTAssertEqual(r1.failed, 0)
        let desk = try XCTUnwrap(lib.track("Youtube_desk1"))
        XCTAssertEqual(desk.origin, .synced)
        XCTAssertGreaterThan((try FileManager.default.attributesOfItem(atPath: lib.url(of: desk).path)[.size] as? Int) ?? 0, 1000)
        XCTAssertEqual(desk.lyricsSynced, "[00:01.00]from the desktop")
        XCTAssertTrue(desk.liked)
        XCTAssertEqual(Set(lib.livePlaylists.map(\.name)), ["Desk Mix", "On The Go"])
        XCTAssertEqual(lib.livePlaylists.first { $0.name == "Desk Mix" }?.trackIds.first, "Youtube_desk1")

        let myKey = try XCTUnwrap(lib.track(mineId)?.syncKey)
        let m = try await api.manifest()
        XCTAssertEqual(m.tracks.count, 3)
        XCTAssertNotNil(m.addresses, "the computer lists its addresses for phones to learn")
        let up = try XCTUnwrap(m.tracks.first { $0.key == myKey })
        XCTAssertEqual(up.title, "Phone Song"); XCTAssertTrue(up.liked, "phone like reached the computer")
        XCTAssertEqual(m.playlists.first { $0.name == "On The Go" }?.keys, [myKey])

        // second sync: nothing to move
        let r2 = try await SyncEngine(api: api, local: local).run()
        XCTAssertEqual(r2.received, 0); XCTAssertEqual(r2.sent, 0)

        // phone edits (unlike, delete playlist) reach the computer
        lib.toggleLike("Youtube_desk1")
        lib.deletePlaylist(pl.id)
        _ = try await SyncEngine(api: api, local: local).run()
        let m3 = try await api.manifest()
        XCTAssertEqual(m3.tracks.first { $0.key == "Youtube_desk1" }?.liked, false)
        XCTAssertNotNil(m3.playlists.first { $0.id == pl.id }?.deletedAt)

        // remote downloads & search run on the computer
        let q = try await api.requestDownload("https://example.com/song", label: "Test Song")
        XCTAssertTrue(q.ok)
        do { _ = try await api.requestDownload("not a link"); XCTFail("bad link accepted") } catch let e as SyncError { XCTAssertEqual(e.status, 400) }
        let jobs = try await api.jobs()
        XCTAssertEqual(jobs.first?.state, "done")
        let hits = try await api.search("hello", source: "youtube")
        XCTAssertEqual(hits.first?.title, "hello (result)")
    }

    /// Two computers ("laptop" and "studio" hubs): after pairing both and syncing, every computer and the phone have everything.
    func testSeveralComputersEndUpTheSame() async throws {
        guard let env = ProcessInfo.processInfo.environment["PULSE_SYNC_MULTI"], env.contains(",") else {
            throw XCTSkip("set TEST_RUNNER_PULSE_SYNC_MULTI=port:code,port:code (two hubs)")
        }
        let hubs = env.split(separator: ",").map { $0.split(separator: ":").map(String.init) }
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("multi-\(UUID().uuidString)")
        let lib = Library(root: root)
        let suite = UserDefaults(suiteName: "multi-\(UUID().uuidString)")!
        let m = SyncManager(library: lib, defaults: suite, tokens: [:])   // tokens: [:] keeps this test out of the Keychain
        func settle() async throws {
            for _ in 0..<600 where m.syncing { try await Task.sleep(nanoseconds: 100_000_000) }
            XCTAssertFalse(m.syncing, "sync finished")
        }
        for h in hubs {
            try await m.pair(host: "127.0.0.1", port: Int(h[0])!, code: h[1])
            try await settle()
        }
        XCTAssertEqual(m.computers.map(\.name), ["Pulse on Laptop", "Pulse on Studio"])
        XCTAssertEqual(m.main?.name, "Pulse on Laptop")
        m.sync()
        try await Task.sleep(nanoseconds: 200_000_000)
        try await settle()
        print("multi: \(m.lastResult ?? "-") \(m.lastError ?? "")")
        XCTAssertNil(m.lastError)

        XCTAssertEqual(Set(lib.tracks.map(\.title)), ["Laptop Song", "Imported On Laptop", "Studio Song", "Imported On Studio"])
        for c in m.computers {
            let man = try await m.api(c).manifest()
            XCTAssertEqual(Set(man.tracks.map(\.title)), ["Laptop Song", "Imported On Laptop", "Studio Song", "Imported On Studio"], "\(c.name) has every song")
            XCTAssertEqual(Set(man.playlists.filter { $0.deletedAt == nil }.map(\.name)), ["Laptop Mix", "Studio Mix"], "\(c.name) has both playlists")
        }
        // main computer: download requests go to the first one that answers
        m.makeMain(m.computers[1].id)
        XCTAssertEqual(m.main?.name, "Pulse on Studio")
        let queued = try await m.requestDownload("https://example.com/song")
        XCTAssertTrue(queued)
        XCTAssertFalse(m.jobs.isEmpty)
        XCTAssertEqual(Set(m.jobs.compactMap(\.computer)), ["Pulse on Laptop", "Pulse on Studio"], "jobs from every computer, labelled")
        m.forget(m.computers[0].id)
        XCTAssertEqual(m.computers.map(\.name), ["Pulse on Laptop"])
    }
}
