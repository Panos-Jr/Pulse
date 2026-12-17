import Foundation

/// Finding the real song behind a title. Downloads often come from channels that aren't the artist
/// ("Lofi Beats Channel", "XYZ VEVO"), and titles carry noise ("(Official Video)", "[Lyrics]", "| 4K").
/// `plan` turns a title + artist into an ordered list of searches; lyrics and artwork both use it.
/// Same rules and test cases as the desktop and Android apps (desktop/test/fixtures/lookup-cases.json).
enum Lookup {
    struct Plan: Equatable { var withArtist: [[String]]; var titleOnly: [String] }
    struct Cover: Identifiable, Equatable { var id: String { url }; let url: String; let thumb: String; let title: String; let artist: String; let album: String?; let source: String }
    typealias Get = (URL) async throws -> Data?

    private static func re(_ p: String) -> NSRegularExpression { try! NSRegularExpression(pattern: p, options: .caseInsensitive) }
    private static let noise = re(#"\s*[(\[](?:[^)\]]*?\b(?:official|video|audio|lyrics?|lyric\s*video|visuali[sz]er|hd|hq|4k|mv|m/v|free\s*(?:download|dl)|prod\.?|produced|remaster(?:ed)?|explicit|clean|live|full\s*album|ost)\b[^)\]]*?)[)\]]"#)
    private static let feat = re(#"\s*[(\[]?\s*\b(?:feat\.?|ft\.?|featuring)\s+[^)\]]*[)\]]?"#)
    private static let tail = re(#"\s*(?:\||//|•)\s.*$"#)
    private static let bare = re(#"\s+(?:official\s+(?:music\s+)?(?:video|audio)|(?:official\s+)?lyrics?(?:\s+video)?|full\s+album|ost|soundtrack)$"#)
    private static let channel = re(#"\s*(?:-\s*Topic|VEVO|Official(?:\s+(?:Channel|Music))?|Music|Records|TV)$"#)
    private static let unknown = re(#"^(?:unknown(?: artist)?|various artists?|na|)$"#)
    private static let variant = re(#"\b(remix|instrumental|karaoke|acoustic|live|edit|version|cover|sped up|slowed|8d)\b"#)

    private static func sub(_ r: NSRegularExpression, _ s: String, _ with: String = "") -> String {
        r.stringByReplacingMatches(in: s, range: NSRange(s.startIndex..., in: s), withTemplate: with)
    }
    private static func matches(_ r: NSRegularExpression, _ s: String) -> Bool { r.firstMatch(in: s, range: NSRange(s.startIndex..., in: s)) != nil }
    private static func squash(_ s: String) -> String {
        s.replacingOccurrences(of: #"["“”]"#, with: "", options: .regularExpression)
            .replacingOccurrences(of: #"\s+"#, with: " ", options: .regularExpression).trimmingCharacters(in: .whitespaces)
    }

    /// Index of the first " - " (or en/em dash) outside (…)/[…], or nil.
    static func dashIndex(_ t: String) -> String.Index? {
        let chars = Array(t)
        var depth = 0
        guard chars.count > 2 else { return nil }
        for i in 1..<(chars.count - 1) {
            let c = chars[i]
            if c == "(" || c == "[" { depth += 1 }
            else if c == ")" || c == "]" { depth = max(0, depth - 1) }
            else if depth == 0 && "-–—".contains(c) && chars[i - 1].isWhitespace && chars[i + 1].isWhitespace { return t.index(t.startIndex, offsetBy: i) }
        }
        return nil
    }

    static func cleanTitle(_ t: String) -> String { sub(bare, squash(sub(tail, sub(feat, sub(noise, t))))) }
    static func cleanArtist(_ a: String) -> String { let s = squash(sub(channel, sub(feat, a))); return matches(unknown, s) ? "" : s }

    static func plan(title: String, artist: String) -> Plan {
        let t = cleanTitle(title), a = cleanArtist(artist)
        var withArtist: [[String]] = [], titleOnly: [String] = []
        func add(_ tt0: String, _ aa0: String) {
            let tt = squash(tt0), aa = cleanArtist(aa0)
            if !tt.isEmpty, !aa.isEmpty, !withArtist.contains(where: { $0[0].lowercased() == tt.lowercased() && $0[1].lowercased() == aa.lowercased() }) { withArtist.append([tt, aa]) }
        }
        func only(_ tt0: String) { let tt = squash(tt0); if !tt.isEmpty, !titleOnly.contains(where: { $0.lowercased() == tt.lowercased() }) { titleOnly.append(tt) } }
        if let i = dashIndex(t) {
            let left = String(t[..<i]).trimmingCharacters(in: .whitespaces), right = String(t[t.index(after: i)...]).trimmingCharacters(in: .whitespaces)
            add(right, left); add(right, a); only(right)
        }
        add(t, a)
        only(t)
        return Plan(withArtist: withArtist, titleOnly: titleOnly)
    }

    static func norm(_ s: String?) -> String {
        (s ?? "").lowercased().folding(options: [.diacriticInsensitive, .widthInsensitive], locale: nil)
            .replacingOccurrences(of: #"[^\p{L}\p{N}]+"#, with: " ", options: .regularExpression).trimmingCharacters(in: .whitespaces)
    }
    static func sameTitle(_ a: String?, _ b: String?) -> Bool {
        let x = norm(cleanTitle(a ?? "")), y = norm(cleanTitle(b ?? ""))
        return !x.isEmpty && !y.isEmpty && (x == y || x.contains(y) || y.contains(x))
    }
    private static func close(_ a: Double, _ b: Int, _ tol: Double = 8) -> Bool { a <= 0 || b <= 0 || abs(a - Double(b)) <= tol }

    // MARK: lyrics (LRCLIB)
    private struct Rec: Decodable { let trackName: String?; let name: String?; let syncedLyrics: String?; let plainLyrics: String?; let instrumental: Bool?; let duration: Double? }
    private static func has(_ r: Rec?) -> Bool { guard let r else { return false }; return (r.syncedLyrics?.isEmpty == false) || (r.plainLyrics?.isEmpty == false) || r.instrumental == true }
    private static func pick(_ r: Rec) -> LrcLib.Result {
        LrcLib.Result(synced: r.syncedLyrics?.nilIfEmpty, plain: r.plainLyrics?.nilIfEmpty ?? (r.instrumental == true ? "♪ Instrumental ♪" : nil))
    }
    private static func url(_ base: String, _ q: [(String, String)]) -> URL {
        var c = URLComponents(string: base)!; c.queryItems = q.map { URLQueryItem(name: $0.0, value: $0.1) }; return c.url!
    }
    private static let lrclib = "https://lrclib.net/api"

    /// Lyrics following the plan. Network failures throw, so nothing is marked "not found" by mistake.
    static func findLyrics(title: String, artist: String, durationSec: Int, get: Get) async throws -> LrcLib.Result? {
        let p = plan(title: title, artist: artist)
        let bySynced: (Rec, Rec) -> Bool = { ($0.syncedLyrics?.isEmpty == false ? 0 : 1) < ($1.syncedLyrics?.isEmpty == false ? 0 : 1) }
        for pair in p.withArtist {
            var q = [("track_name", pair[0]), ("artist_name", pair[1])]
            if durationSec > 0 { q.append(("duration", String(durationSec))) }
            if let d = try await get(url("\(lrclib)/get", q)), let r = try? JSONDecoder().decode(Rec.self, from: d), has(r) { return pick(r) }
            if let d = try await get(url("\(lrclib)/search", [("track_name", pair[0]), ("artist_name", pair[1])])),
               let list = try? JSONDecoder().decode([Rec].self, from: d),
               let best = list.filter({ has($0) && close($0.duration ?? 0, durationSec) }).sorted(by: bySynced).first { return pick(best) }
        }
        // Title only: the uploader probably isn't the artist. Trust it only with a matching length (or an exact title when the length is unknown).
        for t in p.titleOnly {
            guard let d = try await get(url("\(lrclib)/search", [("q", t)])), let list = try? JSONDecoder().decode([Rec].self, from: d) else { continue }
            let ok = list.filter { r in
                let n = r.trackName ?? r.name
                return has(r) && sameTitle(n, t) && (durationSec > 0 ? close(r.duration ?? 0, durationSec, 5) : norm(n) == norm(t))
            }
            if let best = ok.sorted(by: bySynced).first { return pick(best) }
        }
        return nil
    }

    // MARK: artwork (Apple Music, then Deezer)
    private struct Itunes: Decodable { struct R: Decodable { let trackName: String?; let artistName: String?; let collectionName: String?; let trackTimeMillis: Double?; let artworkUrl100: String? }; let results: [R] }
    private struct Deezer: Decodable { struct R: Decodable { struct A: Decodable { let name: String? }; struct Al: Decodable { let title: String?; let cover_xl: String?; let cover_medium: String? }; let title: String?; let duration: Double?; let artist: A?; let album: Al? }; let data: [R]? }

    /// Up to `limit` cover candidates, best first, one per album.
    static func findArtwork(title: String, artist: String, durationSec: Int, limit: Int = 8, get: Get) async -> [Cover] {
        let p = plan(title: title, artist: artist)
        let want = cleanTitle(title)
        var scored: [(Cover, Double)] = []
        func score(_ c: Cover, _ d: Double) -> Double {
            (norm(cleanTitle(c.title)) == norm(p.titleOnly.first ?? want) ? 4 : 0)
            + (p.withArtist.contains { norm(c.artist).contains(norm($0[1])) } ? 2 : 0)
            + (durationSec > 0 && d > 0 ? max(0, 1 - abs(d - Double(durationSec)) / 10) : 0)
            - (matches(variant, c.title) && !matches(variant, want) ? 3 : 0)
        }
        func push(_ c: Cover, _ d: Double) { if !c.url.isEmpty, !scored.contains(where: { $0.0.url == c.url }) { scored.append((c, score(c, d))) } }
        func tryAll(_ term: String, _ accept: (String, String, Double) -> Bool) async {
            if let d = try? await get(url("https://itunes.apple.com/search", [("term", term), ("entity", "song"), ("limit", "15")])), let r = try? JSONDecoder().decode(Itunes.self, from: d) {
                for x in r.results {
                    let dur = (x.trackTimeMillis ?? 0) / 1000
                    guard let small = x.artworkUrl100, accept(x.trackName ?? "", x.artistName ?? "", dur) else { continue }
                    let big = small.replacingOccurrences(of: #"/\d+x\d+(bb)?\.(jpg|png)$"#, with: "/1200x1200bb.$2", options: .regularExpression)
                    push(Cover(url: big, thumb: small.replacingOccurrences(of: "100x100", with: "300x300"), title: x.trackName ?? "", artist: x.artistName ?? "", album: x.collectionName, source: "Apple Music"), dur)
                }
            }
            if let d = try? await get(url("https://api.deezer.com/search", [("q", term), ("limit", "15")])), let r = try? JSONDecoder().decode(Deezer.self, from: d) {
                for x in r.data ?? [] where accept(x.title ?? "", x.artist?.name ?? "", x.duration ?? 0) {
                    guard let big = x.album?.cover_xl else { continue }
                    push(Cover(url: big, thumb: x.album?.cover_medium ?? big, title: x.title ?? "", artist: x.artist?.name ?? "", album: x.album?.title, source: "Deezer"), x.duration ?? 0)
                }
            }
        }
        for pair in p.withArtist where scored.count < limit * 2 {
            let (t, a) = (pair[0], pair[1])
            await tryAll("\(a) \(t)") { rt, ra, d in sameTitle(rt, t) && (norm(ra).contains(norm(a)) || norm(a).contains(norm(ra)) || (durationSec > 0 && close(d, durationSec, 4))) }
        }
        for t in p.titleOnly where scored.count < limit {
            await tryAll(t) { rt, _, d in sameTitle(rt, t) && (durationSec > 0 ? close(d, durationSec, 5) : norm(rt) == norm(t)) }
        }
        var seen = Set<String>()
        return scored.sorted { $0.1 > $1.1 }.map(\.0)
            .filter { seen.insert("\(norm($0.album ?? $0.title))|\(norm($0.artist).split(separator: " ").first.map(String.init) ?? "")").inserted }
            .prefix(limit).map { $0 }
    }

    /// The real network: GET with a few retries (404 → nil).
    static let web: Get = { url in
        var last: Error = URLError(.unknown)
        for attempt in 0..<3 {
            if attempt > 0 { try await Task.sleep(nanoseconds: UInt64(1_000_000_000 * (1 << (attempt - 1)))) }
            var req = URLRequest(url: url, timeoutInterval: 20)
            req.setValue("Pulse iOS (https://github.com/Panos-Jr/Pulse)", forHTTPHeaderField: "User-Agent")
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
}
