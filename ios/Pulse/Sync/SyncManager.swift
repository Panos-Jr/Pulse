import Foundation
import Network
import Observation
import UIKit

/// Every computer this iPhone is paired with, syncing with all of them, and their downloads.
@Observable @MainActor
final class SyncManager {
    /// One way to reach a computer. `kind`: lan, tailscale, other (learned from the computer) or nil; `manual` if you typed it.
    struct Endpoint: Codable, Hashable, Identifiable, Sendable {
        var host: String; var port: Int; var kind: String? = nil; var manual = false
        var id: String { "\(host):\(port)" }
        var label: String {
            switch kind { case "tailscale": "Tailscale"; case "lan": "Home network"; case "other": "Other network"; default: manual ? "Added by you" : "" }
        }
    }

    /// A paired computer ("slot"): the address in use, alternatives, its name and last result. Its token is in the Keychain.
    struct Computer: Codable, Equatable, Identifiable {
        /// SyncRules.deviceId(token): unique per pairing, reveals nothing.
        var id: String
        var host: String; var port: Int; var name: String
        var extra: [Endpoint] = []
        var lastSync: Date? = nil
        var lastResult: String? = nil
        var current: Endpoint { Endpoint(host: host, port: port) }

        /// Makes an address the one in use; the old one stays as an alternative.
        mutating func use(_ e: Endpoint) {
            guard e.id != current.id else { return }
            var rest = extra.filter { $0.id != e.id }
            if !rest.contains(where: { $0.id == current.id }) { rest.insert(current, at: 0) }
            host = e.host; port = e.port; extra = rest
        }
        /// Remembers the addresses the computer reported (Tailscale etc.); typed ones are kept.
        mutating func learn(_ addrs: [RemoteAddress]) {
            guard !addrs.isEmpty else { return }
            let cur = current.id
            let learned = addrs.map { Endpoint(host: $0.host, port: $0.port, kind: $0.kind) }.filter { $0.id != cur }
            let manual = extra.filter { $0.manual }
            extra = manual + learned.filter { l in !manual.contains { $0.id == l.id } }
        }
    }

    /// What we know about a computer right now (not saved).
    struct Status: Equatable { var online = false; var features: Set<String> = []; var verifiedAt: Date? = nil; var connecting = false }

    /// Pulse 1.1 saved one pairing like this.
    private struct LegacyPairing: Codable { var host: String; var port: Int; var computer: String; var extra: [Endpoint]? }

    private(set) var computers: [Computer] = []
    private(set) var status: [String: Status] = [:]
    private(set) var syncing = false
    private(set) var progress: SyncProgress?
    private(set) var lastResult: String?
    private(set) var lastError: String?
    private(set) var lastSync: Date?
    private(set) var jobs: [RemoteJob] = []
    /// Songs a computer removed that are still on this phone, waiting for "remove here too" or "keep".
    private(set) var held: [HeldRemoval] = []
    /// Also sync automatically on mobile data (off: automatic syncs wait for Wi-Fi; Sync now always goes).
    private(set) var syncOnMobileData = false
    func setSyncOnMobileData(_ on: Bool) { syncOnMobileData = on; defaults.set(on, forKey: "sync.mobileData") }
    let discovery = Discovery()
    @ObservationIgnored private let path = NWPathMonitor()
    @ObservationIgnored private var onCellular = false

    @ObservationIgnored private let library: Library
    @ObservationIgnored private let defaults: UserDefaults
    @ObservationIgnored private var tokens: [String: String] = [:]
    @ObservationIgnored private let useKeychain: Bool
    @ObservationIgnored private var syncTask: Task<Void, Never>?
    @ObservationIgnored private var pollTask: Task<Void, Never>?
    @ObservationIgnored private var finishedJobs = Set<String>()
    @ObservationIgnored private var jobsSeeded = false
    @ObservationIgnored private var pendingSync = false

