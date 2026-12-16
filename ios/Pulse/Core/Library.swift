import Foundation
import Observation
import UIKit

/// The library: tracks + playlists in one JSON file (atomic writes), audio in Documents/Pulse.
@Observable @MainActor
final class Library {
    private(set) var tracks: [Track] = []
    private(set) var playlists: [Playlist] = []   // includes tombstones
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

    private struct Saved: Codable { var tracks: [Track]; var playlists: [Playlist] }

    private func load() {
        guard let data = try? Data(contentsOf: file) else { return }
        if let s = try? JSONDecoder().decode(Saved.self, from: data) {
            tracks = s.tracks; playlists = s.playlists; reindex()
        } else {   // never lose a library to a bad file: keep it aside
            try? FileManager.default.moveItem(at: file, to: file.appendingPathExtension("broken-\(nowMs())"))
        }
    }

    /// Debounced (300 ms) atomic save.
    private func changed() {
        reindex()
        saveTask?.cancel()
        let snapshot = Saved(tracks: tracks, playlists: playlists)
        let file = self.file
        saveTask = Task.detached(priority: .utility) {
            try? await Task.sleep(nanoseconds: 300_000_000)
            guard !Task.isCancelled, let data = try? JSONEncoder().encode(snapshot) else { return }
            try? data.write(to: file, options: .atomic)
        }
    }
    func flush() {
        saveTask?.cancel()
        if let data = try? JSONEncoder().encode(Saved(tracks: tracks, playlists: playlists)) { try? data.write(to: file, options: .atomic) }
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
    func remove(_ ids: Set<String>) {
        for t in tracks where ids.contains(t.id) {
            try? FileManager.default.removeItem(at: url(of: t))
            try? FileManager.default.removeItem(at: url(of: t).deletingPathExtension().appendingPathExtension("lrc"))
            if let a = artURL(of: t) { try? FileManager.default.removeItem(at: a) }
        }
        tracks.removeAll { ids.contains($0.id) }
        for i in playlists.indices where playlists[i].trackIds.contains(where: ids.contains) {
            playlists[i].trackIds.removeAll(where: ids.contains); playlists[i].updatedAt = nowMs()
        }
        changed()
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
