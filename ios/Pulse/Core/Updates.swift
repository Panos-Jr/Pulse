import Foundation
import Observation

/// Checks latest.json (published with every release) for a newer Pulse. A sideloaded iPhone app can't replace
/// itself, so this only tells you, with links to the new .ipa and to Sideloadly.
@Observable @MainActor
final class UpdateChecker {
    static let latestURL = URL(string: "https://github.com/Panos-Jr/Pulse/releases/latest/download/latest.json")!
    static let sideloadly = URL(string: "https://sideloadly.io/index.html")!
    struct Release: Equatable { let version: String; let notes: String; let ipa: URL?; let page: URL }

    private(set) var available: Release?
    @ObservationIgnored private let defaults: UserDefaults
    @ObservationIgnored let current: String

    init(defaults: UserDefaults = .standard, current: String = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "0") {
        self.defaults = defaults; self.current = current
    }

    /// 1 if a > b, -1 if a < b, 0 if equal ("1.10.0" > "1.9.2"; a pre-release is older than its release).
    nonisolated static func compare(_ a: String, _ b: String) -> Int {
        func parse(_ v: String) -> ([Int], String?) {
            let s = v.hasPrefix("v") ? String(v.dropFirst()) : v
            let parts = s.split(separator: "-", maxSplits: 1).map(String.init)
            return (parts[0].split(separator: ".").map { Int($0) ?? 0 }, parts.count > 1 ? parts[1] : nil)
        }
        let (x, xp) = parse(a), (y, yp) = parse(b)
        for i in 0..<3 { let p = i < x.count ? x[i] : 0, q = i < y.count ? y[i] : 0; if p != q { return p > q ? 1 : -1 } }
        switch (xp, yp) { case (nil, nil): return 0; case (nil, _): return 1; case (_, nil): return -1; case let (p?, q?): return p == q ? 0 : (p > q ? 1 : -1) }
    }

    nonisolated static func parse(_ data: Data) -> Release? {
        struct Asset: Decodable { let url: String }
        struct Latest: Decodable { let version: String; let notes: String?; let page: String?; let assets: [String: Asset]? }
        guard let l = try? JSONDecoder().decode(Latest.self, from: data) else { return nil }
        return Release(version: l.version, notes: l.notes ?? "", ipa: l.assets?["ios-ipa"].flatMap { URL(string: $0.url) },
                       page: URL(string: l.page ?? "") ?? URL(string: "https://github.com/Panos-Jr/Pulse/releases/latest")!)
    }

    /// Checks at most every 12 hours (or now when `force`).
    func check(force: Bool = false) async {
        let last = defaults.double(forKey: "updates.checkedAt")
        if !force, Date().timeIntervalSince1970 - last < 12 * 3600 { return }
        var req = URLRequest(url: Self.latestURL, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 20)
        req.setValue("Pulse iOS", forHTTPHeaderField: "User-Agent")
        guard let (data, res) = try? await URLSession.shared.data(for: req), (res as? HTTPURLResponse)?.statusCode == 200, let r = Self.parse(data) else { return }
        defaults.set(Date().timeIntervalSince1970, forKey: "updates.checkedAt")
        available = Self.compare(r.version, current) > 0 && defaults.string(forKey: "updates.skipped") != r.version ? r : nil
    }
    func later() { if let v = available?.version { defaults.set(v, forKey: "updates.skipped") }; available = nil }
}
