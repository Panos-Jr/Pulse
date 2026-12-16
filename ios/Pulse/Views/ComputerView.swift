import SwiftUI

struct ComputerView: View {
    @Environment(AppModel.self) private var model
    @State private var pairTarget: PairTarget?
    @State private var manual = false
    @State private var confirmForget = false
    @State private var addingAddress = false
    @State private var newAddress = ""

    struct PairTarget: Identifiable { var id: String { "\(host):\(port)" }; let name: String; let host: String; let port: Int }

    var body: some View {
        let s = model.sync
        NavigationStack {
            List {
                if let p = s.pairing {
                    Section { status(p) }
                    Section { addresses(p) } header: { Text("Addresses") } footer: {
                        Text("Pulse tries all of these and uses whichever answers. Your computer must prove it's the one you paired with before this iPhone talks to it, so adding an address needs no new code. Install Tailscale on both to sync away from home.")
                    }
                    Section("Downloads on \(p.computer)") { jobs }
                    Section {
                        Button(role: .destructive) { confirmForget = true } label: { Label("Unpair this iPhone", systemImage: "xmark.circle") }
                    } footer: {
                        Text("Sync brings over songs, likes, lyrics and playlists both ways. Deleting a song never syncs, so nothing gets lost.")
                    }
                } else {
                    Section { intro }
                    Section("On your Wi-Fi") { discovered }
                    Section {
                        Button { manual = true } label: { Label("Enter address manually", systemImage: "keyboard") }
                            .accessibilityIdentifier("pair.manual")
                    } footer: {
                        Text("In Pulse on your computer: Settings → Phone sync → Pair a phone. It shows the address and a 6-digit code.")
                    }
                }
            }
            .scrollContentBackground(.hidden).background(Theme.bg)
            .navigationTitle("Computer")
            .refreshable { await s.refresh(); await s.pollJobs() }
            .onAppear { if s.isPaired { s.startPolling() } ; s.discovery.start() }
            .onDisappear { if s.isPaired { s.discovery.stop() } }
            .onChange(of: s.discovery.found) { _, found in
                // the computer showed up on this Wi-Fi (maybe with a new IP): reconnect if we'd lost it
                if let p = s.pairing, !s.online, found.contains(where: { $0.name == p.computer }) { Task { await s.refresh() } }
            }
            .sheet(item: $pairTarget) { t in PairSheet(target: t) }
            .sheet(isPresented: $manual) { PairSheet(target: nil) }
            .confirmationDialog("Unpair from \(s.pairing?.computer ?? "")?", isPresented: $confirmForget, titleVisibility: .visible) {
                Button("Unpair", role: .destructive) { s.forget() }
            } message: { Text("Your music stays on this iPhone. You can pair again any time.") }
        }
    }

    @ViewBuilder private func addresses(_ p: SyncManager.Pairing) -> some View {
        let s = model.sync
        ForEach(s.endpoints) { e in
            let inUse = e.id == p.current.id
            HStack(spacing: 10) {
                Image(systemName: inUse && s.online ? "checkmark.circle.fill" : e.kind == "tailscale" ? "network" : "wifi")
                    .foregroundStyle(inUse && s.online ? Color.green : Theme.text2)
                VStack(alignment: .leading, spacing: 2) {
                    Text(e.id).font(.body.monospacedDigit())
                    let note = [inUse ? (s.online ? "In use" : "Last used") : nil, e.label.nilIfEmpty].compactMap { $0 }.joined(separator: " · ")
                    if !note.isEmpty { Text(note).font(.caption).foregroundStyle(Theme.text3) }
                }
            }
            .swipeActions { if !inUse && (p.extra ?? []).contains(where: { $0.id == e.id }) {
                Button(role: .destructive) { s.removeAddress(e) } label: { Label("Remove", systemImage: "trash") }
            } }
        }
        Button { newAddress = ""; addingAddress = true } label: { Label("Add address", systemImage: "plus") }
            .accessibilityIdentifier("address.add")
            .alert("Add an address", isPresented: $addingAddress) {
                TextField("100.101.2.3 or my-pc.tailnet.ts.net", text: $newAddress)
                    .textInputAutocapitalization(.never).autocorrectionDisabled().keyboardType(.URL)
                Button("Add") {
                    if s.addAddress(newAddress) {
                        Task { model.say(await s.connect(force: true) ? "Connected to \(s.pairing?.computer ?? "your computer")" : "Saved. Pulse will try it next time") }
                    } else { model.say("That doesn't look like an address") }
                }
                Button("Cancel", role: .cancel) {}
            } message: { Text("Your computer's Tailscale IP or name, or any other address it can be reached on. Port \(String(p.port)) is used unless you add :port.") }
        if s.connecting { HStack(spacing: 8) { ProgressView(); Text("Trying addresses…").font(.footnote).foregroundStyle(Theme.text2) } }
    }

    private var intro: some View {
        VStack(alignment: .leading, spacing: 10) {
            Image(systemName: "laptopcomputer.and.iphone").font(.system(size: 38)).foregroundStyle(Theme.accent)
            Text("Pair with Pulse on your computer").font(.title3.bold())
            Text("Your computer becomes this iPhone's download engine and music hub: send it links or searches, and songs, lyrics, likes and playlists sync over Wi-Fi. No cloud, no account.")
                .font(.subheadline).foregroundStyle(Theme.text2)
        }.padding(.vertical, 6)
    }

