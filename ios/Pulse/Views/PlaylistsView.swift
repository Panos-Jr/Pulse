import SwiftUI

struct PlaylistsList: View {
    @Environment(AppModel.self) private var model
    @State private var naming = false
    @State private var name = ""

    var body: some View {
        Button { name = ""; naming = true } label: { Label("New playlist", systemImage: "plus.circle.fill").font(.body.weight(.semibold)) }
            .listRowBackground(Color.clear)
            .alert("New playlist", isPresented: $naming) {
                TextField("Name", text: $name)
                Button("Create") { model.library.createPlaylist(name) }
                Button("Cancel", role: .cancel) {}
            }
        let lists = model.library.livePlaylists
        if lists.isEmpty {
            EmptyState(icon: "music.note.list", title: "No playlists", message: "Make one here, or sync the ones on your computer.")
                .listRowBackground(Color.clear).listRowSeparator(.hidden)
        }
        ForEach(lists) { p in
            NavigationLink { PlaylistDetail(id: p.id) } label: {
                HStack(spacing: 12) {
                    PlaylistCover(playlist: p)
                    VStack(alignment: .leading, spacing: 3) {
                        Text(p.name).font(.body.weight(.medium))
                        Text("\(p.trackIds.count) song\(p.trackIds.count == 1 ? "" : "s")").font(.subheadline).foregroundStyle(Theme.text2)
                    }
                }
            }
            .listRowBackground(Color.clear)
            .accessibilityIdentifier("playlist.\(p.name)")
        }
    }
}

struct PlaylistCover: View {
    @Environment(AppModel.self) private var model
    let playlist: Playlist
    var size: CGFloat = 52
    var body: some View {
        let ts = Array(model.library.tracks(in: playlist).prefix(4))
        if ts.count >= 4 {
            Grid(horizontalSpacing: 0, verticalSpacing: 0) {
                GridRow { Artwork(track: ts[0], size: size / 2, radius: 0); Artwork(track: ts[1], size: size / 2, radius: 0) }
                GridRow { Artwork(track: ts[2], size: size / 2, radius: 0); Artwork(track: ts[3], size: size / 2, radius: 0) }
            }.clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
        } else {
            ZStack {
                RoundedRectangle(cornerRadius: 8, style: .continuous).fill(Theme.gradient(playlist.id))
                Image(systemName: "music.note.list").font(.system(size: size * 0.36)).foregroundStyle(.white.opacity(0.9))
            }.frame(width: size, height: size)
        }
    }
}

struct PlaylistDetail: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    let id: String
    @State private var renaming = false
    @State private var name = ""
    @State private var confirmDelete = false
    @State private var adding = false

    var body: some View {
        if let p = model.library.playlist(id), p.deletedAt == nil {
            let songs = model.library.tracks(in: p)
            List {
                VStack(spacing: 12) {
                    PlaylistCover(playlist: p, size: 160).shadow(radius: 20)
                    Text(p.name).font(.title2.bold())
                    Text("\(songs.count) songs · \(formatTime(songs.reduce(0) { $0 + $1.durationMs }))").font(.subheadline).foregroundStyle(Theme.text2)
                    HStack(spacing: 12) {
                        Button { model.player.play(songs.map(\.id), shuffled: false) } label: { Label("Play", systemImage: "play.fill").frame(maxWidth: .infinity).foregroundStyle(Theme.onAccent) }
                            .buttonStyle(.borderedProminent)
                        Button { model.player.play(songs.map(\.id), shuffled: true) } label: { Label("Shuffle", systemImage: "shuffle").frame(maxWidth: .infinity) }
                            .buttonStyle(.bordered)
                    }.controlSize(.large).disabled(songs.isEmpty)
                }
                .frame(maxWidth: .infinity).listRowBackground(Color.clear).listRowSeparator(.hidden)

                ForEach(songs) { t in
                    SongRow(track: t) { model.player.play(songs.map(\.id), start: t.id) }
                }
                .onMove { from, to in model.library.editPlaylist(id) { $0.trackIds.move(fromOffsets: from, toOffset: to) } }
                .onDelete { idx in let ids = idx.map { songs[$0].id }; model.library.editPlaylist(id) { pl in pl.trackIds.removeAll(where: ids.contains) } }
            }
            .listStyle(.plain).scrollContentBackground(.hidden).background(Theme.bg)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItemGroup(placement: .topBarTrailing) {
                    EditButton()
                    Menu {
                        Button { adding = true } label: { Label("Add songs", systemImage: "plus") }
                        Button { name = p.name; renaming = true } label: { Label("Rename", systemImage: "pencil") }
                        Button(role: .destructive) { confirmDelete = true } label: { Label("Delete playlist", systemImage: "trash") }
                    } label: { Image(systemName: "ellipsis.circle") }
                }
            }
            .alert("Rename playlist", isPresented: $renaming) {
                TextField("Name", text: $name)
                Button("Save") { let n = name.trimmingCharacters(in: .whitespaces); if !n.isEmpty { model.library.editPlaylist(id) { $0.name = n } } }
                Button("Cancel", role: .cancel) {}
            }
            .confirmationDialog("Delete “\(p.name)”?", isPresented: $confirmDelete, titleVisibility: .visible) {
                Button("Delete playlist", role: .destructive) { model.library.deletePlaylist(id); dismiss() }
            } message: { Text("The songs stay in your library. The playlist is removed from your computer at the next sync.") }
            .sheet(isPresented: $adding) { AddSongsSheet(playlistId: id) }
        } else {
            EmptyState(icon: "music.note.list", title: "Playlist removed", message: "It was deleted here or on your computer.")
        }
    }
}

private struct AddSongsSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    let playlistId: String
    @State private var picked = Set<String>()
    @State private var query = ""

    var body: some View {
        NavigationStack {
            let have = Set(model.library.playlist(playlistId)?.trackIds ?? [])
            let list = model.library.tracks.filter { !have.contains($0.id) && (query.isEmpty || "\($0.title) \($0.artist)".localizedCaseInsensitiveContains(query)) }
            List(list) { t in
                HStack(spacing: 12) {
                    Image(systemName: picked.contains(t.id) ? "checkmark.circle.fill" : "circle").foregroundStyle(picked.contains(t.id) ? Theme.accent : Theme.text3)
                    Artwork(track: t, size: 40, radius: 6)
                    VStack(alignment: .leading) { Text(t.title).lineLimit(1); Text(t.artist).font(.caption).foregroundStyle(Theme.text2).lineLimit(1) }
                }
                .contentShape(Rectangle())
                .onTapGesture { if picked.contains(t.id) { picked.remove(t.id) } else { picked.insert(t.id) } }
            }
            .listStyle(.plain)
            .searchable(text: $query)
            .navigationTitle("Add songs").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Add \(picked.count)") {
                        let ordered = model.library.tracks.map(\.id).filter(picked.contains)
                        model.library.add(ordered, to: playlistId); dismiss()
                    }.disabled(picked.isEmpty)
                }
            }
        }
    }
}