    var isPaired: Bool { !computers.isEmpty }
    var main: Computer? { computers.first }
    var online: Bool { computers.contains { status[$0.id]?.online == true } }
    /// Some paired computer can run downloads for this phone (Pulse 1.1+ on it).
    var canDownload: Bool { computers.contains { status[$0.id]?.features.contains("download") == true } }
    var activeJobs: Int { jobs.filter(\.isActive).count }
    var connecting: Bool { status.values.contains(where: \.connecting) }
    func api(_ c: Computer) -> SyncAPI { SyncAPI(host: c.host, port: c.port, token: tokens[c.id]) }

    /// `tokens` is for tests (slot id → token); the app keeps them in the Keychain.
    init(library: Library, defaults: UserDefaults = .standard, tokens: [String: String]? = nil) {
        self.library = library; self.defaults = defaults; self.useKeychain = tokens == nil
        syncOnMobileData = defaults.bool(forKey: "sync.mobileData")
        if let d = defaults.data(forKey: "sync.computers"), let list = try? JSONDecoder().decode([Computer].self, from: d) { computers = list }
        // Deleting the app clears its settings but not the Keychain: the paired computers come back with their tokens
        else if tokens == nil, let s = Keychain.get("computers"), let list = try? JSONDecoder().decode([Computer].self, from: Data(s.utf8)) { computers = list }
        if let d = defaults.data(forKey: "sync.held"), let list = try? JSONDecoder().decode([HeldRemoval].self, from: d) { held = list }
        if let tokens { self.tokens = tokens } else {
            for c in computers { keychainToken(c.id).map { self.tokens[c.id] = $0 } }
            migrate()
        }
        computers.removeAll { self.tokens[$0.id] == nil }   // a slot without its token can't be used
        lastSync = defaults.object(forKey: "sync.last") as? Date
        lastResult = defaults.string(forKey: "sync.lastResult")
        path.pathUpdateHandler = { [weak self] p in
            let cell = p.usesInterfaceType(.cellular) && !p.usesInterfaceType(.wifi) && !p.usesInterfaceType(.wiredEthernet)
            Task { @MainActor in self?.onCellular = cell }
        }
        path.start(queue: DispatchQueue(label: "pulse.path"))
    }
    private func keychainToken(_ id: String) -> String? { Keychain.get("token.\(id)") }

    /// Turns Pulse 1.1's single pairing into the first slot.
    private func migrate() {
        guard let d = defaults.data(forKey: "sync.pairing"), let old = try? JSONDecoder().decode(LegacyPairing.self, from: d),
              let token = Keychain.get("token") else { return }
        let id = SyncRules.deviceId(token: token)
        Keychain.set("token.\(id)", token); tokens[id] = token
        if !computers.contains(where: { $0.id == id }) {
            computers.insert(Computer(id: id, host: old.host, port: old.port, name: old.computer, extra: old.extra ?? [],
                                      lastSync: defaults.object(forKey: "sync.last") as? Date, lastResult: defaults.string(forKey: "sync.lastResult")), at: 0)
        }
        save()
        Keychain.set("token", nil); defaults.removeObject(forKey: "sync.pairing")
    }

    static var deviceName: String { UIDevice.current.name }
    private func save() {
        let d = try? JSONEncoder().encode(computers)
        defaults.set(d, forKey: "sync.computers")
        if useKeychain { Keychain.set("computers", computers.isEmpty ? nil : d.flatMap { String(data: $0, encoding: .utf8) }) }
    }
    private func edit(_ id: String, _ change: (inout Computer) -> Void) {
        guard let i = computers.firstIndex(where: { $0.id == id }) else { return }
        change(&computers[i]); save()
    }
    func computer(_ id: String) -> Computer? { computers.first { $0.id == id } }

