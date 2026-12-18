import Foundation

/// Milliseconds since 1970: the same clock the other Pulse apps use for sync stamps.
func nowMs() -> Int64 { Int64(Date().timeIntervalSince1970 * 1000) }

enum LyricsState: Int, Codable { case notFetched = 0, found = 1, notFound = 2 }

enum Origin: String, Codable {
    /// Picked from the Files app (copied into Pulse's folder).
    case imported
    /// Received from Pulse on your computer (downloads land here too).
    case synced
}

struct Track: Codable, Identifiable, Hashable {
    var id: String
    var title: String
    var artist: String
    var album: String? = nil
    var durationMs: Int64 = 0
    /// File name inside the Pulse folder (Documents/Pulse, visible in the Files app).
    var file: String
    /// Cover art file name inside Application Support/Art.
    var art: String? = nil
    var addedAt: Int64 = nowMs()
    var origin: Origin = .imported
    var lyricsSynced: String? = nil
    var lyricsPlain: String? = nil
    var lyricsState: LyricsState = .notFetched
    var lyricsAt: Int64 = 0
    var lyricsOffsetMs: Int64 = 0
    var liked: Bool = false
    var likedAt: Int64 = 0
    var plays: Int = 0
    /// Identity shared with the other Pulse apps (see SyncRules).
    var syncKey: String? = nil
    /// When the cover was last found online or picked (ms; nil = never). Optional so libraries saved by 1.2 still load.
    var artAt: Int64? = nil
    /// Fingerprint of the file's content (cached; recomputed when the size changes) so the same file matches on every device.
    var contentHash: String? = nil
    var hashSize: Int64? = nil

    var hasLyrics: Bool { lyricsSynced != nil || lyricsPlain != nil }
}

/// A playlist. A deleted playlist stays as a tombstone (`deletedAt`) so the deletion reaches your computer.
struct Playlist: Codable, Identifiable, Hashable {
    var id: String
    var name: String
    var trackIds: [String] = []
    var createdAt: Int64 = nowMs()
    var updatedAt: Int64 = nowMs()
    var deletedAt: Int64? = nil

    static func new(_ name: String, ids: [String] = []) -> Playlist {
        Playlist(id: "pl_" + String(nowMs(), radix: 36) + String(Int.random(in: 1000...9999)), name: name, trackIds: ids)
    }
}
