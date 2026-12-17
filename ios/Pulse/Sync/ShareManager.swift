import Foundation
import Observation
import UIKit

/// Phone-to-phone: host a one-time session (merge everything, or send a selection) or join one.
@Observable @MainActor
final class ShareManager {
    enum State: Equatable {
        case idle, starting
        case hosting(code: String, mode: PhoneHost.Mode, addresses: [String], guest: String?, activity: String?)
        case joining(phase: String, done: Int, total: Int)
        case finished(String)
    }
    private(set) var state: State = .idle
    let discovery = Discovery(type: Discovery.shareType)
    @ObservationIgnored private var host: PhoneHost?
    @ObservationIgnored private let library: Library

    init(library: Library) { self.library = library }
    var name: String { UIDevice.current.name }
    var isBusy: Bool { switch state { case .hosting, .joining, .starting: true; default: false } }

    /// Starts hosting. For `.send`, `songs` are library track ids and `playlists` playlist ids.
    func host(_ mode: PhoneHost.Mode, songs: Set<String> = [], playlists: Set<String> = []) async {
        state = .starting
        let local = IOSSyncLocal(library: library)
        var selection: PhoneHost.Selection?
        if mode == .send {
            var keys = Set<String>()
            for id in songs { if let t = library.track(id), let k = await local.key(of: t) { keys.insert(k) } }
            // songs in the chosen playlists need keys too
            for p in library.livePlaylists where playlists.contains(p.id) { for t in library.tracks(in: p) { _ = await local.key(of: t) } }
            selection = PhoneHost.Selection(keys: keys, playlistIds: playlists)
        }
        let h = PhoneHost(local: local, name: name, mode: mode, selection: selection) { [weak self] ev in self?.handle(ev, mode: mode) }
        do { try h.start(); host = h } catch { state = .finished("Couldn't start the session: \(error.localizedDescription)"); return }
        UIApplication.shared.isIdleTimerDisabled = true   // the session needs Pulse open and the phone awake
    }

    private func handle(_ ev: PhoneHost.Event, mode: PhoneHost.Mode) {
        switch ev {
        case let .ready(port):
            guard let h = host else { return }
            state = .hosting(code: h.code, mode: mode, addresses: localIPv4Addresses().map { "\($0):\(port)" }, guest: nil, activity: nil)
        case let .joined(g):
            if case let .hosting(code, m, a, _, _) = state { state = .hosting(code: code, mode: m, addresses: a, guest: g, activity: "Connected") }
        case let .activity(text):
            if case let .hosting(code, m, a, g, _) = state { state = .hosting(code: code, mode: m, addresses: a, guest: g, activity: text) }
        case let .finished(received, sent):
            var guest = "the other phone"
            if case let .hosting(_, _, _, g, _) = state, let g { guest = g }
            state = .finished(mode == .send ? "Sent \(sent) song\(sent == 1 ? "" : "s") to \(guest)"
                              : "Done. \(received) received, \(sent) sent. Both phones now have the same music, likes and playlists.")
            stopHost()
            library.flush()
        case let .failed(msg):
            state = .finished("The session stopped: \(msg)"); stopHost()
        }
    }

    func stopHost() { host?.stop(); host = nil; UIApplication.shared.isIdleTimerDisabled = false }
    func reset() { stopHost(); state = .idle }

    /// Joins a session; throws with a message for the pairing step, then runs in the background.
    func join(host addr: String, port: Int, code: String) async throws {
        let pub = SyncAPI(host: addr, port: port, token: nil)
        let hello = try await pub.hello()
        guard hello.kind == "phone" else { throw SyncError(message: "That's a computer: pair with it in the Computer tab instead.", status: 0) }
        let send = hello.mode == "send"
        let (token, other) = try await pub.pair(code: code, device: name)
        state = .joining(phase: "Connecting to \(other)…", done: 0, total: 0)
        UIApplication.shared.isIdleTimerDisabled = true
        Task {
            defer { UIApplication.shared.isIdleTimerDisabled = false }
            let api = SyncAPI(host: addr, port: port, token: token)
            do {
                let r = try await SyncEngine(api: api, local: IOSSyncLocal(library: library)).run(receiveOnly: send) { [weak self] p in
                    self?.state = .joining(phase: p.phase, done: p.done, total: p.total)
                }
                await api.done(received: r.received, sent: r.sent)
                library.flush()
                state = .finished(send
                    ? "Got \(r.received) song\(r.received == 1 ? "" : "s") from \(other)" + (r.playlists > 0 ? " and \(r.playlists) playlist\(r.playlists == 1 ? "" : "s")" : "")
                    : "Done with \(other). \(r.received) received, \(r.sent) sent" + (r.failed > 0 ? ", \(r.failed) failed" : "") + ".")
            } catch {
                state = .finished("The session stopped: \(error.localizedDescription)")
            }
        }
    }
}
