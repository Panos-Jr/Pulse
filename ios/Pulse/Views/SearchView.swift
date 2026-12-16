import SwiftUI

/// Find music or paste links. Your computer does the downloading (iOS can't run yt-dlp), then sends the songs over Wi-Fi.
struct SearchView: View {
    @Environment(AppModel.self) private var model
    @State private var query = ""
    @State private var source = "youtube"
    @State private var results: [SearchHit] = []
    @State private var searching = false
    @State private var error: String?
    @State private var queued = Set<String>()
    @State private var link = ""
    @State private var sending = false

    private var looksLikeLink: Bool { query.contains("://") || query.hasPrefix("www.") }

    var body: some View {
        NavigationStack {
            List {
                if !model.sync.isPaired {
                    notPaired.listRowBackground(Color.clear).listRowSeparator(.hidden)
                } else if !model.sync.canDownload && model.sync.online {
                    EmptyState(icon: "arrow.up.circle", title: "Update Pulse on your computer",
                               message: "Downloading from your iPhone needs Pulse 1.1 or later on \(model.sync.pairing?.computer ?? "your computer").")
                        .listRowBackground(Color.clear)
                } else {
                    linkBox.listRowBackground(Color.clear).listRowSeparator(.hidden)
                    Picker("Source", selection: $source) {
                        Text("YouTube").tag("youtube"); Text("SoundCloud").tag("soundcloud")
                    }.pickerStyle(.segmented).listRowBackground(Color.clear).listRowSeparator(.hidden)
                        .onChange(of: source) { _, _ in if !query.isEmpty && !looksLikeLink { runSearch() } }
                    if searching { HStack { Spacer(); ProgressView("Searching on \(model.sync.pairing?.computer ?? "your computer")…"); Spacer() }.listRowBackground(Color.clear) }
                    if let error { Text(error).font(.footnote).foregroundStyle(.orange).listRowBackground(Color.clear) }
                    ForEach(results) { r in resultRow(r) }
                    if !results.isEmpty {
                        Text("Songs download on your computer and arrive here automatically while Pulse is open.")
                            .font(.footnote).foregroundStyle(Theme.text3).listRowBackground(Color.clear)
                    }
                }
            }
            .listStyle(.plain).scrollContentBackground(.hidden).background(Theme.bg)
            .navigationTitle("Get music")
            .searchable(text: $query, prompt: "Search songs or paste a link")
            .onSubmit(of: .search) { looksLikeLink ? send(query.trimmingCharacters(in: .whitespaces), label: nil) : runSearch() }
        }
    }

    private var notPaired: some View {
        EmptyState(icon: "desktopcomputer.and.arrow.down", title: "Downloads go through your computer",
                   message: "Pair with Pulse on your Mac or PC (Computer tab). Search here or paste YouTube, SoundCloud or Spotify links, and your computer downloads them and sends them to this iPhone.")
    }

    private var linkBox: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("Paste links").font(.subheadline.weight(.semibold))
            HStack {
                TextField("YouTube, SoundCloud, Spotify… (one per line)", text: $link, axis: .vertical)
                    .lineLimit(1...4).textInputAutocapitalization(.never).autocorrectionDisabled()
                    .padding(10).background(Theme.surface2, in: RoundedRectangle(cornerRadius: 10))
                    .accessibilityIdentifier("link.field")
                Button {
                    if let s = UIPasteboard.general.string { link = s }
                } label: { Image(systemName: "doc.on.clipboard") }.accessibilityLabel("Paste")
            }
            Button {
                let links = link.split(whereSeparator: \.isNewline).map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
                Task {
                    sending = true
                    var ok = 0
                    for l in links { if (try? await model.sync.requestDownload(l)) != nil { ok += 1 } }
                    sending = false
                    if ok > 0 { link = "" }
                    model.say(ok == 0 ? "Couldn't send that to your computer" : "Sent \(ok) link\(ok == 1 ? "" : "s") to your computer")
                }
            } label: {
                HStack { if sending { ProgressView() }; Text("Download on my computer") }.frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent).disabled(link.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || sending)
            .accessibilityIdentifier("link.send")
        }
        .padding(.vertical, 4)
    }

    private func resultRow(_ r: SearchHit) -> some View {
        HStack(spacing: 12) {
            AsyncImage(url: r.thumbnail.flatMap(URL.init(string:))) { img in img.resizable().scaledToFill() } placeholder: { Theme.gradient(r.id) }
                .frame(width: 64, height: 48).clipShape(RoundedRectangle(cornerRadius: 6))
            VStack(alignment: .leading, spacing: 2) {
                Text(r.title).font(.subheadline.weight(.medium)).lineLimit(2)
                Text([r.artist, r.durationSec.map { formatTime(Int64($0) * 1000) }].compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: " · "))
                    .font(.caption).foregroundStyle(Theme.text2).lineLimit(1)
            }
            Spacer()
            Button { send(r.url, label: r.title) } label: {
                Image(systemName: queued.contains(r.url) ? "checkmark.circle.fill" : "arrow.down.circle").font(.title2)
                    .foregroundStyle(queued.contains(r.url) ? Theme.accent2 : Theme.accent)
            }
            .buttonStyle(.plain).disabled(queued.contains(r.url))
            .accessibilityLabel(queued.contains(r.url) ? "Sent" : "Download \(r.title)")
        }
        .listRowBackground(Color.clear)
    }

    private func runSearch() {
        let q = query.trimmingCharacters(in: .whitespaces)
        guard !q.isEmpty else { return }
        searching = true; error = nil
        Task {
            do { results = try await model.sync.search(q, source: source); if results.isEmpty { error = "Nothing found." } }
            catch { self.error = "Search failed: \(error.localizedDescription)" }
            searching = false
        }
    }

    private func send(_ url: String, label: String?) {
        Task {
            do {
                let fresh = try await model.sync.requestDownload(url, label: label)
                queued.insert(url)
                model.say(fresh ? "Downloading on your computer…" : "Already downloading")
            } catch { model.say(error.localizedDescription) }
        }
    }
}
