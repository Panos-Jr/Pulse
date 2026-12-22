import Foundation
import Network

/// A phone hosting a phone-to-phone session: a small HTTP server speaking the desktop hub's protocol
/// (hello, pair, manifest, file and art GET/PUT, merge, done), so the other phone (iPhone or Android) runs its
/// normal SyncEngine against it. One guest per session, a fresh 6-digit code, and it ends when the guest is done.
/// iOS only keeps it running while Pulse is open on screen.
///
/// merge: both phones end up with everything (likes, lyrics, playlists: newest wins).
/// send: only the chosen songs/playlists go to the guest; nothing comes back and likes/plays stay separate.
@MainActor
final class PhoneHost {
    enum Mode: String { case merge, send }
    struct Selection { var keys: Set<String>; var playlistIds: Set<String> }
    enum Event: Equatable { case ready(port: Int), joined(String), activity(String), finished(received: Int, sent: Int), failed(String) }

    let name: String
    let mode: Mode
    let code = String(Int.random(in: 100_000...999_999))
    private let local: SyncLocal
    private let selection: Selection?
    private let onEvent: (Event) -> Void
    private var listener: NWListener?
    private var token: String?
    private var guest: String?
    private var tries = 0
    private var shared: Set<String>? = nil
    private var known = Set<String>()
    private var gotFiles = 0, servedFiles = 0
    private(set) var finished = false
    private(set) var port = 0

    init(local: SyncLocal, name: String, mode: Mode, selection: Selection? = nil, onEvent: @escaping (Event) -> Void = { _ in }) {
        self.local = local; self.name = name; self.mode = mode; self.selection = selection; self.onEvent = onEvent
    }

    /// Starts listening (any free port) and advertises the session on the Wi-Fi as `_pulse-share._tcp`.
    func start(advertise: Bool = true) throws {
        let l = try NWListener(using: .tcp, on: .any)
        if advertise { l.service = NWListener.Service(name: name, type: Discovery.shareType) }
        l.stateUpdateHandler = { [weak self] st in
            Task { @MainActor in
                guard let self else { return }
                switch st {
                case .ready: self.port = Int(l.port?.rawValue ?? 0); self.onEvent(.ready(port: self.port))
                case .failed(let e): self.onEvent(.failed(e.localizedDescription))
                default: break
                }
            }
        }
        l.newConnectionHandler = { [weak self] c in
            c.start(queue: .global(qos: .userInitiated))
            Task { @MainActor in await self?.serve(c) }
        }
        l.start(queue: .global(qos: .userInitiated))
        listener = l
    }
    func stop() { listener?.cancel(); listener = nil }

    // MARK: HTTP plumbing
    struct Request { var method: String; var path: String; var headers: [String: String]; var body = Data(); var file: URL? = nil; var length = 0 }
    enum Response { case json(Int, Data); case file(URL, String); case data(Data, String) }
    struct Fail: Error { let status: Int; let message: String }

    private nonisolated func receive(_ c: NWConnection) async throws -> Data? {
        try await withCheckedThrowingContinuation { cont in
            c.receive(minimumIncompleteLength: 1, maximumLength: 256 * 1024) { data, _, complete, error in
                if let error { cont.resume(throwing: error) }
                else if let data, !data.isEmpty { cont.resume(returning: data) }
                else { cont.resume(returning: complete ? nil : Data()) }
            }
        }
    }
    private nonisolated func send(_ c: NWConnection, _ d: Data) async throws {
        try await withCheckedThrowingContinuation { (cont: CheckedContinuation<Void, Error>) in
            c.send(content: d, completion: .contentProcessed { e in if let e { cont.resume(throwing: e) } else { cont.resume() } })
        }
    }

