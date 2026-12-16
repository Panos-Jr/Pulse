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
enum LrcLib {
    struct Result { let synced: String?; let plain: String? }
    private struct Rec: Decodable { let syncedLyrics: String?; let plainLyrics: String?; let instrumental: Bool?; let duration: Double? }

    private static func get(_ url: URL) async throws -> Data? {
        var last: Error = URLError(.unknown)
        for attempt in 0..<3 {
            if attempt > 0 { try await Task.sleep(nanoseconds: UInt64(1_000_000_000 * (1 << (attempt - 1)))) }
            var req = URLRequest(url: url, timeoutInterval: 20)
            req.setValue("Pulse iOS 1.0 (https://github.com/Panos-Jr/Pulse)", forHTTPHeaderField: "User-Agent")
            do {
                let (data, res) = try await URLSession.shared.data(for: req)
                let code = (res as? HTTPURLResponse)?.statusCode ?? 0
                if code == 404 { return nil }
                if (200..<300).contains(code) { return data }
                last = URLError(.badServerResponse)
                if code != 429 && code < 500 { throw last }
            } catch let e as URLError where e.code != .badServerResponse { last = e }
        }
        throw last
    }

    static func find(title: String, artist: String, durationSec: Int) async throws -> Result? {
        func pick(_ r: Rec) -> Result? {
            let plain = r.plainLyrics ?? (r.instrumental == true ? "♪ Instrumental ♪" : nil)
            return (r.syncedLyrics ?? plain) == nil ? nil : Result(synced: r.syncedLyrics, plain: plain)
        }
        if !artist.isEmpty, artist != "Unknown artist" {
            var c = URLComponents(string: "https://lrclib.net/api/get")!
            c.queryItems = [.init(name: "track_name", value: title), .init(name: "artist_name", value: artist)] + (durationSec > 0 ? [.init(name: "duration", value: String(durationSec))] : [])
            if let d = try await get(c.url!), let r = try? JSONDecoder().decode(Rec.self, from: d), let p = pick(r) { return p }
        }
        var c = URLComponents(string: "https://lrclib.net/api/search")!
        c.queryItems = artist.isEmpty ? [.init(name: "q", value: title)] : [.init(name: "track_name", value: title), .init(name: "artist_name", value: artist)]
        guard let d = try await get(c.url!), let list = try? JSONDecoder().decode([Rec].self, from: d) else { return nil }
        let close = list.filter { durationSec <= 0 || abs(($0.duration ?? 0) - Double(durationSec)) < 8 }
        return (close.first { $0.syncedLyrics != nil } ?? close.first).flatMap(pick)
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
