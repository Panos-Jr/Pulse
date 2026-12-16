import Foundation
import Observation
import UIKit

/// Pairing, syncing and the computer's downloads, as seen from the iPhone.
@Observable @MainActor
final class SyncManager {
    /// One way to reach the computer. `kind`: lan, tailscale, other (learned from the computer) or nil; `manual` if you typed it.
    struct Endpoint: Codable, Hashable, Identifiable, Sendable {
        var host: String; var port: Int; var kind: String? = nil; var manual = false
        var id: String { "\(host):\(port)" }
        var label: String {
            switch kind { case "tailscale": "Tailscale"; case "lan": "Home network"; case "other": "Other network"; default: manual ? "Added by you" : "" }
        }
    }
    /// The paired computer: the address in use, the alternatives, and its name (the token is in the Keychain).
    struct Pairing: Codable, Equatable {
        var host: String; var port: Int; var computer: String
        var extra: [Endpoint]? = nil   // optional so pairings saved by 1.1.0 still decode
        var current: Endpoint { Endpoint(host: host, port: port) }
    }

    private(set) var pairing: Pairing?
    private(set) var features: Set<String> = []
    private(set) var online = false
    private(set) var syncing = false
    private(set) var progress: SyncProgress?
    private(set) var lastResult: String?
    private(set) var lastError: String?
    private(set) var lastSync: Date?
    private(set) var jobs: [RemoteJob] = []
    let discovery = Discovery()

    @ObservationIgnored private let library: Library
    @ObservationIgnored private let defaults: UserDefaults
    @ObservationIgnored private var token: String?
    @ObservationIgnored private var syncTask: Task<Void, Never>?
    @ObservationIgnored private var pollTask: Task<Void, Never>?
    @ObservationIgnored private var finishedJobs = Set<String>()
    @ObservationIgnored private var pendingSync = false
    @ObservationIgnored private var verifiedAt: Date?
    private(set) var connecting = false

    var isPaired: Bool { pairing != nil && token != nil }
    var canDownload: Bool { isPaired && features.contains("download") }
    var activeJobs: Int { jobs.filter(\.isActive).count }
    var api: SyncAPI? { pairing.map { SyncAPI(host: $0.host, port: $0.port, token: token) } }

    /// `token` is for tests; the app reads it from the Keychain.
    init(library: Library, defaults: UserDefaults = .standard, token: String? = nil) {
        self.library = library; self.defaults = defaults
        if let d = defaults.data(forKey: "sync.pairing"), let p = try? JSONDecoder().decode(Pairing.self, from: d) {
            pairing = p; self.token = token ?? Keychain.get("token")
        }
        lastSync = defaults.object(forKey: "sync.last") as? Date
        lastResult = defaults.string(forKey: "sync.lastResult")
    }

    static var deviceName: String { UIDevice.current.name }

    // MARK: pairing
    func pair(host rawHost: String, port: Int, code: String) async throws {
        let host = rawHost.trimmingCharacters(in: .whitespaces)
        let probe = SyncAPI(host: host, port: port, token: nil)
        _ = try await probe.hello()
        let (tok, name) = try await probe.pair(code: code.filter(\.isNumber), device: Self.deviceName)
        Keychain.set("token", tok); token = tok
        let p = Pairing(host: host, port: port, computer: name)
        defaults.set(try? JSONEncoder().encode(p), forKey: "sync.pairing")
        pairing = p; lastError = nil; finishedJobs = []
        await refresh()
        sync()
    }
    func forget() {
        syncTask?.cancel(); pollTask?.cancel()
        Keychain.set("token", nil); token = nil
        defaults.removeObject(forKey: "sync.pairing"); pairing = nil
        features = []; online = false; jobs = []; lastError = nil; verifiedAt = nil
    }
    private func save(_ p: Pairing) { pairing = p; defaults.set(try? JSONEncoder().encode(p), forKey: "sync.pairing") }