    // MARK: pairing
    /// Pairs with a computer (another slot; pairing again with the same computer replaces its old slot).
    func pair(host rawHost: String, port: Int, code: String) async throws {
        let host = rawHost.trimmingCharacters(in: .whitespaces)
        let probe = SyncAPI(host: host, port: port, token: nil)
        _ = try await probe.hello()
        let (tok, name) = try await probe.pair(code: code.filter(\.isNumber), device: Self.deviceName)
        let c = Computer(id: SyncRules.deviceId(token: tok), host: host, port: port, name: name)
        for old in computers where old.name == name && old.id != c.id { forget(old.id) }
        if useKeychain { Keychain.set("token.\(c.id)", tok) }
        tokens[c.id] = tok
        computers.append(c); save()
        lastError = nil
        await connect(c.id, force: true)
        sync(only: c.id)
    }
    func forget(_ id: String) {
        if useKeychain { Keychain.set("token.\(id)", nil) }
        tokens[id] = nil; status[id] = nil
        computers.removeAll { $0.id == id }; save()
        jobs.removeAll { $0.computerId == id }
    }
    /// Moves a computer to the top: it's tried first for downloads and searches.
    func makeMain(_ id: String) {
        guard let i = computers.firstIndex(where: { $0.id == id }) else { return }
        computers.insert(computers.remove(at: i), at: 0); save()
    }

    // MARK: addresses
    /// Every address to try for a computer: the one in use, alternatives, and what Bonjour sees on this Wi-Fi.
    func endpoints(_ id: String) -> [Endpoint] {
        guard let c = computer(id) else { return [] }
        var out = [c.current], seen: Set<String> = [c.current.id]
        for e in c.extra where seen.insert(e.id).inserted { out.append(e) }
        for f in discovery.found where f.name == c.name {
            let e = Endpoint(host: f.host, port: f.port, kind: "lan")
            if seen.insert(e.id).inserted { out.append(e) }
        }
        return out
    }
    /// Adds an address by hand ("100.101.2.3", "my-pc.tailnet.ts.net:47800"). Port defaults to the current one.
    @discardableResult func addAddress(_ raw: String, to id: String) -> Bool {
        guard let c = computer(id), let e = Self.parseAddress(raw, defaultPort: c.port) else { return false }
        guard e.id != c.current.id else { return true }
        edit(id) { $0.extra = [e] + $0.extra.filter { $0.id != e.id } }
        status[id]?.verifiedAt = nil
        return true
    }
    func removeAddress(_ e: Endpoint, from id: String) { edit(id) { $0.extra.removeAll { $0.id == e.id } } }

