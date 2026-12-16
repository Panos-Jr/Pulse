import Foundation
import Observation
import UIKit

/// Pairing, syncing and the computer's downloads, as seen from the iPhone.
@Observable @MainActor
final class SyncManager {
    struct Pairing: Codable, Equatable { var host: String; var port: Int; var computer: String }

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

    var isPaired: Bool { pairing != nil && token != nil }
    var canDownload: Bool { isPaired && features.contains("download") }
    var activeJobs: Int { jobs.filter(\.isActive).count }
    var api: SyncAPI? { pairing.map { SyncAPI(host: $0.host, port: $0.port, token: token) } }

    init(library: Library, defaults: UserDefaults = .standard) {
        self.library = library; self.defaults = defaults
        if let d = defaults.data(forKey: "sync.pairing"), let p = try? JSONDecoder().decode(Pairing.self, from: d) {
            pairing = p; token = Keychain.get("token")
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
        features = []; online = false; jobs = []; lastError = nil
    }
    /// The computer moved to a new address (found again via Bonjour).
    func relocate(host: String, port: Int) {
        guard var p = pairing, p.host != host || p.port != port else { return }
        p.host = host; p.port = port; pairing = p
        defaults.set(try? JSONEncoder().encode(p), forKey: "sync.pairing")
    }

    /// Checks the computer is reachable and what it can do.
    func refresh() async {
        guard let api else { return }
        do {
            let h = try await api.hello()
            features = Set(h.features ?? []); online = true
            if var p = pairing, p.computer != h.name { p.computer = h.name; pairing = p }
        } catch {
            online = false
            // Bonjour may know a new address (DHCP gave the computer another IP)
            if let p = pairing, let f = discovery.found.first(where: { $0.name == p.computer }) {
                relocate(host: f.host, port: f.port)
                if let h = try? await api.hello() { features = Set(h.features ?? []); online = true }
            }
        }
    }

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
        guard let api else { return }
        syncing = true; lastError = nil
        progress = SyncProgress(phase: "Connecting")
        UIApplication.shared.isIdleTimerDisabled = true
        let bg = UIApplication.shared.beginBackgroundTask(withName: "Pulse sync")
        defer {
            syncing = false; progress = nil
            UIApplication.shared.isIdleTimerDisabled = false
            UIApplication.shared.endBackgroundTask(bg)
        }
        do {
            let r = try await SyncEngine(api: api, local: IOSSyncLocal(library: library)).run { [weak self] p in self?.progress = p }
            online = true
            lastResult = r.summary; lastSync = Date()
            defaults.set(lastSync, forKey: "sync.last"); defaults.set(lastResult, forKey: "sync.lastResult")
            library.flush()
        } catch is CancellationError {
            lastError = "Sync stopped"
        } catch let e as SyncError where e.status == 401 {
            lastError = "Your computer forgot this phone. Pair again."; forget()
        } catch {
            online = false
            lastError = "Couldn't reach \(pairing?.computer ?? "your computer"). Is Pulse open on it, on the same Wi-Fi?"
        }
        if pendingSync { pendingSync = false; sync() }
    }

    // MARK: remote downloads & search
    func requestDownload(_ url: String, label: String? = nil) async throws -> Bool {
        guard let api else { throw SyncError(message: "Pair with your computer first", status: 0) }
        let r = try await api.requestDownload(url, label: label)
        await pollJobs()
        startPolling()
        return r.duplicate != true
    }
    func search(_ q: String, source: String) async throws -> [SearchHit] {
        guard let api else { throw SyncError(message: "Pair with your computer first", status: 0) }
        return try await api.search(q, source: source)
    }
    func pollJobs() async {
        guard let api, isPaired else { return }
        guard let j = try? await api.jobs() else { online = false; return }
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
