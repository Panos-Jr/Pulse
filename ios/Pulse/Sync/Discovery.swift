import Foundation
import Network

/// Finds Pulse with Bonjour: computers (_pulse._tcp, published by the desktop hub) by default,
/// or phones hosting a phone-to-phone session (`Discovery.shareType`).
@Observable @MainActor
final class Discovery {
    static let computerType = "_pulse._tcp"
    static let shareType = "_pulse-share._tcp"
    let type: String
    init(type: String = Discovery.computerType) { self.type = type }

    struct Found: Identifiable, Hashable { var id: String { name }; let name: String; let host: String; let port: Int }
    private(set) var found: [Found] = []
    private(set) var searching = false
    @ObservationIgnored private var browser: NWBrowser?
    @ObservationIgnored private var resolving: [String: NWConnection] = [:]

    func start() {
        guard browser == nil else { return }
        let b = NWBrowser(for: .bonjour(type: type, domain: nil), using: .tcp)
        b.browseResultsChangedHandler = { [weak self] results, _ in
            Task { @MainActor in self?.update(results) }
        }
        b.stateUpdateHandler = { [weak self] st in
            Task { @MainActor in
                switch st { case .failed, .cancelled: self?.searching = false; self?.browser = nil
                default: self?.searching = true }
            }
        }
        b.start(queue: .main); browser = b; searching = true
    }
    func stop() {
        browser?.cancel(); browser = nil; searching = false
        resolving.values.forEach { $0.cancel() }; resolving = [:]
    }

    private func update(_ results: Set<NWBrowser.Result>) {
        let names = Set(results.compactMap { r -> String? in if case let .service(n, _, _, _) = r.endpoint { return n }; return nil })
        found.removeAll { !names.contains($0.name) }
        for r in results { if case let .service(name, _, _, _) = r.endpoint, !found.contains(where: { $0.name == name }) { resolve(name, r.endpoint) } }
    }

    /// Opens a throwaway TCP connection to learn the service's IPv4 address and port.
    private func resolve(_ name: String, _ endpoint: NWEndpoint) {
        guard resolving[name] == nil else { return }
        let params = NWParameters.tcp
        (params.defaultProtocolStack.internetProtocol as? NWProtocolIP.Options)?.version = .v4
        let c = NWConnection(to: endpoint, using: params)
        resolving[name] = c
        c.stateUpdateHandler = { [weak self] st in
            guard case .ready = st else { if case .failed = st { Task { @MainActor in self?.resolving[name] = nil }; c.cancel() }; return }
            if case let .hostPort(host, port)? = c.currentPath?.remoteEndpoint {
                var h = "\(host)"
                if let i = h.firstIndex(of: "%") { h = String(h[..<i]) }
                let f = Found(name: name, host: h, port: Int(port.rawValue))
                Task { @MainActor in
                    guard let self else { return }
                    self.found.removeAll { $0.name == name }; self.found.append(f)
                    self.resolving[name] = nil
                }
            }
            c.cancel()
        }
        c.start(queue: .main)
    }
}
