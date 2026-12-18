import SwiftUI

struct ComputerView: View {
    @Environment(AppModel.self) private var model
    @State private var pairTarget: PairTarget?
    @State private var manual = false
    @State private var adding = false
    @State private var showShare = false

    struct PairTarget: Identifiable { var id: String { "\(host):\(port)" }; let name: String; let host: String; let port: Int }

    var body: some View {
        let s = model.sync
        NavigationStack {
            List {
                if s.isPaired {
                    Section { syncAll } footer: {
                        Text(s.computers.count > 1
                             ? "Every computer's music, likes, lyrics and playlists meet on this iPhone, so they all end up the same. Songs you remove here are removed on your computers too; songs removed on a computer are only removed here after you say so."
                             : "Sync brings over songs, likes, lyrics and playlists both ways. Songs you remove here are removed on your computer too; songs removed on the computer are only removed here after you say so.")
                    }
                    Section(s.computers.count > 1 ? "Your computers" : "Your computer") {
                        ForEach(Array(s.computers.enumerated()), id: \.element.id) { i, c in
                            NavigationLink { ComputerDetail(id: c.id) } label: { row(c, main: i == 0 && s.computers.count > 1) }
                        }
                        Button { adding = true } label: { Label("Pair another computer", systemImage: "plus") }
                            .accessibilityIdentifier("pair.another")
                    }
                    Section {
                        Toggle("Sync on mobile data", isOn: Binding(get: { s.syncOnMobileData }, set: { s.setSyncOnMobileData($0) }))
                            .accessibilityIdentifier("sync.mobileData")
                    } footer: {
                        Text("Off: Pulse syncs by itself only on Wi-Fi. Sync now always works on any connection; away from home your computer is reachable with Tailscale.")
                    }
                    Section("Downloads") { jobs }
                }
                if !s.isPaired || adding {
                    if !s.isPaired { Section { intro } }
                    Section(adding ? "Pair another computer · on your Wi-Fi" : "On your Wi-Fi") { discovered }
                    Section {
                        Button { manual = true } label: { Label("Enter address manually", systemImage: "keyboard") }
                            .accessibilityIdentifier("pair.manual")
                        if adding { Button("Cancel", role: .cancel) { adding = false } }
                    } footer: {
                        Text("In Pulse on the computer: Settings → Phone sync → Pair a phone. It shows the address and a 6-digit code.")
                    }
                }
                Section {
                    Button { showShare = true } label: {
                        HStack(spacing: 12) {
                            Image(systemName: "iphone.gen3.radiowaves.left.and.right").font(.title2).foregroundStyle(Theme.accent).frame(width: 34)
                            VStack(alignment: .leading, spacing: 2) {
                                Text("Phone to phone").foregroundStyle(.white)
                                Text("Merge with another phone, or send it some songs").font(.caption).foregroundStyle(Theme.text2)
                            }
                        }
                    }.accessibilityIdentifier("share.open")
                }
            }
            .scrollContentBackground(.hidden).background(Theme.bg)
            .navigationTitle(s.computers.count > 1 ? "Computers" : "Computer")
            .refreshable { await s.refresh(); await s.pollJobs() }
            .onAppear { if s.isPaired { s.startPolling() }; s.discovery.start() }
            .onChange(of: s.discovery.found) { _, found in
                // a computer showed up on this Wi-Fi (maybe with a new IP): reconnect if we'd lost it
                for c in s.computers where s.status[c.id]?.online != true && found.contains(where: { $0.name == c.name }) {
                    Task { await s.connect(c.id, force: true) }
                }
            }
            .sheet(item: $pairTarget) { t in PairSheet(target: t) { adding = false } }
            .sheet(isPresented: $manual) { PairSheet(target: nil) { adding = false } }
            .fullScreenCover(isPresented: $showShare) { ShareView() }
        }
    }

