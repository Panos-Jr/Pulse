import Foundation

struct SyncError: LocalizedError {
    let message: String; let status: Int
    var errorDescription: String? { message }
}

/// HTTP client for the Pulse hub on your computer (desktop sync.js). Everything but hello/pair carries the device token.
struct SyncAPI: Sendable {
    let host: String
    let port: Int
    var token: String?

    private var base: String { "http://\(host.contains(":") ? "[\(host)]" : host):\(port)/api/" }
    private static let session: URLSession = {
        let c = URLSessionConfiguration.default
        c.httpMaximumConnectionsPerHost = 6   // the engine moves several songs at once over kept-open connections
        c.timeoutIntervalForRequest = 60
        c.timeoutIntervalForResource = 60 * 60
        c.waitsForConnectivity = false
        return URLSession(configuration: c)
    }()

    private func request(_ path: String, _ method: String = "GET", timeout: TimeInterval = 15) -> URLRequest {
        let enc = path.addingPercentEncoding(withAllowedCharacters: .urlPathAllowed) ?? path
        var r = URLRequest(url: URL(string: base + enc)!, timeoutInterval: timeout)
        r.httpMethod = method
        if let token { r.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization") }
        return r
    }
    private func check(_ data: Data, _ res: URLResponse) throws -> Data {
        let code = (res as? HTTPURLResponse)?.statusCode ?? 0
        guard (200..<300).contains(code) else {
            let msg = (try? JSONDecoder().decode([String: String].self, from: data))?["error"]
            throw SyncError(message: msg ?? (code == 401 ? "This phone isn't paired any more" : "Your computer answered \(code)"), status: code)
        }
        return data
    }
    private func send<T: Decodable>(_ r: URLRequest, as: T.Type) async throws -> T {
        let (d, res) = try await Self.session.data(for: r)
        return try JSONDecoder().decode(T.self, from: try check(d, res))
    }
    private func post<T: Decodable>(_ path: String, _ body: some Encodable, timeout: TimeInterval = 60, as t: T.Type) async throws -> T {
        var r = request(path, "POST", timeout: timeout)
        r.setValue("application/json", forHTTPHeaderField: "Content-Type")
        r.httpBody = try JSONEncoder().encode(body)
        return try await send(r, as: t)
    }

    /// `kind` is "phone" for a phone hosting a session, whose `mode` is "merge" or "send".
    struct Hello: Decodable { var app: String; var protocol_: Int?; var name: String; var version: String?; var features: [String]?; var kind: String?; var mode: String?
        enum CodingKeys: String, CodingKey { case app, protocol_ = "protocol", name, version, features, kind, mode } }
    func hello() async throws -> Hello {
        let h = try await send(request("hello", timeout: 5), as: Hello.self)
        guard h.app == "pulse" else { throw SyncError(message: "That isn't Pulse", status: 0) }
        return h
    }
    /// Returns (token, computer name).
    func pair(code: String, device: String) async throws -> (String, String) {
        struct Body: Encodable { let code: String; let device: String }
        struct Res: Decodable { let token: String; let name: String }
        let r = try await post("pair", Body(code: code, device: device), timeout: 15, as: Res.self)
        return (r.token, r.name)
    }
    /// Asks the computer to prove it holds this phone's pairing, without sending the token. Returns the computer's name.
    func verify(token: String) async throws -> String {
        struct Body: Encodable { let id: String; let nonce: String }
        struct Res: Decodable { let name: String; let proof: String }
        let nonce = (0..<16).map { _ in String(format: "%02x", UInt8.random(in: 0...255)) }.joined()
        var probe = self; probe.token = nil
        let r = try await probe.post("verify", Body(id: SyncRules.deviceId(token: token), nonce: nonce), timeout: 5, as: Res.self)
        guard r.proof == SyncRules.verifyProof(token: token, nonce: nonce) else { throw SyncError(message: "That isn't the computer this phone paired with", status: 0) }
        return r.name
    }
    /// lite: the song list without lyrics text (hubs that don't know "lite" ignore it and send everything).
    /// Answers come gzip'd when the hub can; URLSession unzips them.
    func manifest(lite: Bool = false) async throws -> Manifest {
        var r = request("manifest", timeout: 120)
        if lite { r.url = URL(string: base + "manifest?lite=1") }
        return try await send(r, as: Manifest.self)
    }

    /// Streams a song to a temp file (no memory spike for long mixes).
    func download(_ key: String, to dest: URL) async throws {
        let (tmp, res) = try await Self.session.download(for: request("file/\(key)", timeout: 60))
        _ = try check(Data(), res)
        try? FileManager.default.removeItem(at: dest)
        try FileManager.default.moveItem(at: tmp, to: dest)
    }
    func downloadArt(_ key: String, to dest: URL) async -> Bool {
        guard let (d, res) = try? await Self.session.data(for: request("art/\(key)")),
              (res as? HTTPURLResponse)?.statusCode == 200, !d.isEmpty else { return false }
        return (try? d.write(to: dest)) != nil
    }
    func upload(_ t: WireTrack, file: URL) async throws {
        struct Meta: Encodable { let title: String; let artist: String; let album: String?; let durationMs: Int64; let ext: String; let hash: String? }
        var r = request("file/\(t.key)", "PUT", timeout: 120)
        let meta = try JSONEncoder().encode(Meta(title: t.title, artist: t.artist, album: t.album, durationMs: t.durationMs, ext: t.ext, hash: t.hash))
        r.setValue(meta.base64EncodedString(), forHTTPHeaderField: "X-Pulse-Meta")
        r.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
        let (d, res) = try await Self.session.upload(for: r, fromFile: file)
        _ = try check(d, res)
    }
    /// artAt: when this cover was chosen (the other side keeps whichever is newest).
    func uploadArt(_ key: String, data: Data, mime: String, artAt: Int64 = 0) async throws {
        var r = request("art/\(key)", "PUT")
        r.setValue(mime, forHTTPHeaderField: "Content-Type")
        if artAt > 0 { r.setValue(String(artAt), forHTTPHeaderField: "X-Pulse-Art-At") }
        let (d, res) = try await Self.session.upload(for: r, from: data)
        _ = try check(d, res)
    }
    func merge(tracks: [WireMeta], playlists: [WirePlaylist], removed: [Removal] = []) async throws -> MergeResult {
        struct Body: Encodable { let tracks: [WireMeta]; let playlists: [WirePlaylist]; let removed: [Removal] }
        return try await post("merge", Body(tracks: tracks, playlists: playlists, removed: removed), timeout: 120, as: MergeResult.self)
    }

    /// Tells a hosting phone the session is over (it shows the result and closes).
    func done(received: Int, sent: Int) async {
        struct Body: Encodable { let received: Int; let sent: Int }
        struct Ok: Decodable { var ok: Bool? }
        _ = try? await post("done", Body(received: received, sent: sent), timeout: 5, as: Ok.self)
    }

    // Remote downloads & search: run by the computer's downloader.
    struct Queued: Decodable { var ok: Bool; var id: String?; var duplicate: Bool? }
    func requestDownload(_ url: String, label: String? = nil) async throws -> Queued {
        struct Body: Encodable { let url: String; let label: String? }
        return try await post("download", Body(url: url, label: label), timeout: 20, as: Queued.self)
    }
    func jobs() async throws -> [RemoteJob] {
        struct Res: Decodable { var jobs: [RemoteJob] }
        return try await send(request("jobs", timeout: 10), as: Res.self).jobs
    }
    func search(_ q: String, source: String) async throws -> [SearchHit] {
        struct Body: Encodable { let q: String; let source: String }
        struct Res: Decodable { var results: [SearchHit] }
        return try await post("search", Body(q: q, source: source), timeout: 60, as: Res.self).results
    }
}