    /// One connection, many requests (keep-alive): a new connection per song costs a round trip and a slow start.
    /// Connections are served at the same time (each waits on the network, not on the others).
    private func serve(_ c: NWConnection) async {
        defer { c.cancel() }
        var buf = Data()   // bytes received but not used yet (the start of the next request)
        while true {
            do {
                var headerEnd = buf.range(of: Data("\r\n\r\n".utf8))
                while headerEnd == nil {
                    guard let d = try await receive(c) else { return }
                    buf.append(d)
                    headerEnd = buf.range(of: Data("\r\n\r\n".utf8))
                    if buf.count > 64 * 1024 && headerEnd == nil { return }
                }
                let head = String(decoding: buf[..<headerEnd!.lowerBound], as: UTF8.self).components(separatedBy: "\r\n")
                let first = head[0].split(separator: " ").map(String.init)
                guard first.count >= 2 else { return }
                var headers: [String: String] = [:]
                for h in head.dropFirst() { if let i = h.firstIndex(of: ":") { headers[h[..<i].lowercased()] = h[h.index(after: i)...].trimmingCharacters(in: .whitespaces) } }
                var req = Request(method: first[0], path: String(first[1].split(separator: "?")[0]), headers: headers)
                req.length = Int(headers["content-length"] ?? "") ?? 0
                var rest = Data(buf[headerEnd!.upperBound...])
                // bodies: songs stream to a temp file, everything else (JSON) stays in memory
                if req.method == "PUT" {
                    let url = local.tempFile("part")
                    FileManager.default.createFile(atPath: url.path, contents: nil)
                    let fh = try FileHandle(forWritingTo: url)
                    var got = min(rest.count, req.length)
                    try fh.write(contentsOf: rest.prefix(req.length)); rest = Data(rest.dropFirst(req.length))
                    while got < req.length, let d = try await receive(c) {
                        let take = min(d.count, req.length - got)
                        try fh.write(contentsOf: d.prefix(take)); got += take
                        if take < d.count { rest.append(d.dropFirst(take)) }
                    }
                    try fh.close()
                    req.file = url
                } else {
                    guard req.length <= 64 * 1024 * 1024 else { throw Fail(status: 413, message: "Too large") }
                    while rest.count < req.length, let d = try await receive(c) { rest.append(d) }
                    req.body = Data(rest.prefix(req.length)); rest = Data(rest.dropFirst(req.length))
                }
                buf = rest
                defer { if let f = req.file { try? FileManager.default.removeItem(at: f) } }
                let res: Response
                do { res = try await route(req) } catch let f as Fail { res = .json(f.status, Self.json(["error": f.message])) }
                try await respond(c, res)
                if headers["connection"]?.lowercased() == "close" || finished { return }
            } catch {
                try? await respond(c, .json(500, Self.json(["error": "\(error.localizedDescription)"])))
                return
            }
        }
    }

    private func respond(_ c: NWConnection, _ r: Response) async throws {
        func head(_ status: Int, _ type: String, _ len: Int) -> Data {
            Data("HTTP/1.1 \(status) \(status < 400 ? "OK" : "Error")\r\nContent-Type: \(type)\r\nContent-Length: \(len)\r\nConnection: keep-alive\r\n\r\n".utf8)
        }
        switch r {
        case let .json(s, d): try await send(c, head(s, "application/json", d.count) + d)
        case let .data(d, mime): try await send(c, head(200, mime, d.count) + d)
        case let .file(url, mime):
            let fh = try FileHandle(forReadingFrom: url)
            defer { try? fh.close() }
            let size = Int(try fh.seekToEnd()); try fh.seek(toOffset: 0)
            try await send(c, head(200, mime, size))
            while let chunk = try fh.read(upToCount: 256 * 1024), !chunk.isEmpty { try await send(c, chunk) }
        }
    }

    static func json(_ o: Any) -> Data { (try? JSONSerialization.data(withJSONObject: o)) ?? Data("{}".utf8) }
    private static func ok() -> Response { .json(200, json(["ok": true])) }
    private func encode<T: Encodable>(_ v: T) -> Response { .json(200, (try? JSONEncoder().encode(v)) ?? Data("{}".utf8)) }