    private func row(_ c: SyncManager.Computer, main: Bool) -> some View {
        let st = model.sync.status[c.id]
        return HStack(spacing: 12) {
            Image(systemName: "desktopcomputer").font(.title2).foregroundStyle(Theme.accent).frame(width: 34)
            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: 6) {
                    Text(c.name).font(.headline).lineLimit(1)
                    if main { Text("MAIN").font(.caption2.bold()).foregroundStyle(Theme.accent) }
                }
                HStack(spacing: 6) {
                    Circle().fill(st?.online == true ? Color.green : Theme.text3).frame(width: 7, height: 7)
                    Text(st?.connecting == true ? "Connecting…" : st?.online == true ? "Connected" : c.lastSync.map { "Synced \($0.formatted(.relative(presentation: .named)))" } ?? "Not synced yet")
                        .font(.caption).foregroundStyle(Theme.text2)
                }
            }
        }
        .accessibilityIdentifier("computer.\(c.name)")
    }

    private var syncAll: some View {
        let s = model.sync
        return VStack(alignment: .leading, spacing: 12) {
            if let pr = s.progress {
                VStack(alignment: .leading, spacing: 6) {
                    Text(pr.phase).font(.subheadline).lineLimit(1)
                    if pr.total > 0 { ProgressView(value: Double(pr.done), total: Double(pr.total)) } else { ProgressView().frame(maxWidth: .infinity, alignment: .leading) }
                }
            } else {
                if let e = s.lastError { Text(e).font(.footnote).foregroundStyle(.orange) }
                if let r = s.lastResult {
                    Text(r).font(.footnote).foregroundStyle(Theme.text2)
                    if let d = s.lastSync { Text("Last synced \(d.formatted(.relative(presentation: .named)))").font(.caption).foregroundStyle(Theme.text3) }
                }
            }
            Button { s.syncing ? s.cancelSync() : s.sync() } label: {
                Label(s.syncing ? "Stop" : s.computers.count > 1 ? "Sync all \(s.computers.count)" : "Sync now",
                      systemImage: s.syncing ? "stop.fill" : "arrow.triangle.2.circlepath").frame(maxWidth: .infinity)
                    .foregroundStyle(Theme.onAccent)
            }
            .buttonStyle(.borderedProminent).controlSize(.large)
            .accessibilityIdentifier("sync.now")
        }.padding(.vertical, 6)
    }

    private var intro: some View {
        VStack(alignment: .leading, spacing: 10) {
            Image(systemName: "laptopcomputer.and.iphone").font(.system(size: 38)).foregroundStyle(Theme.accent)
            Text("Pair with Pulse on your computer").font(.title3.bold())
            Text("Your computers become this iPhone's download engine and music hub: send them links or searches, and songs, lyrics, likes and playlists sync over Wi-Fi. Pair as many as you like. No cloud, no account.")
                .font(.subheadline).foregroundStyle(Theme.text2)
        }.padding(.vertical, 6)
    }

    @ViewBuilder private var discovered: some View {
        let found = model.sync.discovery.found.filter { f in !model.sync.computers.contains { $0.name == f.name } }
        if found.isEmpty {
            HStack(spacing: 10) {
                ProgressView()
                Text("Looking for Pulse… make sure it's open on the computer, on the same Wi-Fi.").font(.footnote).foregroundStyle(Theme.text2)
            }
        }
        ForEach(found) { f in
            Button { pairTarget = PairTarget(name: f.name, host: f.host, port: f.port) } label: {
                HStack {
                    Image(systemName: "desktopcomputer").foregroundStyle(Theme.accent)
                    VStack(alignment: .leading) { Text(f.name).foregroundStyle(.white); Text("\(f.host):\(String(f.port))").font(.caption).foregroundStyle(Theme.text3) }
                    Spacer(); Text("Pair").foregroundStyle(Theme.accent)
                }
            }
        }
    }

    @ViewBuilder private var jobs: some View {
        let s = model.sync
        if s.jobs.isEmpty {
            Text("Nothing yet. Use Get music to send links or searches to your computer.").font(.footnote).foregroundStyle(Theme.text2)
        }
        ForEach(s.jobs) { j in
            VStack(alignment: .leading, spacing: 5) {
                HStack {
                    Image(systemName: icon(j.state)).foregroundStyle(j.state == "error" ? .orange : j.state == "done" ? Theme.accent2 : Theme.accent)
                    Text(j.label ?? j.url ?? "Download").lineLimit(1)
                }
                if j.isActive, let pr = j.progress, pr > 0 { ProgressView(value: min(100, pr), total: 100) }
                Text([j.error ?? j.status ?? j.state.capitalized, s.computers.count > 1 ? j.computer : nil].compactMap { $0 }.joined(separator: " · "))
                    .font(.caption).foregroundStyle(Theme.text2).lineLimit(2)
            }
        }
    }
    private func icon(_ state: String) -> String {
        switch state { case "done": "checkmark.circle.fill"; case "error": "exclamationmark.triangle.fill"; case "cancelled": "xmark.circle"; default: "arrow.down.circle" }
    }
}

