import SwiftUI

/// Everything the views share.
@Observable @MainActor
final class AppModel {
    let library: Library
    let player: Player
    let lyrics: LyricsService
    let importer: Importer
    let sync: SyncManager
    let share: ShareManager
    var toast: String?
    var showNowPlaying = false
    /// Song whose cover picker is open.
    var coverFor: String?
    let updates = UpdateChecker()
    @ObservationIgnored private var toastTask: Task<Void, Never>?

    init(root: URL? = nil, defaults: UserDefaults = .standard) {
        library = Library(root: root)
        player = Player(library: library)
        lyrics = LyricsService(library: library)
        importer = Importer(library: library)
        sync = SyncManager(library: library, defaults: defaults)
        share = ShareManager(library: library)
    }

    func say(_ text: String) {
        toast = text
        toastTask?.cancel()
        toastTask = Task { try? await Task.sleep(nanoseconds: 2_600_000_000); if !Task.isCancelled { toast = nil } }
    }

    func delete(_ ids: Set<String>) {
        player.drop(ids); library.remove(ids)
        say(ids.count == 1 ? "Deleted" : "Deleted \(ids.count) songs")
    }

    /// App came to the foreground: pick up dropped files, then sync if it's been a while.
    func foreground() async {
        let n = await importer.scanFolder()
        if n > 0 { say("Added \(n) song\(n == 1 ? "" : "s") from the Pulse folder") }
        if !Demo.enabled { await updates.check() }   // UI tests stay offline
        if sync.isPaired {
            await sync.refresh()
            if sync.online { sync.syncIfStale(); sync.startPolling() }
        }
    }
}

@main
struct PulseApp: App {
    @State private var model: AppModel = {
        if Demo.enabled {
            let suite = UserDefaults(suiteName: "pulse-demo")!
            suite.removePersistentDomain(forName: "pulse-demo")
            let m = AppModel(root: Demo.root(), defaults: suite)
            Demo.seed(m.library)
            return m
        }
        return AppModel()
    }()
    @Environment(\.scenePhase) private var phase

    var body: some Scene {
        WindowGroup {
            RootView()
                .environment(model)
                .preferredColorScheme(.dark)
                .tint(Theme.accent)
                .onOpenURL { url in   // "Open in Pulse" / share sheet
                    guard url.isFileURL else { return }
                    Task { model.say(await model.importer.importFiles([url]).summary) }
                }
        }
        .onChange(of: phase) { _, p in
            if p == .active { Task { await model.foreground() } }
            if p == .background { model.library.flush() }
        }
    }
}