    // MARK: routes
    private func route(_ r: Request) async throws -> Response {
        let parts = r.path.split(separator: "/").map(String.init)
        guard parts.first == "api", parts.count >= 2 else { throw Fail(status: 404, message: "Unknown route") }
        let what = parts[1], arg = parts.count > 2 ? parts[2].removingPercentEncoding : nil
        switch (r.method, what) {
        case ("GET", "hello"):
            return .json(200, Self.json(["app": "pulse", "protocol": 1, "name": name, "kind": "phone", "mode": mode.rawValue, "features": [String]()]))
        case ("POST", "pair"): return try pair(r)
        default: break
        }
        if finished { throw Fail(status: 410, message: "This session has ended") }
        guard let token, r.headers["authorization"] == "Bearer \(token)" else { throw Fail(status: 401, message: "Not paired") }
        switch (r.method, what) {
        case ("GET", "manifest"): return encode(await manifest())
        case ("GET", "file"):
            guard let key = arg, allowed(key), let url = local.audioFile(key) else { throw Fail(status: 404, message: "Unknown song") }
            servedFiles += 1; onEvent(.activity("Sending songs…"))
            return .file(url, "application/octet-stream")
        case ("GET", "art"):
            guard let key = arg, allowed(key), let (d, mime) = local.art(key) else { throw Fail(status: 404, message: "No art") }
            return .data(d, mime)
        case ("PUT", "file"): return try receiveFile(r, key: arg)
        case ("PUT", "art"):
            guard mode == .merge, let key = arg, let f = r.file else { throw Fail(status: 403, message: "This session only sends songs") }
            local.attachArt(key, art: f, artAt: Int64(r.headers["x-pulse-art-at"] ?? "") ?? 0)
            return Self.ok()
        case ("POST", "merge"): return try await merge(r)
        case ("POST", "done"):
            finished = true
            onEvent(.finished(received: gotFiles, sent: servedFiles))
            return Self.ok()
        default: throw Fail(status: 404, message: "Unknown route")
        }
    }

    private func pair(_ r: Request) throws -> Response {
        let b = (try? JSONSerialization.jsonObject(with: r.body)) as? [String: Any] ?? [:]
        if guest != nil { throw Fail(status: 409, message: "Another phone already joined this session") }
        if tries >= 8 { throw Fail(status: 429, message: "Too many wrong codes. Start a new session.") }
        guard ((b["code"] as? String) ?? "").filter(\.isNumber) == code else { tries += 1; throw Fail(status: 403, message: "Wrong code") }
        let t = (0..<32).map { _ in String(format: "%02x", UInt8.random(in: 0...255)) }.joined()
        token = t; guest = String(((b["device"] as? String) ?? "A phone").prefix(80))
        onEvent(.joined(guest!))
        return .json(200, Self.json(["token": t, "name": name]))
    }

    private func allowed(_ key: String) -> Bool { mode == .merge || shared?.contains(key) == true }

    private struct ManifestOut: Encodable { var name: String; var `protocol` = 1; var tracks: [WireTrack]; var playlists: [WirePlaylist]; var removed: [Removal]? }
    private func manifest() async -> ManifestOut {
        var tracks = await local.tracks()
        var lists = local.playlists()
        known = Set(tracks.map(\.key))   // keys and content hashes this phone has
        for t in tracks { if let h = t.hash { known.insert(h) } }
        if mode == .send {
            let sel = selection ?? Selection(keys: [], playlistIds: [])
            lists = lists.filter { sel.playlistIds.contains($0.id) && $0.deletedAt == nil }
            let keys = sel.keys.union(lists.flatMap(\.keys))
            // only the chosen songs, and none of this phone's likes or play counts
            tracks = tracks.filter { keys.contains($0.key) }.map { var t = $0; t.liked = false; t.likedAt = 0; t.plays = 0; return t }
            let have = Set(tracks.map(\.key))
            lists = lists.map { var p = $0; p.keys = p.keys.filter(have.contains); return p }
            shared = have
        }
        onEvent(.activity("Comparing libraries…"))
        return ManifestOut(name: name, tracks: tracks, playlists: lists, removed: mode == .merge ? local.removed() : nil)
    }