    static func parseAddress(_ raw: String, defaultPort: Int) -> Endpoint? {
        var a = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        for pre in ["http://", "https://"] where a.lowercased().hasPrefix(pre) { a.removeFirst(pre.count) }
        a = a.split(separator: "/").first.map(String.init) ?? a
        var host = a, port = defaultPort
        if let i = a.lastIndex(of: ":"), a.filter({ $0 == ":" }).count == 1, let n = Int(a[a.index(after: i)...]) { host = String(a[..<i]); port = n }
        guard !host.isEmpty, host.range(of: #"^[A-Za-z0-9.\-]+$"#, options: .regularExpression) != nil, (1...65535).contains(port) else { return nil }
        return Endpoint(host: host, port: port, kind: host.hasPrefix("100.") ? "tailscale" : nil, manual: true)
    }

    /// Finds an address where this computer answers, trying all of them at once.
    /// Each must prove it holds this phone's pairing (`/api/verify`) before the token is ever sent there,
    /// so adding an address needs no new code: a different machine at that address can't answer.
    @discardableResult func connect(_ id: String, force: Bool = false) async -> Bool {
        guard let c = computer(id), let token = tokens[id] else { return false }
        if !force, let s = status[id], s.online, let v = s.verifiedAt, Date().timeIntervalSince(v) < 60 { return true }
        status[id, default: Status()].connecting = true
        defer { status[id]?.connecting = false }
        let candidates = endpoints(id)
        let currentId = c.current.id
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
        guard let (e, name) = winner else { status[id]?.online = false; status[id]?.verifiedAt = nil; return false }
        edit(id) { $0.use(e); if let name { $0.name = name } }
        var features: Set<String> = []
        if let c2 = computer(id), let h = try? await api(c2).hello() { features = Set(h.features ?? []) }
        status[id] = Status(online: true, features: features, verifiedAt: Date())
        return true
    }

    /// Checks every computer (on any of its addresses) and what each can do.
    func refresh() async {
        await withTaskGroup(of: Void.self) { g in for c in computers { g.addTask { await self.connect(c.id, force: true) } } }
    }

    // MARK: sync
    /// Syncs with every computer (or just one). Round 1 visits each in turn; round 2 passes what later computers
    /// sent on to the earlier ones, so every computer and this phone end up with the same music, likes and playlists.
    func sync(only: String? = nil) {
        guard isPaired else { return }
        if syncing { pendingSync = true; return }
        syncTask = Task { await runSync(only: only) }
    }
    func syncIfStale() {
        if let lastSync, Date().timeIntervalSince(lastSync) < 120 { return }
        if onCellular && !syncOnMobileData { return }   // automatic syncs wait for Wi-Fi unless you allow mobile data
        sync()
    }
    func cancelSync() { syncTask?.cancel() }

    private func runSync(only: String?) async {
        let list = computers.filter { only == nil || $0.id == only }
        guard !list.isEmpty else { syncing = false; progress = nil; UIApplication.shared.isIdleTimerDisabled = false; return }
        syncing = true; lastError = nil
        progress = SyncProgress(phase: "Connecting")
        UIApplication.shared.isIdleTimerDisabled = true
        let bg = UIApplication.shared.beginBackgroundTask(withName: "Pulse sync")
        var again = false   // a sync was asked for while this one ran: it follows straight on (syncing stays true)
        defer {
            if !again { syncing = false; progress = nil; UIApplication.shared.isIdleTimerDisabled = false }
            UIApplication.shared.endBackgroundTask(bg)
        }
        var reached: [String] = [], failures: [String] = [], received = 0, sent = 0
        var heldNow: [HeldRemoval] = []
        rounds: for round in 1...2 {
            let targets = round == 1 ? list.map(\.id) : Array(reached.dropLast())
            if round == 2 && targets.isEmpty { break }
            for id in targets {
                if Task.isCancelled { break rounds }
                guard let c = computer(id) else { continue }
                let label = list.count > 1 ? "\(c.name): " : ""
                progress = SyncProgress(phase: "\(label)connecting")
                guard await connect(id) else {
                    if round == 1 { failures.append("\(c.name): couldn't reach it on any of its addresses") }
                    edit(id) { $0.lastResult = "Couldn't reach it. Is Pulse open on it? Away from home, add its Tailscale address." }
                    continue
                }
                do {
                    // songs removed on a computer are only removed here after you say so; removals made here just go through
                    let r = try await SyncEngine(api: api(computer(id) ?? c), local: IOSSyncLocal(library: library)).run(confirmRemovals: true) { [weak self] p in
                        self?.progress = SyncProgress(phase: label + p.phase, done: p.done, total: p.total)
                    }
                    status[id]?.verifiedAt = Date()
                    edit(id) { $0.learn(r.addresses); $0.lastSync = Date(); $0.lastResult = r.summary }
                    if round == 1 { reached.append(id) }
                    received += r.received; sent += r.sent
                    for t in r.held where !heldNow.contains(where: { $0.key == t.key }) { heldNow.append(HeldRemoval(key: t.key, title: t.title, artist: t.artist, from: c.name)) }
                } catch is CancellationError {
                    break rounds
                } catch let e as SyncError where e.status == 401 {
                    failures.append("\(c.name) forgot this phone. Pair again."); forget(id)
                } catch {
                    status[id]?.online = false; status[id]?.verifiedAt = nil
                    if round == 1 { failures.append("\(c.name): lost the connection during the sync") }
                    edit(id) { $0.lastResult = "Lost the connection during the sync. Try again." }
                }
            }
        }
        library.flush()
        if Task.isCancelled { lastError = "Sync stopped" }
        else if reached.isEmpty {
            lastError = failures.isEmpty ? "Couldn't sync" : failures.joined(separator: "\n") +
                (list.count == 1 ? ". Is Pulse open on it? Away from home, add its Tailscale address under Addresses." : "")
        } else {
            lastSync = Date()
            if list.count == 1, let c = computer(list[0].id) { lastResult = c.lastResult }
            else {
                var s = "Synced with \(reached.count) of \(list.count) computers"
                if received > 0 || sent > 0 { s += " · \(received) received, \(sent) sent" }
                lastResult = s
            }
            if !failures.isEmpty { lastError = failures.joined(separator: "\n") }
            defaults.set(lastSync, forKey: "sync.last"); defaults.set(lastResult, forKey: "sync.lastResult")
            setHeld(heldNow)   // what the computers we reached still want removed
        }
        // (calling sync() here would see `syncing` still true and drop the request)
        if pendingSync { pendingSync = false; again = true; syncTask = Task { await runSync(only: nil) } }
    }

    // MARK: songs removed on a computer
    private func setHeld(_ list: [HeldRemoval]) { held = list; defaults.set(try? JSONEncoder().encode(list), forKey: "sync.held") }
    /// Remove them here too (and remember it, like any removal).
    func removeHeld() {
        let keys = Set(held.map(\.key))
        library.remove(Set(library.tracks.filter { $0.syncKey.map(keys.contains) ?? false }.map(\.id)))
        setHeld([])
    }
    /// Keep them: they count as added again, and the next sync sends them back.
    func keepHeld() {
        let keys = Set(held.map(\.key))
        library.touchAdded(Set(library.tracks.filter { $0.syncKey.map(keys.contains) ?? false }.map(\.id)))
        setHeld([])
        sync()
    }

    // MARK: remote downloads & search (run by a computer: the main one if it answers, else any other)
    /// The computer that should do a download or search right now.
    private func worker() async -> Computer? {
        for c in computers {
            if await connect(c.id), status[c.id]?.features.contains("download") == true { return computer(c.id) }
        }
        return nil
    }
    func requestDownload(_ url: String, label: String? = nil) async throws -> Bool {
        guard isPaired else { throw SyncError(message: "Pair with your computer first", status: 0) }
        guard let c = await worker() else { throw SyncError(message: "None of your computers is reachable right now", status: 0) }
        let r = try await api(c).requestDownload(url, label: label)
        await pollJobs()
        startPolling()
        return r.duplicate != true
    }
    func search(_ q: String, source: String) async throws -> [SearchHit] {
        guard isPaired else { throw SyncError(message: "Pair with your computer first", status: 0) }
        guard let c = await worker() else { throw SyncError(message: "None of your computers is reachable right now", status: 0) }
        return try await api(c).search(q, source: source)
    }
    /// Refreshes every reachable computer's download list; a job that newly finished with songs starts a sync with that computer.
    func pollJobs() async {
        guard isPaired else { return }
        var all: [RemoteJob] = [], finishedOn: [String] = []
        for c in computers where status[c.id]?.features.contains("download") == true || status[c.id] == nil {
            guard await connect(c.id), let list = try? await api(computer(c.id) ?? c).jobs() else { continue }
            for var j in list {
                j.computerId = c.id; j.computer = c.name; j.id = "\(c.id):\(j.id)"
                if j.state == "done" && finishedJobs.insert(j.id).inserted && jobsSeeded && (j.saved ?? 0) > 0 { finishedOn.append(c.id) }
                all.append(j)
            }
        }
        if !jobsSeeded { for j in all where !j.isActive { finishedJobs.insert(j.id) }; jobsSeeded = true }
        jobs = all.sorted { ($0.createdAt ?? 0) > ($1.createdAt ?? 0) }
        if let id = finishedOn.first { sync(only: Set(finishedOn).count == 1 ? id : nil) }   // bring the new songs over
    }
    /// Polls while a computer has active downloads (and briefly after), then stops.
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

/// A song removed on a computer (`from`) that this phone still has.
struct HeldRemoval: Codable, Equatable, Identifiable { var key: String; var title: String; var artist: String; var from: String; var id: String { key } }
