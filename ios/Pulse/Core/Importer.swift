import AVFoundation
import Foundation
import UniformTypeIdentifiers

/// Brings audio into the library: files picked in the Files app, shared to Pulse, or dropped into the Pulse folder.
@MainActor
final class Importer {
    static let audioExts: Set<String> = ["mp3", "m4a", "aac", "wav", "aif", "aiff", "flac", "alac", "caf", "opus", "ogg", "mp4"]
    static let lrcType = UTType(filenameExtension: "lrc") ?? .plainText
    let library: Library
    init(library: Library) { self.library = library }

    struct Report { var added = 0, skipped = 0, lyrics = 0
        var summary: String {
            var s = added == 0 ? "No new songs" : "Added \(added) song\(added == 1 ? "" : "s")"
            if lyrics > 0 { s += " · \(lyrics) lyric file\(lyrics == 1 ? "" : "s")" }
            if skipped > 0 { s += " · \(skipped) skipped" }
            return s
        }
    }

    /// Copies picked files into the Pulse folder and adds them. `.lrc` files attach to the song with the same name.
    func importFiles(_ urls: [URL]) async -> Report {
        var r = Report(), lrcs: [URL] = []
        for u in urls {
            let scoped = u.startAccessingSecurityScopedResource()
            defer { if scoped { u.stopAccessingSecurityScopedResource() } }
            let ext = u.pathExtension.lowercased()
            if ext == "lrc" {
                let tmp = FileManager.default.temporaryDirectory.appendingPathComponent(u.lastPathComponent)
                try? FileManager.default.removeItem(at: tmp)
                if (try? FileManager.default.copyItem(at: u, to: tmp)) != nil { lrcs.append(tmp) }
                continue
            }
            guard Self.audioExts.contains(ext) else { r.skipped += 1; continue }
            if u.deletingLastPathComponent().standardizedFileURL == library.musicDir.standardizedFileURL {
                if await add(existing: u.lastPathComponent) { r.added += 1 } else { r.skipped += 1 }; continue
            }
            var name = u.lastPathComponent, i = 2
            let stem = u.deletingPathExtension().lastPathComponent
            while FileManager.default.fileExists(atPath: library.musicDir.appendingPathComponent(name).path) { name = "\(stem) (\(i)).\(ext)"; i += 1 }
            let dest = library.musicDir.appendingPathComponent(name)
            do { try FileManager.default.copyItem(at: u, to: dest) } catch { r.skipped += 1; continue }
            if await add(existing: name) { r.added += 1 } else { try? FileManager.default.removeItem(at: dest); r.skipped += 1 }
        }
        for l in lrcs { if attachLrc(l) { r.lyrics += 1 }; try? FileManager.default.removeItem(at: l) }
        return r
    }

    /// Picks up songs dropped into the Pulse folder (Files app, Finder/iTunes file sharing).
    func scanFolder() async -> Int {
        let known = library.knownFiles
        let names = (try? FileManager.default.contentsOfDirectory(atPath: library.musicDir.path)) ?? []
        var n = 0
        for name in names where !known.contains(name.lowercased()) && Self.audioExts.contains((name as NSString).pathExtension.lowercased()) {
            if await add(existing: name) { n += 1 }
        }
        // sidecar .lrc files next to songs that have no lyrics yet
        for name in names where (name as NSString).pathExtension.lowercased() == "lrc" {
            _ = attachLrc(library.musicDir.appendingPathComponent(name), onlyIfMissing: true)
        }
        return n
    }

    /// Reads tags + artwork for a file already in the Pulse folder and adds it.
    @discardableResult func add(existing name: String) async -> Bool {
        let url = library.musicDir.appendingPathComponent(name)
        let asset = AVURLAsset(url: url)
        guard let playable = try? await asset.load(.isPlayable), playable else { return false }
        let duration = (try? await asset.load(.duration)).map { $0.seconds.isFinite ? Int64($0.seconds * 1000) : 0 } ?? 0
        let meta = (try? await asset.load(.commonMetadata)) ?? []
        func str(_ id: AVMetadataIdentifier) async -> String? {
            guard let item = AVMetadataItem.metadataItems(from: meta, filteredByIdentifier: id).first else { return nil }
            return (try? await item.load(.stringValue))?.trimmingCharacters(in: .whitespacesAndNewlines).nilIfEmpty
        }
        var title = await str(.commonIdentifierTitle)
        var artist = await str(.commonIdentifierArtist)
        let album = await str(.commonIdentifierAlbumName)
        if title == nil || artist == nil {
            let (a, t) = Self.splitName((name as NSString).deletingPathExtension)
            title = title ?? t; artist = artist ?? a
        }
        let id = "Local_" + String(nowMs(), radix: 36) + String(Int.random(in: 100_000...999_999), radix: 36)
        var art: String?
        if let item = AVMetadataItem.metadataItems(from: meta, filteredByIdentifier: .commonIdentifierArtwork).first,
           let data = try? await item.load(.dataValue), !data.isEmpty {
            let a = "\(id).jpg"
            if (try? data.write(to: library.artDir.appendingPathComponent(a))) != nil { art = a }
        }
        var t = Track(id: id, title: title ?? "Untitled", artist: artist ?? "Unknown artist", album: album, durationMs: duration, file: name, art: art)
        let lrc = url.deletingPathExtension().appendingPathExtension("lrc")
        if let text = try? String(contentsOf: lrc, encoding: .utf8) { Self.apply(text, to: &t) }
        library.upsert(t)
        return true
    }

    /// "Artist - Title" from a file name (the dash must be outside brackets).
    nonisolated static func splitName(_ s: String) -> (String?, String) {
        var depth = 0
        let chars = Array(s)
        for i in chars.indices {
            switch chars[i] {
            case "(", "[": depth += 1
            case ")", "]": depth = max(0, depth - 1)
            case "-" where depth == 0 && i > 0 && i < chars.count - 1 && chars[i - 1] == " " && chars[i + 1] == " ":
                let a = String(chars[..<(i - 1)]).trimmingCharacters(in: .whitespaces)
                let t = String(chars[(i + 2)...]).trimmingCharacters(in: .whitespaces)
                if !a.isEmpty && !t.isEmpty { return (a, t) }
            default: break
            }
        }
        return (nil, s.trimmingCharacters(in: .whitespaces))
    }

    nonisolated static func apply(_ text: String, to t: inout Track) {
        if Lrc.parse(text).isEmpty { t.lyricsPlain = text; t.lyricsSynced = nil } else { t.lyricsSynced = text }
        t.lyricsState = .found; t.lyricsAt = nowMs()
    }

    private func attachLrc(_ url: URL, onlyIfMissing: Bool = false) -> Bool {
        let stem = url.deletingPathExtension().lastPathComponent.lowercased()
        guard let t = library.tracks.first(where: { ($0.file as NSString).deletingPathExtension.lowercased() == stem }),
              !(onlyIfMissing && t.hasLyrics), let text = try? String(contentsOf: url, encoding: .utf8) else { return false }
        library.update(t.id) { Self.apply(text, to: &$0) }
        return true
    }
}

extension String { var nilIfEmpty: String? { isEmpty ? nil : self } }
