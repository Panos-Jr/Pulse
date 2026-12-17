import Foundation

/// What the engine needs from the phone's library (app: IOSSyncLocal; tests use a fake).
@MainActor
protocol SyncLocal: AnyObject {
    func tracks() async -> [WireTrack]
    func playlists() -> [WirePlaylist]
    func audioFile(_ key: String) -> URL?
    func art(_ key: String) -> (Data, String)?
    func tempFile(_ ext: String) -> URL
    func saveIncoming(_ t: WireTrack, audio: URL, art: URL?) throws
    func applyMeta(_ merged: [WireMeta])
    func applyPlaylists(_ merged: [WirePlaylist])
    /// Sets the cover of a song that's already here (a newer cover from the other side); artAt is when it was chosen.
    func attachArt(_ key: String, art: URL, artAt: Int64)
}

struct SyncProgress: Equatable { var phase: String; var done = 0; var total = 0 }

struct SyncResult: Equatable {
    var received: Int, sent: Int, playlists: Int, failed: Int, computer: String
    var addresses: [RemoteAddress] = []
    var summary: String {
        var s = received == 0 && sent == 0 ? "Everything was already in sync"
            : [received > 0 ? "\(received) song\(received == 1 ? "" : "s") received" : nil, sent > 0 ? "\(sent) sent" : nil].compactMap { $0 }.joined(separator: ", ")
        s += " · \(playlists) playlist\(playlists == 1 ? "" : "s")"
        if failed > 0 { s += " · \(failed) failed (will retry next time)" }
        return s
    }
}

/// One sync, same steps as Android's SyncEngine: compare → receive → send → merge likes, lyrics & playlists.
/// Song deletions never sync, so nothing is ever lost.
@MainActor
struct SyncEngine {
    let api: SyncAPI
    let local: SyncLocal

    /// receiveOnly: a phone sharing a selection ("send" session): take its songs and playlists, send nothing back,
    /// and keep this phone's own likes and play counts.
    func run(receiveOnly: Bool = false, progress: (SyncProgress) -> Void = { _ in }) async throws -> SyncResult {
        progress(SyncProgress(phase: "Comparing libraries"))
        let remote = try await api.manifest()
        let mine = await local.tracks()
        let myKeys = Set(mine.map(\.key)), theirKeys = Set(remote.tracks.map(\.key))
        let toGet = remote.tracks.filter { !myKeys.contains($0.key) }
        let toSend = receiveOnly ? [] : mine.filter { !theirKeys.contains($0.key) }
        let total = toGet.count + toSend.count
        var done = 0, got = 0, sent = 0, failed = 0

        for t in toGet {
            try Task.checkCancellation()
            progress(SyncProgress(phase: "Receiving “\(t.title)”", done: done, total: total))
            let audio = local.tempFile(t.ext)
            let art = t.hasArt ? local.tempFile("img") : nil
            do {
                try await api.download(t.key, to: audio)
                var hasArt = false
                if let art { hasArt = await api.downloadArt(t.key, to: art) }
                try local.saveIncoming(t, audio: audio, art: hasArt ? art : nil)
                got += 1
            } catch is CancellationError { throw CancellationError() } catch { failed += 1 }
            try? FileManager.default.removeItem(at: audio)
            if let art { try? FileManager.default.removeItem(at: art) }
            done += 1
        }
        for t in toSend {
            try Task.checkCancellation()
            progress(SyncProgress(phase: "Sending “\(t.title)”", done: done, total: total))
            do {
                guard let file = local.audioFile(t.key) else { throw SyncError(message: "missing file", status: 0) }
                try await api.upload(t, file: file)
                if t.hasArt, let (data, mime) = local.art(t.key) { try? await api.uploadArt(t.key, data: data, mime: mime, artAt: t.artAt ?? 0) }
                sent += 1
            } catch is CancellationError { throw CancellationError() } catch { failed += 1 }
            done += 1
        }

        // Covers changed since the last sync (found online or picked by hand): the newest one wins
        let theirs = Dictionary(remote.tracks.map { ($0.key, $0) }, uniquingKeysWith: { a, _ in a })
        for m in mine {
            guard let r = theirs[m.key] else { continue }
            let rAt = r.artAt ?? 0, mAt = m.artAt ?? 0
            if r.hasArt && rAt > mAt {
                progress(SyncProgress(phase: "Updating cover art", done: done, total: total))
                let f = local.tempFile("img")
                if await api.downloadArt(m.key, to: f) { local.attachArt(m.key, art: f, artAt: rAt) }
                try? FileManager.default.removeItem(at: f)
            } else if !receiveOnly && m.hasArt && mAt > rAt, let (data, mime) = local.art(m.key) {
                progress(SyncProgress(phase: "Updating cover art", done: done, total: total))
                try? await api.uploadArt(m.key, data: data, mime: mime, artAt: mAt)   // a cover is never worth failing the sync over
            }
        }

        if receiveOnly {
            local.applyPlaylists(remote.playlists)
            return SyncResult(received: got, sent: 0, playlists: remote.playlists.filter { $0.deletedAt == nil }.count,
                              failed: failed, computer: remote.name ?? "the other phone")
        }
        progress(SyncProgress(phase: "Merging likes, lyrics & playlists", done: done, total: total))
        let merged = try await api.merge(tracks: await local.tracks().map(\.meta), playlists: local.playlists())
        local.applyMeta(merged.tracks)
        local.applyPlaylists(merged.playlists)
        return SyncResult(received: got, sent: sent, playlists: merged.playlists.filter { $0.deletedAt == nil }.count,
                          failed: failed, computer: remote.name ?? "your computer", addresses: remote.addresses ?? [])
    }
}

