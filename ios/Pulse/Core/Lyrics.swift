import Foundation

struct LyricLine: Equatable { let t: Int64; let text: String }

/// LRC parsing: same behaviour (and test cases) as the Android and desktop apps.
enum Lrc {
    private static let stamp = try! NSRegularExpression(pattern: #"\[(\d{1,2}):(\d{2})(?:[.:](\d{1,3}))?\]"#)
    private static let offsetTag = try! NSRegularExpression(pattern: #"\[offset:\s*([+-]?\d+)\]"#, options: .caseInsensitive)

    static func parse(_ lrc: String?) -> [LyricLine] {
        guard let lrc, !lrc.isEmpty else { return [] }
        let ns = lrc as NSString
        var offset: Int64 = 0
        if let m = offsetTag.firstMatch(in: lrc, range: NSRange(location: 0, length: ns.length)) {
            offset = Int64(ns.substring(with: m.range(at: 1)).replacingOccurrences(of: "+", with: "")) ?? 0
        }
        var out: [LyricLine] = []
        for raw in lrc.components(separatedBy: "\n") {
            let line = raw as NSString
            let ms = stamp.matches(in: raw, range: NSRange(location: 0, length: line.length))
            guard let last = ms.last else { continue }
            let text = line.substring(from: last.range.location + last.range.length).trimmingCharacters(in: .whitespacesAndNewlines)
            for m in ms {
                let min = Int64(line.substring(with: m.range(at: 1))) ?? 0
                let sec = Int64(line.substring(with: m.range(at: 2))) ?? 0
                let f = m.range(at: 3).location == NSNotFound ? "" : line.substring(with: m.range(at: 3))
                let frac: Int64 = f.isEmpty ? 0 : f.count == 1 ? (Int64(f) ?? 0) * 100 : f.count == 2 ? (Int64(f) ?? 0) * 10 : (Int64(f) ?? 0)
                out.append(LyricLine(t: max(0, min * 60_000 + sec * 1000 + frac - offset), text: text))
            }
        }
        return out.sorted { $0.t < $1.t }
    }

    /// Last line whose time ≤ position, or -1 before the first line.
    static func activeIndex(_ lines: [LyricLine], _ ms: Int64) -> Int {
        var lo = 0, hi = lines.count - 1, ans = -1
        while lo <= hi { let mid = (lo + hi) / 2; if lines[mid].t <= ms { ans = mid; lo = mid + 1 } else { hi = mid - 1 } }
        return ans
    }
}

/// LRCLIB client (free, open lyrics database). Network failures throw, so a song is never marked "no lyrics" by mistake.
/// Lyrics from LRCLIB (free, open, synced). The search itself is in `Lookup`.
enum LrcLib {
    struct Result { let synced: String?; let plain: String? }
    /// Exact match, then "Artist - Title" from the title, then title only with a matching length.
    static func find(title: String, artist: String, durationSec: Int) async throws -> Result? {
        try await Lookup.findLyrics(title: title, artist: artist, durationSec: durationSec, get: Lookup.web)
    }
}

/// Fetches and stores lyrics; batches run 3 at a time with a retry pass for network failures.
@MainActor
final class LyricsService {
    enum Outcome { case found, notFound, failed }
    let library: Library
    init(library: Library) { self.library = library }

    func fetch(_ id: String) async -> Outcome {
        guard let t = library.track(id) else { return .failed }
        do {
            guard let r = try await LrcLib.find(title: t.title, artist: t.artist, durationSec: Int(t.durationMs / 1000)) else {
                library.update(id) { $0.lyricsState = .notFound }   // no stamp: "not found" never beats real lyrics in a sync
                return .notFound
            }
            library.update(id) { $0.lyricsSynced = r.synced; $0.lyricsPlain = r.plain; $0.lyricsState = .found; $0.lyricsAt = nowMs() }
            library.writeLrc(id)
            return .found
        } catch { return .failed }
    }

    /// Returns (found, notFound, failed).
    func fetchMissing(includeNotFound: Bool = false, progress: @escaping (Int, Int) -> Void = { _, _ in }) async -> (Int, Int, Int) {
        let ids = library.tracks.filter { $0.lyricsState == .notFetched || (includeNotFound && $0.lyricsState == .notFound) }.map(\.id)
        var found = 0, notFound = 0, failed: [String] = [], done = 0
        var it = ids.makeIterator()
        await withTaskGroup(of: (String, Outcome).self) { group in
            for _ in 0..<3 { if let id = it.next() { group.addTask { (id, await self.fetch(id)) } } }
            while let (id, r) = await group.next() {
                done += 1; progress(done, ids.count)
                switch r { case .found: found += 1; case .notFound: notFound += 1; case .failed: failed.append(id) }
                if let next = it.next() { group.addTask { (next, await self.fetch(next)) } }
            }
        }
        var stillFailed = 0
        if !failed.isEmpty {
            try? await Task.sleep(nanoseconds: 2_000_000_000)
            for id in failed {
                switch await fetch(id) { case .found: found += 1; case .notFound: notFound += 1; case .failed: stillFailed += 1 }
            }
        }
        return (found, notFound, stillFailed)
    }
}