/// One computer: status, its addresses, sync just this one, make main, unpair.
struct ComputerDetail: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    let id: String
    @State private var addingAddress = false
    @State private var newAddress = ""
    @State private var confirmForget = false

    var body: some View {
        let s = model.sync
        if let c = s.computer(id) {
            let st = s.status[id]
            List {
                Section {
                    LabeledContent("Status", value: st?.online == true ? "Connected" : "Not reachable right now")
                    if let d = c.lastSync { LabeledContent("Last synced", value: d.formatted(.relative(presentation: .named))) }
                    if let r = c.lastResult { Text(r).font(.footnote).foregroundStyle(Theme.text2) }
                    if s.computers.count > 1 {
                        Button { s.sync(only: id) } label: { Label("Sync just this one", systemImage: "arrow.triangle.2.circlepath") }.disabled(s.syncing)
                        if s.main?.id != id { Button { s.makeMain(id) } label: { Label("Make main computer", systemImage: "star") } }
                    }
                } footer: {
                    if s.computers.count > 1 { Text("The main computer is tried first for downloads and searches; if it's off, another one takes over.") }
                }
                Section { addresses(c) } header: { Text("Addresses") } footer: {
                    Text("Pulse tries all of these and uses whichever answers. The computer must prove it's the one you paired with before this iPhone talks to it, so adding an address needs no new code. Install Tailscale on both to sync away from home.")
                }
                Section {
                    Button(role: .destructive) { confirmForget = true } label: { Label("Unpair \(c.name)", systemImage: "xmark.circle") }
                }
            }
            .scrollContentBackground(.hidden).background(Theme.bg)
            .navigationTitle(c.name).navigationBarTitleDisplayMode(.inline)
            .confirmationDialog("Unpair from \(c.name)?", isPresented: $confirmForget, titleVisibility: .visible) {
                Button("Unpair", role: .destructive) { s.forget(id); dismiss() }
            } message: { Text("Your music stays on this iPhone. You can pair again any time.") }
            .alert("Add an address", isPresented: $addingAddress) {
                TextField("100.101.2.3 or my-pc.tailnet.ts.net", text: $newAddress)
                    .textInputAutocapitalization(.never).autocorrectionDisabled().keyboardType(.URL)
                Button("Add") {
                    if s.addAddress(newAddress, to: id) {
                        Task { model.say(await s.connect(id, force: true) ? "Connected to \(c.name)" : "Saved. Pulse will try it next time") }
                    } else { model.say("That doesn't look like an address") }
                }
                Button("Cancel", role: .cancel) {}
            } message: { Text("The computer's Tailscale IP or name, or any other address it can be reached on. Port \(String(c.port)) is used unless you add :port.") }
        }
    }

    @ViewBuilder private func addresses(_ c: SyncManager.Computer) -> some View {
        let s = model.sync, online = s.status[id]?.online == true
        ForEach(s.endpoints(id)) { e in
            let inUse = e.id == c.current.id
            HStack(spacing: 10) {
                Image(systemName: inUse && online ? "checkmark.circle.fill" : e.kind == "tailscale" ? "network" : "wifi")
                    .foregroundStyle(inUse && online ? Color.green : Theme.text2)
                VStack(alignment: .leading, spacing: 2) {
                    Text(e.id).font(.body.monospacedDigit())
                    let note = [inUse ? (online ? "In use" : "Last used") : nil, e.label.nilIfEmpty].compactMap { $0 }.joined(separator: " · ")
                    if !note.isEmpty { Text(note).font(.caption).foregroundStyle(Theme.text3) }
                }
            }
            .swipeActions { if !inUse && c.extra.contains(where: { $0.id == e.id }) {
                Button(role: .destructive) { s.removeAddress(e, from: id) } label: { Label("Remove", systemImage: "trash") }
            } }
        }
        Button { newAddress = ""; addingAddress = true } label: { Label("Add address", systemImage: "plus") }
            .accessibilityIdentifier("address.add")
        if s.status[id]?.connecting == true { HStack(spacing: 8) { ProgressView(); Text("Trying addresses…").font(.footnote).foregroundStyle(Theme.text2) } }
    }
}

/// Enter the 6-digit code shown on the computer (and the address, when it wasn't found automatically).
struct PairSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    let target: ComputerView.PairTarget?
    var onPaired: () -> Void = {}
    @State private var address = ""
    @State private var code = ""
    @State private var busy = false
    @State private var error: String?
    @FocusState private var codeFocused: Bool

    var body: some View {
        NavigationStack {
            Form {
                if let target {
                    Section { Label(target.name, systemImage: "desktopcomputer") }
                } else {
                    Section {
                        TextField("192.168.1.20:47800", text: $address)
                            .keyboardType(.URL).textInputAutocapitalization(.never).autocorrectionDisabled()
                            .accessibilityIdentifier("pair.address")
                    } header: { Text("Computer address") } footer: { Text("Shown under Settings → Phone sync on the computer.") }
                }
                Section {
                    TextField("123456", text: $code)
                        .keyboardType(.numberPad).font(.system(size: 34, weight: .bold, design: .rounded).monospacedDigit())
                        .multilineTextAlignment(.center).focused($codeFocused)
                        .onChange(of: code) { _, c in code = String(c.filter(\.isNumber).prefix(6)) }
                        .accessibilityIdentifier("pair.code")
                } header: { Text("Pairing code") } footer: { Text("On the computer: Settings → Phone sync → Pair a phone.") }
                if let error { Section { Text(error).foregroundStyle(.orange) } }
            }
            .navigationTitle("Pair").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    if busy { ProgressView() } else {
                        Button("Pair") { pair() }.disabled(code.count != 6 || (target == nil && address.isEmpty))
                            .accessibilityIdentifier("pair.submit")
                    }
                }
            }
            .onAppear { codeFocused = target != nil }
        }
    }

    private func pair() {
        var host = target?.host ?? "", port = target?.port ?? 47800
        if target == nil {
            guard let e = SyncManager.parseAddress(address, defaultPort: 47800) else { error = "That doesn't look like an address"; return }
            host = e.host; port = e.port
        }
        busy = true; error = nil
        Task {
            do { try await model.sync.pair(host: host, port: port, code: code); onPaired(); dismiss(); model.say("Paired. Syncing…") }
            catch { self.error = (error as? SyncError)?.message ?? "Couldn't reach \(host). Is Pulse open on the computer, on the same Wi-Fi?" }
            busy = false
        }
    }
}