    // MARK: addresses
    /// Every address to try: the one in use, alternatives (learned or typed), and what Bonjour sees on this Wi-Fi.
    var endpoints: [Endpoint] {
        guard let p = pairing else { return [] }
        var out = [p.current], seen: Set<String> = [p.current.id]
        for e in p.extra ?? [] where seen.insert(e.id).inserted { out.append(e) }
        for f in discovery.found where f.name == p.computer {
            let e = Endpoint(host: f.host, port: f.port, kind: "lan")
            if seen.insert(e.id).inserted { out.append(e) }
        }
        return out
    }
    /// Makes an address the one in use; the old one stays as an alternative.
    func use(_ e: Endpoint) {
        guard var p = pairing, e.id != p.current.id else { return }
        var extra = (p.extra ?? []).filter { $0.id != e.id }
        if !extra.contains(where: { $0.id == p.current.id }) { extra.insert(p.current, at: 0) }
        p.host = e.host; p.port = e.port; p.extra = extra
        save(p)
    }
    /// Adds an address by hand ("100.101.2.3", "my-pc.tailnet.ts.net:47800"). Port defaults to the current one.
    @discardableResult func addAddress(_ raw: String) -> Bool {
        guard var p = pairing else { return false }
        var a = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        for pre in ["http://", "https://"] where a.lowercased().hasPrefix(pre) { a.removeFirst(pre.count) }
        a = a.split(separator: "/").first.map(String.init) ?? a
        var host = a, port = p.port
        if let i = a.lastIndex(of: ":"), a.filter({ $0 == ":" }).count == 1, let n = Int(a[a.index(after: i)...]) { host = String(a[..<i]); port = n }
        guard !host.isEmpty, host.range(of: #"^[A-Za-z0-9.\-]+$"#, options: .regularExpression) != nil, (1...65535).contains(port) else { return false }
        let e = Endpoint(host: host, port: port, kind: host.hasPrefix("100.") ? "tailscale" : nil, manual: true)
        guard e.id != p.current.id else { return true }
        p.extra = [e] + (p.extra ?? []).filter { $0.id != e.id }
        save(p); verifiedAt = nil
        return true
    }
    func removeAddress(_ e: Endpoint) {
        guard var p = pairing else { return }
        p.extra = (p.extra ?? []).filter { $0.id != e.id }
        save(p)
    }
    /// Remembers the addresses the computer reported (Tailscale etc.), so they work later away from home. Typed ones are kept.
    private func learn(_ addrs: [RemoteAddress]) {
        guard var p = pairing, !addrs.isEmpty else { return }
        let learned = addrs.map { Endpoint(host: $0.host, port: $0.port, kind: $0.kind) }.filter { $0.id != p.current.id }
        let manual = (p.extra ?? []).filter { $0.manual && !learned.contains($0) }
        let next = manual + learned.filter { l in !manual.contains { $0.id == l.id } }
        if next != (p.extra ?? []) { p.extra = next; save(p) }
    }

    /// Finds an address where the paired computer answers, trying all of them at once.
    /// Each one must prove it holds this phone's pairing (`/api/verify`) before the token is ever sent there,
    /// so adding an address needs no new code: a different machine at that address can't answer.
    @discardableResult func connect(force: Bool = false) async -> Bool {
        guard let p = pairing, let token else { return false }
        if !force, online, let v = verifiedAt, Date().timeIntervalSince(v) < 60 { return true }
        connecting = true
        defer { connecting = false }
        let candidates = endpoints
        let currentId = p.current.id
        let winner: (Endpoint, String?)? = await withTaskGroup(of: (Endpoint, String?)?.self) { group in
            for e in candidates {
                group.addTask {
                    let probe = SyncAPI(host: e.host, port: e.port, token: nil)
                    do { return (e, try await probe.verify(token: token)) }
                    catch let err as SyncError where err.status == 401 && e.id == currentId {
                        // Pulse 1.1.0 on the computer has no /verify: trust only the address we paired on
                        return (try? await probe.hello()) != nil ? (e, nil) : nil
                    } catch { return nil }
                }
            }
            for await r in group { if let r { group.cancelAll(); return r } }
            return nil
        }
        guard let (e, name) = winner else { online = false; verifiedAt = nil; return false }
        use(e)
        if let name, var p2 = pairing, p2.computer != name { p2.computer = name; save(p2) }
        if let h = try? await api?.hello() { features = Set(h.features ?? []) }
        online = true; verifiedAt = Date()
        return true
    }

    /// Checks the computer is reachable (on any of its addresses) and what it can do.
    func refresh() async { await connect(force: true) }

    // MARK: sync
    func sync() {
        guard isPaired else { return }
        if syncing { pendingSync = true; return }
        syncTask = Task { await runSync() }
    }
    func syncIfStale() {
        if let lastSync, Date().timeIntervalSince(lastSync) < 120 { return }
        sync()
    }
    func cancelSync() { syncTask?.cancel() }

    private func runSync() async {
        syncing = true; lastError = nil
        progress = SyncProgress(phase: "Connecting")
        guard await connect(), let api else {
            syncing = false; progress = nil
            lastError = "Couldn't reach \(pairing?.computer ?? "your computer") on any of its addresses. Is Pulse open on it? Away from home, add its Tailscale address under Addresses."
            if pendingSync { pendingSync = false }
            return
        }
        UIApplication.shared.isIdleTimerDisabled = true
        let bg = UIApplication.shared.beginBackgroundTask(withName: "Pulse sync")
        defer {
            syncing = false; progress = nil
            UIApplication.shared.isIdleTimerDisabled = false
            UIApplication.shared.endBackgroundTask(bg)
        }
        do {
            let r = try await SyncEngine(api: api, local: IOSSyncLocal(library: library)).run { [weak self] p in self?.progress = p }
            online = true; verifiedAt = Date()
            learn(r.addresses)
            lastResult = r.summary; lastSync = Date()
            defaults.set(lastSync, forKey: "sync.last"); defaults.set(lastResult, forKey: "sync.lastResult")
            library.flush()
        } catch is CancellationError {
            lastError = "Sync stopped"
        } catch let e as SyncError where e.status == 401 {
            lastError = "Your computer forgot this phone. Pair again."; forget()
        } catch {
            online = false; verifiedAt = nil
            lastError = "Lost the connection to \(pairing?.computer ?? "your computer") during the sync. Try again."
        }
        if pendingSync { pendingSync = false; sync() }
    }

    // MARK: remote downloads & search
    func requestDownload(_ url: String, label: String? = nil) async throws -> Bool {
        await connect()
        guard let api else { throw SyncError(message: "Pair with your computer first", status: 0) }
        let r = try await api.requestDownload(url, label: label)
        await pollJobs()
        startPolling()
        return r.duplicate != true
    }
    func search(_ q: String, source: String) async throws -> [SearchHit] {
        await connect()
        guard let api else { throw SyncError(message: "Pair with your computer first", status: 0) }
        return try await api.search(q, source: source)
    }
    func pollJobs() async {
        guard isPaired, await connect(), let api else { return }
        guard let j = try? await api.jobs() else { online = false; verifiedAt = nil; return }
        online = true
        let first = jobs.isEmpty && finishedJobs.isEmpty
        var newlySaved = false
        for job in j where job.state == "done" && !finishedJobs.contains(job.id) {
            finishedJobs.insert(job.id)
            if !first && (job.saved ?? 0) > 0 { newlySaved = true }
        }
        if first { for job in j where job.isActive == false { finishedJobs.insert(job.id) } }
        jobs = j
        if newlySaved { sync() }   // the computer finished downloading: bring the songs over
    }
    /// Polls while the computer has active downloads (and briefly after), then stops.
    func startPolling() {
        guard pollTask == nil else { return }
        pollTask = Task { [weak self] in
            var idle = 0
            while !Task.isCancelled, let self, self.isPaired, idle < 3 {
                await self.pollJobs()
                idle = self.activeJobs > 0 ? 0 : idle + 1
                try? await Task.sleep(nanoseconds: 2_000_000_000)
            }
            self?.pollTask = nil
        }
    }
}