    private struct UploadMeta: Decodable { var title: String?; var artist: String?; var album: String?; var durationMs: Int64?; var ext: String?; var hash: String? }
    private func receiveFile(_ r: Request, key: String?) throws -> Response {
        guard mode == .merge else { throw Fail(status: 403, message: "This session only sends songs") }
        guard let key, key.range(of: #"^[\w-]{3,120}$"#, options: .regularExpression) != nil, let file = r.file else { throw Fail(status: 400, message: "Bad key") }
        let size = (try? FileManager.default.attributesOfItem(atPath: file.path)[.size] as? Int) ?? 0
        guard size == r.length, size > 0 else { throw Fail(status: 400, message: "Upload was cut off") }
        let meta = (r.headers["x-pulse-meta"].flatMap { Data(base64Encoded: $0) }).flatMap { try? JSONDecoder().decode(UploadMeta.self, from: $0) }
        var ext = (meta?.ext ?? "m4a").lowercased()
        if ext.range(of: #"^[a-z0-9]{1,5}$"#, options: .regularExpression) == nil { ext = "m4a" }
        let hash: String? = meta?.hash
        let sameFileHere = hash.map { known.contains($0) } ?? false
        if !sameFileHere, known.insert(key).inserted {
            if let hash { known.insert(hash) }
            let audio = local.tempFile(ext)
            try FileManager.default.moveItem(at: file, to: audio)
            let t = WireTrack(key: key, title: String((meta?.title ?? "Unknown").prefix(300)), artist: String((meta?.artist ?? "Unknown artist").prefix(300)),
                              album: meta?.album, durationMs: meta?.durationMs ?? 0, ext: ext, size: Int64(size), hash: meta?.hash)
            do { try local.saveIncoming(t, audio: audio, art: nil) } catch { known.remove(key); try? FileManager.default.removeItem(at: audio); throw error }
            gotFiles += 1; onEvent(.activity("Receiving songs…"))
        }
        return Self.ok()
    }

    private struct MergeIn: Decodable { var tracks: [WireMeta]?; var playlists: [WirePlaylist]?; var removed: [Removal]? }
    private struct MergeOut: Encodable { var tracks: [WireMeta]; var playlists: [WirePlaylist]; var removed: [Removal]? }
    private func merge(_ r: Request) async throws -> Response {
        guard let b = try? JSONDecoder().decode(MergeIn.self, from: r.body) else { throw Fail(status: 400, message: "Bad request") }
        guard mode == .merge else { return encode(MergeOut(tracks: [], playlists: [])) }   // a "send" guest shouldn't merge
        // songs removed on the other phone are removed here too (and the other way round, via the answer)
        let before: [WireTrack] = await local.tracks()
        let all: [Removal] = SyncRules.mergeRemoved(local.removed(), b.removed ?? [])
        await local.applyRemoved(all.filter { SyncRules.stillRemoved($0, before) })
        let mine = Dictionary(await local.tracks().map { ($0.key, $0.meta) }, uniquingKeysWith: { a, _ in a })
        let merged = (b.tracks ?? []).compactMap { t in mine[t.key].map { SyncRules.mergeMeta($0, t) } }
        local.applyMeta(merged)
        let lists = SyncRules.mergePlaylists(local.playlists(), b.playlists ?? [])
        local.applyPlaylists(lists)
        onEvent(.activity("Merging likes, lyrics & playlists…"))
        return encode(MergeOut(tracks: merged, playlists: lists, removed: local.removed()))
    }
}

/// This phone's IPv4 addresses (shown so the other phone can type one if discovery doesn't find it).
func localIPv4Addresses() -> [String] {
    var out: [String] = []
    var ifs: UnsafeMutablePointer<ifaddrs>?
    guard getifaddrs(&ifs) == 0, let first = ifs else { return [] }
    defer { freeifaddrs(ifs) }
    for p in sequence(first: first, next: { $0.pointee.ifa_next }) {
        let i = p.pointee
        guard let sa = i.ifa_addr, sa.pointee.sa_family == UInt8(AF_INET), (Int32(i.ifa_flags) & IFF_LOOPBACK) == 0, (Int32(i.ifa_flags) & IFF_UP) != 0 else { continue }
        var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
        if getnameinfo(sa, socklen_t(sa.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 {
            let s = String(cString: host)
            if !s.hasPrefix("169.254.") { out.append(s) }
        }
    }
    return out
}