    @ViewBuilder private var discovered: some View {
        let found = model.sync.discovery.found
        if found.isEmpty {
            HStack(spacing: 10) {
                ProgressView()
                Text("Looking for Pulse… make sure it's open on your computer, on the same Wi-Fi.").font(.footnote).foregroundStyle(Theme.text2)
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

    private func status(_ p: SyncManager.Pairing) -> some View {
        let s = model.sync
        return VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 12) {
                Image(systemName: "desktopcomputer").font(.title).foregroundStyle(Theme.accent)
                VStack(alignment: .leading, spacing: 2) {
                    Text(p.computer).font(.headline)
                    HStack(spacing: 6) {
                        Circle().fill(s.online ? Color.green : Theme.text3).frame(width: 7, height: 7)
                        Text(s.online ? "Connected · \(p.host)" : "Not reachable right now").font(.caption).foregroundStyle(Theme.text2)
                    }
                }
            }
            if let pr = s.progress {
                VStack(alignment: .leading, spacing: 6) {
                    Text(pr.phase).font(.subheadline).lineLimit(1)
                    if pr.total > 0 { ProgressView(value: Double(pr.done), total: Double(pr.total)) } else { ProgressView().frame(maxWidth: .infinity, alignment: .leading) }
                }
            } else {
                if let e = s.lastError { Text(e).font(.footnote).foregroundStyle(.orange) }
                else if let r = s.lastResult {
                    Text(r).font(.footnote).foregroundStyle(Theme.text2)
                    if let d = s.lastSync { Text("Last synced \(d.formatted(.relative(presentation: .named)))").font(.caption).foregroundStyle(Theme.text3) }
                }
            }
            HStack {
                Button { s.syncing ? s.cancelSync() : s.sync() } label: {
                    Label(s.syncing ? "Stop" : "Sync now", systemImage: s.syncing ? "stop.fill" : "arrow.triangle.2.circlepath").frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent).controlSize(.large)
                .accessibilityIdentifier("sync.now")
            }
        }.padding(.vertical, 6)
    }

    @ViewBuilder private var jobs: some View {
        let js = model.sync.jobs
        if js.isEmpty {
            Text("Nothing yet. Use Get music to send links or searches to your computer.").font(.footnote).foregroundStyle(Theme.text2)
        }
        ForEach(js) { j in
            VStack(alignment: .leading, spacing: 5) {
                HStack {
                    Image(systemName: icon(j.state)).foregroundStyle(j.state == "error" ? .orange : j.state == "done" ? Theme.accent2 : Theme.accent)
                    Text(j.label ?? j.url ?? "Download").lineLimit(1)
                }
                if j.isActive, let pr = j.progress, pr > 0 { ProgressView(value: min(100, pr), total: 100) }
                Text(j.error ?? j.status ?? j.state.capitalized).font(.caption).foregroundStyle(Theme.text2).lineLimit(2)
            }
        }
    }
    private func icon(_ state: String) -> String {
        switch state { case "done": "checkmark.circle.fill"; case "error": "exclamationmark.triangle.fill"; case "cancelled": "xmark.circle"; default: "arrow.down.circle" }
    }
}

/// Enter the 6-digit code shown on the computer (and the address, when it wasn't found automatically).
struct PairSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    let target: ComputerView.PairTarget?
    @State private var address = ""
    @State private var code = ""
    @State private var busy = false
    @State private var error: String?
    @FocusState private var codeFocused: Bool

    var body: some View {
        NavigationStack {
            Form {
                if target == nil {
                    Section {
                        TextField("192.168.1.20:47800", text: $address)
                            .keyboardType(.URL).textInputAutocapitalization(.never).autocorrectionDisabled()
                            .accessibilityIdentifier("pair.address")
                    } header: { Text("Computer address") } footer: { Text("Shown under Settings → Phone sync on your computer.") }
                } else {
                    Section { Label(target!.name, systemImage: "desktopcomputer") }
                }
                Section {
                    TextField("123456", text: $code)
                        .keyboardType(.numberPad).font(.system(size: 34, weight: .bold, design: .rounded).monospacedDigit())
                        .multilineTextAlignment(.center).focused($codeFocused)
                        .onChange(of: code) { _, c in code = String(c.filter(\.isNumber).prefix(6)) }
                        .accessibilityIdentifier("pair.code")
                } header: { Text("Pairing code") } footer: { Text("On your computer: Settings → Phone sync → Pair a phone.") }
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
            var a = address.trimmingCharacters(in: .whitespaces)
            for p in ["http://", "https://"] where a.hasPrefix(p) { a.removeFirst(p.count) }
            a = a.split(separator: "/").first.map(String.init) ?? a
            if let i = a.lastIndex(of: ":"), !a.hasPrefix("["), let n = Int(a[a.index(after: i)...]) { host = String(a[..<i]); port = n } else { host = a }
        }
        busy = true; error = nil
        Task {
            do { try await model.sync.pair(host: host, port: port, code: code); dismiss(); model.say("Paired. Syncing…") }
            catch { self.error = (error as? SyncError)?.message ?? "Couldn't reach \(host). Is Pulse open on your computer, on the same Wi-Fi?" }
            busy = false
        }
    }
}
