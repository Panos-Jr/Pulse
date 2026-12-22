# Pulse architecture

How Pulse works, from the download pipeline to Wi-Fi sync. Every name in `code` links to its line in the source.
The [function index](#function-index) at the end lists **every** function and class with a one-line description.

> Generated from the source by `scripts/gen-architecture.py` (line numbers are exact for this commit).

**Contents:** [Big picture](#big-picture) · [Shared rules](#shared-rules-two-languages-one-behaviour) · [Downloads](#downloads) · [Lyrics](#lyrics) · [Library & storage](#library--storage) · [Playback](#playback) · [Desktop app](#desktop-app) · [Android app](#android-app) · [iPhone app](#iphone-app) · [Wi-Fi sync](#wi-fi-sync) · [Testing & CI](#testing--ci) · [Limits & ideas](#known-limits--ideas) · [Function index](#function-index)

---

## Big picture

```mermaid
flowchart LR
  subgraph Phone["Android (Kotlin · Compose)"]
    UI1[Compose UI] --> VM[LibraryViewModel]
    VM --> Room[(Room DB)]
    VM --> WM[WorkManager jobs<br/>download · lyrics · sync]
    WM --> YT1[yt-dlp + QuickJS<br/>youtubedl-android]
    VM --> PC[PlayerConnection] --> PS[PlaybackService<br/>Media3 ExoPlayer]
  end
  subgraph Desktop["Desktop (Electron)"]
    R[Renderer · Preact UI<br/>Player + Web Audio] <-->|IPC| M[Main process]
    M --> Store[(library.json)]
    M --> YT2[yt-dlp binary<br/>JS runtime = Electron's Node]
    M --> Hub[Sync hub · HTTP + mDNS]
  end
  subgraph iPhone["iPhone (Swift · SwiftUI)"]
    UI3[SwiftUI views] --> AM[AppModel]
    AM --> Lib[(library.json + Files folder)]
    AM --> AVP[Player · AVPlayer<br/>lock screen controls]
    AM --> SM[SyncManager]
  end
  WM -- "Wi-Fi: pair · manifest · files · merge" --> Hub
  SM -- "Wi-Fi: same sync + download · jobs · search" --> Hub
  YT1 & YT2 --> Web[(YouTube · SoundCloud)]
  WM & M & AM --> LRC[(LRCLIB lyrics)]
```

| | Android | Desktop |
|---|---|---|
| UI | Jetpack Compose, one activity, ViewModels | Preact + htm (no build step), one global state object |
| Long work | WorkManager foreground jobs (survive screen-off) | Main-process services with events |
| Storage | Room/SQLite (`tracks`, `playlists`) + MediaStore for files | One JSON file, atomic writes |
| Files | `Music/Pulse` via MediaStore | `~/Music/Pulse` (configurable), watched |
| Downloads | yt-dlp via youtubedl-android (Python + QuickJS + ffmpeg bundled) | Standalone yt-dlp binary, no ffmpeg |
| Playback | Media3 ExoPlayer in a MediaSessionService | `<audio>` → Web Audio graph (EQ, analyser) |
| Sync | Client (discovery, worker) | Hub (server, pairing, merge) |

## Cover art

Every app can find a cover online or take your own image: ⟦D/main/artwork.js:Artwork⟧ (desktop dialog with a grid of matches and "Choose an image file…"), ⟦A/library/Covers.kt:Covers⟧ + ⟦A/ui/CoverDialog.kt:CoverDialog⟧ (Android, system photo picker), ⟦I/Views/CoverSheet.swift:CoverSheet⟧ (iPhone, PhotosPicker; also from a long-press on the playing cover). "Find missing artwork" fills every song without one.

A changed cover gets a new file name (so no view shows a stale image) and an `artAt` stamp. Sync carries it like likes and lyrics: the manifest lists `artAt`; after sending and receiving songs, the engine fetches covers that are newer on the other side and uploads its own newer ones with `X-Pulse-Art-At` (⟦D/main/sync.js:receiveArt⟧ ignores an older one). Hubs and phones from before 1.3 have no `artAt`, which reads as 0.

## Updates

Every release publishes `latest.json` at a fixed link, `https://github.com/Panos-Jr/Pulse/releases/latest/download/latest.json`, written by `scripts/make-latest.js`. It holds the version, the notes from `CHANGELOG.md`, and each file's URL, size and SHA-256. That gives one hard-coded link that always points at the newest release, with no API limits and no commits needed to publish.

| | How it updates |
|---|---|
| Desktop (⟦D/main/updater.js:Updater⟧) | Checks at start and every 6 h. Windows installs run the new setup silently (`/S --force-run`, it relaunches Pulse); macOS swaps the app bundle after Pulse quits and reopens it; an AppImage replaces itself and restarts. Portable zips, `.deb` and read-only locations get the download page (⟦D/main/updater.js:installKind⟧). Every download is checked against the release's size and SHA-256 first. |
| Android (⟦A/update/Updater.kt:Updater⟧) | Checks every 12 h, downloads the APK for the phone's CPU, verifies it (⟦A/update/Updates.kt:saveVerified⟧) and installs it through `PackageInstaller` (Android asks you to confirm). In-place updates keep the library, which needs every release signed with the same key (the `PULSE_KEYSTORE…` secrets). |
| iPhone (⟦I/Core/Updates.swift:UpdateChecker⟧) | A sideloaded app can't replace itself, so it shows what's new with links to the new `.ipa` and Sideloadly. |

## Speed

Every sync client sends up to 4 songs at once (`PARALLEL` / `SyncEngine.parallel`) over kept-open HTTP connections. Hubs answer with `features: ["gzip", "lite"]`. With **gzip**, JSON goes compressed both ways. With **lite**, the manifest leaves lyrics text out (`?lite=1`). The client then sends its lyrics only when they're newer than the hub's, and says which version it has (`lyricsKnownAt`). The merge answer only carries text the client lacks; otherwise it sets `lyricsSame`. Newly received songs are stored with `lyricsAt` 0 until the merge brings their text. The desktop hub caches its key index (`byKey`) on the store's `shape` counter, which only goes up when songs are added, removed or moved, and adds synced songs to it in place. Phone hosts keep connections open and stream files outside their state lock. `SyncBench` (Android tests, `PULSE_BENCH=1`) measures all of this through `NetSim`, a proxy that adds latency and a shared bandwidth cap.

## Computer to computer

A computer joins another computer's hub exactly like a phone does. `syncClient.js` is the phone engine ported to JS (`runSync`), with `DesktopLocal` putting the computer's library behind the same interface (built on the hub's own helpers). `peers.js` keeps the paired computers in `settings.syncPeers`, with tokens encrypted by Electron's `safeStorage` where available. It finds each computer at its last address, its known addresses or by Bonjour, always checked with `verify`. It syncs at start, every 30 minutes and on demand. Removals that arrive from the other computer are held and asked about, like on phones.

## Spotify playlists and albums

Spotify audio can't be downloaded, so every Spotify song is matched on YouTube. Pulse reads title, artist and length, searches the top 6 results, and keeps the first one within 15 s of the length (falling back to the top hit). A search like that is one song, never a playlist. Playlists and albums are read from Spotify's embed page (`open.spotify.com/embed/<type>/<id>`, the `__NEXT_DATA__` JSON; `parseSpotifyList`). That page carries the whole album, or the first 100 songs of a playlist. Each song is then matched like a single link (`runSpotifyList` on desktop and Android) and added to a playlist keyed by the link without `?si=`, in Spotify's order. Each saved song remembers its Spotify id (`spotifyId` on desktop, `sourceUrl` = the track link on Android), so the same Spotify song is never fetched twice and pasting a list again only fetches what's new.

## Removed songs and duplicates

Every device keeps a list of removed songs, `[{key, at}]` (`removedSongs` in the desktop library, `Removals` prefs on Android, `Library.removed` on iPhone). Removing a song adds its key, unless another copy of the same file is still in the library. The list travels both ways in every sync (`removed` in the manifest and in the merge request and answer), and the newest removal per key wins (`mergeRemoved`, kept to 5000 entries). A device removes any song on the list that it got **before** the removal time. A copy added after it (downloaded or received again) cancels the removal (`stillRemoved`, which uses `addedAt` on the wire).

Each song on the wire also carries `hash`, the content fingerprint of its file (cached per file). The phone matches the other side's songs by key or by hash. When the same file has different keys, the phone adopts the other side's key (`adoptKey`). This happens, for example, after a reinstall, when the phone only knows a download by its content. The hub's `receiveFile` refuses a second upload of a key that is still arriving, or of a file it already has under another key. On Android, a scan never re-adds a removed file (the `ignored` set). On desktop, imported files you removed are kept in `ignoredPaths`.

**Asking before removing on the phone.** Phones sync with computers using `confirmRemovals`. A removal that came from elsewhere and would delete a song still on the phone is held back: it isn't applied, and the song isn't sent back. The held songs are returned in `SyncResult.held`, stored (`SyncPrefs.held` / `SyncManager.held`), and shown as a question. **Remove here too** runs a normal removal. **Keep & send back** marks the songs as added now (`touchAdded`), so the removal no longer applies to them and the next sync sends them back. Removals made on the phone itself never ask. Phone-to-phone sessions don't ask either.

**Find duplicates** (`findDuplicates` in main.js, `Removals.group` on Android) groups songs that are the same file, or that have the same cleaned title and artist with lengths within 2 s. Copy suffixes like " (1)" and " 2" are ignored when comparing titles. The best copy of each group comes first (likes, lyrics, cover, plays, no suffix). Removing the others goes through the normal removal, so other devices follow.

## Shared rules (two languages, one behaviour)

The apps share no code (the iPhone app adds Swift versions of LRC parsing, sync keys and merge rules, pinned by the same fixtures), but a few rules must behave **identically**. Each is implemented twice and pinned by tests with the same fixtures:

| Rule | Desktop | Android | Pinned by |
|---|---|---|---|
| Title cleanup ("Artist - Song (Official Video)") | ⟦D/main/parse.js:cleanMeta⟧ | ⟦A/download/MetaCleaner.kt:clean⟧ | `test/parse.test.js`, `LogicTest.kt` |
| LRC parsing | ⟦D/renderer/lrc.js:parseLrc⟧ | ⟦A/lyrics/LrcParser.kt:parse⟧ | same cases both sides |
| yt-dlp output lines | ⟦D/main/parse.js:parseDownload⟧ | ⟦A/download/OutputParser.kt:parseDownload⟧ | real captured lines |
| Spotify page parsing | ⟦D/main/parse.js:parseSpotify⟧ | ⟦A/download/OutputParser.kt:parseSpotify⟧ | same saved page `spotify_track.html` |
| Sync content key | ⟦D/main/syncCore.js:contentKey⟧ | ⟦A/sync/SyncRules.kt:contentKey⟧ | `small.bin`/`large.bin` → `C_27814271…`, `C_9f2ea2f6…` (also ⟦I/Sync/SyncRules.swift:contentKey⟧ on iPhone) |

**Title cleanup:** brackets containing *official, video, audio, lyrics, visualiser, hd, hq, 4k, mv* or *free download* (whole words only, so "Audiomachine" survives) are dropped. The string is then split on the **first dash outside brackets** (⟦D/main/parse.js:dashOutsideBrackets⟧), so `Beat [Happy - Travel]` isn't misread as an artist. With no dash, the uploader becomes the artist, minus `- Topic` or `VEVO`.

## Downloads

### The pipeline

```mermaid
sequenceDiagram
  participant U as User
  participant Q as Queue / Worker
  participant S as Spotify page
  participant Y as yt-dlp
  participant F as Music/Pulse
  U->>Q: link (paste · share · search hit · drop)
  alt Spotify track
    Q->>S: GET (crawler UA)
    S-->>Q: og:title · musician · duration
    Q->>Y: ytsearch6:"artist - title" + --match-filter duration±15s --max-downloads 1
  else anything else
    Q->>Y: the URL
  end
  loop every finished song
    Y-->>Q: @@PULSE@@path@@|@@id@@|@@…  (after_move)
    Q->>F: move as "Artist - Title.ext", register track, add to playlist
  end
  opt failed like a YouTube block (403, bot check, challenge…)
    Q->>Y: update to nightly, retry with -4 (archive skips finished songs)
  end
  Q->>Q: lyrics for new songs
```

Code: desktop ⟦D/main/downloader.js:run⟧ / ⟦D/main/downloader.js:attempt⟧ / ⟦D/main/downloader.js:save⟧; Android ⟦A/download/DownloadWorker.kt:doWork⟧ / ⟦A/download/DownloadWorker.kt:run⟧ / ⟦A/download/DownloadWorker.kt:save⟧.

### Talking to yt-dlp

yt-dlp is a command-line program; Pulse runs it as a subprocess and **never scrapes its human-readable output**. Instead:

| Option | Why |
|---|---|
| `--print after_move:@@PULSE@@%(filepath)s@@\|@@%(id)s@@\|@@…` | One machine-readable line per finished file, with a marker that can't occur in titles. Fields: `DOWNLOAD_FIELDS` in ⟦D/main/parse.js:template⟧. |
| `--print before_dl:@@NOW@@%(title)s` | The title of the song being downloaded, for "Song 3 of 25 · *title*". |
| `--no-quiet --newline` | `--print` implies quiet; this brings back `[download] 45.3%` and `Downloading item 3 of 25` lines (⟦D/main/parse.js:parseItem⟧, ⟦D/main/parse.js:parsePercent⟧). |
| `-f bestaudio[ext=m4a][protocol^=http]/bestaudio[protocol^=http]/bestaudio/best` (desktop) | Audio only, preferring plain HTTP streams so no ffmpeg is needed to stitch fragments. Android uses `bestaudio/best` + `-x` (ffmpeg is bundled there). |
| `--download-archive <job file>` | Per-job list of finished ids: a retry skips songs that already finished. |
| `--no-playlist` | `watch?v=…&list=…` downloads just that song; real playlist links still download every item. |
| `-i` | One unavailable item doesn't stop a playlist. |
| `--js-runtimes node:<electron> ` + `ELECTRON_RUN_AS_NODE=1` (desktop) | YouTube's signature/"n" challenge needs JavaScript. Electron *is* a Node 24 binary, so yt-dlp borrows it. Android: youtubedl-android passes its bundled QuickJS. See ⟦D/main/engine.js:spawn⟧. |
| `-4 --rm-cache-dir` (retry only) | IPv6 ranges and stale player-JS caches are common causes of 403s. |

**Keeping it working:** YouTube changes its URL signing every few weeks, and an outdated yt-dlp gets `HTTP 403`. The engine updates on launch, at most every 12 h (⟦D/main/engine.js:update⟧, ⟦A/download/Engine.kt:update⟧). If a download still fails in a way ⟦D/main/parse.js:isYoutubeBlock⟧ recognises, it switches to the **nightly** build and retries once. Errors reach the user through ⟦D/main/parse.js:friendlyError⟧.

**Playlists:** each result line is saved the moment it arrives. Android uses a coroutine `Channel` feeding a consumer while yt-dlp runs. A long playlist therefore fills the library live, and a killed job keeps what finished. The desktop turns `%(playlist_title)s` / `%(playlist_index)s` into a Pulse playlist in the original order (⟦D/main/downloader.js:addToJobPlaylist⟧).

**Search:** `ytsearch25:` / `scsearch25:` with `--flat-playlist` (metadata only, no media requests) and `--match-filter "duration>?40 & duration<?1200"`, which drops 30-second SoundCloud previews and hour-long mixes. See ⟦D/main/downloader.js:search⟧, ⟦A/download/OnlineSearch.kt:search⟧.

## Lyrics

- **Source:** [LRCLIB](https://lrclib.net), searched by the shared lookup plan (see "Finding the real song" below): ⟦D/main/lookup.js:findLyrics⟧, ⟦A/lyrics/Lookup.kt:findLyrics⟧, ⟦I/Core/Lookup.swift:findLyrics⟧.
- **Reliability:** HTTP calls retry network errors, 429 and 5xx with backoff (⟦D/main/lookup.js:getJson⟧, ⟦A/download/Http.kt:get⟧). A network failure returns `failed` and **never** marks a song "no lyrics", so it's retried later.
- **Batches:** 3 requests in flight, then a slower second pass over failures (⟦D/main/lyrics.js:fetchMany⟧, ⟦A/lyrics/LyricsRepository.kt:fetchMissing⟧). On Android the batch is a foreground WorkManager job (⟦A/lyrics/LyricsWorker.kt:doWork⟧) that waits for a connection and survives the screen turning off. Before that change, Android cut background network access and batches silently half-finished.
- **Display:** LRC is parsed to sorted `{t, text}` lines. The active line is a binary search (⟦D/renderer/lrc.js:activeIndex⟧) at about 60 fps, with a 150–200 ms lead so the highlight lands as the word is sung, plus the per-song offset the user can nudge. Android auto-scroll pauses for 3 s after a manual scroll (⟦A/ui/NowPlaying.kt:SyncedLyrics⟧).
- **Offline files:** lyrics are stored in the library and, for songs in the Pulse folder, as a `.lrc` next to the audio (⟦D/main/lyrics.js:writeLrc⟧, ⟦I/Core/Library.swift:writeLrc⟧, and on Android ⟦A/library/LrcFiles.kt:LrcFiles⟧ through a one-time folder grant, since MediaStore only takes audio in Music/). Importers read sidecar `.lrc` files too, so lyrics survive a reinstall.

### Finding the real song (lyrics and covers)

Downloads often come from channels that aren't the artist, with titles full of noise. ⟦D/main/lookup.js:lookupPlan⟧ (⟦A/lyrics/Lookup.kt:plan⟧, ⟦I/Core/Lookup.swift:plan⟧) turns a title and uploader into ordered searches:

1. clean the title: strip "(Official Video)", "[Lyrics]", "feat. …", "| promo", trailing "OST" and similar (⟦D/main/lookup.js:cleanTitle⟧);
2. if the title reads "Artist - Song" (dash outside brackets), try that artist first;
3. then the uploader, minus "VEVO", " - Topic", "Official";
4. finally the title alone, accepted only when the length matches within 5 s (or the title matches exactly when the length is unknown).

All three apps run the same cases from `desktop/test/fixtures/lookup-cases.json`. Covers use the same plan against Apple Music (iTunes Search) and Deezer (⟦D/main/lookup.js:findArtwork⟧): results are scored (exact title, right artist, closest length; remixes, live and instrumental versions last unless the song is one), and one tile is kept per album.

## Library & storage

**Desktop:** ⟦D/main/store.js:Store⟧ keeps tracks, playlists, playlist tombstones and settings in `library.json`. Writes are debounced (400 ms) and atomic: written to a temp file, then renamed. A corrupt file is kept aside rather than crashing. Tracks reference files by absolute path. The renderer receives everything **except lyrics text** (⟦D/main/store.js:publicState⟧), which it fetches per song.

**Android:** Room (⟦A/data/TrackDao.kt:AppDatabase⟧, schema v3). Files live in public `Music/Pulse` via **MediaStore** (⟦A/library/MusicStore.kt:publish⟧). Downloads go to private storage first, then are copied in with `IS_PENDING`. Imported files are **linked, not copied**. MediaStore URIs are preferred over per-file SAF grants (⟦A/library/Importer.kt:preferMediaUri⟧) because Android caps persisted grants per app. Migrations rebuild tables with Room's exact `CREATE` SQL so schema validation passes; they're verified against real SQLite (see [Testing](#testing--ci)).

**Origins:** `download` / `sync` files belong to Pulse, so deleting the song deletes the file. `import` / `folder` files belong to you, so deleting only unlinks them. On desktop the file goes to the OS trash.

**Folder watching (desktop):** `fs.watch` on the music folder, debounced 1.5 s, triggers a quiet rescan (⟦D/main/importer.js:watch⟧). Pulse registers its own downloads **before** moving them into the folder, so the watcher recognises them instead of importing duplicates.

## Playback

**Desktop audio graph** (⟦D/renderer/player.js:graph⟧):

```mermaid
flowchart LR
  A["&lt;audio crossOrigin&gt;<br/>pulse://media/id"] --> S[MediaElementSource] --> P[Preamp gain] --> E["10 biquads<br/>32 Hz lowshelf … 16 kHz highshelf"] --> AN[Analyser<br/>fft 2048] --> D[Speakers]
  AN -.-> V[Visualizer canvas]
```

The custom `pulse://` protocol (⟦D/main/main.js:serveFile⟧) is the subtle part:
- **Range requests** (206 Partial Content), or seeking breaks.
- **CORS headers** plus `crossOrigin="anonymous"`. Otherwise Chromium treats the audio as cross-origin and `MediaElementSource` outputs **pure silence**.
- It serves files **by track id only**, never by raw path, so a page can't read arbitrary files.

**OS integration:** the Media Session API gives media keys, the Windows media flyout, macOS Now Playing and Linux MPRIS for free. Artwork has to be a `blob:` URL there (⟦D/renderer/player.js:updateMetadata⟧). A play counts after 30 s or half the song. The sleep timer fades the preamp over about 4 s.

**Android:** ⟦A/playback/PlaybackService.kt:onCreate⟧ runs ExoPlayer with audio focus, pause-on-unplug and a wake lock inside a `MediaSessionService`, which provides lock-screen, notification and Bluetooth controls. The UI talks to it through ⟦A/playback/PlayerConnection.kt:PlayerConnection⟧, which queues commands until the controller connects.

## Desktop app

**Process model.** The main process owns all state and I/O. The renderer is a sandboxed page that talks to it only through a whitelisted bridge (⟦D/main/preload.js:invoke⟧, `contextIsolation`, `sandbox: true`).

```mermaid
flowchart TB
  subgraph Main["Main process (Node)"]
    direction LR
    Store --- Engine --- Downloader --- Lyrics --- Importer --- Sync["SyncServer"]
  end
  subgraph Windows
    MW["Main window<br/>(the player)"] 
    MP[Mini player]
    OV[Desktop lyrics]
    T[Tray]
  end
  MW <-->|"invoke: 40 channels"| Main
  Main -->|"state · downloads · status · toast"| MW & MP & OV
  MW -->|"player:state (100 ms)"| Main -->|relay| MP & OV & T
  MP & OV & T -->|"player:command"| Main -->|relay| MW
```

- **The main window is the player.** The mini player, desktop-lyrics overlay and tray are remote controls: they send `player:command`, and the main window broadcasts `player:state` (title, progress, current and next lyric line, line start and end for the karaoke fill) every 100 ms. See ⟦D/renderer/core.js:broadcast⟧.
- **UI state:** one mutable object `A` plus `bump()`, which coalesces re-renders to one per animation frame (⟦D/renderer/core.js:bump⟧). Playback position is separate (⟦D/renderer/core.js:usePosition⟧), so only progress bars and lyrics re-render at 60 fps.
- **Song table:** virtualised. Only the visible rows plus 8 above and below are rendered, at a fixed 54 px row height (⟦D/renderer/ui.js:TrackTable⟧), so it stays smooth with tens of thousands of songs. Selection works like a file explorer, and dragging sends `application/x-pulse-tracks`.
- **Windows:** frameless with custom controls, except macOS (traffic lights). The overlay is transparent and always on top at `screen-saver` level, visible on full-screen spaces. Locking it calls `setIgnoreMouseEvents(true, {forward: true})` (⟦D/main/main.js:applyOverlayLock⟧).
- **Accent colour:** the cover is drawn at 24×24 and pixels are bucketed into 18 hues. The bucket that's both popular and saturated wins, pinned to 72 % lightness (⟦D/renderer/core.js:applyAccent⟧).
- **Input:** global keys (⟦D/renderer/app.js:App⟧ and the listeners after it), Ctrl+V anywhere for links, drag and drop of files, folders or links, and a command palette (⟦D/renderer/ui.js:Palette⟧). Global hotkeys are registered in the main process.

**Packaging:** electron-builder. `scripts/fetch-ytdlp.js` drops each platform's yt-dlp into `vendor/<os>`, which ships as `resources/bin`. On first run it's copied to the app's data folder so it can self-update without admin rights (⟦D/main/engine.js:_install⟧).

## Android app

- **Startup** (⟦A/PulseApp.kt:onCreate⟧): migrate v1 downloads, run a quiet rescan, then initialise yt-dlp and ffmpeg off the main thread. The first launch updates yt-dlp before any download (90 s cap), because the bundled one is old enough that YouTube rejects it.
- **Background work:** downloads, lyrics batches and sync are WorkManager `CoroutineWorker`s running in the foreground with a `dataSync` notification. They keep going with the screen off and are retried or deduplicated by unique work names.
- **UI:** `MainActivity` hosts a single Compose tree. Screens are swapped with `AnimatedContent` (library, search, playlist, sync), with the full-screen player sliding over them. The player is wrapped in a `Surface`, which both sets white content colour and blocks taps from reaching the library behind it.
- **Shrinking:** release builds use R8. Workers and ViewModels are created by reflection; their library-provided keep rules preserve the constructors, and the yt-dlp wrapper's Jackson classes are kept explicitly (`proguard-rules.pro`).

## iPhone app

iOS doesn't allow an app to run yt-dlp (no Python, no JIT, no spawning processes), so the iPhone app is a full player whose **downloads run on your computer**. The hub gained three endpoints for this; the phone sends a link or a search, the computer's normal download queue runs it, and the finished songs arrive at the next sync.

```mermaid
sequenceDiagram
  participant I as iPhone (SyncManager)
  participant H as Desktop hub
  participant D as Desktop downloader (yt-dlp)
  I->>H: POST /api/search {q, source}
  H->>D: search(engine, q, source)
  H-->>I: results[title, artist, url, thumbnail]
  I->>H: POST /api/download {url, label}
  H->>D: add(url, {from: device name})
  loop every 2 s while jobs are active
    I->>H: GET /api/jobs
  end
  Note over I: a job finished with songs saved
  I->>H: normal sync (manifest → GET /api/file/:key …)
```

- **Hub side:** ⟦D/main/sync.js:remoteDownload⟧, ⟦D/main/sync.js:remoteJobs⟧ and ⟦D/main/sync.js:remoteSearch⟧ call a small `remote` interface that `main.js` wires to the real downloader. `GET /api/hello` advertises `features: ["download","search"]`, so older hubs are detected and the phone asks you to update Pulse on the computer. Jobs started from a phone show "from <device>" in the desktop's Downloads view.
- **State:** ⟦I/PulseApp.swift:AppModel⟧ owns everything; the classes are `@Observable` so SwiftUI redraws only what read a changed property. The playback position is a separate ⟦I/Core/Player.swift:PlaybackClock⟧, so the 10-per-second updates redraw just the progress bars and lyrics.
- **Library:** ⟦I/Core/Library.swift:Library⟧ keeps songs and playlists in one JSON file (debounced atomic writes), audio in `Documents/Pulse` (visible in the Files app thanks to `UIFileSharingEnabled`), and art in Application Support. Files you drop into that folder are picked up by ⟦I/Core/Importer.swift:scanFolder⟧ when the app comes to the foreground; tags and artwork come from AVFoundation (⟦I/Core/Importer.swift:add⟧), and a same-named `.lrc` becomes lyrics.
- **Playback:** ⟦I/Core/Player.swift:Player⟧ wraps `AVPlayer` with the background-audio mode, a queue with shuffle and repeat, headphone-unplug pause, interruption handling (calls, Siri), and lock-screen / Control Center controls via `MPRemoteCommandCenter` and ⟦I/Core/Player.swift:updateNowPlaying⟧.
- **Lyrics:** ⟦I/Core/Lyrics.swift:Lrc⟧ is the same parser as the other apps; ⟦I/Core/Lyrics.swift:LrcLib⟧ uses the shared lookup plan, and failures throw so a network blip never marks a song as having no lyrics. Batches run three at a time with a retry pass (⟦I/Core/Lyrics.swift:fetchMissing⟧).
- **Sync:** ⟦I/Sync/SyncEngine.swift:SyncEngine⟧ is a straight port of the Kotlin engine behind the same `SyncLocal` seam; ⟦I/Sync/SyncEngine.swift:IOSSyncLocal⟧ hashes files off the main thread once and caches the key. ⟦I/Sync/Discovery.swift:Discovery⟧ browses Bonjour with `NWBrowser` and resolves a service to IPv4 by opening a throwaway connection (⟦I/Sync/Discovery.swift:resolve⟧). The token lives in the Keychain (⟦I/Sync/Keychain.swift:Keychain⟧). ⟦I/Sync/SyncManager.swift:pollJobs⟧ watches the computer's downloads and starts a sync when one finishes.
- **Permissions:** `NSLocalNetworkUsageDescription` + `NSBonjourServices` for discovery, and ATS allows plain HTTP to local addresses for the hub.
- **Distribution:** CI builds an unsigned `Pulse-iOS.ipa` (`CODE_SIGNING_ALLOWED=NO`, `Payload/Pulse.app` zipped). [Sideloadly](https://sideloadly.io/index.html) signs it with your Apple ID when installing; free accounts need a re-sign every 7 days.

## Wi-Fi sync

```mermaid
sequenceDiagram
  participant P as Phone (SyncEngine)
  participant H as Desktop hub (SyncServer)
  Note over H: mDNS: "Pulse on hostname" · _pulse._tcp
  P->>H: GET /api/hello
  P->>H: POST /api/pair {code, device}
  H-->>P: {token}  (hub stores sha256(token))
  P->>H: GET /api/manifest   (Bearer token)
  H-->>P: tracks[key, meta, likes, lyrics, stamps] · playlists[keys, stamps, tombstones]
  loop songs the phone lacks
    P->>H: GET /api/file/:key  (+ /api/art/:key)
  end
  loop songs the computer lacks
    P->>H: PUT /api/file/:key  (X-Pulse-Meta header, streamed body)
  end
  P->>H: POST /api/merge {its tracks + playlists}
  H-->>P: merged result (newest edit wins per item)
  Note over P,H: both apply the same merged state
```

**Identity:** a downloaded song's key is its source id (`Youtube_abc`), the same on both devices. Anything else gets a **content key**: `C_` + the first 24 hex characters of `SHA-1(whole file if ≤ 512 KiB, else first 256 KiB + last 256 KiB, then the size as text)`. It's cheap, stable across renames, and cached per track. A received song's local id is ⟦D/main/syncCore.js:idForKey⟧.

**Merge rules** (⟦D/main/syncCore.js:mergeMeta⟧, ⟦D/main/syncCore.js:mergePlaylists⟧). The hub merges and both sides apply the result:

| Data | Rule |
|---|---|
| Liked | The newer `likedAt` wins |
| Lyrics + offset | The newer `lyricsAt` wins. An empty, unstamped side never beats real lyrics, and "not found online" doesn't stamp |
| Plays | max(both) |
| Playlists | The newer of `updatedAt` or `deletedAt` wins. Deletions are tombstones, so they travel; a later rename revives a deleted playlist |
| Songs | Union. **Deletions never sync** |

**Pairing and security:** a 6-digit code (`crypto.randomInt`), valid for 5 minutes with 8 attempts. Pairing returns a 256-bit token; the hub stores only its SHA-256 (⟦D/main/sync.js:pair⟧, ⟦D/main/sync.js:device⟧). Traffic is plain HTTP on the LAN; Android enables cleartext in `network_security_config.xml`. That's fine for a home network; TLS with a pinned self-signed certificate is the upgrade path.

**Discovery:** the desktop publishes with `bonjour-service`, and the phone browses with `NsdManager`, resolving one service at a time because older Android allows only one resolve in flight (⟦A/sync/Discovery.kt:next⟧). If a paired computer's IP changes, ⟦A/sync/Discovery.kt:findOnce⟧ finds it again by name before the sync starts.

**Engine** (⟦A/sync/SyncEngine.kt:run⟧) is plain Kotlin behind a `SyncLocal` interface. The Android implementation is ⟦A/sync/AndroidSyncLocal.kt:AndroidSyncLocal⟧, and tests use an in-memory fake, which is how it was tested against the real Node hub.

### Several computers per phone

A phone keeps a list of paired computers ("slots": ⟦A/sync/Computers.kt:PairedComputer⟧, ⟦I/Sync/SyncManager.swift:Computer⟧), each with its own token (on iPhone in the Keychain under `token.<slot id>`), addresses and last result. The slot id is `deviceId(token)`, so it's unique per pairing and reveals nothing. Pulse 1.1's single pairing is turned into the first slot on upgrade.

"Sync all" (⟦A/sync/SyncWorker.kt:doWork⟧, ⟦I/Sync/SyncManager.swift:runSync⟧) works in two rounds. Round 1 syncs each computer in turn, so the phone collects everything and gives each computer what the earlier ones had. Round 2 revisits the computers reached in round 1 (except the last), passing on what the later ones sent. Because every rule is "newest wins" or a union, the order doesn't change the outcome: all computers and the phone end up the same. The first computer in the list is the **main** one; downloads and searches from the iPhone go to it when it answers, otherwise to the next paired computer that can download.

### Phone to phone

There's no computer in the middle, so one phone runs the hub protocol itself for a single session: ⟦A/sync/PhoneHost.kt:PhoneHost⟧ (plain JVM sockets) and ⟦I/Sync/PhoneHost.swift:PhoneHost⟧ (`NWListener`). The other phone runs its normal SyncEngine against it, so iPhone ↔ Android works for free.

| | Merge everything | Send a selection |
|---|---|---|
| Guest gets | every song, like, lyric and playlist | only the chosen songs and playlists (a playlist brings its songs) |
| Host gets | the guest's songs, likes, lyrics and playlists | nothing |
| Likes and play counts | merged (newest wins, max plays) | not shared: the manifest sends them zeroed |
| How | normal `run()` | `run(receiveOnly: true)`; `PUT /file` and `PUT /art` refuse with 403, and only shared songs can be downloaded |

Sessions are deliberately short-lived: a fresh 6-digit code (8 tries), one guest (a second `pair` gets 409), a token that only lives in memory, and the guest's `POST /api/done` ends it (later requests get 410). The host announces itself as `_pulse-share._tcp` (Android NSD / `NWListener.service`) and also shows its address for typing in. On iPhone the host must stay open on screen, since iOS suspends background apps, so both apps keep the screen awake during a session.

### Reaching the computer from anywhere (alternative addresses)

A pairing is tied to the computer, not to one IP. Phones keep a list of addresses: the one they paired on, the ones the computer reports in each manifest (labelled `lan`, `tailscale` or `other` by ⟦D/main/sync.js:addressKind⟧), and any you type in. Before each sync they try them all at once (⟦I/Sync/SyncManager.swift:connect⟧, ⟦A/sync/SyncConnect.kt:find⟧) and use the first that answers.

The pairing code protected the first meeting; for new addresses the protection is a challenge–response, so typing an address needs no code. A phone must never send its bearer token to a machine that merely *says* it's your computer (same name, same port: easy to fake), so:

```mermaid
sequenceDiagram
  participant P as Phone
  participant X as Any address
  P->>X: POST /api/verify {id: sha256(sha256(token))[:32], nonce}
  Note over X: finds the device whose stored sha256(token) gives that id
  X-->>P: {name, proof: HMAC(sha256(token), "pulse-verify:"+nonce)}
  Note over P: recomputes the proof; only on a match is the token used here
  P->>X: GET /api/manifest (Authorization: Bearer token)
```

The id reveals nothing usable (it's a hash of a hash), the nonce is fresh each time so proofs can't be replayed, and only a hub that stored this phone's sha256(token) at pairing can compute the HMAC (⟦D/main/sync.js:verify⟧, ⟦D/main/sync.js:verifyProof⟧; phone side ⟦I/Sync/SyncRules.swift:verifyProof⟧, ⟦A/sync/SyncRules.kt:verifyProof⟧, all pinned to one test vector). A hub from Pulse 1.1.0 has no `/verify`; phones then fall back to the plain old check, but only for the exact address they paired on.

With Tailscale on both devices, the computer's `100.x` address is learned at the first sync at home, and later syncs, downloads and searches work on mobile data with nothing to set up.

## Testing & CI

| Test | What it proves |
|---|---|
| `desktop/test/*.test.js` (`npm test`) | Parsers, title cleanup, LRC, errors, sync keys and merge rules, using real captured yt-dlp and Spotify data |
| `android/app/src/test` (`./gradlew testDebugUnitTest`) | The same rules in Kotlin, with the **same fixtures and expected values** |
| `SyncIntegrationTest` (`PULSE_SYNC=port:code:dir`) | The Kotlin `SyncEngine` against the real Node hub (`node desktop/scripts/sync-test-server.js <audio dir>`): pairing, both-way transfer, likes, lyrics, playlists, deletions, 401s |
| `ios/PulseTests` (`ios/scripts/ci.sh test`) | Swift rules with the same fixtures; `LiveHubTests` runs the real iOS sync code against the real Node hub (pairing, both-way sync, deletions, remote download/jobs/search) and two more hubs at once (several computers end up the same); `PhoneHostTests` runs two phone libraries against each other over loopback in both session modes |
| `android/.../PhoneHostTest.kt` | A host phone and a guest phone over real sockets in both modes, the code lockout, and the multi-computer slot rules |
| `ios/PulseUITests` | Drives the app on a simulator with a generated demo library: play/pause, full player, synced lyrics, tabs, pairing screen, with screenshots |
| `desktop/scripts/e2e.mjs` | Playwright drives the real Electron app on Xvfb: playback, seeking, a non-silent analyser, import, playlists, search, a real download, mini player, overlay, no console errors |
| Room migrations | Migration SQL replayed in SQLite and compared with the `CREATE` statements Room generates |

**Workflows:**
- `ci.yml`: both test suites and Android lint on every push.
- `ios.yml`: iOS unit, live-hub and UI tests on a macOS runner, plus the unsigned IPA.
- `release.yml`: on a `v*` tag, builds Windows (NSIS + zip), macOS (universal dmg/zip), Linux (AppImage + deb), Android (split APKs) and iPhone (unsigned IPA), then publishes a GitHub Release.
- `pages.yml`: deploys `website/`.

## Known limits & ideas

- **Desktop store:** one JSON file. It's fine into the thousands; for tens of thousands, move tracks to SQLite (`better-sqlite3`). The store API is small, so this is a contained change.
- **Sync transport:** HTTP plus a token. Add TLS with a pinned certificate exchanged during pairing.
- **Sync scope:** title and artist edits don't sync yet. Add `metaAt` and merge it like `likedAt`.
- **Android signing:** CI signs with a throwaway key unless the `PULSE_KEYSTORE_*` secrets are set.
- **yt-dlp dependency:** everything download-related is only as robust as yt-dlp, which is why auto-updating plus the nightly fallback matter.
- **Ideas that fit the architecture:**
  - Smart playlists: a filter plus sort stored on the playlist.
  - Crossfade: two `<audio>` elements and two `MediaElementSource`s with gain ramps.
  - Last.fm scrobbling: the play-count hook is already there.
  - Desktop → phone "play here" handoff over the sync channel.

---

## Function index
