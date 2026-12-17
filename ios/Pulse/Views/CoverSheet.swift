import PhotosUI
import SwiftUI

/// Cover art for one song: covers found online (Apple Music, Deezer), or a photo from the library.
struct CoverSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    let id: String
    @State private var results: [Lookup.Cover]?
    @State private var photo: PhotosPickerItem?
    @State private var busy = false

    var body: some View {
        let t = model.library.track(id)
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    if let t { Text("\(t.title) · \(t.artist)").font(.subheadline).foregroundStyle(Theme.text2).lineLimit(1) }
                    if let r = results {
                        if r.isEmpty {
                            EmptyState(icon: "photo", title: "No covers found", message: "Nothing matched online. Pick a photo instead, or fix the title and artist first.")
                        } else {
                            LazyVGrid(columns: [GridItem(.adaptive(minimum: 104), spacing: 12)], spacing: 14) {
                                ForEach(r) { c in
                                    Button { Task { await apply(c) } } label: {
                                        VStack(alignment: .leading, spacing: 3) {
                                            AsyncImage(url: URL(string: c.thumb)) { $0.resizable().scaledToFill() } placeholder: { Theme.surface2 }
                                                .frame(maxWidth: .infinity).aspectRatio(1, contentMode: .fit).clipShape(RoundedRectangle(cornerRadius: 8))
                                            Text(c.album ?? c.title).font(.caption).foregroundStyle(.white).lineLimit(1)
                                            Text("\(c.artist) · \(c.source)").font(.caption2).foregroundStyle(Theme.text3).lineLimit(1)
                                        }
                                    }.buttonStyle(.plain).disabled(busy)
                                }
                            }
                        }
                    } else {
                        HStack(spacing: 10) { ProgressView(); Text("Looking on Apple Music and Deezer…").foregroundStyle(Theme.text2) }
                            .frame(maxWidth: .infinity).padding(.vertical, 40)
                    }
                }.padding(16)
            }
            .background(Theme.bg)
            .navigationTitle("Cover art").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    PhotosPicker(selection: $photo, matching: .images) { Label("Photos", systemImage: "photo.on.rectangle") }
                }
            }
            .overlay { if busy { ProgressView().padding(24).background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 14)) } }
            .task {
                guard let t else { results = []; return }
                results = await Lookup.findArtwork(title: t.title, artist: t.artist, durationSec: Int(t.durationMs / 1000), get: Lookup.web)
            }
            .onChange(of: photo) { _, item in
                guard let item else { return }
                Task {
                    busy = true
                    defer { busy = false }
                    guard let data = try? await item.loadTransferable(type: Data.self), let img = UIImage(data: data), let jpg = img.jpegData(compressionQuality: 0.9) else {
                        model.say("Couldn't read that photo"); return
                    }
                    finish(model.library.setArt(id, data: jpg))
                }
            }
        }
    }

    private func apply(_ c: Lookup.Cover) async {
        busy = true
        defer { busy = false }
        guard let u = URL(string: c.url), u.scheme == "https", let (data, _) = try? await URLSession.shared.data(from: u), data.count < 15_000_000 else {
            model.say("Couldn't download that cover"); return
        }
        finish(model.library.setArt(id, data: data))
    }

    private func finish(_ ok: Bool) {
        model.say(ok ? "Cover art updated" : "That isn't a JPEG, PNG or WebP image")
        if ok { model.player.updateNowPlaying(); dismiss() }
    }
}