/// SyncLocal backed by the app's Library.
@MainActor
final class IOSSyncLocal: SyncLocal {
    let library: Library
    init(library: Library) { self.library = library }

    /// Sync key per track: its source id for downloads, else a content hash (computed once, off the main thread, then cached).
    func key(of t: Track) async -> String? {
        if let k = t.syncKey { return k }
        let url = library.url(of: t)
        let k = await Task.detached(priority: .utility) { try? SyncRules.contentKey(url) }.value
        if let k { library.setSyncKey(t.id, k) }
        return k
    }
    private func keyed() async -> [(String, Track)] {
        var seen = Set<String>(), out: [(String, Track)] = []
        for t in library.tracks where FileManager.default.fileExists(atPath: library.url(of: t).path) {
            if let k = await key(of: t), seen.insert(k).inserted { out.append((k, t)) }
        }
        return out
    }
    private func track(forKey k: String) -> Track? { library.tracks.first { $0.syncKey == k } }

    func tracks() async -> [WireTrack] {
        await keyed().map { k, t in
            let size = (try? FileManager.default.attributesOfItem(atPath: library.url(of: t).path)[.size] as? Int64) ?? 0
            return WireTrack(key: k, title: t.title, artist: t.artist, album: t.album, durationMs: t.durationMs,
                             ext: (t.file as NSString).pathExtension.lowercased(), size: size, hasArt: t.art != nil,
                             liked: t.liked, likedAt: t.likedAt, plays: t.plays, lyricsSynced: t.lyricsSynced, lyricsPlain: t.lyricsPlain,
                             lyricsOffsetMs: t.lyricsOffsetMs, lyricsAt: t.lyricsAt, artAt: t.artAt ?? 0)
        }
    }
    func playlists() -> [WirePlaylist] {
        library.playlists.map { p in
            WirePlaylist(id: p.id, name: p.name, keys: p.trackIds.compactMap { library.track($0)?.syncKey },
                         createdAt: p.createdAt, updatedAt: p.updatedAt, deletedAt: p.deletedAt)
        }
    }
    func audioFile(_ key: String) -> URL? { track(forKey: key).map(library.url(of:)) }
    func art(_ key: String) -> (Data, String)? {
        guard let t = track(forKey: key), let u = library.artURL(of: t), let d = try? Data(contentsOf: u) else { return nil }
        return (d, u.pathExtension == "png" ? "image/png" : "image/jpeg")
    }
    func tempFile(_ ext: String) -> URL {
        FileManager.default.temporaryDirectory.appendingPathComponent("sync-\(UUID().uuidString).\(ext)")
    }
    func saveIncoming(_ t: WireTrack, audio: URL, art: URL?) throws {
        let ext = t.ext.isEmpty ? "m4a" : t.ext
        let name = library.uniqueFileName(artist: t.artist, title: t.title, ext: ext)
        try FileManager.default.moveItem(at: audio, to: library.musicDir.appendingPathComponent(name))
        let id = SyncRules.idForKey(t.key)
        var artName: String?
        if let art {
            let a = "\(id).jpg"
            try? FileManager.default.removeItem(at: library.artDir.appendingPathComponent(a))
            if (try? FileManager.default.moveItem(at: art, to: library.artDir.appendingPathComponent(a))) != nil { artName = a }
        }
        library.upsert(Track(id: id, title: t.title, artist: t.artist, album: t.album, durationMs: t.durationMs, file: name, art: artName,
                             origin: .synced, lyricsSynced: t.lyricsSynced, lyricsPlain: t.lyricsPlain,
                             lyricsState: (t.lyricsSynced ?? t.lyricsPlain) != nil ? .found : .notFetched,
                             lyricsAt: t.lyricsAt, lyricsOffsetMs: t.lyricsOffsetMs, liked: t.liked, likedAt: t.likedAt,
                             plays: t.plays, syncKey: t.key, artAt: t.artAt))
        library.writeLrc(id)
    }
    func attachArt(_ key: String, art: URL, artAt: Int64) {
        guard let t = track(forKey: key), let data = try? Data(contentsOf: art) else { return }
        if t.art != nil, artAt > 0, artAt <= (t.artAt ?? 0) { return }   // ours is as new or newer
        library.setArt(t.id, data: data, at: artAt)
    }
    func applyMeta(_ merged: [WireMeta]) {
        for m in merged {
            guard let t = track(forKey: m.key) else { continue }
            library.update(t.id) {
                $0.liked = m.liked; $0.likedAt = m.likedAt; $0.plays = max($0.plays, m.plays)
                $0.lyricsSynced = m.lyricsSynced; $0.lyricsPlain = m.lyricsPlain; $0.lyricsOffsetMs = m.lyricsOffsetMs; $0.lyricsAt = m.lyricsAt
                if m.hasLyrics { $0.lyricsState = .found }
            }
            if m.hasLyrics { library.writeLrc(t.id) }
        }
    }
    func applyPlaylists(_ merged: [WirePlaylist]) {
        let idOf = Dictionary(library.tracks.compactMap { t in t.syncKey.map { ($0, t.id) } }, uniquingKeysWith: { a, _ in a })
        for p in merged {
            let existing = library.playlist(p.id)
            library.putPlaylist(Playlist(id: p.id, name: p.deletedAt == nil ? p.name : (existing?.name ?? p.name),
                                         trackIds: p.deletedAt == nil ? p.keys.compactMap { idOf[$0] } : [],
                                         createdAt: p.createdAt > 0 ? p.createdAt : (existing?.createdAt ?? nowMs()),
                                         updatedAt: p.updatedAt, deletedAt: p.deletedAt))
        }
    }
}
