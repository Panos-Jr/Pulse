import CryptoKit
import Foundation

/// The sync rules shared by every Pulse app (desktop syncCore.js, Android SyncRules.kt). Same algorithm, same test fixtures.
enum SyncRules {
    static let chunk = 256 * 1024

    /// Content fingerprint: SHA-1 of the whole file (≤512 KiB) or its first+last 256 KiB, then the size as text.
    static func contentKey(_ url: URL) throws -> String {
        let h = try FileHandle(forReadingFrom: url)
        defer { try? h.close() }
        let size = Int(try h.seekToEnd())
        var sha = Insecure.SHA1()
        try h.seek(toOffset: 0)
        if size <= 2 * chunk {
            sha.update(data: try h.read(upToCount: size) ?? Data())
        } else {
            sha.update(data: try h.read(upToCount: chunk) ?? Data())
            try h.seek(toOffset: UInt64(size - chunk))
            sha.update(data: try h.read(upToCount: chunk) ?? Data())
        }
        sha.update(data: Data(String(size).utf8))
        let hex = sha.finalize().map { String(format: "%02x", $0) }.joined()
        return "C_" + hex.prefix(24)
    }

    private static let downloadKey = try! NSRegularExpression(pattern: #"^(Youtube|Soundcloud|Bandcamp|Vimeo|Generic|[A-Z][A-Za-z]+)_[\w-]+$"#)
    static func isSourceKey(_ k: String?) -> Bool {
        guard let k, !k.hasPrefix("C_"), !k.hasPrefix("Local_"), !k.hasPrefix("Sync_") else { return false }
        return downloadKey.firstMatch(in: k, range: NSRange(location: 0, length: (k as NSString).length)) != nil
    }
    static func sha256Hex(_ s: String) -> String { SHA256.hash(data: Data(s.utf8)).map { String(format: "%02x", $0) }.joined() }
    /// Non-secret id the hub uses to find this phone's pairing: first 32 hex of sha256(sha256(token)).
    static func deviceId(token: String) -> String { String(sha256Hex(sha256Hex(token)).prefix(32)) }
    /// What only the real hub (which stores sha256(token)) can answer to a nonce.
    static func verifyProof(token: String, nonce: String) -> String {
        let key = SymmetricKey(data: Data(sha256Hex(token).utf8))
        return HMAC<SHA256>.authenticationCode(for: Data("pulse-verify:\(nonce)".utf8), using: key).map { String(format: "%02x", $0) }.joined()
    }

    /// Local track id for a song received from the computer.
    static func idForKey(_ key: String) -> String { isSourceKey(key) ? key : "Sync_" + key }

    /// Newest wins per field group; an unstamped "no lyrics" never beats real lyrics.
    static func mergeMeta(_ a: WireMeta, _ b: WireMeta) -> WireMeta {
        let like = b.likedAt > a.likedAt ? b : a
        var lyr = b.lyricsAt > a.lyricsAt ? b : a
        let other = lyr == a ? b : a
        if !lyr.hasLyrics && other.hasLyrics && !(lyr.lyricsAt > 0) { lyr = other }
        return WireMeta(key: a.key, liked: like.liked, likedAt: like.likedAt,
                        lyricsSynced: lyr.lyricsSynced, lyricsPlain: lyr.lyricsPlain,
                        lyricsOffsetMs: lyr.lyricsOffsetMs, lyricsAt: lyr.lyricsAt, plays: max(a.plays, b.plays))
    }

    /// Removed songs: newest removal per key wins; at most maxRemoved are kept (newest first). Same as syncCore.js.
    static let maxRemoved = 5000
    static func mergeRemoved(_ a: [Removal], _ b: [Removal]) -> [Removal] {
        var m: [String: Int64] = [:]
        for r in a + b where !r.key.isEmpty && r.at > 0 { m[r.key] = max(m[r.key] ?? 0, r.at) }
        var out: [Removal] = m.map { Removal(key: $0.key, at: $0.value) }
        out.sort { x, y in x.at != y.at ? x.at > y.at : x.key < y.key }
        return Array(out.prefix(maxRemoved))
    }
    /// A removal stops counting once that song was added again after it.
    static func stillRemoved(_ r: Removal, _ copies: [WireTrack]) -> Bool {
        for c in copies where c.key == r.key { if let at = c.addedAt, at > r.at { return false } }
        return true
    }

    /// Newest change (edit or deletion) wins; deletions stay as tombstones.
    static func mergePlaylists(_ local: [WirePlaylist], _ remote: [WirePlaylist]) -> [WirePlaylist] {
        func stamp(_ p: WirePlaylist) -> Int64 { max(p.updatedAt, p.deletedAt ?? 0) }
        var out = Dictionary(local.map { ($0.id, $0) }, uniquingKeysWith: { a, _ in a })
        for r in remote { if let l = out[r.id], stamp(r) <= stamp(l) { continue }; out[r.id] = r }
        return out.values.sorted { $0.createdAt < $1.createdAt }
    }
}

// MARK: wire types (JSON, same field names as the hub)

struct WireTrack: Codable, Equatable {
    var key: String
    var title: String
    var artist: String
    var album: String?
    var durationMs: Int64 = 0
    var ext: String
    var size: Int64 = 0
    var hasArt: Bool = false
    var liked: Bool = false
    var likedAt: Int64 = 0
    var plays: Int = 0
    var lyricsSynced: String?
    var lyricsPlain: String?
    var lyricsOffsetMs: Int64 = 0
    var lyricsAt: Int64 = 0
    /// When the cover was last changed (nil from hubs older than 1.3); the newest cover wins.
    var artAt: Int64? = nil
    /// Content fingerprint of the file, so the same file matches on every device whatever its key (nil from old versions).
    var hash: String? = nil
    /// When this device got the song; a removal made before that no longer applies to it.
    var addedAt: Int64? = nil

