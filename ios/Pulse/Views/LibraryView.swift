import SwiftUI
import UniformTypeIdentifiers

struct LibraryView: View {
    @Environment(AppModel.self) private var model
    enum Section: String, CaseIterable { case songs = "Songs", liked = "Liked", playlists = "Playlists" }
    enum Sort: String, CaseIterable { case recent = "Recently added", title = "Title", artist = "Artist", plays = "Most played" }
    @State private var section: Section = .songs
    @State private var sort: Sort = .recent
    @State private var query = ""
    @State private var importing = false
    @State private var lyricsBusy: String?

    private var songs: [Track] {
        var list = model.library.tracks
        if section == .liked { list = list.filter(\.liked) }
        if !query.isEmpty {
            let q = query.lowercased()
            list = list.filter { $0.title.lowercased().contains(q) || $0.artist.lowercased().contains(q) || ($0.album ?? "").lowercased().contains(q) }
        }
        switch sort {
        case .recent: list.sort { $0.addedAt > $1.addedAt }
        case .title: list.sort { $0.title.localizedCaseInsensitiveCompare($1.title) == .orderedAscending }
        case .artist: list.sort {
            let c = $0.artist.localizedCaseInsensitiveCompare($1.artist)
            return c == .orderedSame ? $0.title.localizedCaseInsensitiveCompare($1.title) == .orderedAscending : c == .orderedAscending
        }
        case .plays: list.sort { $0.plays > $1.plays }
        }
        return list
    }

    var body: some View {
        NavigationStack {
            List {
                Picker("Section", selection: $section) { ForEach(Section.allCases, id: \.self) { Text($0.rawValue) } }
                    .pickerStyle(.segmented).listRowBackground(Color.clear).listRowSeparator(.hidden)
                    .accessibilityIdentifier("library.section")
                if let u = model.updates.available { UpdateBanner(release: u).listRowBackground(Color.clear).listRowSeparator(.hidden) }
                if let lyricsBusy {
                    HStack(spacing: 10) { ProgressView(); Text(lyricsBusy).font(.footnote).foregroundStyle(Theme.text2) }
                        .listRowBackground(Color.clear)
                }
                if section == .playlists {
                    PlaylistsList()
                } else {
                    let list = songs
                    if list.isEmpty {
                        emptyState.listRowBackground(Color.clear).listRowSeparator(.hidden)
                    } else {
                        shuffleRow(list)
                        ForEach(list) { t in
                            SongRow(track: t) { model.player.play(list.map(\.id), start: t.id) }
                        }
                    }
                }
            }
            .listStyle(.plain)
            .scrollContentBackground(.hidden)
            .background(Theme.bg)
            .navigationTitle("Pulse")
            .searchable(text: $query, prompt: "Songs, artists, albums")
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Menu {
                        Button { importing = true } label: { Label("Import from Files", systemImage: "folder.badge.plus") }
                        Button { fetchLyrics() } label: { Label("Get missing lyrics", systemImage: "text.quote") }
                            .disabled(lyricsBusy != nil)
                        Picker("Sort", selection: $sort) { ForEach(Sort.allCases, id: \.self) { Text($0.rawValue) } }
                    } label: { Image(systemName: "ellipsis.circle") }
                    .accessibilityIdentifier("library.menu")
                }
            }
            .fileImporter(isPresented: $importing, allowedContentTypes: [.audio, Importer.lrcType], allowsMultipleSelection: true) { r in
                guard case let .success(urls) = r else { return }
                Task { model.say(await model.importer.importFiles(urls).summary) }
            }
            .refreshable { await model.foreground() }
        }
    }

    private func shuffleRow(_ list: [Track]) -> some View {
        HStack(spacing: 12) {
            Button { model.player.play(list.map(\.id), shuffled: false) } label: {
                Label("Play", systemImage: "play.fill").frame(maxWidth: .infinity).foregroundStyle(Theme.onAccent)
            }.buttonStyle(.borderedProminent)
            Button { model.player.play(list.map(\.id), shuffled: true) } label: {
                Label("Shuffle", systemImage: "shuffle").frame(maxWidth: .infinity)
            }.buttonStyle(.bordered)
        }
        .controlSize(.large).listRowBackground(Color.clear).listRowSeparator(.hidden)
    }

    @ViewBuilder private var emptyState: some View {
        if !query.isEmpty { EmptyState(icon: "magnifyingglass", title: "No matches", message: "Nothing in your library matches “\(query)”.") }
        else if section == .liked { EmptyState(icon: "heart", title: "No liked songs yet", message: "Tap the heart on any song and it shows up here, on your computer too.") }
        else {
            VStack(spacing: 14) {
                EmptyState(icon: "waveform", title: "Your library is empty",
                           message: "Pair with Pulse on your computer to bring your music over, send links to download, or import files.")
                Button { importing = true } label: { Label("Import from Files", systemImage: "folder") }.buttonStyle(.bordered)
            }
        }
    }

    private func fetchLyrics() {
        lyricsBusy = "Looking for lyrics…"
        Task {
            let (found, notFound, failed) = await model.lyrics.fetchMissing { done, total in lyricsBusy = "Lyrics \(done) of \(total)…" }
            lyricsBusy = nil
            model.say(found + notFound + failed == 0 ? "Every song already has lyrics checked"
                      : "\(found) found · \(notFound) not available" + (failed > 0 ? " · \(failed) failed, try again" : ""))
            if found > 0 { model.sync.sync() }
        }
    }
}

struct SongRow: View {
    @Environment(AppModel.self) private var model
    let track: Track
    var onTap: () -> Void
    @State private var confirmDelete = false

