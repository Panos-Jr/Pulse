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
    /// Songs removed here or learned from other devices (still in force).
    func removed() -> [Removal]
    /// Replaces the removal list with this merged one and removes the songs it names (unless ours was added after).
    func applyRemoved(_ all: [Removal]) async
    /// The same file is known on the other side by another key: use theirs from now on.
    func adoptKey(_ mine: String, _ theirs: String)
}

struct SyncProgress: Equatable { var phase: String; var done = 0; var total = 0 }

struct SyncResult: Equatable {
    var received: Int, sent: Int, playlists: Int, failed: Int, computer: String
    var addresses: [RemoteAddress] = []
    /// Songs the other side removed that are still on this phone, waiting for you to say remove or keep (see confirmRemovals).
    var held: [WireTrack] = []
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
    /// Songs sent or received at once. More helps little on a fast link.
    static let parallel = 4
    let api: SyncAPI
    let local: SyncLocal

    /// receiveOnly: a phone sharing a selection ("send" session): take its songs and playlists, send nothing back,
    /// and keep this phone's own likes and play counts.
    /// confirmRemovals: songs removed on the other side aren't removed from this phone straight away; they come back in
    /// `held` (neither removed nor sent back) until you choose. Removals made on this phone always go through.
    func run(receiveOnly: Bool = false, confirmRemovals: Bool = false, progress: (SyncProgress) -> Void = { _ in }) async throws -> SyncResult {
        progress(SyncProgress(phase: "Comparing libraries"))
        let remote = try await api.manifest(lite: true)
        let lite = (remote.features ?? []).contains("lite")   // lyrics text left out; the merge answer brings the ones we lack
        // 1. songs removed on either side stay removed (a removal made before a copy was added again doesn't count)
        var held: [WireTrack] = []
        if !receiveOnly {
            let merged: [Removal] = SyncRules.mergeRemoved(local.removed(), remote.removed ?? [])
            let removals: [Removal] = merged.filter { SyncRules.stillRemoved($0, remote.tracks) }
            if confirmRemovals {
                var before: [String: WireTrack] = [:]
                for t in await local.tracks() { before[t.key] = t }
                for r in removals { if let t = before[r.key], (t.addedAt ?? 0) <= r.at { held.append(t) } }
            }
            let hk = Set(held.map(\.key))
            await local.applyRemoved(removals.filter { !hk.contains($0.key) })
        }
        let heldKeys = Set(held.map(\.key))
        // 2. the same file under different keys (e.g. after a reinstall): one song, using the other side's key
        var mine = await local.tracks()
        var theirByHash: [String: WireTrack] = [:]
        for t in remote.tracks { if let h = t.hash, theirByHash[h] == nil { theirByHash[h] = t } }
        let theirKeys = Set(remote.tracks.map(\.key))
        var adopted = false
        let mineKeys = Set(mine.map(\.key))
        for m in mine {
            guard let h = m.hash, let r = theirByHash[h] else { continue }
            if theirKeys.contains(m.key) || r.key == m.key || mineKeys.contains(r.key) { continue }
            local.adoptKey(m.key, r.key); adopted = true
        }
        if adopted { mine = await local.tracks() }
        let gone = receiveOnly ? Set<String>() : Set(local.removed().map(\.key))
        let myKeys = Set(mine.map(\.key))
        let myHashes = Set(mine.compactMap(\.hash))
        let theirHashes = Set(theirByHash.keys)
        /// Whether `t` is missing from a library with these keys and hashes, and wasn't removed.
        func wanted(_ t: WireTrack, keys: Set<String>, hashes: Set<String>) -> Bool {
            if keys.contains(t.key) || gone.contains(t.key) || heldKeys.contains(t.key) { return false }
            if let h = t.hash, hashes.contains(h) { return false }
            return true
        }
        let toGet: [WireTrack] = remote.tracks.filter { wanted($0, keys: myKeys, hashes: myHashes) }
        let toSend: [WireTrack] = receiveOnly ? [] : mine.filter { wanted($0, keys: theirKeys, hashes: theirHashes) }
        let total = toGet.count + toSend.count
        var done = 0, got = 0, sent = 0, failed = 0

        // Songs move `parallel` at a time: one at a time, every song waits a round trip or more for the last one
        enum Outcome { case got, sent, failed }
        try await withThrowingTaskGroup(of: Outcome.self) { group in
            var running = 0
            func tally(_ o: Outcome) {
                done += 1
                switch o { case .got: got += 1; case .sent: sent += 1; case .failed: failed += 1 }
            }
            for t0 in toGet {
                try Task.checkCancellation()
                if running >= Self.parallel, let o = try await group.next() { running -= 1; tally(o) }
                // lite: the lyrics text comes with the merge, so the stamp waits until then (else the merge would think we have them)
                var t = t0
                if lite && t.lyricsSynced == nil && t.lyricsPlain == nil { t.lyricsAt = 0 }
                progress(SyncProgress(phase: "Receiving “\(t.title)”", done: done, total: total))
                running += 1
                let song = t
                group.addTask { @MainActor in
                    let t = song
                    let audio = local.tempFile(t.ext)
                    let art = t.hasArt ? local.tempFile("img") : nil
                    defer { try? FileManager.default.removeItem(at: audio); if let art { try? FileManager.default.removeItem(at: art) } }
                    do {
                        try await api.download(t.key, to: audio)
                        var hasArt = false
                        if let art { hasArt = await api.downloadArt(t.key, to: art) }
                        try local.saveIncoming(t, audio: audio, art: hasArt ? art : nil)
                        return .got
                    } catch is CancellationError { throw CancellationError() } catch { return .failed }
                }
            }
            for t in toSend {
                try Task.checkCancellation()
                if running >= Self.parallel, let o = try await group.next() { running -= 1; tally(o) }
                progress(SyncProgress(phase: "Sending “\(t.title)”", done: done, total: total))
                running += 1
                group.addTask { @MainActor in
                    do {
                        guard let file = local.audioFile(t.key) else { throw SyncError(message: "missing file", status: 0) }
                        try await api.upload(t, file: file)
                        if t.hasArt, let (data, mime) = local.art(t.key) { try? await api.uploadArt(t.key, data: data, mime: mime, artAt: t.artAt ?? 0) }
                        return .sent
                    } catch is CancellationError { throw CancellationError() } catch { return .failed }
                }
            }
            while let o = try await group.next() { tally(o) }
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
        var remoteAt: [String: Int64] = [:]
        for t in remote.tracks { remoteAt[t.key] = t.lyricsAt }
        var outgoing: [WireMeta] = []
        for m in await local.tracks() {
            var x = m.meta
            if lite {
                // send our lyrics only when they're newer than the hub's (or it lacks this song); say which ones we have
                let newer = m.lyricsAt > (remoteAt[m.key] ?? -1) && x.hasLyrics
                if !newer { x.lyricsSynced = nil; x.lyricsPlain = nil; x.lyricsAt = 0 }
                x.lyricsKnownAt = m.lyricsAt
            }
            outgoing.append(x)
        }
        let merged = try await api.merge(tracks: outgoing, playlists: local.playlists(), removed: local.removed())
        if let r = merged.removed { await local.applyRemoved(r.filter { !heldKeys.contains($0.key) }) }
        local.applyMeta(merged.tracks)
        local.applyPlaylists(merged.playlists)
        return SyncResult(received: got, sent: sent, playlists: merged.playlists.filter { $0.deletedAt == nil }.count,
                          failed: failed, computer: remote.name ?? "your computer", addresses: remote.addresses ?? [], held: held)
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
        var out: [WireTrack] = []
        for (k, t) in await keyed() {
            let size = (try? FileManager.default.attributesOfItem(atPath: library.url(of: t).path)[.size] as? Int64) ?? 0
            let hash = await library.contentHash(of: t)
            out.append(WireTrack(key: k, title: t.title, artist: t.artist, album: t.album, durationMs: t.durationMs,
                                 ext: (t.file as NSString).pathExtension.lowercased(), size: size, hasArt: t.art != nil,
                                 liked: t.liked, likedAt: t.likedAt, plays: t.plays, lyricsSynced: t.lyricsSynced, lyricsPlain: t.lyricsPlain,
                                 lyricsOffsetMs: t.lyricsOffsetMs, lyricsAt: t.lyricsAt, artAt: t.artAt ?? 0, hash: hash, addedAt: t.addedAt))
        }
        return out
    }
    func removed() -> [Removal] {
        var copies: [WireTrack] = []
        for t in library.tracks { if let k = t.syncKey { copies.append(WireTrack(key: k, title: "", artist: "", ext: "", addedAt: t.addedAt)) } }
        return library.removed.filter { SyncRules.stillRemoved($0, copies) }
    }
    func applyRemoved(_ all: [Removal]) async {
        var keep: [Removal] = [], gone = Set<String>()
        for r in all {
            guard let t = track(forKey: r.key) else { keep.append(r); continue }
            if t.addedAt > r.at { continue }   // added again after it was removed: the removal is over
            keep.append(r); gone.insert(t.id)
        }
        library.setRemoved(keep)
        if !gone.isEmpty { library.remove(gone, record: false) }
    }
    func adoptKey(_ mine: String, _ theirs: String) {
        if let t = track(forKey: mine) { library.setSyncKey(t.id, theirs) }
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
        let id = SyncRules.idForKey(t.key)
        if library.track(id) != nil || track(forKey: t.key) != nil { return }   // already here (a retried transfer): never a second copy
        library.forgetRemoval(t.key)   // received on purpose, so it's no longer "removed"
        let ext = t.ext.isEmpty ? "m4a" : t.ext
        let name = library.uniqueFileName(artist: t.artist, title: t.title, ext: ext)
        try FileManager.default.moveItem(at: audio, to: library.musicDir.appendingPathComponent(name))
        var artName: String?
        if let art {
            let a = "\(id).jpg"
            try? FileManager.default.removeItem(at: library.artDir.appendingPathComponent(a))
            if (try? FileManager.default.moveItem(at: art, to: library.artDir.appendingPathComponent(a))) != nil { artName = a }
        }
        let hashSize: Int64? = t.hash == nil ? nil : t.size
        library.upsert(Track(id: id, title: t.title, artist: t.artist, album: t.album, durationMs: t.durationMs, file: name, art: artName,
                             origin: .synced, lyricsSynced: t.lyricsSynced, lyricsPlain: t.lyricsPlain,
                             lyricsState: (t.lyricsSynced ?? t.lyricsPlain) != nil ? .found : .notFetched,
                             lyricsAt: t.lyricsAt, lyricsOffsetMs: t.lyricsOffsetMs, liked: t.liked, likedAt: t.likedAt,
                             plays: t.plays, syncKey: t.key, artAt: t.artAt, contentHash: t.hash, hashSize: hashSize))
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
            // lyricsSame (lite merge): ours are still the newest; the hub left the text out
            let same = m.lyricsSame == true
            let synced = same ? t.lyricsSynced : m.lyricsSynced, plain = same ? t.lyricsPlain : m.lyricsPlain
            let unchanged = t.liked == m.liked && t.likedAt == m.likedAt && t.plays >= m.plays && t.lyricsSynced == synced
                && t.lyricsPlain == plain && t.lyricsOffsetMs == m.lyricsOffsetMs && t.lyricsAt == m.lyricsAt
            if unchanged { continue }   // a library change per song would redraw the list thousands of times
            let hasLyrics = (synced?.isEmpty == false) || (plain?.isEmpty == false)
            library.update(t.id) {
                $0.liked = m.liked; $0.likedAt = m.likedAt; $0.plays = max($0.plays, m.plays)
                $0.lyricsSynced = synced; $0.lyricsPlain = plain; $0.lyricsOffsetMs = m.lyricsOffsetMs; $0.lyricsAt = m.lyricsAt
                if hasLyrics { $0.lyricsState = .found }
            }
            if hasLyrics && !same { library.writeLrc(t.id) }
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