    var meta: WireMeta { WireMeta(key: key, liked: liked, likedAt: likedAt, lyricsSynced: lyricsSynced, lyricsPlain: lyricsPlain, lyricsOffsetMs: lyricsOffsetMs, lyricsAt: lyricsAt, plays: plays) }
}

/// The part of a song that merges (likes, lyrics, plays).
struct WireMeta: Codable, Equatable {
    var key: String
    var liked: Bool = false
    var likedAt: Int64 = 0
    var lyricsSynced: String?
    var lyricsPlain: String?
    var lyricsOffsetMs: Int64 = 0
    var lyricsAt: Int64 = 0
    var plays: Int = 0
    /// Lite merge: the lyrics version this phone has, so the hub only sends text it lacks.
    var lyricsKnownAt: Int64? = nil
    /// In a lite merge answer: the phone's lyrics are still the newest; keep them (the text was left out).
    var lyricsSame: Bool? = nil
    var hasLyrics: Bool { (lyricsSynced?.isEmpty == false) || (lyricsPlain?.isEmpty == false) }

    init(key: String, liked: Bool = false, likedAt: Int64 = 0, lyricsSynced: String? = nil, lyricsPlain: String? = nil, lyricsOffsetMs: Int64 = 0, lyricsAt: Int64 = 0, plays: Int = 0) {
        self.key = key; self.liked = liked; self.likedAt = likedAt; self.lyricsSynced = lyricsSynced
        self.lyricsPlain = lyricsPlain; self.lyricsOffsetMs = lyricsOffsetMs; self.lyricsAt = lyricsAt; self.plays = plays
    }
    // Missing numbers decode as 0 (older hubs / partial objects)
    init(from d: Decoder) throws {
        let c = try d.container(keyedBy: CodingKeys.self)
        key = try c.decode(String.self, forKey: .key)
        liked = try c.decodeIfPresent(Bool.self, forKey: .liked) ?? false
        likedAt = try c.decodeIfPresent(Int64.self, forKey: .likedAt) ?? 0
        lyricsSynced = try c.decodeIfPresent(String.self, forKey: .lyricsSynced)
        lyricsPlain = try c.decodeIfPresent(String.self, forKey: .lyricsPlain)
        lyricsOffsetMs = try c.decodeIfPresent(Int64.self, forKey: .lyricsOffsetMs) ?? 0
        lyricsAt = try c.decodeIfPresent(Int64.self, forKey: .lyricsAt) ?? 0
        plays = try c.decodeIfPresent(Int.self, forKey: .plays) ?? 0
        lyricsSame = try c.decodeIfPresent(Bool.self, forKey: .lyricsSame)
    }
}

struct WirePlaylist: Codable, Equatable {
    var id: String
    var name: String
    var keys: [String]
    var createdAt: Int64 = 0
    var updatedAt: Int64 = 0
    var deletedAt: Int64?
}

/// An address the computer can be reached on (`kind`: lan, tailscale, other).
struct RemoteAddress: Codable, Equatable, Hashable { var host: String; var port: Int; var kind: String? }
/// A song removed on some device; every device keeps the list so it doesn't come back.
struct Removal: Codable, Equatable, Hashable { var key: String; var at: Int64 }
/// removed is nil when the other side is an older version that doesn't pass removals on.
/// features: what the other side understands ("lite": lyrics text only when needed).
struct Manifest: Decodable { var name: String?; var addresses: [RemoteAddress]?; var tracks: [WireTrack]; var playlists: [WirePlaylist]; var removed: [Removal]?; var features: [String]? }
struct MergeResult: Decodable { var tracks: [WireMeta]; var playlists: [WirePlaylist]; var removed: [Removal]? }

/// A download running on the computer.
struct RemoteJob: Decodable, Identifiable, Equatable {
    var id: String
    var url: String?
    var label: String?
    var state: String
    var status: String?
    var progress: Double?
    var error: String?
    var saved: Int?
    var createdAt: Int64?
    /// Which paired computer runs it (filled in by the phone).
    var computerId: String?
    var computer: String?
    var isActive: Bool { state == "queued" || state == "running" }
}

/// A search hit found by the computer (YouTube / SoundCloud).
struct SearchHit: Decodable, Identifiable, Equatable {
    var id: String
    var key: String?
    var title: String
    var artist: String?
    var durationSec: Int?
    var url: String
    var thumbnail: String?
    var source: String?
}
