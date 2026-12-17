import AVKit
import SwiftUI

struct NowPlayingView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var showLyrics = false
    @State private var showQueue = false
    @State private var dragY: CGFloat = 0
    @State private var coverOpen = false

    var body: some View {
        let p = model.player
        // The blurred art is a .background, so it can never change the layout. As a ZStack child, a fill-scaled
        // image sized itself to the screen's height on both axes, pushing the controls off the sides of the screen.
        ZStack {
            if let t = p.current {
                VStack(spacing: 0) {
                    header.gesture(dismissDrag)
                    if showLyrics {
                        LyricsPanel(track: t, clock: p.clock).padding(.top, 8)
                    } else {
                        Spacer(minLength: 12)
                        Artwork(track: t, size: min(UIScreen.main.bounds.width - 48, 360), radius: 18)
                            .shadow(color: .black.opacity(0.5), radius: 30, y: 16)
                            .scaleEffect(p.isPlaying ? 1 : 0.9).animation(.spring(duration: 0.45), value: p.isPlaying)
                            .accessibilityIdentifier("np.art")
                            .gesture(dismissDrag)
                            .contextMenu { Button { coverOpen = true } label: { Label("Change cover art", systemImage: "photo") } }
                        Spacer(minLength: 12)
                    }
                    titleRow(t)
                    Scrubber(clock: p.clock) { p.seek($0) }.padding(.top, 14)
                    controls.padding(.top, 6)
                    footer(t).padding(.top, 14).padding(.bottom, 8)
                }
                .padding(.horizontal, 24)
            } else {
                EmptyState(icon: "music.note", title: "Nothing playing", message: "Pick a song from your library.")
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(background(p.current))
        .offset(y: dragY)
        .sheet(isPresented: $showQueue) { QueueSheet() }
        .sheet(isPresented: $coverOpen) { if let id = model.player.currentId { CoverSheet(id: id) } }
        .foregroundStyle(.white)
    }

    /// Pull the header or artwork down to close (not the scrubber or lyrics, which scroll).
    private var dismissDrag: some Gesture {
        DragGesture(minimumDistance: 12).onChanged { dragY = max(0, $0.translation.height) }.onEnded { v in
            if v.translation.height > 140 { dismiss() } else { withAnimation(.spring) { dragY = 0 } }
        }
    }

    private func background(_ t: Track?) -> some View {
        ZStack {
            Theme.bg
            Color.clear.overlay {
                if let t, let img = model.library.artImage(t) {
                    Image(uiImage: img).resizable().scaledToFill().blur(radius: 60).opacity(0.55)
                } else {
                    Rectangle().fill(Theme.gradient(t?.id ?? "pulse")).blur(radius: 80).opacity(0.45)
                }
            }
            .clipped()
            LinearGradient(colors: [.black.opacity(0.1), .black.opacity(0.75)], startPoint: .top, endPoint: .bottom)
        }.ignoresSafeArea()
    }

    private var header: some View {
        HStack {
            Button { dismiss() } label: { Image(systemName: "chevron.down").font(.title3.weight(.semibold)).frame(width: 44, height: 44) }
                .accessibilityIdentifier("np.close").accessibilityLabel("Close")
            Spacer()
            Text("Now playing").font(.footnote.weight(.semibold)).foregroundStyle(Theme.text2).textCase(.uppercase)
            Spacer()
            Button { showQueue = true } label: { Image(systemName: "list.bullet").font(.title3).frame(width: 44, height: 44) }
                .accessibilityLabel("Queue")
        }
    }

    private func titleRow(_ t: Track) -> some View {
        HStack(alignment: .center) {
            VStack(alignment: .leading, spacing: 4) {
                Text(t.title).font(.title2.bold()).lineLimit(1).accessibilityIdentifier("np.title")
                Text(t.artist).font(.title3).foregroundStyle(Theme.text2).lineLimit(1)
            }
            Spacer()
            Button { model.library.toggleLike(t.id) } label: {
                Image(systemName: t.liked ? "heart.fill" : "heart").font(.title2).foregroundStyle(t.liked ? Theme.accent : .white)
                    .symbolEffect(.bounce, value: t.liked)
            }.accessibilityLabel(t.liked ? "Unlike" : "Like").accessibilityIdentifier("np.like")
        }
    }

    private var controls: some View {
        let p = model.player
        return HStack {
            Button { p.toggleShuffle() } label: { Image(systemName: "shuffle").font(.title3).foregroundStyle(p.shuffle ? Theme.accent : Theme.text2) }
                .accessibilityLabel("Shuffle")
            Spacer()
            Button { p.previous() } label: { Image(systemName: "backward.fill").font(.system(size: 30)) }.accessibilityLabel("Previous")
            Spacer()
            Button { p.toggle() } label: {
                Image(systemName: p.isPlaying ? "pause.circle.fill" : "play.circle.fill").font(.system(size: 76))
                    .contentTransition(.symbolEffect(.replace))
            }.accessibilityIdentifier("np.playpause").accessibilityLabel(p.isPlaying ? "Pause" : "Play")
            Spacer()
            Button { p.next() } label: { Image(systemName: "forward.fill").font(.system(size: 30)) }.accessibilityLabel("Next")
            Spacer()
            Button { p.cycleRepeat() } label: {
                Image(systemName: p.repeatMode == .one ? "repeat.1" : "repeat").font(.title3)
                    .foregroundStyle(p.repeatMode == .off ? Theme.text2 : Theme.accent)
            }.accessibilityLabel("Repeat")
        }
        .foregroundStyle(.white)   // never black: always readable on the blurred art
    }

    private func footer(_ t: Track) -> some View {
        HStack {
            Button { withAnimation(.spring(duration: 0.35)) { showLyrics.toggle() } } label: {
                Label("Lyrics", systemImage: "quote.bubble\(showLyrics ? ".fill" : "")").font(.subheadline.weight(.semibold))
                    .padding(.horizontal, 14).padding(.vertical, 8)
                    .background(showLyrics ? Theme.accent.opacity(0.25) : .white.opacity(0.08), in: Capsule())
            }.accessibilityIdentifier("np.lyrics")
            Spacer()
            AirPlayButton().frame(width: 36, height: 36)
        }
    }
}

struct Scrubber: View {
    let clock: PlaybackClock
    let seek: (Int64) -> Void
    @State private var dragging: Double?

    var body: some View {
        let dur = max(1, Double(clock.durationMs))
        let value = dragging ?? Double(clock.ms)
        VStack(spacing: 4) {
            GeometryReader { g in
                let x = g.size.width * CGFloat(min(1, value / dur))
                ZStack(alignment: .leading) {
                    Capsule().fill(.white.opacity(0.18)).frame(height: dragging == nil ? 4 : 8)
                    Capsule().fill(.white).frame(width: x, height: dragging == nil ? 4 : 8)
                }
                .frame(maxHeight: .infinity)
                .contentShape(Rectangle())
                .gesture(DragGesture(minimumDistance: 0)
                    .onChanged { dragging = min(dur, max(0, Double($0.location.x / g.size.width) * dur)) }
                    .onEnded { _ in if let d = dragging { seek(Int64(d)) }; dragging = nil })
                .animation(.easeOut(duration: 0.15), value: dragging == nil)
            }.frame(height: 24)
            HStack {
                Text(formatTime(Int64(value))); Spacer(); Text("-" + formatTime(Int64(dur - value)))
            }.font(.caption.monospacedDigit()).foregroundStyle(Theme.text2)
        }
        .accessibilityElement()
        .accessibilityLabel("Position")
        .accessibilityValue(formatTime(Int64(value)))
        .accessibilityAdjustableAction { dir in seek(Int64(value) + (dir == .increment ? 10_000 : -10_000)) }
    }
}

/// Synced lyrics that follow the song; tap a line to jump there. Plain lyrics just scroll.
struct LyricsPanel: View {
    @Environment(AppModel.self) private var model
    let track: Track
    let clock: PlaybackClock
    @State private var loading = false
    @State private var userScrolled = Date.distantPast

    var body: some View {
        let lines = Lrc.parse(track.lyricsSynced)
        Group {
            if !lines.isEmpty { synced(lines) }
            else if let plain = track.lyricsPlain {
                ScrollView { Text(plain).font(.title3.weight(.semibold)).lineSpacing(8).frame(maxWidth: .infinity, alignment: .leading).padding(.vertical, 20) }
            } else { missing }
        }
        .frame(maxHeight: .infinity)
        .mask(LinearGradient(stops: [.init(color: .clear, location: 0), .init(color: .black, location: 0.08), .init(color: .black, location: 0.9), .init(color: .clear, location: 1)], startPoint: .top, endPoint: .bottom))
    }

    private func synced(_ lines: [LyricLine]) -> some View {
        let active = Lrc.activeIndex(lines, clock.ms + track.lyricsOffsetMs)
        return VStack(spacing: 0) {
            ScrollViewReader { proxy in
                ScrollView(showsIndicators: false) {
                    LazyVStack(alignment: .leading, spacing: 18) {
                        Color.clear.frame(height: 120)
                        ForEach(Array(lines.enumerated()), id: \.offset) { i, l in
                            Text(l.text.isEmpty ? "♪" : l.text)
                                .font(.system(size: 26, weight: .bold))
                                .foregroundStyle(i == active ? .white : .white.opacity(i < active ? 0.35 : 0.5))
                                .scaleEffect(i == active ? 1 : 0.96, anchor: .leading)
                                .animation(.spring(duration: 0.35), value: active)
                                .id(i)
                                .onTapGesture { model.player.seek(max(0, l.t - track.lyricsOffsetMs)); if !model.player.isPlaying { model.player.play() } }
                        }
                        Color.clear.frame(height: 200)
                    }
                }
                .simultaneousGesture(DragGesture().onChanged { _ in userScrolled = Date() })
                .onChange(of: active) { _, a in
                    guard a >= 0, Date().timeIntervalSince(userScrolled) > 3 else { return }
                    withAnimation(.spring(duration: 0.5)) { proxy.scrollTo(a, anchor: UnitPoint(x: 0, y: 0.35)) }
                }
                .onAppear { if active >= 0 { proxy.scrollTo(active, anchor: UnitPoint(x: 0, y: 0.35)) } }
            }
            HStack(spacing: 14) {
                Text("Sync").font(.caption).foregroundStyle(Theme.text3)
                Button { nudge(-250) } label: { Image(systemName: "minus.circle") }.accessibilityLabel("Lyrics earlier")
                Text(String(format: "%+.2fs", Double(track.lyricsOffsetMs) / 1000)).font(.caption.monospacedDigit()).foregroundStyle(Theme.text2)
                Button { nudge(250) } label: { Image(systemName: "plus.circle") }.accessibilityLabel("Lyrics later")
            }.font(.body).padding(.vertical, 6)
        }
    }

    private func nudge(_ d: Int64) {
        model.library.update(track.id) { $0.lyricsOffsetMs += d; $0.lyricsAt = nowMs() }
    }

    private var missing: some View {
        VStack(spacing: 14) {
            Image(systemName: "quote.bubble").font(.system(size: 36)).foregroundStyle(Theme.text3)
            Text(track.lyricsState == .notFound ? "No lyrics found for this song" : "No lyrics saved yet").foregroundStyle(Theme.text2)
            Button {
                loading = true
                Task {
                    let r = await model.lyrics.fetch(track.id); loading = false
                    if r == .failed { model.say("Couldn't reach the lyrics service") }
                    if r == .found { model.sync.sync() }
                }
            } label: {
                if loading { ProgressView() } else { Label(track.lyricsState == .notFound ? "Try again" : "Get lyrics", systemImage: "arrow.down.circle") }
            }.buttonStyle(.borderedProminent).disabled(loading)
            Text("Saved on your iPhone, so they work offline.").font(.caption).foregroundStyle(Theme.text3)
        }.frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}

struct QueueSheet: View {
    @Environment(AppModel.self) private var model
    var body: some View {
        NavigationStack {
            let p = model.player
            List {
                ForEach(Array(p.queue.enumerated()), id: \.offset) { i, id in
                    if let t = model.library.track(id) {
                        HStack(spacing: 12) {
                            Artwork(track: t, size: 40, radius: 6)
                            VStack(alignment: .leading) {
                                Text(t.title).foregroundStyle(i == p.index ? Theme.accent : .white).lineLimit(1)
                                Text(t.artist).font(.caption).foregroundStyle(Theme.text2).lineLimit(1)
                            }
                            Spacer()
                            if i == p.index { Image(systemName: "speaker.wave.2.fill").foregroundStyle(Theme.accent) }
                        }
                        .contentShape(Rectangle())
                        .onTapGesture { p.jump(i) }
                        .opacity(i < p.index ? 0.45 : 1)
                    }
                }
            }
            .listStyle(.plain)
            .navigationTitle("Up next").navigationBarTitleDisplayMode(.inline)
        }
        .presentationDetents([.medium, .large])
    }
}

struct AirPlayButton: UIViewRepresentable {
    func makeUIView(context: Context) -> AVRoutePickerView {
        let v = AVRoutePickerView(); v.tintColor = .white; v.activeTintColor = UIColor(Theme.accent); return v
    }
    func updateUIView(_ v: AVRoutePickerView, context: Context) {}
}