    var body: some View {
        let playing = model.player.currentId == track.id
        HStack(spacing: 12) {
            Artwork(track: track, size: 48)
                .overlay { if playing { RoundedRectangle(cornerRadius: 8).fill(.black.opacity(0.45)); Image(systemName: "waveform").foregroundStyle(Theme.accent) } }
            VStack(alignment: .leading, spacing: 3) {
                Text(track.title).font(.body.weight(.medium)).foregroundStyle(playing ? Theme.accent : .white).lineLimit(1)
                HStack(spacing: 5) {
                    if track.lyricsSynced != nil { Image(systemName: "text.quote").font(.caption2).foregroundStyle(Theme.accent2) }
                    Text(track.artist).lineLimit(1)
                }.font(.subheadline).foregroundStyle(Theme.text2)
            }
            Spacer(minLength: 4)
            if track.liked { Image(systemName: "heart.fill").font(.caption).foregroundStyle(Theme.accent) }
            Text(formatTime(track.durationMs)).font(.caption.monospacedDigit()).foregroundStyle(Theme.text3)
        }
        .contentShape(Rectangle())
        .onTapGesture(perform: onTap)
        .listRowBackground(Color.clear)
        .listRowInsets(EdgeInsets(top: 6, leading: 16, bottom: 6, trailing: 16))
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isButton)
        .accessibilityIdentifier("song.\(track.title)")
        .swipeActions(edge: .leading) {
            Button { model.player.playNext([track.id]); model.say("Playing next") } label: { Label("Play next", systemImage: "text.insert") }.tint(Theme.accent)
        }
        .swipeActions(edge: .trailing) {
            Button { model.library.toggleLike(track.id) } label: { Label(track.liked ? "Unlike" : "Like", systemImage: track.liked ? "heart.slash" : "heart") }.tint(.pink)
        }
        .contextMenu { SongMenu(track: track, confirmDelete: $confirmDelete) }
        .confirmationDialog("Delete “\(track.title)” from this iPhone?", isPresented: $confirmDelete, titleVisibility: .visible) {
            Button("Delete", role: .destructive) { model.delete([track.id]) }
        } message: { Text("It stays on your computer. Deletions don't sync.") }
    }
}

struct SongMenu: View {
    @Environment(AppModel.self) private var model
    let track: Track
    @Binding var confirmDelete: Bool
    @State private var newPlaylist = false

    var body: some View {
        Button { model.player.playNext([track.id]); model.say("Playing next") } label: { Label("Play next", systemImage: "text.insert") }
        Button { model.player.addToQueue([track.id]); model.say("Added to queue") } label: { Label("Add to queue", systemImage: "text.append") }
        Menu {
            ForEach(model.library.livePlaylists) { p in
                Button(p.name) { model.say(model.library.add([track.id], to: p.id) > 0 ? "Added to \(p.name)" : "Already in \(p.name)") }
            }
            Button { let p = model.library.createPlaylist("New playlist", ids: [track.id]); model.say("Added to \(p.name)") } label: { Label("New playlist", systemImage: "plus") }
        } label: { Label("Add to playlist", systemImage: "music.note.list") }
        Button { model.library.toggleLike(track.id) } label: { Label(track.liked ? "Unlike" : "Like", systemImage: track.liked ? "heart.slash" : "heart") }
        Button { model.coverFor = track.id } label: { Label(track.art == nil ? "Find cover art" : "Change cover art", systemImage: "photo") }
        Button {
            Task {
                switch await model.lyrics.fetch(track.id) {
                case .found: model.say("Lyrics saved for offline")
                case .notFound: model.say("No lyrics found for this one")
                case .failed: model.say("Couldn't reach the lyrics service")
                }
            }
        } label: { Label(track.hasLyrics ? "Refresh lyrics" : "Get lyrics", systemImage: "text.quote") }
        Divider()
        Button(role: .destructive) { confirmDelete = true } label: { Label("Delete from iPhone", systemImage: "trash") }
    }
}

/// A new Pulse is out. Sideloaded apps can't update themselves, so: download the .ipa and install it with Sideloadly
/// (it keeps your library when the bundle id stays the same).
struct UpdateBanner: View {
    @Environment(AppModel.self) private var model
    @Environment(\.openURL) private var openURL
    let release: UpdateChecker.Release
    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Image(systemName: "sparkles").foregroundStyle(Theme.accent)
                Text("Pulse \(release.version) is here").font(.headline)
                Spacer()
                Button { model.updates.later() } label: { Image(systemName: "xmark").foregroundStyle(Theme.text3) }.buttonStyle(.plain).accessibilityLabel("Later")
            }
            ForEach(release.notes.split(separator: "\n").map { $0.trimmingCharacters(in: CharacterSet(charactersIn: "-*• ")) }.filter { !$0.isEmpty }.prefix(3), id: \.self) {
                Text("• \($0)").font(.footnote).foregroundStyle(Theme.text2)
            }
            Text("Install it from your computer with Sideloadly, like the first time. Your songs and lyrics stay.").font(.caption).foregroundStyle(Theme.text3)
            HStack {
                Button("What's new") { openURL(release.page) }.buttonStyle(.bordered)
                Spacer()
                Button { openURL(release.ipa ?? release.page) } label: { Label("Get the .ipa", systemImage: "arrow.down.circle").foregroundStyle(Theme.onAccent) }
                    .buttonStyle(.borderedProminent)
            }
            .controlSize(.small)
        }
        .padding(14)
        .background(Theme.surface, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
        .accessibilityIdentifier("update.banner")
    }
}
