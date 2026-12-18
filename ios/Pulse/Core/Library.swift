import Foundation
import Observation
import UIKit

/// The library: tracks + playlists in one JSON file (atomic writes), audio in Documents/Pulse.
@Observable @MainActor
final class Library {
    private(set) var tracks: [Track] = []
    private(set) var playlists: [Playlist] = []   // includes tombstones
    /// Songs removed here or on another device; passed on in every sync so they don't come back.
    private(set) var removed: [Removal] = []
    var livePlaylists: [Playlist] { playlists.filter { $0.deletedAt == nil } }

    let musicDir: URL
    let artDir: URL
    private let file: URL
    @ObservationIgnored private var saveTask: Task<Void, Never>?
    @ObservationIgnored private var byId: [String: Int] = [:]

    init(root: URL? = nil) {
        let fm = FileManager.default
        let docs = root ?? fm.urls(for: .documentDirectory, in: .userDomainMask)[0]
        let support = root?.appendingPathComponent("support") ?? fm.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        musicDir = docs.appendingPathComponent("Pulse", isDirectory: true)
        artDir = support.appendingPathComponent("Art", isDirectory: true)
        file = support.appendingPathComponent("library.json")
        for d in [musicDir, artDir, support] { try? fm.createDirectory(at: d, withIntermediateDirectories: true) }
        load()
    }

    private struct Saved: Codable { var tracks: [Track]; var playlists: [Playlist]; var removed: [Removal]? }

    private func load() {
        guard let data = try? Data(contentsOf: file) else { return }
        if let s = try? JSONDecoder().decode(Saved.self, from: data) {
            tracks = s.tracks; playlists = s.playlists; removed = s.removed ?? []; reindex()
        } else {   // never lose a library to a bad file: keep it aside
            try? FileManager.default.moveItem(at: file, to: file.appendingPathExtension("broken-\(nowMs())"))
        }
    }

    /// Debounced (300 ms) atomic save.
    private func changed() {
        reindex()
        saveTask?.cancel()
        let snapshot = Saved(tracks: tracks, playlists: playlists, removed: removed)
        let file = self.file
        saveTask = Task.detached(priority: .utility) {
            try? await Task.sleep(nanoseconds: 300_000_000)
            guard !Task.isCancelled, let data = try? JSONEncoder().encode(snapshot) else { return }
            try? data.write(to: file, options: .atomic)
        }
    }
    func flush() {
        saveTask?.cancel()
        if let data = try? JSONEncoder().encode(Saved(tracks: tracks, playlists: playlists, removed: removed)) { try? data.write(to: file, options: .atomic) }
    }
    private func reindex() { byId = Dictionary(uniqueKeysWithValues: tracks.enumerated().map { ($1.id, $0) }) }

    // MARK: tracks
    func track(_ id: String) -> Track? { byId[id].map { tracks[$0] } }
    func url(of t: Track) -> URL { musicDir.appendingPathComponent(t.file) }
    func artURL(of t: Track) -> URL? { t.art.map { artDir.appendingPathComponent($0) } }

    func upsert(_ t: Track) {
        if let i = byId[t.id] { tracks[i] = t } else { tracks.insert(t, at: 0) }
        changed()
    }
    func update(_ id: String, _ change: (inout Track) -> Void) {
        guard let i = byId[id] else { return }
        change(&tracks[i]); changed()
    }
    func toggleLike(_ id: String) { update(id) { $0.liked.toggle(); $0.likedAt = nowMs() } }
    func countPlay(_ id: String) { update(id) { $0.plays += 1 } }

    /// Deletes the song and its file (everything in Pulse's folder belongs to Pulse) and drops it from playlists.
    /// record: also remember the removal so other devices remove it and don't send it back (off when the removal
    /// came from another device). Removing one of two copies of the same file removes nothing elsewhere.
    func remove(_ ids: Set<String>, record: Bool = true) {
        let gone = tracks.filter { ids.contains($0.id) }
        var ident: [(key: String?, hash: String?)] = []
        if record {
            for t in gone {
                let hash: String? = t.contentHash ?? (try? SyncRules.contentKey(url(of: t)))
                ident.append((key: t.syncKey ?? hash, hash: hash))
            }
        }
        for t in gone {
            try? FileManager.default.removeItem(at: url(of: t))
            try? FileManager.default.removeItem(at: url(of: t).deletingPathExtension().appendingPathExtension("lrc"))
            if let a = artURL(of: t) { try? FileManager.default.removeItem(at: a) }
        }
        tracks.removeAll { ids.contains($0.id) }
        for i in playlists.indices where playlists[i].trackIds.contains(where: ids.contains) {
            playlists[i].trackIds.removeAll(where: ids.contains); playlists[i].updatedAt = nowMs()
        }
        if record {
            let keys = Set(tracks.compactMap(\.syncKey))
            let hashes = Set(tracks.compactMap(\.contentHash))
            let now = nowMs()
            var add: [Removal] = []
            for i in ident {
                guard let k = i.key, !keys.contains(k) else { continue }
                if let h = i.hash, hashes.contains(h) { continue }   // another copy of the file is still here
                add.append(Removal(key: k, at: now))
            }
            if !add.isEmpty { removed = SyncRules.mergeRemoved(removed, add) }
        }
        changed()
    }
    /// "Keep" for songs removed elsewhere: they count as added again now, so the next sync sends them back.
    func touchAdded(_ ids: Set<String>) {
        let now = nowMs()
        for i in tracks.indices where ids.contains(tracks[i].id) { tracks[i].addedAt = now }
        changed()
    }
    func setRemoved(_ list: [Removal]) { removed = SyncRules.mergeRemoved(list, []); changed() }
    func forgetRemoval(_ key: String) { if removed.contains(where: { $0.key == key }) { removed.removeAll { $0.key == key }; changed() } }

