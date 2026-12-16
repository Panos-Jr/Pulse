import AVFoundation
import MediaPlayer
import Observation
import UIKit

/// Playback position, kept separate so only progress bars and lyrics re-render ten times a second.
@Observable @MainActor
final class PlaybackClock { var ms: Int64 = 0; var durationMs: Int64 = 0 }

/// The audio engine: AVPlayer, queue, shuffle/repeat, lock screen + Control Center + headphone controls.
@Observable @MainActor
final class Player {
    enum Repeat { case off, all, one }
    private(set) var queue: [String] = []
    private(set) var index = -1
    private(set) var isPlaying = false
    private(set) var shuffle = false
    var repeatMode: Repeat = .off
    let clock = PlaybackClock()

    @ObservationIgnored private let player = AVPlayer()
    @ObservationIgnored private var original: [String] = []
    @ObservationIgnored private var timeObserver: Any?
    @ObservationIgnored private var counted = false
    @ObservationIgnored private let library: Library

    var currentId: String? { queue.indices.contains(index) ? queue[index] : nil }
    var current: Track? { currentId.flatMap(library.track) }

    init(library: Library) {
        self.library = library
        try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .default)
        timeObserver = player.addPeriodicTimeObserver(forInterval: CMTime(value: 1, timescale: 10), queue: .main) { [weak self] t in
            MainActor.assumeIsolated { self?.tick(t) }
        }
        let nc = NotificationCenter.default
        nc.addObserver(forName: .AVPlayerItemDidPlayToEndTime, object: nil, queue: .main) { [weak self] n in
            MainActor.assumeIsolated { if (n.object as? AVPlayerItem) === self?.player.currentItem { self?.ended() } }
        }
        nc.addObserver(forName: AVAudioSession.interruptionNotification, object: nil, queue: .main) { [weak self] n in
            let type = (n.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt).flatMap(AVAudioSession.InterruptionType.init)
            let opts = AVAudioSession.InterruptionOptions(rawValue: n.userInfo?[AVAudioSessionInterruptionOptionKey] as? UInt ?? 0)
            MainActor.assumeIsolated {
                if type == .began { self?.setPlaying(false) } else if type == .ended, opts.contains(.shouldResume) { self?.play() }
            }
        }
        nc.addObserver(forName: AVAudioSession.routeChangeNotification, object: nil, queue: .main) { [weak self] n in
            let reason = (n.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt).flatMap(AVAudioSession.RouteChangeReason.init)
            MainActor.assumeIsolated { if reason == .oldDeviceUnavailable { self?.pause() } }   // headphones unplugged
        }
        setupRemoteCommands()
    }

    private func tick(_ t: CMTime) {
        clock.ms = Int64(max(0, t.seconds) * 1000)
        let d = player.currentItem?.duration.seconds ?? 0
        clock.durationMs = d.isFinite ? Int64(d * 1000) : (current?.durationMs ?? 0)
        if !counted, let id = currentId, clock.ms > min(30_000, max(1, clock.durationMs / 2)) { counted = true; library.countPlay(id) }
    }

    // MARK: queue
    func play(_ ids: [String], start: String? = nil, shuffled: Bool? = nil) {
        guard !ids.isEmpty else { return }
        if let shuffled { shuffle = shuffled }
        original = ids
        let first = start ?? (shuffle ? ids.randomElement()! : ids[0])
        queue = shuffle ? [first] + ids.filter { $0 != first }.shuffled() : ids
        index = queue.firstIndex(of: first) ?? 0
        load(autoplay: true)
    }
    func toggleShuffle() { shuffle.toggle(); reshuffle() }
    private func reshuffle() {
        guard let cur = currentId else { return }
        queue = shuffle ? [cur] + original.filter { $0 != cur }.shuffled() : original
        index = queue.firstIndex(of: cur) ?? 0
    }
    func playNext(_ ids: [String]) {
        guard currentId != nil else { return play(ids) }
        queue.insert(contentsOf: ids, at: index + 1); original.append(contentsOf: ids)
    }
    func addToQueue(_ ids: [String]) {
        guard currentId != nil else { return play(ids) }
        queue.append(contentsOf: ids); original.append(contentsOf: ids)
    }
    /// A song was deleted from the library.
    func drop(_ ids: Set<String>) {
        let wasCurrent = currentId.map(ids.contains) ?? false
        let cur = currentId
        queue.removeAll(where: ids.contains); original.removeAll(where: ids.contains)
        if wasCurrent { player.replaceCurrentItem(with: nil); index = min(index, queue.count - 1); setPlaying(false); if index >= 0 { load(autoplay: false) } }
        else if let cur { index = queue.firstIndex(of: cur) ?? -1 }
    }

    private func load(autoplay: Bool) {
        guard let t = current else { return }
        counted = false
        player.replaceCurrentItem(with: AVPlayerItem(url: library.url(of: t)))
        clock.ms = 0; clock.durationMs = t.durationMs
        updateNowPlaying()
        if autoplay { play() }
    }

    // MARK: transport
    func play() {
        guard current != nil else { return }
        try? AVAudioSession.sharedInstance().setActive(true)
        player.play(); setPlaying(true)
    }
    func pause() { player.pause(); setPlaying(false) }
    func toggle() { isPlaying ? pause() : play() }
    func next(auto: Bool = false) {
        guard !queue.isEmpty else { return }
        if index < queue.count - 1 { index += 1 }
        else if repeatMode == .all || !auto { index = 0 }
        else { pause(); seek(0); return }
        load(autoplay: true)
    }
    func previous() {
        if clock.ms > 3000 || index <= 0 { seek(0); return }
        index -= 1; load(autoplay: true)
    }
    func jump(_ i: Int) { guard queue.indices.contains(i) else { return }; index = i; load(autoplay: true) }
    func seek(_ ms: Int64) {
        player.seek(to: CMTime(value: max(0, ms), timescale: 1000), toleranceBefore: .zero, toleranceAfter: .zero)
        clock.ms = ms; updateNowPlaying()
    }
    func cycleRepeat() { repeatMode = repeatMode == .off ? .all : repeatMode == .all ? .one : .off }

    private func ended() {
        if repeatMode == .one { seek(0); play() } else { next(auto: true) }
    }
    private func setPlaying(_ v: Bool) { isPlaying = v; updateNowPlaying() }

    // MARK: lock screen, Control Center, headphones, CarPlay-style remotes
    private func setupRemoteCommands() {
        let c = MPRemoteCommandCenter.shared()
        c.playCommand.addTarget { [weak self] _ in MainActor.assumeIsolated { self?.play() }; return .success }
        c.pauseCommand.addTarget { [weak self] _ in MainActor.assumeIsolated { self?.pause() }; return .success }
        c.togglePlayPauseCommand.addTarget { [weak self] _ in MainActor.assumeIsolated { self?.toggle() }; return .success }
        c.nextTrackCommand.addTarget { [weak self] _ in MainActor.assumeIsolated { self?.next() }; return .success }
        c.previousTrackCommand.addTarget { [weak self] _ in MainActor.assumeIsolated { self?.previous() }; return .success }
        c.changePlaybackPositionCommand.addTarget { [weak self] e in
            guard let e = e as? MPChangePlaybackPositionCommandEvent else { return .commandFailed }
            MainActor.assumeIsolated { self?.seek(Int64(e.positionTime * 1000)) }
            return .success
        }
    }
    func updateNowPlaying() {
        guard let t = current else { MPNowPlayingInfoCenter.default().nowPlayingInfo = nil; return }
        var info: [String: Any] = [
            MPMediaItemPropertyTitle: t.title, MPMediaItemPropertyArtist: t.artist,
            MPMediaItemPropertyPlaybackDuration: Double(clock.durationMs) / 1000,
            MPNowPlayingInfoPropertyElapsedPlaybackTime: Double(clock.ms) / 1000,
            MPNowPlayingInfoPropertyPlaybackRate: isPlaying ? 1.0 : 0.0,
        ]
        if let a = t.album { info[MPMediaItemPropertyAlbumTitle] = a }
        if let img = library.artImage(t) { info[MPMediaItemPropertyArtwork] = MPMediaItemArtwork(boundsSize: img.size) { _ in img } }
        MPNowPlayingInfoCenter.default().nowPlayingInfo = info
    }
}
