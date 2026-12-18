import SwiftUI

struct RootView: View {
    @Environment(AppModel.self) private var model
    @State private var tab = 0
    @State private var heldLater = false

    /// "3 songs were removed on Pulse on Laptop"
    private var heldTitle: String {
        let h = model.sync.held, n = h.count
        let from: String = Array(Set(h.map(\.from))).sorted().joined(separator: " and ")
        let was: String = n == 1 ? " was" : "s were"
        return "\(n) song" + was + " removed on " + from
    }
    private var heldMessage: String {
        let h = model.sync.held
        let one = h.count == 1
        let it: String = one ? "it" : "them"
        let goes: String = one ? "it goes" : "they go"
        var names: [String] = []
        for x in h.prefix(5) { names.append(x.title + " – " + x.artist) }
        if h.count > 5 { names.append("and \(h.count - 5) more") }
        return "Remove " + it + " from this iPhone too? If you keep " + it + ", " + goes + " back to the computer on the next sync.\n\n" + names.joined(separator: "\n")
    }

    var body: some View {
        @Bindable var model = model
        TabView(selection: $tab) {
            LibraryView().withMiniPlayer().tag(0).tabItem { Label("Library", systemImage: "music.note.list") }
            SearchView().withMiniPlayer().tag(1).tabItem { Label("Get music", systemImage: "arrow.down.circle") }
            ComputerView().withMiniPlayer().tag(2).tabItem { Label("Computer", systemImage: "desktopcomputer") }
                .badge(model.sync.activeJobs)
        }
        .overlay(alignment: .top) {
            if let t = model.toast { Toast(text: t).padding(.top, 8) }
        }
        .animation(.spring(duration: 0.3), value: model.toast)
        .fullScreenCover(isPresented: $model.showNowPlaying) { NowPlayingView() }
        .sheet(item: Binding(get: { model.coverFor.map(IdBox.init) }, set: { model.coverFor = $0?.id })) { CoverSheet(id: $0.id) }
        .alert(heldTitle, isPresented: Binding(get: { !model.sync.held.isEmpty && !heldLater }, set: { if !$0 { heldLater = true } })) {
            Button("Remove here too", role: .destructive) { model.sync.removeHeld() }
            Button("Keep & send back") { model.sync.keepHeld() }
            Button("Later", role: .cancel) { heldLater = true }
        } message: { Text(heldMessage) }
        .onChange(of: model.sync.held) { _, _ in heldLater = false }
        .background(Theme.bg)
    }
}

extension View {
    /// The mini player sits just above the tab bar, and lists scroll clear of it.
    func withMiniPlayer() -> some View { safeAreaInset(edge: .bottom, spacing: 0) { MiniPlayer() } }
}

struct MiniPlayer: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        let p = model.player
        if let t = p.current {
            VStack(spacing: 0) {
                HStack(spacing: 12) {
                    Artwork(track: t, size: 42, radius: 7)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(t.title).font(.subheadline.weight(.semibold)).lineLimit(1)
                        Text(t.artist).font(.caption).foregroundStyle(Theme.text2).lineLimit(1)
                    }
                    Spacer(minLength: 8)
                    Button { p.toggle() } label: {
                        Image(systemName: p.isPlaying ? "pause.fill" : "play.fill").font(.title3).frame(width: 40, height: 40)
                    }.accessibilityIdentifier("mini.playpause").accessibilityLabel(p.isPlaying ? "Pause" : "Play")
                    Button { p.next() } label: { Image(systemName: "forward.fill").font(.title3).frame(width: 40, height: 40) }
                        .accessibilityLabel("Next")
                }
                .foregroundStyle(.white)
                .padding(.horizontal, 12).padding(.vertical, 8)
                MiniProgress(clock: p.clock).padding(.horizontal, 12)
            }
            .background(Theme.surface2.opacity(0.92), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
            .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
            .padding(.horizontal, 8).padding(.bottom, 4)
            .contentShape(Rectangle())
            .onTapGesture { model.showNowPlaying = true }
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("miniplayer")
        }
    }
}

private struct MiniProgress: View {
    let clock: PlaybackClock
    var body: some View {
        GeometryReader { g in
            Capsule().fill(.white.opacity(0.1)).overlay(alignment: .leading) {
                Capsule().fill(Theme.accent).frame(width: g.size.width * CGFloat(clock.durationMs > 0 ? min(1, Double(clock.ms) / Double(clock.durationMs)) : 0))
            }
        }.frame(height: 2).padding(.bottom, 6)
    }
}

/// Lets a plain id drive `.sheet(item:)`.
struct IdBox: Identifiable { let id: String }
