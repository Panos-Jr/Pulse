import SwiftUI

/// Phone to phone: host a session (merge everything, or send a selection) or join one nearby.
struct ShareView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var picking = false
    @State private var joinTarget: JoinTarget?
    @State private var manual = false

    struct JoinTarget: Identifiable { var id: String { "\(host):\(port)" }; let name: String; let host: String; let port: Int }

    var body: some View {
        let sh = model.share
        NavigationStack {
            Group {
                switch sh.state {
                case .idle: idle
                case .starting: ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity)
                case let .hosting(code, mode, addresses, guest, activity): hosting(code: code, mode: mode, addresses: addresses, guest: guest, activity: activity)
                case let .joining(phase, done, total): joining(phase: phase, done: done, total: total)
                case let .finished(text): finished(text)
                }
            }
            .background(Theme.bg)
            .navigationTitle("Phone to phone").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(sh.isBusy ? "Stop" : "Close") { sh.reset(); dismiss() }.accessibilityIdentifier("share.close")
                }
            }
            .onAppear { sh.discovery.start() }
            .onDisappear { sh.discovery.stop() }
            .sheet(isPresented: $picking) { SelectionPicker { songs, lists in picking = false; Task { await sh.host(.send, songs: songs, playlists: lists) } } }
            .sheet(item: $joinTarget) { t in JoinSheet(target: t) }
            .sheet(isPresented: $manual) { JoinSheet(target: nil) }
        }
    }

    private var idle: some View {
        List {
            Section {
                choice("arrow.left.arrow.right", "Merge everything", "Both phones end up with the same songs, likes, lyrics and playlists. For your own two phones.") {
                    Task { await model.share.host(.merge) }
                }.accessibilityIdentifier("share.merge")
                choice("paperplane", "Send a selection", "Pick songs or playlists to give the other phone. Nothing comes back, and your likes stay yours.") { picking = true }
                    .accessibilityIdentifier("share.send")
            } header: { Text("Host on this iPhone") } footer: { Text("The other phone joins with a code. Works with iPhone and Android, on the same Wi-Fi.") }
            Section("Join a phone nearby") {
                let found = model.share.discovery.found
                if found.isEmpty {
                    HStack(spacing: 10) { ProgressView(); Text("Looking for a phone hosting a session…").font(.footnote).foregroundStyle(Theme.text2) }
                }
                ForEach(found) { f in
                    Button { joinTarget = JoinTarget(name: f.name, host: f.host, port: f.port) } label: {
                        HStack { Image(systemName: "iphone").foregroundStyle(Theme.accent); Text(f.name).foregroundStyle(.white); Spacer(); Text("Join").foregroundStyle(Theme.accent) }
                    }
                }
                Button { manual = true } label: { Label("Enter the address manually", systemImage: "keyboard") }
            }
        }
        .scrollContentBackground(.hidden)
    }

    private func choice(_ icon: String, _ title: String, _ text: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 14) {
                Image(systemName: icon).font(.title2).foregroundStyle(Theme.accent).frame(width: 34)
                VStack(alignment: .leading, spacing: 3) {
                    Text(title).font(.headline).foregroundStyle(.white)
                    Text(text).font(.subheadline).foregroundStyle(Theme.text2)
                }
            }.padding(.vertical, 6)
        }
    }

    private func hosting(code: String, mode: PhoneHost.Mode, addresses: [String], guest: String?, activity: String?) -> some View {
        VStack(spacing: 16) {
            Text(mode == .merge ? "Merging everything" : "Sending a selection").font(.headline).foregroundStyle(Theme.accent)
            Text(code.prefix(3) + " " + code.suffix(3)).font(.system(size: 52, weight: .bold, design: .rounded).monospacedDigit())
                .accessibilityIdentifier("share.code")
            Text("On the other phone: Pulse → Computer → Phone to phone → join “\(model.share.name)” and type this code.")
                .font(.subheadline).foregroundStyle(Theme.text2).multilineTextAlignment(.center)
            if !addresses.isEmpty { Text("Address: " + addresses.joined(separator: "  ·  ")).font(.caption).foregroundStyle(Theme.text3).multilineTextAlignment(.center) }
            HStack(spacing: 10) {
                if let guest { Image(systemName: "checkmark.circle.fill").foregroundStyle(Theme.accent2); Text("\(guest): \(activity ?? "connected")") }
                else { ProgressView(); Text("Waiting for the other phone…") }
            }.padding(.top, 8)
            Text("Keep Pulse open on this iPhone until it's done.").font(.caption).foregroundStyle(Theme.text3)
            Spacer()
        }
        .padding(24).frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    private func joining(phase: String, done: Int, total: Int) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(phase).lineLimit(1)
            if total > 0 { ProgressView(value: Double(done), total: Double(total)) } else { ProgressView().frame(maxWidth: .infinity, alignment: .leading) }
            Text("Keep Pulse open on both phones.").font(.caption).foregroundStyle(Theme.text3)
            Spacer()
        }.padding(24)
    }

    private func finished(_ text: String) -> some View {
        VStack(spacing: 16) {
            Image(systemName: "checkmark.circle.fill").font(.system(size: 56)).foregroundStyle(Theme.accent2)
            Text(text).multilineTextAlignment(.center).accessibilityIdentifier("share.result")
            Button { model.share.reset() } label: { Text("Done").frame(maxWidth: 200).foregroundStyle(Theme.onAccent) }.buttonStyle(.borderedProminent).controlSize(.large)
            Spacer()
        }.padding(32).frame(maxWidth: .infinity)
    }
}