    /// Content fingerprint of a song's file (worked out off the main thread, cached until the file's size changes).
    func contentHash(of t: Track) async -> String? {
        let u = url(of: t)
        let size = (try? FileManager.default.attributesOfItem(atPath: u.path)[.size] as? Int64) ?? 0
        if let h = t.contentHash, t.hashSize == size { return h }
        guard let h = await Task.detached(priority: .utility, operation: { try? SyncRules.contentKey(u) }).value else { return nil }
        update(t.id) { $0.contentHash = h; $0.hashSize = size }
        return h
    }

    var knownFiles: Set<String> { Set(tracks.map { $0.file.lowercased() }) }

    // MARK: playlists
    func playlist(_ id: String) -> Playlist? { playlists.first { $0.id == id } }
    func tracks(in p: Playlist) -> [Track] { p.trackIds.compactMap(track) }

    @discardableResult func createPlaylist(_ name: String, ids: [String] = []) -> Playlist {
        let p = Playlist.new(name.trimmingCharacters(in: .whitespaces).isEmpty ? "Playlist \(livePlaylists.count + 1)" : name, ids: ids)
        playlists.append(p); changed(); return p
    }
    func editPlaylist(_ id: String, _ change: (inout Playlist) -> Void) {
        guard let i = playlists.firstIndex(where: { $0.id == id }) else { return }
        change(&playlists[i]); playlists[i].updatedAt = nowMs(); changed()
    }
    /// Returns how many songs were new to the playlist.
    @discardableResult func add(_ ids: [String], to pid: String) -> Int {
        var n = 0
        editPlaylist(pid) { p in for id in ids where !p.trackIds.contains(id) { p.trackIds.append(id); n += 1 } }
        return n
    }
    func deletePlaylist(_ id: String) {
        guard let i = playlists.firstIndex(where: { $0.id == id }) else { return }
        playlists[i].deletedAt = nowMs(); playlists[i].trackIds = []; changed()
    }

    // MARK: sync helpers (used by IOSSyncLocal)
    func setSyncKey(_ id: String, _ key: String) { update(id) { $0.syncKey = key } }
    func putPlaylist(_ p: Playlist) {
        if let i = playlists.firstIndex(where: { $0.id == p.id }) { playlists[i] = p } else { playlists.append(p) }
        changed()
    }

    /// A unique, filesystem-safe "Artist - Title.ext" in the Pulse folder.
    func uniqueFileName(artist: String, title: String, ext: String) -> String {
        let base = [artist, title].filter { !$0.isEmpty }.joined(separator: " - ")
            .components(separatedBy: CharacterSet(charactersIn: "/\\:*?\"<>|").union(.controlCharacters)).joined(separator: "_")
            .trimmingCharacters(in: .whitespacesAndNewlines.union(CharacterSet(charactersIn: ".")))
        let clean = String((base.isEmpty ? "Track" : base).prefix(120))
        var name = "\(clean).\(ext)"; var i = 2
        while FileManager.default.fileExists(atPath: musicDir.appendingPathComponent(name).path) { name = "\(clean) (\(i)).\(ext)"; i += 1 }
        return name
    }

    // MARK: lyrics files
    /// Keeps a .lrc next to the song in the Pulse folder (visible in the Files app; read back if the library is ever rebuilt).
    func writeLrc(_ id: String) {
        guard let t = track(id), let text = t.lyricsSynced ?? t.lyricsPlain else { return }
        let lrc = url(of: t).deletingPathExtension().appendingPathExtension("lrc")
        try? Data(text.utf8).write(to: lrc, options: .atomic)
    }

    // MARK: cover art
    static func imageExt(_ d: Data) -> String? {
        let b = [UInt8](d.prefix(12))
        if b.count > 3, b[0] == 0xFF, b[1] == 0xD8 { return "jpg" }
        if b.count > 3, b[0] == 0x89, b[1] == 0x50 { return "png" }
        if b.count >= 12, String(bytes: b[8..<12], encoding: .ascii) == "WEBP" { return "webp" }
        return nil
    }
    /// Saves image data as a song's cover (new file each time, so nothing shows a stale image) and stamps artAt.
    @discardableResult func setArt(_ id: String, data: Data, at: Int64 = nowMs()) -> Bool {
        guard let t = track(id), let ext = Self.imageExt(data) else { return false }
        let safe = String(id.map { $0.isLetter || $0.isNumber || $0 == "_" || $0 == "-" ? $0 : "_" }.prefix(80))
        let name = "\(safe)-\(at).\(ext)"
        guard (try? data.write(to: artDir.appendingPathComponent(name), options: .atomic)) != nil else { return false }
        let old = t.art
        update(id) { $0.art = name; $0.artAt = at }
        if let old, old != name { try? FileManager.default.removeItem(at: artDir.appendingPathComponent(old)) }
        return true
    }

    // MARK: art cache
    @ObservationIgnored private let artCache = NSCache<NSString, UIImage>()
    func artImage(_ t: Track) -> UIImage? {
        guard let u = artURL(of: t) else { return nil }
        if let img = artCache.object(forKey: u.path as NSString) { return img }
        guard let img = UIImage(contentsOfFile: u.path) else { return nil }
        artCache.setObject(img, forKey: u.path as NSString)
        return img
    }
}