/// Choose songs and playlists to send.
private struct SelectionPicker: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    let onStart: (Set<String>, Set<String>) -> Void
    @State private var songs = Set<String>()
    @State private var lists = Set<String>()
    @State private var query = ""

    var body: some View {
        let lib = model.library
        let fromLists = Set(lib.livePlaylists.filter { lists.contains($0.id) }.flatMap(\.trackIds))
        let count = songs.union(fromLists).count
        NavigationStack {
            List {
                if query.isEmpty && !lib.livePlaylists.isEmpty {
                    Section("Playlists") {
                        ForEach(lib.livePlaylists) { p in
                            row(p.name, "\(p.trackIds.count) songs", on: lists.contains(p.id)) { if lists.contains(p.id) { lists.remove(p.id) } else { lists.insert(p.id) } }
                        }
                    }
                }
                Section("Songs") {
                    ForEach(lib.tracks.filter { query.isEmpty || "\($0.title) \($0.artist)".localizedCaseInsensitiveContains(query) }) { t in
                        row(t.title, t.artist, on: songs.contains(t.id) || fromLists.contains(t.id)) {
                            guard !fromLists.contains(t.id) else { return }
                            if songs.contains(t.id) { songs.remove(t.id) } else { songs.insert(t.id) }
                        }
                    }
                }
            }
            .listStyle(.plain)
            .searchable(text: $query)
            .navigationTitle("Choose what to send").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) { Button("Share \(count)") { onStart(songs, lists) }.disabled(count == 0) }
            }
        }
    }

    private func row(_ title: String, _ sub: String, on: Bool, tap: @escaping () -> Void) -> some View {
        HStack(spacing: 12) {
            Image(systemName: on ? "checkmark.circle.fill" : "circle").foregroundStyle(on ? Theme.accent : Theme.text3)
            VStack(alignment: .leading) { Text(title).lineLimit(1); Text(sub).font(.caption).foregroundStyle(Theme.text2).lineLimit(1) }
        }
        .contentShape(Rectangle()).onTapGesture(perform: tap)
    }
}

/// Type the code shown on the hosting phone (and its address when it wasn't found automatically).
private struct JoinSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    let target: ShareView.JoinTarget?
    @State private var address = ""
    @State private var code = ""
    @State private var busy = false
    @State private var error: String?

    var body: some View {
        NavigationStack {
            Form {
                if let target { Section { Label(target.name, systemImage: "iphone") } }
                else {
                    Section { TextField("192.168.1.23:52731", text: $address).keyboardType(.URL).textInputAutocapitalization(.never).autocorrectionDisabled() }
                    header: { Text("Other phone's address") } footer: { Text("Shown on the hosting phone.") }
                }
                Section("Code") {
                    TextField("123456", text: $code).keyboardType(.numberPad)
                        .font(.system(size: 34, weight: .bold, design: .rounded).monospacedDigit()).multilineTextAlignment(.center)
                        .onChange(of: code) { _, c in code = String(c.filter(\.isNumber).prefix(6)) }
                }
                if let error { Section { Text(error).foregroundStyle(.orange) } }
            }
            .navigationTitle("Join").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    if busy { ProgressView() } else { Button("Join") { join() }.disabled(code.count != 6 || (target == nil && address.isEmpty)) }
                }
            }
        }
    }

    private func join() {
        var host = target?.host ?? "", port = target?.port ?? 0
        if target == nil {
            guard let e = SyncManager.parseAddress(address, defaultPort: 0), e.port > 0 else { error = "Type the address with its port, like 192.168.1.23:52731"; return }
            host = e.host; port = e.port
        }
        busy = true; error = nil
        Task {
            do { try await model.share.join(host: host, port: port, code: code); dismiss() }
            catch { self.error = (error as? SyncError)?.message ?? "Couldn't reach \(host). Same Wi-Fi?" }
            busy = false
        }
    }
}
