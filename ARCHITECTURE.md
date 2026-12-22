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

Every app can find a cover online or take your own image: [`Artwork`](desktop/src/main/artwork.js#L15) (desktop dialog with a grid of matches and "Choose an image file…"), [`Covers`](android/app/src/main/java/dev/pulse/player/library/Covers.kt#L24) + [`CoverDialog`](android/app/src/main/java/dev/pulse/player/ui/CoverDialog.kt#L30) (Android, system photo picker), [`CoverSheet`](ios/Pulse/Views/CoverSheet.swift#L5) (iPhone, PhotosPicker; also from a long-press on the playing cover). "Find missing artwork" fills every song without one.

A changed cover gets a new file name (so no view shows a stale image) and an `artAt` stamp. Sync carries it like likes and lyrics: the manifest lists `artAt`; after sending and receiving songs, the engine fetches covers that are newer on the other side and uploads its own newer ones with `X-Pulse-Art-At` ([`receiveArt`](desktop/src/main/sync.js#L310) ignores an older one). Hubs and phones from before 1.3 have no `artAt`, which reads as 0.

## Updates

Every release publishes `latest.json` at a fixed link, `https://github.com/Panos-Jr/Pulse/releases/latest/download/latest.json`, written by `scripts/make-latest.js`. It holds the version, the notes from `CHANGELOG.md`, and each file's URL, size and SHA-256. That gives one hard-coded link that always points at the newest release, with no API limits and no commits needed to publish.

| | How it updates |
|---|---|
| Desktop ([`Updater`](desktop/src/main/updater.js#L49)) | Checks at start and every 6 h. Windows installs run the new setup silently (`/S --force-run`, it relaunches Pulse); macOS swaps the app bundle after Pulse quits and reopens it; an AppImage replaces itself and restarts. Portable zips, `.deb` and read-only locations get the download page ([`installKind`](desktop/src/main/updater.js#L33)). Every download is checked against the release's size and SHA-256 first. |
| Android ([`Updater`](android/app/src/main/java/dev/pulse/player/update/Updater.kt#L27)) | Checks every 12 h, downloads the APK for the phone's CPU, verifies it ([`saveVerified`](android/app/src/main/java/dev/pulse/player/update/Updates.kt#L43)) and installs it through `PackageInstaller` (Android asks you to confirm). In-place updates keep the library, which needs every release signed with the same key (the `PULSE_KEYSTORE…` secrets). |
| iPhone ([`UpdateChecker`](ios/Pulse/Core/Updates.swift#L7)) | A sideloaded app can't replace itself, so it shows what's new with links to the new `.ipa` and Sideloadly. |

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
| Title cleanup ("Artist - Song (Official Video)") | [`cleanMeta`](desktop/src/main/parse.js#L20) | [`clean`](android/app/src/main/java/dev/pulse/player/download/MetaCleaner.kt#L11) | `test/parse.test.js`, `LogicTest.kt` |
| LRC parsing | [`parseLrc`](desktop/src/renderer/lrc.js#L3) | [`parse`](android/app/src/main/java/dev/pulse/player/lyrics/LrcParser.kt#L9) | same cases both sides |
| yt-dlp output lines | [`parseDownload`](desktop/src/main/parse.js#L40) | [`parseDownload`](android/app/src/main/java/dev/pulse/player/download/OutputParser.kt#L32) | real captured lines |
| Spotify page parsing | [`parseSpotify`](desktop/src/main/parse.js#L93) | [`parseSpotify`](android/app/src/main/java/dev/pulse/player/download/OutputParser.kt#L86) | same saved page `spotify_track.html` |
| Sync content key | [`contentKey`](desktop/src/main/syncCore.js#L9) | [`contentKey`](android/app/src/main/java/dev/pulse/player/sync/SyncRules.kt#L12) | `small.bin`/`large.bin` → `C_27814271…`, `C_9f2ea2f6…` (also [`contentKey`](ios/Pulse/Sync/SyncRules.swift#L9) on iPhone) |

**Title cleanup:** brackets containing *official, video, audio, lyrics, visualiser, hd, hq, 4k, mv* or *free download* (whole words only, so "Audiomachine" survives) are dropped. The string is then split on the **first dash outside brackets** ([`dashOutsideBrackets`](desktop/src/main/parse.js#L29)), so `Beat [Happy - Travel]` isn't misread as an artist. With no dash, the uploader becomes the artist, minus `- Topic` or `VEVO`.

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

Code: desktop [`run`](desktop/src/main/downloader.js#L71) / [`attempt`](desktop/src/main/downloader.js#L202) / [`save`](desktop/src/main/downloader.js#L231); Android [`doWork`](android/app/src/main/java/dev/pulse/player/download/DownloadWorker.kt#L70) / [`run`](android/app/src/main/java/dev/pulse/player/download/DownloadWorker.kt#L171) / [`save`](android/app/src/main/java/dev/pulse/player/download/DownloadWorker.kt#L220).

### Talking to yt-dlp

yt-dlp is a command-line program; Pulse runs it as a subprocess and **never scrapes its human-readable output**. Instead:

| Option | Why |
|---|---|
| `--print after_move:@@PULSE@@%(filepath)s@@\|@@%(id)s@@\|@@…` | One machine-readable line per finished file, with a marker that can't occur in titles. Fields: `DOWNLOAD_FIELDS` in [`template`](desktop/src/main/parse.js#L14). |
| `--print before_dl:@@NOW@@%(title)s` | The title of the song being downloaded, for "Song 3 of 25 · *title*". |
| `--no-quiet --newline` | `--print` implies quiet; this brings back `[download] 45.3%` and `Downloading item 3 of 25` lines ([`parseItem`](desktop/src/main/parse.js#L78), [`parsePercent`](desktop/src/main/parse.js#L79)). |
| `-f bestaudio[ext=m4a][protocol^=http]/bestaudio[protocol^=http]/bestaudio/best` (desktop) | Audio only, preferring plain HTTP streams so no ffmpeg is needed to stitch fragments. Android uses `bestaudio/best` + `-x` (ffmpeg is bundled there). |
| `--download-archive <job file>` | Per-job list of finished ids: a retry skips songs that already finished. |
| `--no-playlist` | `watch?v=…&list=…` downloads just that song; real playlist links still download every item. |
| `-i` | One unavailable item doesn't stop a playlist. |
| `--js-runtimes node:<electron> ` + `ELECTRON_RUN_AS_NODE=1` (desktop) | YouTube's signature/"n" challenge needs JavaScript. Electron *is* a Node 24 binary, so yt-dlp borrows it. Android: youtubedl-android passes its bundled QuickJS. See [`spawn`](desktop/src/main/engine.js#L72). |
| `-4 --rm-cache-dir` (retry only) | IPv6 ranges and stale player-JS caches are common causes of 403s. |

**Keeping it working:** YouTube changes its URL signing every few weeks, and an outdated yt-dlp gets `HTTP 403`. The engine updates on launch, at most every 12 h ([`update`](desktop/src/main/engine.js#L46), [`update`](android/app/src/main/java/dev/pulse/player/download/Engine.kt#L33)). If a download still fails in a way [`isYoutubeBlock`](desktop/src/main/parse.js#L126) recognises, it switches to the **nightly** build and retries once. Errors reach the user through [`friendlyError`](desktop/src/main/parse.js#L131).

**Playlists:** each result line is saved the moment it arrives. Android uses a coroutine `Channel` feeding a consumer while yt-dlp runs. A long playlist therefore fills the library live, and a killed job keeps what finished. The desktop turns `%(playlist_title)s` / `%(playlist_index)s` into a Pulse playlist in the original order ([`addToJobPlaylist`](desktop/src/main/downloader.js#L265)).

**Search:** `ytsearch25:` / `scsearch25:` with `--flat-playlist` (metadata only, no media requests) and `--match-filter "duration>?40 & duration<?1200"`, which drops 30-second SoundCloud previews and hour-long mixes. See [`search`](desktop/src/main/downloader.js#L293), [`search`](android/app/src/main/java/dev/pulse/player/download/OnlineSearch.kt#L12).

## Lyrics

- **Source:** [LRCLIB](https://lrclib.net), searched by the shared lookup plan (see "Finding the real song" below): [`findLyrics`](desktop/src/main/lookup.js#L84), [`findLyrics`](android/app/src/main/java/dev/pulse/player/lyrics/Lookup.kt#L79), [`findLyrics`](ios/Pulse/Core/Lookup.swift#L86).
- **Reliability:** HTTP calls retry network errors, 429 and 5xx with backoff ([`getJson`](desktop/src/main/lookup.js#L65), [`get`](android/app/src/main/java/dev/pulse/player/download/Http.kt#L17)). A network failure returns `failed` and **never** marks a song "no lyrics", so it's retried later.
- **Batches:** 3 requests in flight, then a slower second pass over failures ([`fetchMany`](desktop/src/main/lyrics.js#L42), [`fetchMissing`](android/app/src/main/java/dev/pulse/player/lyrics/LyricsRepository.kt#L41)). On Android the batch is a foreground WorkManager job ([`doWork`](android/app/src/main/java/dev/pulse/player/lyrics/LyricsWorker.kt#L51)) that waits for a connection and survives the screen turning off. Before that change, Android cut background network access and batches silently half-finished.
- **Display:** LRC is parsed to sorted `{t, text}` lines. The active line is a binary search ([`activeIndex`](desktop/src/renderer/lrc.js#L21)) at about 60 fps, with a 150–200 ms lead so the highlight lands as the word is sung, plus the per-song offset the user can nudge. Android auto-scroll pauses for 3 s after a manual scroll ([`SyncedLyrics`](android/app/src/main/java/dev/pulse/player/ui/NowPlaying.kt#L253)).
- **Offline files:** lyrics are stored in the library and, for songs in the Pulse folder, as a `.lrc` next to the audio ([`writeLrc`](desktop/src/main/lyrics.js#L30), [`writeLrc`](ios/Pulse/Core/Library.swift#L175), and on Android [`LrcFiles`](android/app/src/main/java/dev/pulse/player/library/LrcFiles.kt#L19) through a one-time folder grant, since MediaStore only takes audio in Music/). Importers read sidecar `.lrc` files too, so lyrics survive a reinstall.

### Finding the real song (lyrics and covers)

Downloads often come from channels that aren't the artist, with titles full of noise. [`lookupPlan`](desktop/src/main/lookup.js#L37) ([`plan`](android/app/src/main/java/dev/pulse/player/lyrics/Lookup.kt#L46), [`plan`](ios/Pulse/Core/Lookup.swift#L47)) turns a title and uploader into ordered searches:

1. clean the title: strip "(Official Video)", "[Lyrics]", "feat. …", "| promo", trailing "OST" and similar ([`cleanTitle`](desktop/src/main/lookup.js#L28));
2. if the title reads "Artist - Song" (dash outside brackets), try that artist first;
3. then the uploader, minus "VEVO", " - Topic", "Official";
4. finally the title alone, accepted only when the length matches within 5 s (or the title matches exactly when the length is unknown).

All three apps run the same cases from `desktop/test/fixtures/lookup-cases.json`. Covers use the same plan against Apple Music (iTunes Search) and Deezer ([`findArtwork`](desktop/src/main/lookup.js#L111)): results are scored (exact title, right artist, closest length; remixes, live and instrumental versions last unless the song is one), and one tile is kept per album.

## Library & storage

**Desktop:** [`Store`](desktop/src/main/store.js#L29) keeps tracks, playlists, playlist tombstones and settings in `library.json`. Writes are debounced (400 ms) and atomic: written to a temp file, then renamed. A corrupt file is kept aside rather than crashing. Tracks reference files by absolute path. The renderer receives everything **except lyrics text** ([`publicState`](desktop/src/main/store.js#L92)), which it fetches per song.

**Android:** Room ([`AppDatabase`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L110), schema v3). Files live in public `Music/Pulse` via **MediaStore** ([`publish`](android/app/src/main/java/dev/pulse/player/library/MusicStore.kt#L36)). Downloads go to private storage first, then are copied in with `IS_PENDING`. Imported files are **linked, not copied**. MediaStore URIs are preferred over per-file SAF grants ([`preferMediaUri`](android/app/src/main/java/dev/pulse/player/library/Importer.kt#L172)) because Android caps persisted grants per app. Migrations rebuild tables with Room's exact `CREATE` SQL so schema validation passes; they're verified against real SQLite (see [Testing](#testing--ci)).

**Origins:** `download` / `sync` files belong to Pulse, so deleting the song deletes the file. `import` / `folder` files belong to you, so deleting only unlinks them. On desktop the file goes to the OS trash.

**Folder watching (desktop):** `fs.watch` on the music folder, debounced 1.5 s, triggers a quiet rescan ([`watch`](desktop/src/main/importer.js#L117)). Pulse registers its own downloads **before** moving them into the folder, so the watcher recognises them instead of importing duplicates.

## Playback

**Desktop audio graph** ([`graph`](desktop/src/renderer/player.js#L40)):

```mermaid
flowchart LR
  A["&lt;audio crossOrigin&gt;<br/>pulse://media/id"] --> S[MediaElementSource] --> P[Preamp gain] --> E["10 biquads<br/>32 Hz lowshelf … 16 kHz highshelf"] --> AN[Analyser<br/>fft 2048] --> D[Speakers]
  AN -.-> V[Visualizer canvas]
```

The custom `pulse://` protocol ([`serveFile`](desktop/src/main/main.js#L44)) is the subtle part:
- **Range requests** (206 Partial Content), or seeking breaks.
- **CORS headers** plus `crossOrigin="anonymous"`. Otherwise Chromium treats the audio as cross-origin and `MediaElementSource` outputs **pure silence**.
- It serves files **by track id only**, never by raw path, so a page can't read arbitrary files.

**OS integration:** the Media Session API gives media keys, the Windows media flyout, macOS Now Playing and Linux MPRIS for free. Artwork has to be a `blob:` URL there ([`updateMetadata`](desktop/src/renderer/player.js#L195)). A play counts after 30 s or half the song. The sleep timer fades the preamp over about 4 s.

**Android:** [`onCreate`](android/app/src/main/java/dev/pulse/player/playback/PlaybackService.kt#L16) runs ExoPlayer with audio focus, pause-on-unplug and a wake lock inside a `MediaSessionService`, which provides lock-screen, notification and Bluetooth controls. The UI talks to it through [`PlayerConnection`](android/app/src/main/java/dev/pulse/player/playback/PlayerConnection.kt#L31), which queues commands until the controller connects.

## Desktop app

**Process model.** The main process owns all state and I/O. The renderer is a sandboxed page that talks to it only through a whitelisted bridge ([`invoke`](desktop/src/main/preload.js#L4), `contextIsolation`, `sandbox: true`).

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

- **The main window is the player.** The mini player, desktop-lyrics overlay and tray are remote controls: they send `player:command`, and the main window broadcasts `player:state` (title, progress, current and next lyric line, line start and end for the karaoke fill) every 100 ms. See [`broadcast`](desktop/src/renderer/core.js#L133).
- **UI state:** one mutable object `A` plus `bump()`, which coalesces re-renders to one per animation frame ([`bump`](desktop/src/renderer/core.js#L24)). Playback position is separate ([`usePosition`](desktop/src/renderer/core.js#L43)), so only progress bars and lyrics re-render at 60 fps.
- **Song table:** virtualised. Only the visible rows plus 8 above and below are rendered, at a fixed 54 px row height ([`TrackTable`](desktop/src/renderer/ui.js#L91)), so it stays smooth with tens of thousands of songs. Selection works like a file explorer, and dragging sends `application/x-pulse-tracks`.
- **Windows:** frameless with custom controls, except macOS (traffic lights). The overlay is transparent and always on top at `screen-saver` level, visible on full-screen spaces. Locking it calls `setIgnoreMouseEvents(true, {forward: true})` ([`applyOverlayLock`](desktop/src/main/main.js#L138)).
- **Accent colour:** the cover is drawn at 24×24 and pixels are bucketed into 18 hues. The bucket that's both popular and saturated wins, pinned to 72 % lightness ([`applyAccent`](desktop/src/renderer/core.js#L151)).
- **Input:** global keys ([`App`](desktop/src/renderer/app.js#L17) and the listeners after it), Ctrl+V anywhere for links, drag and drop of files, folders or links, and a command palette ([`Palette`](desktop/src/renderer/ui.js#L677)). Global hotkeys are registered in the main process.

**Packaging:** electron-builder. `scripts/fetch-ytdlp.js` drops each platform's yt-dlp into `vendor/<os>`, which ships as `resources/bin`. On first run it's copied to the app's data folder so it can self-update without admin rights ([`_install`](desktop/src/main/engine.js#L27)).

## Android app

- **Startup** ([`onCreate`](android/app/src/main/java/dev/pulse/player/PulseApp.kt#L31)): migrate v1 downloads, run a quiet rescan, then initialise yt-dlp and ffmpeg off the main thread. The first launch updates yt-dlp before any download (90 s cap), because the bundled one is old enough that YouTube rejects it.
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

- **Hub side:** [`remoteDownload`](desktop/src/main/sync.js#L357), [`remoteJobs`](desktop/src/main/sync.js#L363) and [`remoteSearch`](desktop/src/main/sync.js#L371) call a small `remote` interface that `main.js` wires to the real downloader. `GET /api/hello` advertises `features: ["download","search"]`, so older hubs are detected and the phone asks you to update Pulse on the computer. Jobs started from a phone show "from <device>" in the desktop's Downloads view.
- **State:** [`AppModel`](ios/Pulse/PulseApp.swift#L5) owns everything; the classes are `@Observable` so SwiftUI redraws only what read a changed property. The playback position is a separate [`PlaybackClock`](ios/Pulse/Core/Player.swift#L8), so the 10-per-second updates redraw just the progress bars and lyrics.
- **Library:** [`Library`](ios/Pulse/Core/Library.swift#L7) keeps songs and playlists in one JSON file (debounced atomic writes), audio in `Documents/Pulse` (visible in the Files app thanks to `UIFileSharingEnabled`), and art in Application Support. Files you drop into that folder are picked up by [`scanFolder`](ios/Pulse/Core/Importer.swift#L51) when the app comes to the foreground; tags and artwork come from AVFoundation ([`add`](ios/Pulse/Core/Importer.swift#L66)), and a same-named `.lrc` becomes lyrics.
- **Playback:** [`Player`](ios/Pulse/Core/Player.swift#L12) wraps `AVPlayer` with the background-audio mode, a queue with shuffle and repeat, headphone-unplug pause, interruption handling (calls, Siri), and lock-screen / Control Center controls via `MPRemoteCommandCenter` and [`updateNowPlaying`](ios/Pulse/Core/Player.swift#L148).
- **Lyrics:** [`Lrc`](ios/Pulse/Core/Lyrics.swift#L6) is the same parser as the other apps; [`LrcLib`](ios/Pulse/Core/Lyrics.swift#L44) uses the shared lookup plan, and failures throw so a network blip never marks a song as having no lyrics. Batches run three at a time with a retry pass ([`fetchMissing`](ios/Pulse/Core/Lyrics.swift#L73)).
- **Sync:** [`SyncEngine`](ios/Pulse/Sync/SyncEngine.swift#L43) is a straight port of the Kotlin engine behind the same `SyncLocal` seam; [`IOSSyncLocal`](ios/Pulse/Sync/SyncEngine.swift#L193) hashes files off the main thread once and caches the key. [`Discovery`](ios/Pulse/Sync/Discovery.swift#L7) browses Bonjour with `NWBrowser` and resolves a service to IPv4 by opening a throwaway connection ([`resolve`](ios/Pulse/Sync/Discovery.swift#L45)). The token lives in the Keychain ([`Keychain`](ios/Pulse/Sync/Keychain.swift#L5)). [`pollJobs`](ios/Pulse/Sync/SyncManager.swift#L354) watches the computer's downloads and starts a sync when one finishes.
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

**Identity:** a downloaded song's key is its source id (`Youtube_abc`), the same on both devices. Anything else gets a **content key**: `C_` + the first 24 hex characters of `SHA-1(whole file if ≤ 512 KiB, else first 256 KiB + last 256 KiB, then the size as text)`. It's cheap, stable across renames, and cached per track. A received song's local id is [`idForKey`](desktop/src/main/syncCore.js#L27).

**Merge rules** ([`mergeMeta`](desktop/src/main/syncCore.js#L30), [`mergePlaylists`](desktop/src/main/syncCore.js#L45)). The hub merges and both sides apply the result:

| Data | Rule |
|---|---|
| Liked | The newer `likedAt` wins |
| Lyrics + offset | The newer `lyricsAt` wins. An empty, unstamped side never beats real lyrics, and "not found online" doesn't stamp |
| Plays | max(both) |
| Playlists | The newer of `updatedAt` or `deletedAt` wins. Deletions are tombstones, so they travel; a later rename revives a deleted playlist |
| Songs | Union. **Deletions never sync** |

**Pairing and security:** a 6-digit code (`crypto.randomInt`), valid for 5 minutes with 8 attempts. Pairing returns a 256-bit token; the hub stores only its SHA-256 ([`pair`](desktop/src/main/sync.js#L171), [`device`](desktop/src/main/sync.js#L118)). Traffic is plain HTTP on the LAN; Android enables cleartext in `network_security_config.xml`. That's fine for a home network; TLS with a pinned self-signed certificate is the upgrade path.

**Discovery:** the desktop publishes with `bonjour-service`, and the phone browses with `NsdManager`, resolving one service at a time because older Android allows only one resolve in flight ([`next`](android/app/src/main/java/dev/pulse/player/sync/Discovery.kt#L45)). If a paired computer's IP changes, [`findOnce`](android/app/src/main/java/dev/pulse/player/sync/Discovery.kt#L67) finds it again by name before the sync starts.

**Engine** ([`run`](android/app/src/main/java/dev/pulse/player/sync/SyncEngine.kt#L71)) is plain Kotlin behind a `SyncLocal` interface. The Android implementation is [`AndroidSyncLocal`](android/app/src/main/java/dev/pulse/player/sync/AndroidSyncLocal.kt#L22), and tests use an in-memory fake, which is how it was tested against the real Node hub.

### Several computers per phone

A phone keeps a list of paired computers ("slots": [`PairedComputer`](android/app/src/main/java/dev/pulse/player/sync/Computers.kt#L10), [`Computer`](ios/Pulse/Sync/SyncManager.swift#L19)), each with its own token (on iPhone in the Keychain under `token.<slot id>`), addresses and last result. The slot id is `deviceId(token)`, so it's unique per pairing and reveals nothing. Pulse 1.1's single pairing is turned into the first slot on upgrade.

"Sync all" ([`doWork`](android/app/src/main/java/dev/pulse/player/sync/SyncWorker.kt#L40), [`runSync`](ios/Pulse/Sync/SyncManager.swift#L248)) works in two rounds. Round 1 syncs each computer in turn, so the phone collects everything and gives each computer what the earlier ones had. Round 2 revisits the computers reached in round 1 (except the last), passing on what the later ones sent. Because every rule is "newest wins" or a union, the order doesn't change the outcome: all computers and the phone end up the same. The first computer in the list is the **main** one; downloads and searches from the iPhone go to it when it answers, otherwise to the next paired computer that can download.

### Phone to phone

There's no computer in the middle, so one phone runs the hub protocol itself for a single session: [`PhoneHost`](android/app/src/main/java/dev/pulse/player/sync/PhoneHost.kt#L27) (plain JVM sockets) and [`PhoneHost`](ios/Pulse/Sync/PhoneHost.swift#L12) (`NWListener`). The other phone runs its normal SyncEngine against it, so iPhone ↔ Android works for free.

| | Merge everything | Send a selection |
|---|---|---|
| Guest gets | every song, like, lyric and playlist | only the chosen songs and playlists (a playlist brings its songs) |
| Host gets | the guest's songs, likes, lyrics and playlists | nothing |
| Likes and play counts | merged (newest wins, max plays) | not shared: the manifest sends them zeroed |
| How | normal `run()` | `run(receiveOnly: true)`; `PUT /file` and `PUT /art` refuse with 403, and only shared songs can be downloaded |

Sessions are deliberately short-lived: a fresh 6-digit code (8 tries), one guest (a second `pair` gets 409), a token that only lives in memory, and the guest's `POST /api/done` ends it (later requests get 410). The host announces itself as `_pulse-share._tcp` (Android NSD / `NWListener.service`) and also shows its address for typing in. On iPhone the host must stay open on screen, since iOS suspends background apps, so both apps keep the screen awake during a session.

### Reaching the computer from anywhere (alternative addresses)

A pairing is tied to the computer, not to one IP. Phones keep a list of addresses: the one they paired on, the ones the computer reports in each manifest (labelled `lan`, `tailscale` or `other` by [`addressKind`](desktop/src/main/sync.js#L24)), and any you type in. Before each sync they try them all at once ([`connect`](ios/Pulse/Sync/SyncManager.swift#L199), [`find`](android/app/src/main/java/dev/pulse/player/sync/SyncConnect.kt#L14)) and use the first that answers.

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

The id reveals nothing usable (it's a hash of a hash), the nonce is fresh each time so proofs can't be replayed, and only a hub that stored this phone's sha256(token) at pairing can compute the HMAC ([`verify`](desktop/src/main/sync.js#L163), [`verifyProof`](desktop/src/main/sync.js#L22); phone side [`verifyProof`](ios/Pulse/Sync/SyncRules.swift#L36), [`verifyProof`](android/app/src/main/java/dev/pulse/player/sync/SyncRules.kt#L28), all pinned to one test vector). A hub from Pulse 1.1.0 has no `/verify`; phones then fall back to the plain old check, but only for the exact address they paired on.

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

Every function and class, by file. Click a name to jump to its line.

### Desktop · main process

#### [`main/artwork.js`](desktop/src/main/artwork.js)

| Name | | What it does |
|---|---|---|
| [`sniff`](desktop/src/main/artwork.js#L12) |  | Image type from the first bytes (JPEG, PNG, WebP), or null. |
| [`safe`](desktop/src/main/artwork.js#L13) |  | A song id made safe for a file name. |
| [`Artwork`](desktop/src/main/artwork.js#L15) | class | Cover art for desktop songs: search online, apply a result, use an image file, or fill every missing cover in the background. |
| [`search`](desktop/src/main/artwork.js#L19) |  | Cover candidates for one song, best first. */ |
| [`apply`](desktop/src/main/artwork.js#L40) |  | Downloads a cover from a search result (https only, images only, ≤ 15 MB). */ |
| [`fromFile`](desktop/src/main/artwork.js#L51) |  | Uses an image file from disk. */ |
| [`findMissing`](desktop/src/main/artwork.js#L58) |  | Gives every song without a cover the best match found online. */ |

#### [`main/downloader.js`](desktop/src/main/downloader.js)

| Name | | What it does |
|---|---|---|
| [`Downloader`](desktop/src/main/downloader.js#L15) | class | The download queue (2 in parallel): Spotify matching, yt-dlp attempts with retries, live saving, playlist creation. |
| [`publicJobs`](desktop/src/main/downloader.js#L26) |  | Jobs without internal fields (child process, archive path), for the UI. |
| [`changed`](desktop/src/main/downloader.js#L29) |  | Emits the job list to the UI. |
| [`add`](desktop/src/main/downloader.js#L32) |  | text can be a pasted message; the first URL in it is used. Search hits pass {url, title}. */ |
| [`cancel`](desktop/src/main/downloader.js#L47) |  | Kills a running job's yt-dlp process or drops a queued one. |
| [`clearFinished`](desktop/src/main/downloader.js#L54) |  | Removes done/failed/cancelled jobs from the list. |
| [`retry`](desktop/src/main/downloader.js#L55) |  | Re-queues a failed or cancelled job. |
| [`pump`](desktop/src/main/downloader.js#L60) |  | Starts queued jobs while fewer than `maxParallel` are running. |
| [`fail`](desktop/src/main/downloader.js#L69) |  | Marks a job failed with a friendly message. |
| [`run`](desktop/src/main/downloader.js#L71) |  | Runs one job: resolve Spotify → attempt → (YouTube block? update to nightly, retry with -4) → (Spotify no match? top hit) → lyrics → summary. |
| [`enough`](desktop/src/main/downloader.js#L98) |  | Whether the job already has every song it expects (no retry needed). |
| [`runSpotifyList`](desktop/src/main/downloader.js#L128) |  | A Spotify playlist or album: read its songs from Spotify's embed page, match each one on YouTube like a single Spotify link, and collect them in a playlist with Spotify's name and order. Songs already downloaded from this (or any) Spotify link are skipped, so pasting the link again only fetches what's new. |
| [`addToList`](desktop/src/main/downloader.js#L171) |  | Puts a song in the job's playlist at its place in the original order. */ |
| [`args`](desktop/src/main/downloader.js#L182) |  | Builds the yt-dlp argument list for a job (format, print templates, archive, match filter, retry flags). |
| [`attempt`](desktop/src/main/downloader.js#L202) |  | Spawns yt-dlp and parses its stdout live: result lines → save, item/percent lines → progress. |
| [`throttledChange`](desktop/src/main/downloader.js#L225) |  | Progress updates to the UI at most every 250 ms. |
| [`save`](desktop/src/main/downloader.js#L231) |  | Moves one finished song into the music folder and adds it to the library (and its playlist). */ |
| [`addToJobPlaylist`](desktop/src/main/downloader.js#L265) |  | For playlist downloads: creates (or reuses) the Pulse playlist and inserts the song at its original index. |
| [`unique`](desktop/src/main/downloader.js#L283) |  | Appends " (2)", " (3)"… to avoid overwriting a file. |
| [`move`](desktop/src/main/downloader.js#L288) |  | Rename, falling back to copy+delete across drives. |
| [`search`](desktop/src/main/downloader.js#L293) |  | Online search through yt-dlp (metadata only, fast). */ |

#### [`main/engine.js`](desktop/src/main/engine.js)

| Name | | What it does |
|---|---|---|
| [`Engine`](desktop/src/main/engine.js#L12) | class | Manages the yt-dlp binary: install, updates (serialized), version, spawning with Electron as the JS runtime. |
| [`setStatus`](desktop/src/main/engine.js#L23) |  | Publishes "Updating download engine…" style status to the UI. |
| [`ready`](desktop/src/main/engine.js#L25) |  | Promise that resolves once yt-dlp is installed and (if due) updated; shared by all callers. |
| [`_install`](desktop/src/main/engine.js#L27) |  | Copies the bundled yt-dlp to the data folder (so it can self-update) or downloads it from GitHub in dev. |
| [`update`](desktop/src/main/engine.js#L46) |  | Updates at most every 12h unless forced. channel: 'stable' \| 'nightly'. */ |
| [`run`](desktop/src/main/engine.js#L47) |  | The update body (runs under the lock). |
| [`getVersion`](desktop/src/main/engine.js#L65) |  | Cached `yt-dlp --version`. |
| [`spawn`](desktop/src/main/engine.js#L72) |  | Spawns yt-dlp. onLine gets every stdout line as it arrives. Returns {code,out,err,child}. */ |
| [`exec`](desktop/src/main/engine.js#L97) |  | `spawn()` and wait for completion. |

#### [`main/importer.js`](desktop/src/main/importer.js)

| Name | | What it does |
|---|---|---|
| [`meta`](desktop/src/main/importer.js#L11) |  | Lazy dynamic import of music-metadata (it's ESM-only). |
| [`Importer`](desktop/src/main/importer.js#L15) | class | Imports files/folders in place, rescans, prunes missing files and watches the music folder. |
| [`setStatus`](desktop/src/main/importer.js#L21) |  | Publishes import progress to the UI. |
| [`serial`](desktop/src/main/importer.js#L22) |  | Runs import jobs one at a time. |
| [`walk`](desktop/src/main/importer.js#L24) |  | Recursive folder walk (depth ≤12, skips hidden/partial files) collecting audio files. |
| [`readTrack`](desktop/src/main/importer.js#L36) |  | Reads tags, duration and embedded cover art; falls back to guessing from the file name; picks up a sidecar .lrc. |
| [`addFiles`](desktop/src/main/importer.js#L61) |  | Adds files not already in the library and reports progress. |
| [`importPaths`](desktop/src/main/importer.js#L76) |  | Files and/or folders from a picker or drag-and-drop. Folders are remembered for rescans. */ |
| [`rescan`](desktop/src/main/importer.js#L97) |  | Adds anything new in the Pulse folder + remembered folders; drops songs whose file is gone. */ |
| [`watch`](desktop/src/main/importer.js#L117) |  | Live: drop files into the Pulse folder and they appear. */ |

#### [`main/lookup.js`](desktop/src/main/lookup.js)

| Name | | What it does |
|---|---|---|
| [`dashIndex`](desktop/src/main/lookup.js#L15) |  | Index of the first " - " (or en/em dash) outside (…)/[…], or -1. */ |
| [`cleanTitle`](desktop/src/main/lookup.js#L28) |  | Title without video noise, features or promo tails. */ |
| [`cleanArtist`](desktop/src/main/lookup.js#L30) |  | Artist without channel suffixes; '' when it's unknown. */ |
| [`lookupPlan`](desktop/src/main/lookup.js#L37) |  | Ordered searches for a song: withArtist: [title, artist] pairs, most likely first ("Artist - Title" in the title beats the uploader) titleOnly:  titles to search on their own; only trusted when the duration matches |
| [`add`](desktop/src/main/lookup.js#L40) |  | Adds a (title, artist) search to the plan unless it's already there. |
| [`norm`](desktop/src/main/lookup.js#L52) |  | Lower-case, accent-free, punctuation-free text for comparing titles. |
| [`sameTitle`](desktop/src/main/lookup.js#L54) |  | Loose title match: same words, or one contains the other (for "Song" vs "Song (Remastered 2011)"). */ |
| [`closeDuration`](desktop/src/main/lookup.js#L58) |  | True when two lengths are within a tolerance (or one is unknown). |
| [`getJson`](desktop/src/main/lookup.js#L65) |  | GET JSON with 3 tries and backoff; 404 → null; other client errors throw. |
| [`pickLyrics`](desktop/src/main/lookup.js#L80) |  | An LRCLIB record → { synced, plain } (instrumentals get a ♪ line). |
| [`hasLyrics`](desktop/src/main/lookup.js#L81) |  | Whether an LRCLIB record has any lyrics (or is marked instrumental). |
| [`findLyrics`](desktop/src/main/lookup.js#L84) |  | Lyrics for a song, following lookupPlan. Throws on network failure (so nothing is marked "not found" by mistake). */ |
| [`big`](desktop/src/main/lookup.js#L108) |  | ── artwork (iTunes Search, then Deezer) ───────────────────── |
| [`findArtwork`](desktop/src/main/lookup.js#L111) |  | Up to `limit` cover candidates [{ url, thumb, title, artist, album, source }], best first. */ |
| [`fromItunes`](desktop/src/main/lookup.js#L122) |  | An iTunes Search result → cover candidate (1200 px image, 300 px thumbnail). |
| [`fromDeezer`](desktop/src/main/lookup.js#L123) |  | A Deezer search result → cover candidate. |

#### [`main/lyrics.js`](desktop/src/main/lyrics.js)

| Name | | What it does |
|---|---|---|
| [`find`](desktop/src/main/lyrics.js#L11) |  | Lyrics lookup (see lookup.js): exact match, then "Artist - Title" from the title, then title only with a matching length. */ |
| [`Lyrics`](desktop/src/main/lyrics.js#L13) | class | Lyrics service: single fetch, .lrc writing, batch job with progress. |
| [`fetch`](desktop/src/main/lyrics.js#L17) |  | 'found' \| 'notfound' \| 'failed' */ |
| [`writeLrc`](desktop/src/main/lyrics.js#L30) |  | Keeps a .lrc next to songs in the Pulse folder, so other players (and the phone app) see them too. */ |
| [`tell`](desktop/src/main/lyrics.js#L39) |  | Progress for the window; a listener that fails never stops the job. */ |
| [`fetchMany`](desktop/src/main/lyrics.js#L42) |  | Batch with 3 in flight, then a slower second pass for anything that hit a network error. */ |
| [`run`](desktop/src/main/lyrics.js#L49) |  | Batch body: 3 workers, then a slower second pass over network failures. |

#### [`main/main.js`](desktop/src/main/main.js)

| Name | | What it does |
|---|---|---|
| [`R`](desktop/src/main/main.js#L30) |  | Path inside src/. |
| [`windows`](desktop/src/main/main.js#L38) |  | ── Broadcast to every window ───────────────────────────────── |
| [`send`](desktop/src/main/main.js#L39) |  | Broadcasts an IPC message to every open window. |
| [`pushState`](desktop/src/main/main.js#L41) |  | Debounced (120 ms) push of the library to the windows. |
| [`serveFile`](desktop/src/main/main.js#L44) |  | ── Media + art over pulse:// (range requests so seeking works, CORS so the visualizer can read audio) |
| [`handleProtocol`](desktop/src/main/main.js#L59) |  | `pulse://media/<id>` and `pulse://art/<id>` → the file of a known track (ids only, never raw paths). |
| [`webPrefs`](desktop/src/main/main.js#L69) |  | ── Windows ────────────────────────────────────────────────── |
| [`createMain`](desktop/src/main/main.js#L72) |  | Creates the main window (frameless except macOS), restores its bounds, implements close-to-tray. |
| [`saveBounds`](desktop/src/main/main.js#L83) |  | Saves the window position and size. |
| [`toggleMini`](desktop/src/main/main.js#L94) |  | Shows the always-on-top mini player and hides the main window, or the reverse. |
| [`toggleOverlay`](desktop/src/main/main.js#L118) |  | Creates/closes the transparent always-on-top desktop-lyrics window. |
| [`save`](desktop/src/main/main.js#L131) |  | Saves the overlay bounds. |
| [`applyOverlayLock`](desktop/src/main/main.js#L138) |  | Locked overlay ignores the mouse (clicks pass through to the window behind). |
| [`createTray`](desktop/src/main/main.js#L146) |  | ── Tray ───────────────────────────────────────────────────── |
| [`updateTray`](desktop/src/main/main.js#L155) |  | Rebuilds the tray menu (now playing, controls, window toggles). |
| [`cmd`](desktop/src/main/main.js#L157) |  | Tray menu item that sends a player command to the main window. |
| [`removeTracks`](desktop/src/main/main.js#L184) |  | Removes songs. Files in the Pulse folder go to the trash; imported files stay where they are but are remembered so a rescan doesn't bring them back. record: also remember the removal so other devices remove the song too and don't send it back (off when the removal itself came from another device). |
| [`findDuplicates`](desktop/src/main/main.js#L207) |  | Groups of songs that are the same: identical files, or same title + artist + length (within 2 s). Best copy first. */ |
| [`clean`](desktop/src/main/main.js#L212) |  | "Faint (1)", "Higher 2": copy suffixes. Only grouped when the artist and length match too, and you confirm. |
| [`inMusicDir`](desktop/src/main/main.js#L235) |  | Is a path inside the Pulse music folder (i.e. a file Pulse may delete)? |
| [`ipc`](desktop/src/main/main.js#L237) |  | Registers every IPC handler (library, playlists, downloads, lyrics, import, settings, sync, windows, player relay). |
| [`h`](desktop/src/main/main.js#L238) |  | Shorthand for `ipcMain.handle` that drops the event argument. |
| [`canCrypt`](desktop/src/main/main.js#L393) |  | Whether Electron can encrypt with the OS keychain here. |
| [`reg`](desktop/src/main/main.js#L423) |  | Registers a global hotkey, ignoring conflicts. |

#### [`main/parse.js`](desktop/src/main/parse.js)

| Name | | What it does |
|---|---|---|
| [`template`](desktop/src/main/parse.js#L14) |  | Builds a yt-dlp `--print` template: marker + fields joined by the separator. |
| [`na`](desktop/src/main/parse.js#L15) |  | yt-dlp prints "NA" for missing fields; normalizes to null. |
| [`cleanMeta`](desktop/src/main/parse.js#L20) |  | "Artist - Title (Official Video)" → {title, artist}: strips noise in brackets, splits on the first dash outside brackets, else uses the uploader. |
| [`dashOutsideBrackets`](desktop/src/main/parse.js#L29) |  | ── yt-dlp output ─────────────────────────────────────────── Index of the first " - " that isn't inside (…) or […], or -1. */ |
| [`parseDownload`](desktop/src/main/parse.js#L40) |  | One `after_move` result line → {path, id, key, title, artist, duration, page, playlist, index, album}. |
| [`parseSearch`](desktop/src/main/parse.js#L60) |  | One search result line → a hit with a thumbnail URL (YouTube mqdefault / SoundCloud t300x300). |
| [`parseItem`](desktop/src/main/parse.js#L78) |  | "[download] Downloading item 3 of 25" → [3, 25]. |
| [`parsePercent`](desktop/src/main/parse.js#L79) |  | "[download]  45.3% …" → 45.3. |
| [`decodeEntities`](desktop/src/main/parse.js#L82) |  | ── Spotify ───────────────────────────────────────────────── |
| [`meta`](desktop/src/main/parse.js#L88) |  | Reads one `<meta property\|name=…>` tag from HTML. |
| [`parseSpotify`](desktop/src/main/parse.js#L93) |  | Spotify track page → {title, artist, durationSec} from og/music meta tags. |
| [`parseSpotifyList`](desktop/src/main/parse.js#L105) |  | A Spotify playlist or album from its embed page (open.spotify.com/embed/playlist/<id>): name and songs. The page carries the whole album, or the first 100 songs of a playlist. Null if the page changed. |
| [`spotifyList`](desktop/src/main/parse.js#L120) |  | {type, id} of a Spotify playlist or album link, or null. */ |
| [`isYoutubeBlock`](desktop/src/main/parse.js#L126) |  | ── Errors ────────────────────────────────────────────────── |
| [`friendlyError`](desktop/src/main/parse.js#L131) |  | Maps yt-dlp errors to plain messages (DRM, bot check, 429, 403, unavailable, unsupported, network). |
| [`parseLrc`](desktop/src/main/parse.js#L148) |  | Main-process copy of the LRC parser. |
| [`ext`](desktop/src/main/parse.js#L169) |  | Lower-case file extension. |
| [`isAudio`](desktop/src/main/parse.js#L170) |  | Supported audio extension? |
| [`mime`](desktop/src/main/parse.js#L174) |  | Content type for audio and image extensions. |
| [`fileName`](desktop/src/main/parse.js#L176) |  | "Artist - Title.ext" made safe for every filesystem (≤120 chars). |
| [`guessFromFileName`](desktop/src/main/parse.js#L181) |  | Title/artist from a file name, dropping leading track numbers. |
| [`hash`](desktop/src/main/parse.js#L185) |  | Java-style 32-bit string hash. |
| [`localId`](desktop/src/main/parse.js#L186) |  | Stable id for an imported file path (case-insensitive on Windows/macOS). |

#### [`main/peers.js`](desktop/src/main/peers.js)

| Name | | What it does |
|---|---|---|
| [`Peers`](desktop/src/main/peers.js#L8) | class | The other computers this one syncs with: pairing, finding, syncing, and the remove-or-keep question. |
| [`peers`](desktop/src/main/peers.js#L17) |  | The paired computers (with their encrypted tokens). |
| [`save`](desktop/src/main/peers.js#L18) |  | Stores the list of computers and tells the window. |
| [`update`](desktop/src/main/peers.js#L19) |  | Changes one computer's record. |
| [`status`](desktop/src/main/peers.js#L21) |  | For the window: no tokens. */ |
| [`changed`](desktop/src/main/peers.js#L27) |  | Sends the status to the window. |
| [`discover`](desktop/src/main/peers.js#L30) |  | Pulse computers on this network (not this one), for the "Connect to a computer" list. */ |
| [`pair`](desktop/src/main/peers.js#L48) |  | Pairs with the computer at host:port using the code it shows, then syncs. */ |
| [`forget`](desktop/src/main/peers.js#L59) |  | Stops syncing with a computer (nothing is deleted). |
| [`reach`](desktop/src/main/peers.js#L62) |  | Finds the computer at one of its addresses (the last that worked first), checking it's really the one we paired with. */ |
| [`sync`](desktop/src/main/peers.js#L72) |  | Finds a computer, checks it's the right one, and syncs (removals from it are held for a choice). |
| [`syncAll`](desktop/src/main/peers.js#L103) |  | Syncs with every paired computer in turn. |
| [`removeHeld`](desktop/src/main/peers.js#L106) |  | Songs removed on the other computer: remove them here too. */ |
| [`keepHeld`](desktop/src/main/peers.js#L113) |  | Keep them: they count as added again, and they go back to the other computer now. */ |
| [`setAuto`](desktop/src/main/peers.js#L121) |  | Turns the start-up and every-30-minutes sync on or off. |
| [`schedule`](desktop/src/main/peers.js#L123) |  | At start (after a moment) and every 30 minutes, while automatic sync is on and there are computers to sync with. */ |

#### [`main/preload.js`](desktop/src/main/preload.js)

| Name | | What it does |
|---|---|---|
| [`invoke`](desktop/src/main/preload.js#L4) |  | Creates an IPC invoker for a whitelisted channel. |
| [`fn`](desktop/src/main/preload.js#L24) |  | IPC listener wrapper that drops the event object. |

#### [`main/store.js`](desktop/src/main/store.js)

| Name | | What it does |
|---|---|---|
| [`DEFAULT_SETTINGS`](desktop/src/main/store.js#L8) |  | Every setting and its default (music folder, EQ, queue, sync, window bounds…). |
| [`Store`](desktop/src/main/store.js#L29) | class | Library + settings in one JSON file with debounced atomic writes and change events. |
| [`save`](desktop/src/main/store.js#L46) |  | ── persistence ── |
| [`flush`](desktop/src/main/store.js#L51) |  | Writes to a temp file then renames over the real one (never leaves a half-written library). |
| [`tracks`](desktop/src/main/store.js#L60) |  | ── tracks ── |
| [`track`](desktop/src/main/store.js#L61) |  | Track by id. |
| [`upsert`](desktop/src/main/store.js#L64) |  | Inserts or merges a track, with defaults for counters and flags. |
| [`patch`](desktop/src/main/store.js#L71) |  | Updates fields of an existing track. |
| [`remove`](desktop/src/main/store.js#L78) |  | Deletes tracks and drops them from playlists (stamping those playlists as changed). |
| [`knownPaths`](desktop/src/main/store.js#L85) |  | Set of normalized paths already in the library (import dedupe). |
| [`publicState`](desktop/src/main/store.js#L92) |  | Library as sent to the UI: lyrics text stays here (fetched per song), only a flag goes over. */ |
| [`createPlaylist`](desktop/src/main/store.js#L100) |  | ── playlists ── |
| [`playlist`](desktop/src/main/store.js#L106) |  | Playlist by id. |
| [`updatePlaylist`](desktop/src/main/store.js#L107) |  | Renames/reorders a playlist and stamps `updatedAt` for sync. |
| [`deletePlaylist`](desktop/src/main/store.js#L108) |  | Deletes a playlist and leaves a dated tombstone so the deletion syncs. |
| [`addToPlaylist`](desktop/src/main/store.js#L113) |  | Adds songs not already present (optionally at an index). |
| [`settings`](desktop/src/main/store.js#L123) |  | ── settings ── |
| [`setSettings`](desktop/src/main/store.js#L124) |  | Merges a settings patch and saves. |
| [`norm`](desktop/src/main/store.js#L127) |  | Path normalization for comparisons (lower-case on Windows). |

#### [`main/sync.js`](desktop/src/main/sync.js)

| Name | | What it does |
|---|---|---|
| [`sniffImage`](desktop/src/main/sync.js#L18) |  | Image type from the first bytes (JPEG, PNG, WebP), or null. |
| [`sha256`](desktop/src/main/sync.js#L19) |  | Hex SHA-256 (device tokens are stored hashed). |
| [`deviceIdFor`](desktop/src/main/sync.js#L21) |  | Non-secret id a phone derives from its token: first 32 hex of sha256(sha256(token)). */ |
| [`verifyProof`](desktop/src/main/sync.js#L22) |  | HMAC-SHA256 of `pulse-verify:<nonce>` keyed by the stored sha256(token): the answer only the real hub can give. |
| [`addressKind`](desktop/src/main/sync.js#L24) |  | 'tailscale' for 100.64.0.0/10 (Tailscale's CGNAT range), 'lan' for private ranges, else 'other'. */ |
| [`SyncServer`](desktop/src/main/sync.js#L32) | class | The Wi-Fi sync hub: HTTP server, mDNS advertisement, pairing, file transfer and metadata merge. |
| [`name`](desktop/src/main/sync.js#L43) |  | "Pulse on <hostname>" — the name phones see. |
| [`addresses`](desktop/src/main/sync.js#L44) |  | This computer's LAN IPv4 addresses (shown in Settings). |
| [`reachable`](desktop/src/main/sync.js#L48) |  | Every address a phone could reach this computer on, labelled (Tailscale/VPN addresses work away from home). */ |
| [`status`](desktop/src/main/sync.js#L51) |  | Running state, port, addresses, active pairing code, paired devices, devices syncing right now. |
| [`changed`](desktop/src/main/sync.js#L59) |  | Emits status to the UI. |
| [`start`](desktop/src/main/sync.js#L61) |  | Listens on the first free port from 47800 and publishes `_pulse._tcp` over mDNS. |
| [`_listen`](desktop/src/main/sync.js#L76) |  | Binds the HTTP server on 0.0.0.0. |
| [`stop`](desktop/src/main/sync.js#L83) |  | Unpublishes mDNS and closes the server. |
| [`startPairing`](desktop/src/main/sync.js#L90) |  | New random 6-digit code, valid 5 minutes, 8 attempts. |
| [`forget`](desktop/src/main/sync.js#L95) |  | Removes a paired device (its token stops working). |
| [`send`](desktop/src/main/sync.js#L101) |  | ── HTTP ───────────────────────────────────────────────── |
| [`fail`](desktop/src/main/sync.js#L110) |  | JSON error response (or drops the socket mid-stream). |
| [`json`](desktop/src/main/sync.js#L111) |  | Reads a JSON request body with a size limit. |
| [`device`](desktop/src/main/sync.js#L118) |  | Authenticates `Authorization: Bearer <token>` against stored token hashes. |
| [`handle`](desktop/src/main/sync.js#L125) |  | Router: hello and pair are public; manifest, file, art and merge need a paired device. |
| [`verify`](desktop/src/main/sync.js#L163) |  | Proves this is the computer a phone paired with, without the phone revealing its token first. The phone sends a non-secret device id (derived from its token) and a random nonce; only the real hub, which stores sha256(token), can answer with HMAC(sha256(token), nonce). Lets a phone try any address (Tailscale, a new IP) safely, with no new pairing code. |
| [`pair`](desktop/src/main/sync.js#L171) |  | Checks the code and issues a 256-bit token (only its hash is kept). |
| [`keyOf`](desktop/src/main/sync.js#L189) |  | ── Library as seen by the other device ───────────────── |
| [`hashOf`](desktop/src/main/sync.js#L198) |  | Content fingerprint of the file itself, so the same file matches on every device whatever its key. Cached until the file changes. */ |
| [`byKey`](desktop/src/main/sync.js#L211) |  | key → track (first copy wins); this.hashes: content hash → track. Cached until the library changes (or 30 s pass, for files deleted behind Pulse's back): a sync asks for it on every song, and rebuilding it checks every file. |
| [`indexAdd`](desktop/src/main/sync.js#L228) |  | A song just added by sync (its upsert was the one change after `before`): into the cached index, instead of rebuilding it (which checks every file) per song. If anything else changed meanwhile (songs arriving in parallel), the index is dropped and rebuilt next time; marking it current would hide those songs. |
| [`find`](desktop/src/main/sync.js#L236) |  | The song a key (or, failing that, a content hash) refers to. */ |
| [`wireTrack`](desktop/src/main/sync.js#L237) |  | A track in the shared wire format (meta + likes + lyrics + stamps). |
| [`removedList`](desktop/src/main/sync.js#L248) |  | Songs removed on any device; a removal stops counting once this computer has a copy added after it. */ |
| [`wirePlaylists`](desktop/src/main/sync.js#L252) |  | Playlists (track ids → sync keys) plus tombstones. |
| [`manifest`](desktop/src/main/sync.js#L259) |  | lite: lyrics text left out (lyricsAt tells the phone whether it needs them; the merge answer carries the ones it lacks). */ |
| [`sendFile`](desktop/src/main/sync.js#L265) |  | Streams a song or its art to the phone. |
| [`receiveFile`](desktop/src/main/sync.js#L274) |  | Streams an upload to a temp file, registers the track, then moves it into the music folder. |
| [`saveFile`](desktop/src/main/sync.js#L283) |  | Writes an uploaded song into the Pulse folder and registers it (after receiveFile's checks). |
| [`forgetRemoval`](desktop/src/main/sync.js#L305) |  | A phone sends cover art: for a song it just uploaded, or a cover it changed (X-Pulse-Art-At = when). */ |
| [`receiveArt`](desktop/src/main/sync.js#L310) |  | Saves uploaded cover art for a known song. |
| [`merge`](desktop/src/main/sync.js#L329) |  | The phone sends its likes/lyrics/playlists; both sides end up with the newest of each. */ |
| [`remoteDownload`](desktop/src/main/sync.js#L357) |  | ── Remote downloads: the iPhone can't run yt-dlp, so it asks this computer to ── |
| [`remoteJobs`](desktop/src/main/sync.js#L363) |  | GET /api/jobs: the computer's download queue (newest 50) in a compact form for phones. |
| [`remoteSearch`](desktop/src/main/sync.js#L371) |  | POST /api/search: runs a YouTube/SoundCloud search with this computer's yt-dlp and returns the hits. |
| [`applyRemoved`](desktop/src/main/sync.js#L382) |  | Merges another device's removals into ours and removes the songs they name (unless ours was added after). Returns removed ids. */ |
| [`applyPlaylists`](desktop/src/main/sync.js#L397) |  | Writes merged playlists back (creates, renames, reorders, deletes). |
| [`unique`](desktop/src/main/sync.js#L416) |  | Non-clobbering file name. |

#### [`main/syncClient.js`](desktop/src/main/syncClient.js)

| Name | | What it does |
|---|---|---|
| [`sha256`](desktop/src/main/syncClient.js#L14) |  | Hex SHA-256 of a string. |
| [`SyncError`](desktop/src/main/syncClient.js#L20) | class | A sync failure, with the HTTP status when there is one. |
| [`SyncApi`](desktop/src/main/syncClient.js#L23) | class | HTTP client for a Pulse hub (another computer, or a phone hosting a session). */ |
| [`request`](desktop/src/main/syncClient.js#L26) |  | One HTTP request on the kept-open connections: JSON (unzipped) or a file written to disk. |
| [`json`](desktop/src/main/syncClient.js#L49) |  | Sends a JSON body (gzip'd when the other side understands it). |
| [`hello`](desktop/src/main/syncClient.js#L57) |  | Asks who is there (must be Pulse). |
| [`verify`](desktop/src/main/syncClient.js#L63) |  | Asks the other computer to prove it holds our pairing, without sending the token. Returns its name. */ |
| [`pair`](desktop/src/main/syncClient.js#L70) |  | Pairs with the code shown on the other side; returns the token and its name. |
| [`manifest`](desktop/src/main/syncClient.js#L71) |  | The other side's songs, playlists and removals (lite: without lyrics text). |
| [`download`](desktop/src/main/syncClient.js#L72) |  | Downloads a song to a file. |
| [`downloadArt`](desktop/src/main/syncClient.js#L73) |  | Downloads a cover to a file, if there is one. |
| [`upload`](desktop/src/main/syncClient.js#L74) |  | Sends a song file (with its title, artist and content hash). |
| [`uploadArt`](desktop/src/main/syncClient.js#L82) |  | Sends a cover (with when it was chosen). |
| [`merge`](desktop/src/main/syncClient.js#L85) |  | Sends likes, lyrics, playlists and removals; gets back the merged result. |
| [`readAll`](desktop/src/main/syncClient.js#L88) |  | Reads a whole answer, unzipping it if needed. |
| [`DesktopLocal`](desktop/src/main/syncClient.js#L99) | class | This computer's library as the "phone" side of a sync. Built on the hub (SyncServer), which already knows how to describe, match and update the library. |
| [`tracks`](desktop/src/main/syncClient.js#L101) |  | This computer's songs as sync sees them. |
| [`playlists`](desktop/src/main/syncClient.js#L102) |  | This computer's playlists (and deleted ones) for the merge. |
| [`removed`](desktop/src/main/syncClient.js#L103) |  | Songs removed here or learned from other devices (still in force). |
| [`applyRemoved`](desktop/src/main/syncClient.js#L105) |  | The merged list replaces ours; songs it names are removed unless ours was added after. */ |
| [`adoptKey`](desktop/src/main/syncClient.js#L112) |  | Uses the other side's key for a song that is the same file. |
| [`filePath`](desktop/src/main/syncClient.js#L113) |  | The file of a song, by key. |
| [`art`](desktop/src/main/syncClient.js#L114) |  | A song's cover bytes and type. |
| [`tempFile`](desktop/src/main/syncClient.js#L120) |  | A temporary file for an incoming song or cover. |
| [`saveIncoming`](desktop/src/main/syncClient.js#L122) |  | A song from the other computer: into the Pulse folder, with its likes, lyrics and cover. */ |
| [`attachArt`](desktop/src/main/syncClient.js#L141) |  | Sets a cover from the other side unless ours is newer. |
| [`applyMeta`](desktop/src/main/syncClient.js#L156) |  | Likes, plays and lyrics after the merge (lyricsSame: ours are still the newest, the text was left out). */ |
| [`applyPlaylists`](desktop/src/main/syncClient.js#L171) |  | Applies the merged playlists. |
| [`uniqueFile`](desktop/src/main/syncClient.js#L174) |  | A file name that isn't taken yet (adds " (2)" and so on). |
| [`pool`](desktop/src/main/syncClient.js#L181) |  | Runs `fn` over items, `limit` at a time. */ |
| [`runSync`](desktop/src/main/syncClient.js#L190) |  | One sync with another hub; the same steps and rules as the phones' SyncEngine (Kotlin/Swift). confirmRemovals: songs the other side removed aren't removed here straight away; they come back in `held`. |
| [`wanted`](desktop/src/main/syncClient.js#L217) |  | Whether a song is missing on one side (by key and content) and wasn't removed or held. |

#### [`main/syncCore.js`](desktop/src/main/syncCore.js)

| Name | | What it does |
|---|---|---|
| [`contentKey`](desktop/src/main/syncCore.js#L9) |  | Content fingerprint for songs that weren't downloaded by Pulse (same file → same key on both devices). */ |
| [`read`](desktop/src/main/syncCore.js#L14) |  | Reads `len` bytes at `pos` from the open file. |
| [`isSourceKey`](desktop/src/main/syncCore.js#L24) |  | Is this key a download id ("Youtube_abc") rather than a content hash? |
| [`idForKey`](desktop/src/main/syncCore.js#L27) |  | Local track id for a song received from the other device. */ |
| [`mergeMeta`](desktop/src/main/syncCore.js#L30) |  | Newest wins per field group. Returns the merged meta (does not mutate). */ |
| [`hasLyr`](desktop/src/main/syncCore.js#L33) |  | Has synced or plain lyrics? |
| [`mergePlaylists`](desktop/src/main/syncCore.js#L45) |  | Playlists: {id, name, keys[], updatedAt, deletedAt}. Newest change wins; deletions are kept as tombstones. */ |
| [`stamp`](desktop/src/main/syncCore.js#L46) |  | A playlist's last change: max(updatedAt, deletedAt). |
| [`mergeRemoved`](desktop/src/main/syncCore.js#L60) |  | Merges removal lists: newest removal per key, at most 5000, newest first. |
| [`stillRemoved`](desktop/src/main/syncCore.js#L66) |  | A removal no longer counts once that song was added again later (downloaded or received after it). */ |

#### [`main/updater.js`](desktop/src/main/updater.js)

| Name | | What it does |
|---|---|---|
| [`compareVersions`](desktop/src/main/updater.js#L20) |  | 1 if a > b, -1 if a < b, 0 if equal ("1.10.0" > "1.9.2"; a pre-release is older than its release). */ |
| [`parse`](desktop/src/main/updater.js#L21) |  | Splits a version into numbers and a pre-release tag. |
| [`installKind`](desktop/src/main/updater.js#L33) |  | How this copy of Pulse can be updated: { kind: 'auto' \| 'manual', asset } where asset is a key in latest.json. env/paths are injectable for tests. |
| [`Updater`](desktop/src/main/updater.js#L49) | class | Checks latest.json, downloads and verifies the right file for this install, installs it and restarts Pulse. |
| [`check`](desktop/src/main/updater.js#L59) |  | Fetches latest.json; returns the state (status 'available' when a newer version exists). */ |
| [`schedule`](desktop/src/main/updater.js#L81) |  | Checks now and then every `hours`. */ |
| [`download`](desktop/src/main/updater.js#L89) |  | Downloads a release file to `dest`, reporting progress, and checks its size and SHA-256. */ |
| [`install`](desktop/src/main/updater.js#L109) |  | Downloads, verifies and installs the update, then quits Pulse (the new version starts on its own). */ |
| [`apply`](desktop/src/main/updater.js#L127) |  | Installs the verified file for this kind of install, then quits so the new version can start. |
| [`run`](desktop/src/main/updater.js#L162) |  | Runs a command and resolves when it exits successfully. |

### Desktop · renderer (UI)

#### [`renderer/app.js`](desktop/src/renderer/app.js)

| Name | | What it does |
|---|---|---|
| [`Safe`](desktop/src/renderer/app.js#L9) | class | Catches a crash inside one screen so the rest of the app keeps updating; shows what broke instead. */ |
| [`App`](desktop/src/renderer/app.js#L17) |  | Root component: titlebar, sidebar, current view, player bar and every overlay (now playing, queue, EQ, menus, palette, dialogs, drop zone, toasts). |
| [`typing`](desktop/src/renderer/app.js#L81) |  | ── Keyboard ────────────────────────────────────────────────── |
| [`external`](desktop/src/renderer/app.js#L132) |  | True for drags coming from outside the app (files, links) as opposed to internal song drags. |

#### [`renderer/core.js`](desktop/src/renderer/core.js)

| Name | | What it does |
|---|---|---|
| [`call`](desktop/src/renderer/core.js#L7) |  | Thin wrapper over the preload bridge: invoke an IPC channel in the main process. |
| [`bump`](desktop/src/renderer/core.js#L24) |  | Schedules one re-render of every subscribed component on the next animation frame (coalesces bursts). |
| [`useApp`](desktop/src/renderer/core.js#L29) |  | Hook: subscribes a component to `bump()` and returns the global state object `A`. |
| [`usePosition`](desktop/src/renderer/core.js#L43) |  | Smooth position for progress bars and lyrics (rAF while visible). */ |
| [`tick`](desktop/src/renderer/core.js#L48) |  | rAF loop inside `usePosition`: reads `audio.currentTime` and updates state when it moved >30 ms. |
| [`setLibrary`](desktop/src/renderer/core.js#L60) |  | ── Library ─────────────────────────────────────────────────── |
| [`tracks`](desktop/src/renderer/core.js#L72) |  | All tracks in the library (as sent by the main process). |
| [`playlist`](desktop/src/renderer/core.js#L73) |  | Looks up a playlist by id. |
| [`viewTracks`](desktop/src/renderer/core.js#L85) |  | The songs shown by the current view, in order. */ |
| [`onTrackMaybeChanged`](desktop/src/renderer/core.js#L103) |  | Player listener: when the current song changes, loads its lyrics, recolours the accent and pushes state to mini/overlay. |
| [`loadLyrics`](desktop/src/renderer/core.js#L110) |  | Fetches a song's lyrics from the main process and parses the LRC into `A.lyrics`. |
| [`findLyrics`](desktop/src/renderer/core.js#L117) |  | Asks the main process to look the song up on LRCLIB now and reports the outcome as a toast. |
| [`setLyricsOffset`](desktop/src/renderer/core.js#L124) |  | Saves the per-song lyric timing nudge (ms) and applies it immediately. |
| [`currentLineIndex`](desktop/src/renderer/core.js#L129) |  | Index of the lyric line to highlight at a playback position (with a 150 ms lead and the song's offset). |
| [`broadcast`](desktop/src/renderer/core.js#L133) |  | Sends title/art/progress/current lyric line to the mini player and desktop-lyrics windows (on change or every 500 ms). |
| [`applyAccent`](desktop/src/renderer/core.js#L151) |  | Derives the accent colour from the cover art: samples a 24×24 copy, buckets pixels by hue, picks the most saturated popular hue. |
| [`setAccent`](desktop/src/renderer/core.js#L174) |  | Writes the accent colour into the `--accent` CSS variable (or resets to violet). |
| [`rgbToHsl`](desktop/src/renderer/core.js#L178) |  | RGB → HSL conversion used by the accent picker. |
| [`toast`](desktop/src/renderer/core.js#L189) |  | Shows a short message at the bottom of the window (errors stay longer). |
| [`go`](desktop/src/renderer/core.js#L195) |  | Navigates to a view and clears selection, filter and the full-screen player. |
| [`openMenu`](desktop/src/renderer/core.js#L196) |  | Opens the custom context menu at the mouse position. |
| [`closeAll`](desktop/src/renderer/core.js#L197) |  | Closes the context menu, command palette and EQ popover. |
| [`ask`](desktop/src/renderer/core.js#L198) |  | Shows a dialog (prompt / confirm / edit) and resolves with the user's answer. |
| [`playIds`](desktop/src/renderer/core.js#L201) |  | ── Actions ─────────────────────────────────────────────────── |
| [`addDownload`](desktop/src/renderer/core.js#L202) |  | Queues a link for download and reports duplicates or bad links. |
| [`newPlaylist`](desktop/src/renderer/core.js#L209) |  | Prompts for a name and creates a playlist (optionally with songs). |
| [`addToPlaylist`](desktop/src/renderer/core.js#L216) |  | Adds songs to a playlist and toasts how many were new. |
| [`removeTracks`](desktop/src/renderer/core.js#L221) |  | Confirms, then removes songs (downloads go to the trash; imports are only unlinked). |
| [`toggleLike`](desktop/src/renderer/core.js#L231) |  | Flips a song's liked state. |
| [`changeArt`](desktop/src/renderer/core.js#L233) |  | Cover art picker: online matches (Apple Music, Deezer) or your own image. */ |
| [`askHeld`](desktop/src/renderer/core.js#L248) |  | Another computer removed songs this one still has: remove them here too, or keep them (they go back to it). */ |
| [`findDuplicates`](desktop/src/renderer/core.js#L257) |  | Duplicate songs: same file twice, or same title, artist and length. The best copy of each is kept. */ |
| [`findMissingArt`](desktop/src/renderer/core.js#L266) |  | Starts the background "find missing artwork" job. |
| [`editTrack`](desktop/src/renderer/core.js#L268) |  | Opens the edit dialog (title, artist, album, lyrics) and saves changes; pasted text with timestamps is stored as synced lyrics. |
| [`trackMenu`](desktop/src/renderer/core.js#L284) |  | Context-menu items for one or more songs. */ |
| [`saveSettings`](desktop/src/renderer/core.js#L321) |  | Applies a settings change now and saves it 400 ms later (changes in between are saved together). */ |
| [`saveQueue`](desktop/src/renderer/core.js#L327) |  | Persists the queue, position, shuffle and repeat so the next launch resumes there. |

#### [`renderer/icons.js`](desktop/src/renderer/icons.js)

| Name | | What it does |
|---|---|---|
| [`Icon`](desktop/src/renderer/icons.js#L56) |  | Renders a Material-style SVG icon by name from the path table above it. |

#### [`renderer/lrc.js`](desktop/src/renderer/lrc.js)

| Name | | What it does |
|---|---|---|
| [`parseLrc`](desktop/src/renderer/lrc.js#L3) |  | Parses LRC text into `{t, text}` lines (multiple stamps per line, 1–3 digit fractions, `[offset:]`). |
| [`activeIndex`](desktop/src/renderer/lrc.js#L21) |  | Binary search: last lyric line whose time is ≤ the position (−1 before the first). |
| [`fmt`](desktop/src/renderer/lrc.js#L26) |  | Formats milliseconds as m:ss or h:mm:ss. |

#### [`renderer/mini.js`](desktop/src/renderer/mini.js)

| Name | | What it does |
|---|---|---|
| [`$`](desktop/src/renderer/mini.js#L1) |  | getElementById shorthand. |
| [`showVol`](desktop/src/renderer/mini.js#L13) |  | Shows a volume on the mini player's slider and mute icon. |

#### [`renderer/overlay.js`](desktop/src/renderer/overlay.js)

| Name | | What it does |
|---|---|---|
| [`$`](desktop/src/renderer/overlay.js#L2) |  | Floating, transparent, always-on-top karaoke line. The current line fills with colour as it's sung. |
| [`setFs`](desktop/src/renderer/overlay.js#L5) |  | Changes the desktop-lyrics font size (18–72 px) and saves it. |

#### [`renderer/player.js`](desktop/src/renderer/player.js)

| Name | | What it does |
|---|---|---|
| [`shuffled`](desktop/src/renderer/player.js#L15) |  | Fisher–Yates shuffle of a copy of an array. |
| [`Player`](desktop/src/renderer/player.js#L17) | class | The audio engine: one `<audio>` element, a Web Audio graph, the queue, shuffle/repeat, sleep timer and OS media integration. |
| [`graph`](desktop/src/renderer/player.js#L40) |  | ── Web Audio graph (lazy: needs a user gesture) ── |
| [`setEq`](desktop/src/renderer/player.js#L59) |  | Merges new EQ settings and applies them. |
| [`applyEq`](desktop/src/renderer/player.js#L60) |  | Ramps preamp and band gains to the current EQ (flat when disabled) with `setTargetAtTime` to avoid clicks. |
| [`current`](desktop/src/renderer/player.js#L69) |  | ── State ── |
| [`track`](desktop/src/renderer/player.js#L70) |  | Getter: the current track object. |
| [`subscribe`](desktop/src/renderer/player.js#L71) |  | Registers a state listener; returns an unsubscribe function. |
| [`emit`](desktop/src/renderer/player.js#L72) |  | Notifies all listeners. |
| [`snapshot`](desktop/src/renderer/player.js#L73) |  | Serializable queue state for persistence. |
| [`playList`](desktop/src/renderer/player.js#L78) |  | ── Queue ── |
| [`restore`](desktop/src/renderer/player.js#L87) |  | Restores a saved queue (paused) after a restart, dropping songs that no longer exist. |
| [`load`](desktop/src/renderer/player.js#L95) |  | Points the audio element at `pulse://media/<id>`, resets play counting, updates OS metadata. |
| [`play`](desktop/src/renderer/player.js#L105) |  | Builds the audio graph on first use, resumes the AudioContext and plays. |
| [`pause`](desktop/src/renderer/player.js#L112) |  | Pauses playback. |
| [`toggle`](desktop/src/renderer/player.js#L113) |  | Play/pause. |
| [`next`](desktop/src/renderer/player.js#L114) |  | Next song; wraps when repeating all or when skipped by hand, stops at the end of the queue otherwise. |
| [`prev`](desktop/src/renderer/player.js#L121) |  | Restarts the song if >3 s in, else goes to the previous one. |
| [`jump`](desktop/src/renderer/player.js#L125) |  | Plays the queue item at an index. |
| [`onEnded`](desktop/src/renderer/player.js#L126) |  | End of song: honours the "end of song" sleep timer and repeat-one, else advances. |
| [`playNext`](desktop/src/renderer/player.js#L131) |  | Inserts songs right after the current one. |
| [`addToQueue`](desktop/src/renderer/player.js#L139) |  | Appends songs to the queue (starts playing if idle). |
| [`removeFromQueue`](desktop/src/renderer/player.js#L143) |  | Removes a queue item (never the current one). |
| [`dropTrack`](desktop/src/renderer/player.js#L150) |  | library removed a song |
| [`toggleShuffle`](desktop/src/renderer/player.js#L158) |  | Shuffles the rest of the queue keeping the current song first, or restores the original order. |
| [`cycleRepeat`](desktop/src/renderer/player.js#L166) |  | off → all → one → off. |
| [`seek`](desktop/src/renderer/player.js#L167) |  | Seeks to seconds, clamped to the song length. |
| [`setVolume`](desktop/src/renderer/player.js#L168) |  | Sets volume 0–1 and remembers the last non-zero level for unmute. |
| [`toggleMute`](desktop/src/renderer/player.js#L169) |  | Mute / restore the last volume. |
| [`setSpeed`](desktop/src/renderer/player.js#L170) |  | Playback rate with pitch preserved. |
| [`setSleep`](desktop/src/renderer/player.js#L172) |  | Sleep timer: minutes, "end of song", or off. |
| [`fadeOutAndPause`](desktop/src/renderer/player.js#L178) |  | Fades the preamp to silence over ~4 s, pauses, then restores the EQ gain. |
| [`setupMediaSession`](desktop/src/renderer/player.js#L186) |  | ── OS integration: media keys, Windows media flyout, macOS Now Playing, Linux MPRIS ── |
| [`updateMetadata`](desktop/src/renderer/player.js#L195) |  | Publishes title/artist/art to the OS media overlay; art is converted to a blob: URL because the OS rejects custom schemes. |
| [`positionState`](desktop/src/renderer/player.js#L207) |  | Updates the OS media overlay's progress bar (at most once a second). |

#### [`renderer/ui.js`](desktop/src/renderer/ui.js)

| Name | | What it does |
|---|---|---|
| [`artUrl`](desktop/src/renderer/ui.js#L12) |  | art/${encodeURIComponent(t.id)}?v=${t.artAt \|\| 0}` : null); |
| [`Art`](desktop/src/renderer/ui.js#L13) |  | Cover art square with a note-icon fallback. |
| [`plural`](desktop/src/renderer/ui.js#L15) |  | "1 song" / "2 songs". |
| [`totalTime`](desktop/src/renderer/ui.js#L16) |  | Total duration of a list as "X h Y min". |
| [`TitleBar`](desktop/src/renderer/ui.js#L19) |  | ── Title bar ───────────────────────────────────────────────── |
| [`Nav`](desktop/src/renderer/ui.js#L35) |  | ── Sidebar ─────────────────────────────────────────────────── |
| [`Sidebar`](desktop/src/renderer/ui.js#L47) |  | Navigation, playlists (drop targets) and settings. |
| [`playlistMenu`](desktop/src/renderer/ui.js#L70) |  | Context menu for a playlist: play, shuffle, queue, rename, export, delete. |
| [`exportM3u`](desktop/src/renderer/ui.js#L82) |  | Downloads a playlist as an extended M3U file (durations + absolute paths). |
| [`TrackTable`](desktop/src/renderer/ui.js#L91) |  | ── Track table (virtualised: smooth with tens of thousands of songs) ── |
| [`click`](desktop/src/renderer/ui.js#L111) |  | Row click with Explorer-style selection: plain, Ctrl/Cmd toggle, Shift range. |
| [`ctx`](desktop/src/renderer/ui.js#L120) |  | Row right-click: selects the row if needed and opens the song menu for the selection. |
| [`dragStart`](desktop/src/renderer/ui.js#L125) |  | Starts dragging the selected songs (custom MIME type) to playlists or to reorder. |
| [`drop`](desktop/src/renderer/ui.js#L131) |  | reorder inside a playlist |
| [`sortHead`](desktop/src/renderer/ui.js#L143) |  | Sortable column header; clicking again flips direction. |
| [`ListView`](desktop/src/renderer/ui.js#L168) |  | ── Song list views (library, liked, playlists…) ────────────── |
| [`runSearch`](desktop/src/renderer/ui.js#L205) |  | ── Online search ───────────────────────────────────────────── |
| [`SearchView`](desktop/src/renderer/ui.js#L215) |  | Online search page: query box (also accepts links), source chips, results with per-row download state. |
| [`DownloadsView`](desktop/src/renderer/ui.js#L248) |  | ── Downloads ───────────────────────────────────────────────── |
| [`submit`](desktop/src/renderer/ui.js#L250) |  | Queues the pasted link and clears the box on success. |
| [`InsightsView`](desktop/src/renderer/ui.js#L279) |  | ── Insights ────────────────────────────────────────────────── |
| [`val`](desktop/src/renderer/ui.js#L291) |  | Bar value for an artist: plays when any exist, else song count. |
| [`Stat`](desktop/src/renderer/ui.js#L293) |  | One number tile on the Insights page. |
| [`Row`](desktop/src/renderer/ui.js#L315) |  | ── Settings ────────────────────────────────────────────────── One settings line: title, optional explanation, and its control on the right. */ |
| [`SettingsView`](desktop/src/renderer/ui.js#L318) |  | The Settings screen: library, phone sync, lyrics, sound, updates, shortcuts. */ |
| [`Toggle`](desktop/src/renderer/ui.js#L320) |  | A settings switch bound to one boolean setting. |
| [`update`](desktop/src/renderer/ui.js#L321) |  | Forces a download-engine update and shows the resulting version. |
| [`updateLabel`](desktop/src/renderer/ui.js#L353) |  | ── Updates ─────────────────────────────────────────────────── |
| [`startUpdate`](desktop/src/renderer/ui.js#L354) |  | "Update & restart" (installs) or "Download" (opens the release page) depending on how Pulse was installed. |
| [`UpdateRow`](desktop/src/renderer/ui.js#L360) |  | Settings row: current version, update status, Check now / Update. |
| [`UpdateCard`](desktop/src/renderer/ui.js#L372) |  | A card above the player bar when a new version is out: what's new, and one click to install. */ |
| [`SyncSection`](desktop/src/renderer/ui.js#L391) |  | ── Phone sync (Settings) ───────────────────────────────── |
| [`ago`](desktop/src/renderer/ui.js#L395) |  | "synced 12 min ago" formatting for paired phones. |
| [`PeersSection`](desktop/src/renderer/ui.js#L414) |  | Other computers: this computer joins theirs like a phone (their code, then sync at start, every 30 min and on demand). */ |
| [`ago`](desktop/src/renderer/ui.js#L416) |  | "synced 12 min ago" formatting for paired phones. |
| [`connect`](desktop/src/renderer/ui.js#L417) |  | Asks for a computer and its code, then pairs and syncs. |
| [`PlayerBar`](desktop/src/renderer/ui.js#L441) |  | ── Player bar ──────────────────────────────────────────────── |
| [`EqPopover`](desktop/src/renderer/ui.js#L479) |  | ── EQ / speed / sleep popover ──────────────────────────────── |
| [`NowPlaying`](desktop/src/renderer/ui.js#L506) |  | ── Full-screen player with lyrics + visualizer ─────────────── |
| [`draw`](desktop/src/renderer/ui.js#L521) |  | Visualizer frame: reads the analyser's spectrum and draws 96 rounded bars on a log-ish frequency spread. |
| [`QueuePanel`](desktop/src/renderer/ui.js#L584) |  | ── Queue drawer ────────────────────────────────────────────── |
| [`ContextMenu`](desktop/src/renderer/ui.js#L596) |  | ── Context menu ────────────────────────────────────────────── |
| [`Dialog`](desktop/src/renderer/ui.js#L610) |  | ── Dialogs ─────────────────────────────────────────────────── |
| [`done`](desktop/src/renderer/ui.js#L612) |  | Closes the dialog and resolves its promise. |
| [`key`](desktop/src/renderer/ui.js#L617) |  | Escape closes the dialog. |
| [`f`](desktop/src/renderer/ui.js#L624) |  | Binds one form field of the edit dialog. |
| [`Palette`](desktop/src/renderer/ui.js#L677) |  | ── Command palette (Ctrl+K) ────────────────────────────────── |
| [`run`](desktop/src/renderer/ui.js#L705) |  | Runs the highlighted palette item and closes the palette. |
| [`Toasts`](desktop/src/renderer/ui.js#L717) |  | Renders the toast stack. |

### Android

#### [`MainActivity.kt`](android/app/src/main/java/dev/pulse/player/MainActivity.kt)

| Name | | What it does |
|---|---|---|
| [`MainActivity`](android/app/src/main/java/dev/pulse/player/MainActivity.kt#L33) | class | Single activity: edge-to-edge Compose UI, share-intent handling, auto-sync on launch. |
| [`onCreate`](android/app/src/main/java/dev/pulse/player/MainActivity.kt#L36) |  | Requests permissions, handles a shared link, enqueues a Wi-Fi-only sync if paired, sets content. |
| [`onStart`](android/app/src/main/java/dev/pulse/player/MainActivity.kt#L54) |  | Every time Pulse comes to the front: quiet rescan of Music/Pulse (+ .lrc files) and an update check. |
| [`onRequestPermissionsResult`](android/app/src/main/java/dev/pulse/player/MainActivity.kt#L62) |  | Scans right after audio access is granted. |
| [`onNewIntent`](android/app/src/main/java/dev/pulse/player/MainActivity.kt#L67) |  | Handles links shared while the app is already open. |
| [`handleShare`](android/app/src/main/java/dev/pulse/player/MainActivity.kt#L72) |  | ACTION_SEND text → download. |
| [`Root`](android/app/src/main/java/dev/pulse/player/MainActivity.kt#L81) |  | Top-level layout: library/search/playlist/sync screens, mini player, full-screen player, add-link sheet, back handling. |

#### [`PulseApp.kt`](android/app/src/main/java/dev/pulse/player/PulseApp.kt)

| Name | | What it does |
|---|---|---|
| [`PulseApp`](android/app/src/main/java/dev/pulse/player/PulseApp.kt#L19) | class | Application singletons: database, lyrics repo, player connection, importer, IO scope, yt-dlp readiness. |
| [`onCreate`](android/app/src/main/java/dev/pulse/player/PulseApp.kt#L31) |  | Migrates old downloads, quiet rescan, then initializes yt-dlp + ffmpeg and updates the engine (≤90 s) off the main thread. |

#### [`data/Track.kt`](android/app/src/main/java/dev/pulse/player/data/Track.kt)

| Name | | What it does |
|---|---|---|
| [`LyricsState`](android/app/src/main/java/dev/pulse/player/data/Track.kt#L8) | class | NOT_FETCHED / FOUND / NOT_FOUND. |
| [`Origin`](android/app/src/main/java/dev/pulse/player/data/Track.kt#L14) | class | DOWNLOADED / IMPORTED / SYNCED (decides whether delete removes the file). |
| [`Track`](android/app/src/main/java/dev/pulse/player/data/Track.kt#L24) | class | Room entity for a song. |
| [`Playlist`](android/app/src/main/java/dev/pulse/player/data/Track.kt#L55) | class | Room entity for a playlist (ids newline-separated, tombstone via deletedAt). |
| [`withIds`](android/app/src/main/java/dev/pulse/player/data/Track.kt#L64) |  | Copy with a new song list and a fresh `updatedAt`. |
| [`new`](android/app/src/main/java/dev/pulse/player/data/Track.kt#L67) |  | New playlist with a time-based id. |

#### [`data/TrackDao.kt`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt)

| Name | | What it does |
|---|---|---|
| [`TrackDao`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L16) | class | Room DAO for tracks and playlists. |
| [`observeAll`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L18) |  | All tracks, newest first (Flow). |
| [`observe`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L21) |  | One track (Flow). |
| [`get`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L24) |  | One track. |
| [`all`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L27) |  | All tracks. |
| [`allUris`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L30) |  | Every track URI (import dedupe). |
| [`legacy`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L33) |  | v1 tracks still in private storage. |
| [`withoutLyrics`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L36) |  | Tracks without saved lyrics. |
| [`lyricsNotFetched`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L39) |  | Tracks never looked up. |
| [`upsert`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L42) |  | Insert or replace a track. |
| [`upsertAll`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L45) |  | Batch insert or replace. |
| [`setLyrics`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L48) |  | Saves lyrics and state, with a change stamp (0 for "not found"). |
| [`setLiked`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L51) |  | Sets liked with a change stamp. |
| [`countPlay`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L54) |  | Increments the play count. |
| [`setArt`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L57) |  | Sets a song's cover file and its artAt stamp. |
| [`withoutArt`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L60) |  | Songs with no cover yet. |
| [`setSyncKey`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L63) |  | Caches a track's sync key. |
| [`touchAdded`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L67) |  | Marks songs as added now ("keep" for songs removed elsewhere, so the next sync sends them back). |
| [`setHash`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L70) |  | Caches a song's content fingerprint and the file size it was worked out for. |
| [`bySource`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L74) |  | A song downloaded from this page (e.g. a Spotify track link), if still in the library. |
| [`byKey`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L77) |  | A song with this id or sync key, if any (so a received song is never saved twice). |
| [`deleteOthersWithUri`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L81) |  | Drops rows a scan added for a file sync was still saving. |
| [`applySynced`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L84) |  | Writes merged likes/plays/lyrics from a sync. |
| [`observePlaylists`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L88) |  | Live playlists (Flow). |
| [`observePlaylist`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L91) |  | One playlist (Flow). |
| [`playlist`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L94) |  | One playlist. |
| [`allPlaylistsIncludingDeleted`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L97) |  | Playlists and tombstones (for sync). |
| [`upsertPlaylist`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L100) |  | Insert or replace a playlist. |
| [`delete`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L103) |  | Deletes a track row. |
| [`deleteIds`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L106) |  | Deletes track rows by id. |
| [`AppDatabase`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L110) | class | Room database (v3) with its migrations. |
| [`migrate`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L116) |  | v1→v2: rebuilds `tracks` adding uri/origin. |
| [`migrate`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L123) |  | v2→v3: rebuilds `tracks` adding likes/plays/sync fields; creates `playlists`. |
| [`migrate`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L130) |  | v2→v3: rebuilds `tracks` adding likes/plays/sync fields; creates `playlists`. |
| [`migrate`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L137) |  | v2→v3: rebuilds `tracks` adding likes/plays/sync fields; creates `playlists`. |
| [`build`](android/app/src/main/java/dev/pulse/player/data/TrackDao.kt#L142) |  | Opens the database with migrations. |

#### [`download/DownloadWorker.kt`](android/app/src/main/java/dev/pulse/player/download/DownloadWorker.kt)

| Name | | What it does |
|---|---|---|
| [`DownloadWorker`](android/app/src/main/java/dev/pulse/player/download/DownloadWorker.kt#L33) | class | Foreground WorkManager job that downloads one link (song or playlist). |
| [`enqueue`](android/app/src/main/java/dev/pulse/player/download/DownloadWorker.kt#L45) |  | Unique work per URL (same link twice keeps the running one). |
| [`Attempt`](android/app/src/main/java/dev/pulse/player/download/DownloadWorker.kt#L59) | class | Result of one yt-dlp run. |
| [`doWork`](android/app/src/main/java/dev/pulse/player/download/DownloadWorker.kt#L70) |  | Resolve → attempt → (block? nightly + retry) → (Spotify? top hit) → lyrics → summary notification. |
| [`buildRequest`](android/app/src/main/java/dev/pulse/player/download/DownloadWorker.kt#L131) |  | yt-dlp options: best audio, extract, metadata, thumbnail, archive, print templates, match filter, retry flags. |
| [`run`](android/app/src/main/java/dev/pulse/player/download/DownloadWorker.kt#L171) |  | Executes yt-dlp; a channel feeds result lines to a consumer that saves each song immediately. |
| [`save`](android/app/src/main/java/dev/pulse/player/download/DownloadWorker.kt#L220) |  | Moves one finished song into Music/Pulse and adds it to the library. */ |
| [`runSpotifyList`](android/app/src/main/java/dev/pulse/player/download/DownloadWorker.kt#L257) |  | A Spotify playlist or album: each song is matched on YouTube like a single Spotify link and collected in a playlist with Spotify's name and order. Songs already downloaded from Spotify are skipped, so sharing the same link again only fetches what's new. |
| [`savePlaylist`](android/app/src/main/java/dev/pulse/player/download/DownloadWorker.kt#L265) |  | Writes the Spotify playlist with the songs found so far, in Spotify order. |
| [`summaryNotification`](android/app/src/main/java/dev/pulse/player/download/DownloadWorker.kt#L308) |  | "23 saved · 2 unavailable" for playlists. |
| [`report`](android/app/src/main/java/dev/pulse/player/download/DownloadWorker.kt#L320) |  | WorkManager progress for the UI. |
| [`fail`](android/app/src/main/java/dev/pulse/player/download/DownloadWorker.kt#L324) |  | Failure result with a friendly message. |
| [`notify`](android/app/src/main/java/dev/pulse/player/download/DownloadWorker.kt#L327) |  | Updates the notification. |
| [`foregroundInfo`](android/app/src/main/java/dev/pulse/player/download/DownloadWorker.kt#L332) |  | Foreground notification (dataSync type). |

#### [`download/Engine.kt`](android/app/src/main/java/dev/pulse/player/download/Engine.kt)

| Name | | What it does |
|---|---|---|
| [`Engine`](android/app/src/main/java/dev/pulse/player/download/Engine.kt#L17) | class | Keeps yt-dlp current. YouTube changes how it signs audio URLs every few weeks; an old yt-dlp gets "HTTP Error 403: Forbidden". The copy bundled in the library is over a year old, so we update on first launch and then at most every 12 hours. |
| [`Result`](android/app/src/main/java/dev/pulse/player/download/Engine.kt#L26) | class | Outcome of an engine update. |
| [`Skipped`](android/app/src/main/java/dev/pulse/player/download/Engine.kt#L27) | class | Updated recently, nothing done. |
| [`Updated`](android/app/src/main/java/dev/pulse/player/download/Engine.kt#L28) | class | New version installed. |
| [`UpToDate`](android/app/src/main/java/dev/pulse/player/download/Engine.kt#L29) | class | Already current. |
| [`Failed`](android/app/src/main/java/dev/pulse/player/download/Engine.kt#L30) | class | Update failed (offline, etc.). |
| [`update`](android/app/src/main/java/dev/pulse/player/download/Engine.kt#L33) |  | Updates yt-dlp (stable or nightly) at most every 12 h unless forced; serialized with a mutex. |
| [`version`](android/app/src/main/java/dev/pulse/player/download/Engine.kt#L56) |  | Installed yt-dlp version. |

#### [`download/Http.kt`](android/app/src/main/java/dev/pulse/player/download/Http.kt)

| Name | | What it does |
|---|---|---|
| [`Http`](android/app/src/main/java/dev/pulse/player/download/Http.kt#L8) | class | Small HTTP GET helper. |
| [`HttpError`](android/app/src/main/java/dev/pulse/player/download/Http.kt#L11) | class | Non-2xx with its status code. |
| [`get`](android/app/src/main/java/dev/pulse/player/download/Http.kt#L17) |  | Returns the body, or null on 404. Retries network errors, 429 and 5xx with backoff (mobile networks drop requests a lot, especially in long batches). |
| [`once`](android/app/src/main/java/dev/pulse/player/download/Http.kt#L33) |  | One GET attempt. |

#### [`download/LinkResolver.kt`](android/app/src/main/java/dev/pulse/player/download/LinkResolver.kt)

| Name | | What it does |
|---|---|---|
| [`LinkResolver`](android/app/src/main/java/dev/pulse/player/download/LinkResolver.kt#L12) | class | Turns whatever the user pasted into something yt-dlp can fetch. YouTube / SoundCloud / most sites -> passed straight through. Spotify -> audio is DRM-protected, so we read title + artist + length from the page and pick the YouTube result whose duration matches. |
| [`Source`](android/app/src/main/java/dev/pulse/player/download/LinkResolver.kt#L13) | class | Direct link or Spotify match. |
| [`Direct`](android/app/src/main/java/dev/pulse/player/download/LinkResolver.kt#L14) | class | A link yt-dlp handles itself. |
| [`Matched`](android/app/src/main/java/dev/pulse/player/download/LinkResolver.kt#L16) | class | A Spotify song, found on YouTube by title, artist and length. */ |
| [`SpotifyList`](android/app/src/main/java/dev/pulse/player/download/LinkResolver.kt#L22) | class | A Spotify playlist or album: each song is matched on its own. key: the link without ?si=... */ |
| [`extractUrl`](android/app/src/main/java/dev/pulse/player/download/LinkResolver.kt#L30) |  | First URL in shared/pasted text. |
| [`resolve`](android/app/src/main/java/dev/pulse/player/download/LinkResolver.kt#L32) |  | Spotify track → title/artist/length from the page; other Spotify links are rejected. |

#### [`download/MetaCleaner.kt`](android/app/src/main/java/dev/pulse/player/download/MetaCleaner.kt)

| Name | | What it does |
|---|---|---|
| [`MetaCleaner`](android/app/src/main/java/dev/pulse/player/download/MetaCleaner.kt#L4) | class | Turns "Artist - Song (Official Music Video) [HD]" into ("Song", "Artist"). */ |
| [`clean`](android/app/src/main/java/dev/pulse/player/download/MetaCleaner.kt#L11) |  | Title cleanup (same rules as the desktop's cleanMeta). |
| [`dashOutsideBrackets`](android/app/src/main/java/dev/pulse/player/download/MetaCleaner.kt#L22) |  | First " - " that isn't inside (…) or […]: "Beat [ Happy - Travel ]" has no artist separator. */ |

#### [`download/OnlineSearch.kt`](android/app/src/main/java/dev/pulse/player/download/OnlineSearch.kt)

| Name | | What it does |
|---|---|---|
| [`OnlineSearch`](android/app/src/main/java/dev/pulse/player/download/OnlineSearch.kt#L11) | class | Searches YouTube / SoundCloud through yt-dlp ("flat" = metadata only, fast, no media requests). */ |
| [`search`](android/app/src/main/java/dev/pulse/player/download/OnlineSearch.kt#L12) |  | `ytsearch20:` / `scsearch20:` with --flat-playlist and a 40 s–20 min duration filter. |

#### [`download/OutputParser.kt`](android/app/src/main/java/dev/pulse/player/download/OutputParser.kt)

| Name | | What it does |
|---|---|---|
| [`OutputParser`](android/app/src/main/java/dev/pulse/player/download/OutputParser.kt#L4) | class | Pure parsing helpers (no Android dependencies) so they can be unit-tested on the JVM. */ |
| [`parseItem`](android/app/src/main/java/dev/pulse/player/download/OutputParser.kt#L12) |  | "[download] Downloading item 3 of 25" -> (3, 25) */ |
| [`template`](android/app/src/main/java/dev/pulse/player/download/OutputParser.kt#L21) |  | yt-dlp print template. |
| [`na`](android/app/src/main/java/dev/pulse/player/download/OutputParser.kt#L23) |  | yt-dlp "NA" → null. |
| [`Downloaded`](android/app/src/main/java/dev/pulse/player/download/OutputParser.kt#L27) | class | A finished song parsed from yt-dlp output. |
| [`parseDownload`](android/app/src/main/java/dev/pulse/player/download/OutputParser.kt#L32) |  | Result line → Downloaded. |
| [`Source`](android/app/src/main/java/dev/pulse/player/download/OutputParser.kt#L50) | class | YouTube / SoundCloud search sources. |
| [`SearchHit`](android/app/src/main/java/dev/pulse/player/download/OutputParser.kt#L55) | class | One search result. |
| [`parseSearch`](android/app/src/main/java/dev/pulse/player/download/OutputParser.kt#L60) |  | Search line → SearchHit. |
| [`SpotifyMeta`](android/app/src/main/java/dev/pulse/player/download/OutputParser.kt#L80) | class | Title, artist and length from a Spotify page. |
| [`meta`](android/app/src/main/java/dev/pulse/player/download/OutputParser.kt#L82) |  | Reads one meta tag. |
| [`parseSpotify`](android/app/src/main/java/dev/pulse/player/download/OutputParser.kt#L86) |  | Spotify page → SpotifyMeta. |
| [`SpotifyItem`](android/app/src/main/java/dev/pulse/player/download/OutputParser.kt#L97) | class | One song of a Spotify playlist or album. index: its place in the list (1-based). */ |
| [`SpotifyList`](android/app/src/main/java/dev/pulse/player/download/OutputParser.kt#L98) | class | A Spotify playlist or album: type, name, songs, and whether Spotify left songs out (100-song limit). |
| [`parseSpotifyList`](android/app/src/main/java/dev/pulse/player/download/OutputParser.kt#L104) |  | A Spotify playlist or album from its embed page (open.spotify.com/embed/playlist/<id>): name and songs. The page has the whole album, or the first 100 songs of a playlist. Null if the page changed. Same as parse.js. |
| [`decodeEntities`](android/app/src/main/java/dev/pulse/player/download/OutputParser.kt#L124) |  | HTML entity decoding. |
| [`isYoutubeBlock`](android/app/src/main/java/dev/pulse/player/download/OutputParser.kt#L133) |  | True when the failure looks like YouTube blocking an outdated/unauthenticated client. */ |
| [`friendlyError`](android/app/src/main/java/dev/pulse/player/download/OutputParser.kt#L140) |  | yt-dlp error → plain message. |

#### [`library/Covers.kt`](android/app/src/main/java/dev/pulse/player/library/Covers.kt)

| Name | | What it does |
|---|---|---|
| [`Covers`](android/app/src/main/java/dev/pulse/player/library/Covers.kt#L24) | class | Cover art: find it online (Apple Music, Deezer via [Lookup]), pick an image, or fill in every missing one. Each change gets a new file name (no stale image caches) and an artAt stamp, so sync passes the newest cover on. |
| [`Summary`](android/app/src/main/java/dev/pulse/player/library/Covers.kt#L26) | class | Result of "find missing artwork": found, not online, failed. |
| [`search`](android/app/src/main/java/dev/pulse/player/library/Covers.kt#L28) |  | Cover candidates for one song (see Lookup.findArtwork). |
| [`apply`](android/app/src/main/java/dev/pulse/player/library/Covers.kt#L41) |  | Downloads a cover from a search result (https only, ≤ 15 MB). */ |
| [`fromUri`](android/app/src/main/java/dev/pulse/player/library/Covers.kt#L44) |  | Uses an image the user picked. */ |
| [`findMissing`](android/app/src/main/java/dev/pulse/player/library/Covers.kt#L51) |  | Gives every song without a cover the best match found online (2 at a time). */ |
| [`sniff`](android/app/src/main/java/dev/pulse/player/library/Covers.kt#L71) |  | Image type from the first bytes (JPEG, PNG, WebP), or null. |
| [`safe`](android/app/src/main/java/dev/pulse/player/library/Covers.kt#L77) |  | A song id made safe for a file name. |
| [`download`](android/app/src/main/java/dev/pulse/player/library/Covers.kt#L79) |  | Downloads an image over https (15 MB cap). |

#### [`library/Importer.kt`](android/app/src/main/java/dev/pulse/player/library/Importer.kt)

| Name | | What it does |
|---|---|---|
| [`Importer`](android/app/src/main/java/dev/pulse/player/library/Importer.kt#L30) | class | Bulk import + folder rescan. Imported files are linked, not copied, so nothing is duplicated: - picked files / folders: via the system picker (persisted access, survives reboots) - Music/Pulse: anything copied there (from a PC or file manager) is found by Rescan Runs on the app scope so leaving the screen doesn't stop a big import. |
| [`autoScan`](android/app/src/main/java/dev/pulse/player/library/Importer.kt#L44) |  | On every app start: quietly pick up songs copied into Music/Pulse and lyrics from .lrc files (at most once a minute). */ |
| [`Candidate`](android/app/src/main/java/dev/pulse/player/library/Importer.kt#L50) | class | A file to import (uri, name, optional .lrc, optional MediaStore meta). |
| [`importDocuments`](android/app/src/main/java/dev/pulse/player/library/Importer.kt#L55) |  | Imports picked files (persisting access; preferring MediaStore URIs to avoid the per-app grant limit). |
| [`importFolder`](android/app/src/main/java/dev/pulse/player/library/Importer.kt#L66) |  | Imports a picked folder tree and remembers it for rescans. |
| [`rescan`](android/app/src/main/java/dev/pulse/player/library/Importer.kt#L72) |  | Re-reads Music/Pulse and every imported folder, adds new songs, removes ones that were deleted. */ |
| [`migrateLegacy`](android/app/src/main/java/dev/pulse/player/library/Importer.kt#L93) |  | v1 stored downloads in private storage; move them to Music/Pulse so they're visible. */ |
| [`launch`](android/app/src/main/java/dev/pulse/player/library/Importer.kt#L105) |  | Runs an import job on the app scope, one at a time, with status. |
| [`report`](android/app/src/main/java/dev/pulse/player/library/Importer.kt#L114) |  | Imported/skipped summary message. |
| [`add`](android/app/src/main/java/dev/pulse/player/library/Importer.kt#L122) |  | Adds candidates not already in the library. Returns how many were added. */ |
| [`readTrack`](android/app/src/main/java/dev/pulse/player/library/Importer.kt#L140) |  | Tags, duration and embedded art via MediaMetadataRetriever; sidecar .lrc; file-name fallback. |
| [`preferMediaUri`](android/app/src/main/java/dev/pulse/player/library/Importer.kt#L172) |  | Use the MediaStore URI when we can: no per-file grant needed (the system caps those). */ |
| [`displayName`](android/app/src/main/java/dev/pulse/player/library/Importer.kt#L177) |  | File name of a content URI. |
| [`isTree`](android/app/src/main/java/dev/pulse/player/library/Importer.kt#L183) |  | Is a persisted permission a folder tree? |
| [`walkTree`](android/app/src/main/java/dev/pulse/player/library/Importer.kt#L186) |  | Fast recursive folder walk with DocumentsContract (DocumentFile is ~10x slower on big folders). */ |

#### [`library/LocalNames.kt`](android/app/src/main/java/dev/pulse/player/library/LocalNames.kt)

| Name | | What it does |
|---|---|---|
| [`LocalNames`](android/app/src/main/java/dev/pulse/player/library/LocalNames.kt#L7) | class | Pure file-name helpers (unit-tested on the JVM). */ |
| [`ext`](android/app/src/main/java/dev/pulse/player/library/LocalNames.kt#L12) |  | Lower-case extension. |
| [`isAudio`](android/app/src/main/java/dev/pulse/player/library/LocalNames.kt#L13) |  | Supported audio extension? |
| [`isLrc`](android/app/src/main/java/dev/pulse/player/library/LocalNames.kt#L14) |  | Is it an .lrc file? |
| [`base`](android/app/src/main/java/dev/pulse/player/library/LocalNames.kt#L15) |  | Name without extension. |
| [`mime`](android/app/src/main/java/dev/pulse/player/library/LocalNames.kt#L17) |  | MIME type for an audio extension. |
| [`fileName`](android/app/src/main/java/dev/pulse/player/library/LocalNames.kt#L30) |  | "Artist - Title.ext", safe on every filesystem. */ |
| [`guessFromFileName`](android/app/src/main/java/dev/pulse/player/library/LocalNames.kt#L38) |  | Best guess from a file name like "03 - Daft Punk - One More Time.mp3" -> ("One More Time", "Daft Punk"). */ |
| [`dedupeKey`](android/app/src/main/java/dev/pulse/player/library/LocalNames.kt#L46) |  | Stable key so the same file found via different routes isn't added twice. */ |
| [`localId`](android/app/src/main/java/dev/pulse/player/library/LocalNames.kt#L51) |  | Stable id from a dedupe key (SHA-1). |

#### [`library/LrcFiles.kt`](android/app/src/main/java/dev/pulse/player/library/LrcFiles.kt)

| Name | | What it does |
|---|---|---|
| [`LrcFiles`](android/app/src/main/java/dev/pulse/player/library/LrcFiles.kt#L19) | class | Lyrics as .lrc files next to the songs in Music/Pulse, so they survive a reinstall and other players see them. Android only lets apps put audio in Music/ through MediaStore, so this uses a one-time folder grant (the system "Use this folder" screen); with it Pulse can write and read .lrc files there. |
| [`grant`](android/app/src/main/java/dev/pulse/player/library/LrcFiles.kt#L31) |  | Saves the folder the user picked. Returns false if it isn't a Music/Pulse folder. */ |
| [`forget`](android/app/src/main/java/dev/pulse/player/library/LrcFiles.kt#L38) |  | Stops writing .lrc files and gives the folder grant back. |
| [`initialUri`](android/app/src/main/java/dev/pulse/player/library/LrcFiles.kt#L44) |  | Where the system picker should open: Music/Pulse on the phone's main storage. */ |
| [`listing`](android/app/src/main/java/dev/pulse/player/library/LrcFiles.kt#L47) |  | .lrc files in the folder: base name (lowercase) → document id. */ |
| [`baseName`](android/app/src/main/java/dev/pulse/player/library/LrcFiles.kt#L59) |  | The song's file name without extension (what its .lrc is called). */ |
| [`inPulseFolder`](android/app/src/main/java/dev/pulse/player/library/LrcFiles.kt#L66) |  | Whether a song lives in Music/Pulse (only those get .lrc files). |
| [`text`](android/app/src/main/java/dev/pulse/player/library/LrcFiles.kt#L69) |  | The lyrics to write: synced if there are any, else plain. |
| [`write`](android/app/src/main/java/dev/pulse/player/library/LrcFiles.kt#L72) |  | Writes (or replaces) one song's .lrc. */ |
| [`Result`](android/app/src/main/java/dev/pulse/player/library/LrcFiles.kt#L85) | class | What a .lrc pass did: lyrics read from files, files written. |
| [`sync`](android/app/src/main/java/dev/pulse/player/library/LrcFiles.kt#L91) |  | Both directions: songs without lyrics pick them up from their .lrc; songs with lyrics but no .lrc get one. Runs after every rescan (so on each app start) and after syncs and lyric batches. |

#### [`library/MusicStore.kt`](android/app/src/main/java/dev/pulse/player/library/MusicStore.kt)

| Name | | What it does |
|---|---|---|
| [`MusicStore`](android/app/src/main/java/dev/pulse/player/library/MusicStore.kt#L17) | class | The public "Music/Pulse" folder: visible in file managers, on a computer and in other music apps. */ |
| [`legacyDir`](android/app/src/main/java/dev/pulse/player/library/MusicStore.kt#L26) |  | Public Music/Pulse folder path on Android 8–9. |
| [`canReadAllAudio`](android/app/src/main/java/dev/pulse/player/library/MusicStore.kt#L28) |  | READ_MEDIA_AUDIO (13+) / READ_EXTERNAL_STORAGE granted? |
| [`canWriteLegacy`](android/app/src/main/java/dev/pulse/player/library/MusicStore.kt#L32) |  | Can write to Music/Pulse (always on 10+, needs permission on 8–9). |
| [`publish`](android/app/src/main/java/dev/pulse/player/library/MusicStore.kt#L36) |  | Moves a finished download into Music/Pulse. Returns the playable URI, or null to keep it private. */ |
| [`Found`](android/app/src/main/java/dev/pulse/player/library/MusicStore.kt#L74) | class | An audio file found in Music/Pulse. |
| [`scanFolder`](android/app/src/main/java/dev/pulse/player/library/MusicStore.kt#L78) |  | MediaStore query for audio in Music/Pulse. |
| [`deleteOwned`](android/app/src/main/java/dev/pulse/player/library/MusicStore.kt#L104) |  | Deletes a file Pulse created. Silently does nothing for files it can't delete. */ |
| [`Presence`](android/app/src/main/java/dev/pulse/player/library/MusicStore.kt#L113) | class | OK / MISSING / UNKNOWN (unknown never deletes anything). |
| [`presence`](android/app/src/main/java/dev/pulse/player/library/MusicStore.kt#L115) |  | Checks whether a URI still opens. |

#### [`library/Removals.kt`](android/app/src/main/java/dev/pulse/player/library/Removals.kt)

| Name | | What it does |
|---|---|---|
| [`Removals`](android/app/src/main/java/dev/pulse/player/library/Removals.kt#L26) | class | Removing songs, so that they stay removed: - Pulse's own files (downloads, songs received by sync) are deleted. - Every removed file is remembered, so the scan when Pulse opens doesn't add it back (a file Pulse can't delete, e.g. one copied in from a computer, stays on the phone but out of the library). - The removal is remembered by song key and passed on in every sync, so your computers remove it too and don't send it back. Removing one of two copies of the same file removes nothing elsewhere. |
| [`forget`](android/app/src/main/java/dev/pulse/player/library/Removals.kt#L36) |  | Drops a key from the removal list (the song was received again on purpose). |
| [`ignored`](android/app/src/main/java/dev/pulse/player/library/Removals.kt#L39) |  | ── files the scan leaves alone ── |
| [`remove`](android/app/src/main/java/dev/pulse/player/library/Removals.kt#L52) |  | record = false when the removal came from another device (it's already on the list). */ |
| [`duplicates`](android/app/src/main/java/dev/pulse/player/library/Removals.kt#L77) |  | Songs that are in the library more than once (see [group]); hashes are worked out (and cached) as needed. */ |
| [`identity`](android/app/src/main/java/dev/pulse/player/library/Removals.kt#L87) |  | (sync key, content hash) of a song, worked out the same way sync does. */ |
| [`DupGroup`](android/app/src/main/java/dev/pulse/player/library/Removals.kt#L94) | class | One song that's in the library several times; the copy to keep comes first. exact: they're all the same file. */ |
| [`group`](android/app/src/main/java/dev/pulse/player/library/Removals.kt#L101) |  | Duplicates: the same file (same content hash), or the same title + artist + length within 2 s (copy suffixes like " (1)" or " 2" ignored, so "Higher 2" pairs with "Higher" only if artist and length match). The best copy (liked, lyrics, cover, plays, no " (1)") is first. |
| [`clean`](android/app/src/main/java/dev/pulse/player/library/Removals.kt#L102) |  | Title or artist for comparing: lower case, no copy suffix, letters and digits only. |
| [`uriOf`](android/app/src/main/java/dev/pulse/player/library/Removals.kt#L123) |  | What to open for a song: its content:// URI, or its legacy private file. |
| [`contentHash`](android/app/src/main/java/dev/pulse/player/library/Removals.kt#L126) |  | The shared content fingerprint (see SyncRules.contentKey), or null if the file can't be read. */ |

#### [`lyrics/Lookup.kt`](android/app/src/main/java/dev/pulse/player/lyrics/Lookup.kt)

| Name | | What it does |
|---|---|---|
| [`Lookup`](android/app/src/main/java/dev/pulse/player/lyrics/Lookup.kt#L17) | class | Finding the real song behind a title. Downloads often come from channels that aren't the artist ("Lofi Beats Channel", "XYZ VEVO"), and titles carry noise ("(Official Video)", "[Lyrics]", "\| 4K"). [plan] turns a title + artist into an ordered list of searches; lyrics and artwork both use it. Same rules and test cases as the desktop and iPhone apps (desktop/test/fixtures/lookup-cases.json). Plain JVM: `get` is injectable for tests. |
| [`Plan`](android/app/src/main/java/dev/pulse/player/lyrics/Lookup.kt#L18) | class | Ordered searches: (title, artist) pairs, then titles on their own. |
| [`Cover`](android/app/src/main/java/dev/pulse/player/lyrics/Lookup.kt#L19) | class | A cover candidate: big image, thumbnail, title, artist, album, source. |
| [`dashIndex`](android/app/src/main/java/dev/pulse/player/lyrics/Lookup.kt#L29) |  | Index of the first " - " (or en/em dash) outside (…)/[…], or -1. */ |
| [`cleanTitle`](android/app/src/main/java/dev/pulse/player/lyrics/Lookup.kt#L43) |  | Title without video noise, features or promo tails. |
| [`cleanArtist`](android/app/src/main/java/dev/pulse/player/lyrics/Lookup.kt#L44) |  | Artist without channel suffixes; empty when unknown. |
| [`plan`](android/app/src/main/java/dev/pulse/player/lyrics/Lookup.kt#L46) |  | The ordered searches for a song (same rules as desktop lookupPlan). |
| [`add`](android/app/src/main/java/dev/pulse/player/lyrics/Lookup.kt#L49) |  | Adds a (title, artist) search to the plan unless it's already there. |
| [`norm`](android/app/src/main/java/dev/pulse/player/lyrics/Lookup.kt#L61) |  | Lower-case, accent-free, punctuation-free text for comparing titles. |
| [`sameTitle`](android/app/src/main/java/dev/pulse/player/lyrics/Lookup.kt#L63) |  | Loose title match: same words, or one contains the other. |
| [`findLyrics`](android/app/src/main/java/dev/pulse/player/lyrics/Lookup.kt#L79) |  | Lyrics following the plan. Network failures throw, so nothing is marked "not found" by mistake. */ |
| [`findArtwork`](android/app/src/main/java/dev/pulse/player/lyrics/Lookup.kt#L103) |  | Up to [limit] cover candidates (Apple Music, then Deezer), best first, one per album. */ |

#### [`lyrics/LrcLib.kt`](android/app/src/main/java/dev/pulse/player/lyrics/LrcLib.kt)

| Name | | What it does |
|---|---|---|
| [`LrcLib`](android/app/src/main/java/dev/pulse/player/lyrics/LrcLib.kt#L4) | class | Lyrics from https://lrclib.net (free, open, no API key, time-synced). The search itself lives in [Lookup]. */ |
| [`Result`](android/app/src/main/java/dev/pulse/player/lyrics/LrcLib.kt#L5) | class | Synced, plain and instrumental flags from LRCLIB. |
| [`find`](android/app/src/main/java/dev/pulse/player/lyrics/LrcLib.kt#L8) |  | Exact match, then "Artist - Title" from the title, then title only with a matching length. */ |

#### [`lyrics/LrcParser.kt`](android/app/src/main/java/dev/pulse/player/lyrics/LrcParser.kt)

| Name | | What it does |
|---|---|---|
| [`LyricLine`](android/app/src/main/java/dev/pulse/player/lyrics/LrcParser.kt#L3) | class | One timed lyric line. |
| [`LrcParser`](android/app/src/main/java/dev/pulse/player/lyrics/LrcParser.kt#L5) | class | LRC parsing and active-line search. |
| [`parse`](android/app/src/main/java/dev/pulse/player/lyrics/LrcParser.kt#L9) |  | LRC text → sorted lines (multiple stamps, fraction digits, offset tag). |
| [`activeIndex`](android/app/src/main/java/dev/pulse/player/lyrics/LrcParser.kt#L26) |  | Index of the line that should be highlighted at [positionMs], or -1 before the first line. */ |

#### [`lyrics/LyricsRepository.kt`](android/app/src/main/java/dev/pulse/player/lyrics/LyricsRepository.kt)

| Name | | What it does |
|---|---|---|
| [`LyricsRepository`](android/app/src/main/java/dev/pulse/player/lyrics/LyricsRepository.kt#L16) | class | Fetches and stores lyrics; batch with 3 in flight and a retry pass. |
| [`Outcome`](android/app/src/main/java/dev/pulse/player/lyrics/LyricsRepository.kt#L18) | class | FOUND / NOT_FOUND / FAILED (network failures never mark a song as "no lyrics"). |
| [`Summary`](android/app/src/main/java/dev/pulse/player/lyrics/LyricsRepository.kt#L19) | class | Counts from a batch. |
| [`fetch`](android/app/src/main/java/dev/pulse/player/lyrics/LyricsRepository.kt#L25) |  | FOUND / NOT_FOUND are saved. FAILED (network) leaves the song untouched so it's retried later, instead of being wrongly marked "no lyrics". |
| [`fetchMissing`](android/app/src/main/java/dev/pulse/player/lyrics/LyricsRepository.kt#L41) |  | Batch: 3 at a time, then one slower second pass for anything that hit a network error. */ |

#### [`lyrics/LyricsWorker.kt`](android/app/src/main/java/dev/pulse/player/lyrics/LyricsWorker.kt)

| Name | | What it does |
|---|---|---|
| [`LyricsWorker`](android/app/src/main/java/dev/pulse/player/lyrics/LyricsWorker.kt#L27) | class | Batch lyrics as a background job: keeps running with the screen off or the app closed, waits for a connection, and retries anything that failed. |
| [`enqueue`](android/app/src/main/java/dev/pulse/player/lyrics/LyricsWorker.kt#L41) |  | [all] = also retry songs previously marked "no lyrics found". */ |
| [`doWork`](android/app/src/main/java/dev/pulse/player/lyrics/LyricsWorker.kt#L51) |  | Runs the batch in the foreground; retries the job while songs failed on the network. |
| [`info`](android/app/src/main/java/dev/pulse/player/lyrics/LyricsWorker.kt#L72) |  | Foreground notification with progress. |

#### [`playback/PlaybackService.kt`](android/app/src/main/java/dev/pulse/player/playback/PlaybackService.kt)

| Name | | What it does |
|---|---|---|
| [`PlaybackService`](android/app/src/main/java/dev/pulse/player/playback/PlaybackService.kt#L13) | class | Background playback + lock-screen / notification / Bluetooth / headset controls, all from Media3. */ |
| [`onCreate`](android/app/src/main/java/dev/pulse/player/playback/PlaybackService.kt#L16) |  | ExoPlayer with audio focus, becoming-noisy pause and a wake lock, wrapped in a MediaSession. |
| [`onGetSession`](android/app/src/main/java/dev/pulse/player/playback/PlaybackService.kt#L37) |  | Hands controllers the session. |
| [`onTaskRemoved`](android/app/src/main/java/dev/pulse/player/playback/PlaybackService.kt#L39) |  | Stops the service when swiped away while paused. |
| [`onDestroy`](android/app/src/main/java/dev/pulse/player/playback/PlaybackService.kt#L44) |  | Releases the player and session. |

#### [`playback/PlayerConnection.kt`](android/app/src/main/java/dev/pulse/player/playback/PlayerConnection.kt)

| Name | | What it does |
|---|---|---|
| [`PlayerState`](android/app/src/main/java/dev/pulse/player/playback/PlayerConnection.kt#L19) | class | What the UI shows about playback. |
| [`PlayerConnection`](android/app/src/main/java/dev/pulse/player/playback/PlayerConnection.kt#L31) | class | UI-side handle to the playback service. All calls are main-thread. */ |
| [`onEvents`](android/app/src/main/java/dev/pulse/player/playback/PlayerConnection.kt#L44) |  | Any player change → republish state. |
| [`publish`](android/app/src/main/java/dev/pulse/player/playback/PlayerConnection.kt#L51) |  | Builds PlayerState and counts a play when a new song starts. |
| [`with`](android/app/src/main/java/dev/pulse/player/playback/PlayerConnection.kt#L67) |  | Runs an action now, or queues it until the controller has connected. |
| [`play`](android/app/src/main/java/dev/pulse/player/playback/PlayerConnection.kt#L73) |  | Sets the queue and starts at an index (optionally shuffled). |
| [`toggle`](android/app/src/main/java/dev/pulse/player/playback/PlayerConnection.kt#L80) |  | Play/pause (restarts a finished queue). |
| [`next`](android/app/src/main/java/dev/pulse/player/playback/PlayerConnection.kt#L81) |  | Next item. |
| [`previous`](android/app/src/main/java/dev/pulse/player/playback/PlayerConnection.kt#L82) |  | restarts track if >3s in, like every good player |
| [`seekTo`](android/app/src/main/java/dev/pulse/player/playback/PlayerConnection.kt#L83) |  | Seek within the song. |
| [`toggleShuffle`](android/app/src/main/java/dev/pulse/player/playback/PlayerConnection.kt#L84) |  | Shuffle on/off. |
| [`cycleRepeat`](android/app/src/main/java/dev/pulse/player/playback/PlayerConnection.kt#L85) |  | off → all → one. |
| [`toMediaItem`](android/app/src/main/java/dev/pulse/player/playback/PlayerConnection.kt#L94) |  | Track → MediaItem (uri + title/artist/artwork). |

#### [`sync/AndroidSyncLocal.kt`](android/app/src/main/java/dev/pulse/player/sync/AndroidSyncLocal.kt)

| Name | | What it does |
|---|---|---|
| [`AndroidSyncLocal`](android/app/src/main/java/dev/pulse/player/sync/AndroidSyncLocal.kt#L22) | class | The phone's library, as the sync engine sees it. */ |
| [`uriOf`](android/app/src/main/java/dev/pulse/player/sync/AndroidSyncLocal.kt#L28) |  | Playable URI of a track. |
| [`info`](android/app/src/main/java/dev/pulse/player/sync/AndroidSyncLocal.kt#L31) |  | (size, extension) without reading the file. */ |
| [`infoAll`](android/app/src/main/java/dev/pulse/player/sync/AndroidSyncLocal.kt#L44) |  | Size and extension of every song in a single MediaStore query. Asking file by file costs two system calls per song, and a sync lists the library several times: seconds of work on a big library even when nothing changed. |
| [`hashOf`](android/app/src/main/java/dev/pulse/player/sync/AndroidSyncLocal.kt#L61) |  | Content fingerprint, cached in the database until the file's size changes. */ |
| [`keyOf`](android/app/src/main/java/dev/pulse/player/sync/AndroidSyncLocal.kt#L68) |  | Cached key, download id, or content hash read through a FileChannel. |
| [`wire`](android/app/src/main/java/dev/pulse/player/sync/AndroidSyncLocal.kt#L75) |  | Track → WireTrack. |
| [`tracks`](android/app/src/main/java/dev/pulse/player/sync/AndroidSyncLocal.kt#L82) |  | Every readable song with its key (hashes once, caches), deduped. |
| [`playlists`](android/app/src/main/java/dev/pulse/player/sync/AndroidSyncLocal.kt#L97) |  | Playlists and tombstones as keys. |
| [`openAudio`](android/app/src/main/java/dev/pulse/player/sync/AndroidSyncLocal.kt#L103) |  | Input stream + length for an upload. |
| [`art`](android/app/src/main/java/dev/pulse/player/sync/AndroidSyncLocal.kt#L110) |  | Cover bytes + MIME (PNG sniffed from the header). |
| [`tempFile`](android/app/src/main/java/dev/pulse/player/sync/AndroidSyncLocal.kt#L116) |  | Temp file in cache/sync. |
| [`saveIncoming`](android/app/src/main/java/dev/pulse/player/sync/AndroidSyncLocal.kt#L119) |  | Publishes a received song to Music/Pulse and inserts it (origin SYNCED). |
| [`removed`](android/app/src/main/java/dev/pulse/player/sync/AndroidSyncLocal.kt#L142) |  | The removal list, minus removals of songs this phone got again since. |
| [`applyRemoved`](android/app/src/main/java/dev/pulse/player/sync/AndroidSyncLocal.kt#L147) |  | Takes the merged removal list and removes the songs it names (unless ours is newer). |
| [`adoptKey`](android/app/src/main/java/dev/pulse/player/sync/AndroidSyncLocal.kt#L158) |  | Uses the other side's key for a song that is the same file. |
| [`keyOf`](android/app/src/main/java/dev/pulse/player/sync/AndroidSyncLocal.kt#L164) |  | Sync key of a library song (after tracks() ran). */ |
| [`attachArt`](android/app/src/main/java/dev/pulse/player/sync/AndroidSyncLocal.kt#L166) |  | Saves cover art uploaded by another phone onto the matching song. |
| [`applyMeta`](android/app/src/main/java/dev/pulse/player/sync/AndroidSyncLocal.kt#L173) |  | Writes merged likes/lyrics. |
| [`applyPlaylists`](android/app/src/main/java/dev/pulse/player/sync/AndroidSyncLocal.kt#L186) |  | Writes merged playlists (keys → local ids). |

#### [`sync/Computers.kt`](android/app/src/main/java/dev/pulse/player/sync/Computers.kt)

| Name | | What it does |
|---|---|---|
| [`PairedComputer`](android/app/src/main/java/dev/pulse/player/sync/Computers.kt#L10) | class | One paired computer ("slot"). A phone can pair with any number of computers; each has its own token, addresses and last result. Plain JVM so the rules are unit-tested. |
| [`use`](android/app/src/main/java/dev/pulse/player/sync/Computers.kt#L22) |  | Makes an address the one in use; the old one stays as an alternative. */ |
| [`addAddress`](android/app/src/main/java/dev/pulse/player/sync/Computers.kt#L27) |  | Adds a typed address as the first alternative. |
| [`removeAddress`](android/app/src/main/java/dev/pulse/player/sync/Computers.kt#L28) |  | Forgets an alternative address. |
| [`learn`](android/app/src/main/java/dev/pulse/player/sync/Computers.kt#L30) |  | Remembers what the computer reported (Tailscale etc.); typed addresses are kept. */ |
| [`toJson`](android/app/src/main/java/dev/pulse/player/sync/Computers.kt#L37) |  | Slot → JSON for SharedPreferences. |
| [`from`](android/app/src/main/java/dev/pulse/player/sync/Computers.kt#L41) |  | JSON → slot. |
| [`listFrom`](android/app/src/main/java/dev/pulse/player/sync/Computers.kt#L46) |  | Reads the saved list of slots (empty on bad data). |
| [`listJson`](android/app/src/main/java/dev/pulse/player/sync/Computers.kt#L49) |  | Writes the list of slots. |
| [`added`](android/app/src/main/java/dev/pulse/player/sync/Computers.kt#L52) |  | Adds a new pairing; pairing again with the same computer (same name) replaces its old slot. */ |

#### [`sync/Discovery.kt`](android/app/src/main/java/dev/pulse/player/sync/Discovery.kt)

| Name | | What it does |
|---|---|---|
| [`Computer`](android/app/src/main/java/dev/pulse/player/sync/Discovery.kt#L13) | class | A discovered computer. |
| [`Discovery`](android/app/src/main/java/dev/pulse/player/sync/Discovery.kt#L19) | class | Finds Pulse on the same Wi-Fi: computers ("_pulse._tcp", the default) or phones hosting a phone-to-phone session (SHARE_TYPE). |
| [`start`](android/app/src/main/java/dev/pulse/player/sync/Discovery.kt#L27) |  | Starts NSD discovery of `_pulse._tcp`. |
| [`onDiscoveryStarted`](android/app/src/main/java/dev/pulse/player/sync/Discovery.kt#L30) |  | NSD callback (unused). |
| [`onDiscoveryStopped`](android/app/src/main/java/dev/pulse/player/sync/Discovery.kt#L31) |  | NSD callback (unused). |
| [`onStartDiscoveryFailed`](android/app/src/main/java/dev/pulse/player/sync/Discovery.kt#L32) |  | Discovery couldn't start. |
| [`onStopDiscoveryFailed`](android/app/src/main/java/dev/pulse/player/sync/Discovery.kt#L33) |  | NSD callback (unused). |
| [`onServiceFound`](android/app/src/main/java/dev/pulse/player/sync/Discovery.kt#L34) |  | Queues a found service for resolution. |
| [`onServiceLost`](android/app/src/main/java/dev/pulse/player/sync/Discovery.kt#L35) |  | Removes a computer that left. |
| [`stop`](android/app/src/main/java/dev/pulse/player/sync/Discovery.kt#L41) |  | Stops discovery. |
| [`next`](android/app/src/main/java/dev/pulse/player/sync/Discovery.kt#L45) |  | Resolves queued services one at a time (older Android allows only one). |
| [`onResolveFailed`](android/app/src/main/java/dev/pulse/player/sync/Discovery.kt#L50) |  | Moves on to the next service. |
| [`onServiceResolved`](android/app/src/main/java/dev/pulse/player/sync/Discovery.kt#L51) |  | Adds the computer with its address and port. |
| [`findOnce`](android/app/src/main/java/dev/pulse/player/sync/Discovery.kt#L67) |  | Used when a paired computer's address changed. */ |
| [`ShareAdvert`](android/app/src/main/java/dev/pulse/player/sync/Discovery.kt#L78) | class | Announces a phone-to-phone session on the Wi-Fi so the other phone finds it. */ |
| [`start`](android/app/src/main/java/dev/pulse/player/sync/Discovery.kt#L81) |  | Starts NSD discovery of `_pulse._tcp`. |
| [`stop`](android/app/src/main/java/dev/pulse/player/sync/Discovery.kt#L93) |  | Stops discovery. |

#### [`sync/PhoneHost.kt`](android/app/src/main/java/dev/pulse/player/sync/PhoneHost.kt)

| Name | | What it does |
|---|---|---|
| [`PhoneHost`](android/app/src/main/java/dev/pulse/player/sync/PhoneHost.kt#L27) | class | A phone hosting a phone-to-phone session: a small HTTP server speaking the same protocol as the desktop hub (hello, pair, manifest, file and art GET/PUT, merge), so the other phone runs its normal SyncEngine against it. One guest per session, a fresh 6-digit code, and it ends when the guest is done. Plain JVM (sockets, no Android APIs): unit-tested against the real engine. MERGE: both phones end up with everything (likes, lyrics, playlists merged; newest wins). SEND: only the chosen songs/playlists go to the guest; it sends nothing back and likes/plays stay separate. |
| [`Mode`](android/app/src/main/java/dev/pulse/player/sync/PhoneHost.kt#L34) | class | Session kind: MERGE (both ways) or SEND (a selection, one way). |
| [`Selection`](android/app/src/main/java/dev/pulse/player/sync/PhoneHost.kt#L35) | class | What a SEND session shares: song keys and playlist ids (their songs are included). |
| [`Event`](android/app/src/main/java/dev/pulse/player/sync/PhoneHost.kt#L36) | class | What the host UI hears: a phone joined, activity text, finished with counts. |
| [`Joined`](android/app/src/main/java/dev/pulse/player/sync/PhoneHost.kt#L37) | class | A phone paired with the session code. |
| [`Activity`](android/app/src/main/java/dev/pulse/player/sync/PhoneHost.kt#L38) | class | Progress text for the host screen. |
| [`Finished`](android/app/src/main/java/dev/pulse/player/sync/PhoneHost.kt#L39) | class | The guest called /done: files received and sent. |
| [`start`](android/app/src/main/java/dev/pulse/player/sync/PhoneHost.kt#L53) |  | Starts listening on every interface; returns the port. */ |
| [`stop`](android/app/src/main/java/dev/pulse/player/sync/PhoneHost.kt#L63) |  | Closes the server socket. |
| [`Req`](android/app/src/main/java/dev/pulse/player/sync/PhoneHost.kt#L66) | class | ── HTTP ── |
| [`readLine`](android/app/src/main/java/dev/pulse/player/sync/PhoneHost.kt#L68) |  | Reads one CRLF-terminated header line from the raw stream. |
| [`handle`](android/app/src/main/java/dev/pulse/player/sync/PhoneHost.kt#L81) |  | One connection, many requests (keep-alive): a new connection per song costs a round trip and a slow start. Requests on different connections run at the same time; only the session's state is locked, not the transfers. |
| [`HttpFail`](android/app/src/main/java/dev/pulse/player/sync/PhoneHost.kt#L102) | class | An error answer with a status code. |
| [`LimitedStream`](android/app/src/main/java/dev/pulse/player/sync/PhoneHost.kt#L103) | class | The request body: reads exactly Content-Length bytes. |
| [`skip`](android/app/src/main/java/dev/pulse/player/sync/PhoneHost.kt#L109) |  | Skips whatever the route left of a request body, so the next request on the connection starts in the right place. |
| [`send`](android/app/src/main/java/dev/pulse/player/sync/PhoneHost.kt#L116) |  | Writes a JSON response. |
| [`sendStream`](android/app/src/main/java/dev/pulse/player/sync/PhoneHost.kt#L121) |  | Streams a file response in 256 KiB chunks. |
| [`bodyJson`](android/app/src/main/java/dev/pulse/player/sync/PhoneHost.kt#L125) |  | Parses a JSON body (64 MiB cap). |
| [`route`](android/app/src/main/java/dev/pulse/player/sync/PhoneHost.kt#L131) |  | ── routes ── |
| [`pair`](android/app/src/main/java/dev/pulse/player/sync/PhoneHost.kt#L173) |  | Checks the session code (8 tries, one guest only) and issues a session token. |
| [`allowed`](android/app/src/main/java/dev/pulse/player/sync/PhoneHost.kt#L186) |  | In a SEND session, only songs in the shared set can be downloaded. |
| [`manifest`](android/app/src/main/java/dev/pulse/player/sync/PhoneHost.kt#L188) |  | This phone's songs and playlists; for SEND only the selection, with likes and plays zeroed. |
| [`receiveFile`](android/app/src/main/java/dev/pulse/player/sync/PhoneHost.kt#L207) |  | PUT /file (MERGE only): streams the song to a temp file, checks its length, adds it to the library. |
| [`receiveArt`](android/app/src/main/java/dev/pulse/player/sync/PhoneHost.kt#L227) |  | PUT /art (MERGE only): attaches cover art to a received song. |
| [`merge`](android/app/src/main/java/dev/pulse/player/sync/PhoneHost.kt#L237) |  | POST /merge: same rules as the hub (newest likes/lyrics, max plays, playlists with tombstones), applied here and returned. |

#### [`sync/SyncApi.kt`](android/app/src/main/java/dev/pulse/player/sync/SyncApi.kt)

| Name | | What it does |
|---|---|---|
| [`SyncError`](android/app/src/main/java/dev/pulse/player/sync/SyncApi.kt#L13) | class | HTTP failure with its status code. |
| [`SyncApi`](android/app/src/main/java/dev/pulse/player/sync/SyncApi.kt#L16) | class | HTTP client for the desktop sync hub (plain JVM: runs in unit tests against the real hub). */ |
| [`url`](android/app/src/main/java/dev/pulse/player/sync/SyncApi.kt#L17) |  | ${if (host.contains(':')) "[$host]" else host}:$port/api/$path") |
| [`open`](android/app/src/main/java/dev/pulse/player/sync/SyncApi.kt#L24) |  | Connections are kept open and reused (no disconnect() after a request that was read to the end): on a slow link a new connection per song costs a round trip, and a cold connection starts slow. |
| [`text`](android/app/src/main/java/dev/pulse/player/sync/SyncApi.kt#L31) |  | The body as text, unzipped if the other side compressed it. */ |
| [`check`](android/app/src/main/java/dev/pulse/player/sync/SyncApi.kt#L37) |  | Throws SyncError for non-2xx (with the hub's message). |
| [`json`](android/app/src/main/java/dev/pulse/player/sync/SyncApi.kt#L44) |  | Reads a JSON response. |
| [`postJson`](android/app/src/main/java/dev/pulse/player/sync/SyncApi.kt#L46) |  | gzip: compress the body (only when the other side said it understands it). */ |
| [`hello`](android/app/src/main/java/dev/pulse/player/sync/SyncApi.kt#L58) |  | Checks that it's Pulse and returns the computer name. |
| [`info`](android/app/src/main/java/dev/pulse/player/sync/SyncApi.kt#L60) |  | The full hello: name, kind ("phone" for a phone hosting a session), mode ("merge" or "send"), features. */ |
| [`done`](android/app/src/main/java/dev/pulse/player/sync/SyncApi.kt#L64) |  | Tells a hosting phone the session is over (it shows the result and closes). */ |
| [`verify`](android/app/src/main/java/dev/pulse/player/sync/SyncApi.kt#L70) |  | Asks the computer to prove it holds this phone's pairing, without sending the token (see the hub's verify()). Returns the computer's name. Lets the phone try any address safely. |
| [`pair`](android/app/src/main/java/dev/pulse/player/sync/SyncApi.kt#L78) |  | Returns (token, computer name). */ |
| [`manifest`](android/app/src/main/java/dev/pulse/player/sync/SyncApi.kt#L82) |  | lite: ask for the song list without lyrics text (hubs that don't know "lite" ignore it and send everything). */ |
| [`download`](android/app/src/main/java/dev/pulse/player/sync/SyncApi.kt#L85) |  | Streams a song to a file. |
| [`downloadArt`](android/app/src/main/java/dev/pulse/player/sync/SyncApi.kt#L89) |  | Streams cover art to a file (false if none). |
| [`upload`](android/app/src/main/java/dev/pulse/player/sync/SyncApi.kt#L95) |  | Streams a song up with its metadata in the X-Pulse-Meta header (fixed-length, no buffering). |
| [`uploadArt`](android/app/src/main/java/dev/pulse/player/sync/SyncApi.kt#L107) |  | artAt: when this cover was chosen (the other side keeps whichever is newest). */ |
| [`merge`](android/app/src/main/java/dev/pulse/player/sync/SyncApi.kt#L115) |  | Sends this phone's likes/lyrics/playlists; the hub keeps the newest of each and returns the result. */ |

#### [`sync/SyncConnect.kt`](android/app/src/main/java/dev/pulse/player/sync/SyncConnect.kt)

| Name | | What it does |
|---|---|---|
| [`SyncConnect`](android/app/src/main/java/dev/pulse/player/sync/SyncConnect.kt#L12) | class | Finds an address where the paired computer answers, trying them all at once (plain JVM: unit-tested against the real hub). Each address must prove it holds this phone's pairing before the token is sent there, so typed-in addresses (Tailscale, a new IP) need no new pairing code. |
| [`find`](android/app/src/main/java/dev/pulse/player/sync/SyncConnect.kt#L14) |  | Returns the endpoint that answered and the computer's name, or null. `paired` is trusted for Pulse 1.1.0 hubs without /verify. */ |

#### [`sync/SyncEngine.kt`](android/app/src/main/java/dev/pulse/player/sync/SyncEngine.kt)

| Name | | What it does |
|---|---|---|
| [`SyncLocal`](android/app/src/main/java/dev/pulse/player/sync/SyncEngine.kt#L15) | class | What the engine needs from the phone's library (Android implementation: AndroidSyncLocal; tests use a fake). */ |
| [`tracks`](android/app/src/main/java/dev/pulse/player/sync/SyncEngine.kt#L17) |  | Every playable song with its sync key and current likes/lyrics. */ |
| [`playlists`](android/app/src/main/java/dev/pulse/player/sync/SyncEngine.kt#L18) |  | SyncLocal: playlists and tombstones. |
| [`openAudio`](android/app/src/main/java/dev/pulse/player/sync/SyncEngine.kt#L19) |  | SyncLocal: open a song for upload. |
| [`art`](android/app/src/main/java/dev/pulse/player/sync/SyncEngine.kt#L20) |  | SyncLocal: cover bytes. |
| [`tempFile`](android/app/src/main/java/dev/pulse/player/sync/SyncEngine.kt#L21) |  | SyncLocal: temp file for a download. |
| [`saveIncoming`](android/app/src/main/java/dev/pulse/player/sync/SyncEngine.kt#L23) |  | Adds a received song (audio + optional art) to the library. */ |
| [`applyMeta`](android/app/src/main/java/dev/pulse/player/sync/SyncEngine.kt#L24) |  | SyncLocal: write merged likes/lyrics. |
| [`applyPlaylists`](android/app/src/main/java/dev/pulse/player/sync/SyncEngine.kt#L25) |  | SyncLocal: write merged playlists. |
| [`attachArt`](android/app/src/main/java/dev/pulse/player/sync/SyncEngine.kt#L27) |  | Sets the cover of a song that is already here (a newer cover from the other side); artAt is when it was chosen. */ |
| [`removed`](android/app/src/main/java/dev/pulse/player/sync/SyncEngine.kt#L29) |  | Songs removed here or learned from other devices (still in force). */ |
| [`applyRemoved`](android/app/src/main/java/dev/pulse/player/sync/SyncEngine.kt#L31) |  | Replaces the removal list with this merged one and removes the songs it names (unless ours was added after). */ |
| [`adoptKey`](android/app/src/main/java/dev/pulse/player/sync/SyncEngine.kt#L33) |  | The same file is known on the other side by another key: use theirs from now on. */ |
| [`SyncProgress`](android/app/src/main/java/dev/pulse/player/sync/SyncEngine.kt#L36) | class | Phase text + counts. |
| [`SyncResult`](android/app/src/main/java/dev/pulse/player/sync/SyncEngine.kt#L37) | class | Received/sent/playlists/failed. |
| [`summary`](android/app/src/main/java/dev/pulse/player/sync/SyncEngine.kt#L42) |  | Human summary of a sync. |
| [`SyncEngine`](android/app/src/main/java/dev/pulse/player/sync/SyncEngine.kt#L62) | class | One sync with a hub: removals, same-file matching, songs (4 at a time), covers, then likes, lyrics and playlists. |
| [`run`](android/app/src/main/java/dev/pulse/player/sync/SyncEngine.kt#L71) |  | receiveOnly: a phone sharing a selection ("send" session): take its songs and playlists, send nothing back, and keep this phone's own likes and play counts. confirmRemovals: songs removed on the other side are not removed from this phone straight away; they're returned in [SyncResult.held] (and neither sent back nor removed) until you choose. Removals made on this phone always go through. |

#### [`sync/SyncPrefs.kt`](android/app/src/main/java/dev/pulse/player/sync/SyncPrefs.kt)

| Name | | What it does |
|---|---|---|
| [`SyncPrefs`](android/app/src/main/java/dev/pulse/player/sync/SyncPrefs.kt#L9) | class | Paired computers (any number) and sync settings. The first computer is the "main" one. Tokens only work for this phone and can be revoked from each computer. |
| [`migrate`](android/app/src/main/java/dev/pulse/player/sync/SyncPrefs.kt#L15) |  | Pulse 1.1 kept one computer in separate keys: turn it into the first slot. */ |
| [`computer`](android/app/src/main/java/dev/pulse/player/sync/SyncPrefs.kt#L30) |  | One slot by id. |
| [`add`](android/app/src/main/java/dev/pulse/player/sync/SyncPrefs.kt#L31) |  | Saves a new pairing (replacing an older slot for the same computer). |
| [`update`](android/app/src/main/java/dev/pulse/player/sync/SyncPrefs.kt#L32) |  | Edits one slot and saves. |
| [`remove`](android/app/src/main/java/dev/pulse/player/sync/SyncPrefs.kt#L33) |  | Unpairs: drops a slot. |
| [`makeMain`](android/app/src/main/java/dev/pulse/player/sync/SyncPrefs.kt#L35) |  | Moves a computer to the top: it's tried first for everything. */ |
| [`HeldRemoval`](android/app/src/main/java/dev/pulse/player/sync/SyncPrefs.kt#L57) | class | A song removed on a computer (`from`) that this phone still has. */ |
| [`toJson`](android/app/src/main/java/dev/pulse/player/sync/SyncPrefs.kt#L58) |  | A held removal as JSON. |
| [`from`](android/app/src/main/java/dev/pulse/player/sync/SyncPrefs.kt#L60) |  | A held removal from JSON. |

#### [`sync/SyncProtocol.kt`](android/app/src/main/java/dev/pulse/player/sync/SyncProtocol.kt)

| Name | | What it does |
|---|---|---|
| [`WireTrack`](android/app/src/main/java/dev/pulse/player/sync/SyncProtocol.kt#L7) | class | One song as the two apps describe it to each other. */ |
| [`toJson`](android/app/src/main/java/dev/pulse/player/sync/SyncProtocol.kt#L23) |  | WireTrack → JSON. |
| [`from`](android/app/src/main/java/dev/pulse/player/sync/SyncProtocol.kt#L33) |  | JSON → WireTrack. |
| [`WirePlaylist`](android/app/src/main/java/dev/pulse/player/sync/SyncProtocol.kt#L44) | class | Playlist in the wire format. |
| [`toJson`](android/app/src/main/java/dev/pulse/player/sync/SyncProtocol.kt#L47) |  | WirePlaylist → JSON. |
| [`from`](android/app/src/main/java/dev/pulse/player/sync/SyncProtocol.kt#L52) |  | JSON → WirePlaylist. |
| [`Endpoint`](android/app/src/main/java/dev/pulse/player/sync/SyncProtocol.kt#L62) | class | One way to reach the computer. kind: lan, tailscale, other (reported by the computer) or null; manual if typed in. */ |
| [`toJson`](android/app/src/main/java/dev/pulse/player/sync/SyncProtocol.kt#L65) |  | WirePlaylist → JSON. |
| [`from`](android/app/src/main/java/dev/pulse/player/sync/SyncProtocol.kt#L67) |  | JSON → Manifest. |
| [`parse`](android/app/src/main/java/dev/pulse/player/sync/SyncProtocol.kt#L69) |  | "100.1.2.3", "pc.tailnet.ts.net:47800", "http://10.0.0.2:47800/" → Endpoint, or null if it isn't an address. */ |
| [`Removal`](android/app/src/main/java/dev/pulse/player/sync/SyncProtocol.kt#L80) | class | A song removed on some device at a time; every device keeps the list so the song doesn't come back. */ |
| [`toJson`](android/app/src/main/java/dev/pulse/player/sync/SyncProtocol.kt#L81) |  | WirePlaylist → JSON. |
| [`from`](android/app/src/main/java/dev/pulse/player/sync/SyncProtocol.kt#L83) |  | JSON → Manifest. |
| [`Manifest`](android/app/src/main/java/dev/pulse/player/sync/SyncProtocol.kt#L88) | class | Computer name, tracks, playlists. |
| [`from`](android/app/src/main/java/dev/pulse/player/sync/SyncProtocol.kt#L96) |  | JSON → Manifest. |

#### [`sync/SyncRules.kt`](android/app/src/main/java/dev/pulse/player/sync/SyncRules.kt)

| Name | | What it does |
|---|---|---|
| [`SyncRules`](android/app/src/main/java/dev/pulse/player/sync/SyncRules.kt#L8) | class | Same rules as the desktop app's syncCore.js (shared test fixtures keep them identical). */ |
| [`contentKey`](android/app/src/main/java/dev/pulse/player/sync/SyncRules.kt#L12) |  | Content fingerprint: whole file if ≤512 KiB, else first+last 256 KiB; then the size as text. */ |
| [`isSourceKey`](android/app/src/main/java/dev/pulse/player/sync/SyncRules.kt#L21) |  | Download id vs content hash. |
| [`hex`](android/app/src/main/java/dev/pulse/player/sync/SyncRules.kt#L23) |  | Bytes → lowercase hex. |
| [`sha256Hex`](android/app/src/main/java/dev/pulse/player/sync/SyncRules.kt#L24) |  | SHA-256 of a string, as hex (the same as the hub's sha256()). |
| [`deviceId`](android/app/src/main/java/dev/pulse/player/sync/SyncRules.kt#L26) |  | Non-secret id the hub uses to find this phone's pairing: first 32 hex of sha256(sha256(token)). */ |
| [`verifyProof`](android/app/src/main/java/dev/pulse/player/sync/SyncRules.kt#L28) |  | What only the real hub (which stores sha256(token)) can answer to a nonce. */ |
| [`mergeMeta`](android/app/src/main/java/dev/pulse/player/sync/SyncRules.kt#L35) |  | Newest wins per field group (same as the hub's mergeMeta); an unstamped "no lyrics" never beats real lyrics. */ |
| [`mergePlaylists`](android/app/src/main/java/dev/pulse/player/sync/SyncRules.kt#L46) |  | Newest change (edit or deletion) wins; deletions stay as tombstones. */ |
| [`mergeRemoved`](android/app/src/main/java/dev/pulse/player/sync/SyncRules.kt#L55) |  | Merges removal lists: newest removal per key, at most 5000, newest first. |
| [`stillRemoved`](android/app/src/main/java/dev/pulse/player/sync/SyncRules.kt#L61) |  | A removal stops counting once that song was added again after it. */ |
| [`idForKey`](android/app/src/main/java/dev/pulse/player/sync/SyncRules.kt#L64) |  | Local id for a song received from the other device. */ |

#### [`sync/SyncWorker.kt`](android/app/src/main/java/dev/pulse/player/sync/SyncWorker.kt)

| Name | | What it does |
|---|---|---|
| [`SyncWorker`](android/app/src/main/java/dev/pulse/player/sync/SyncWorker.kt#L23) | class | Runs one sync in the background (keeps going with the screen off). */ |
| [`enqueue`](android/app/src/main/java/dev/pulse/player/sync/SyncWorker.kt#L32) |  | wifiOnly: automatic syncs wait for Wi-Fi; a tap on "Sync now" goes straight away. */ only: sync just this computer (slot id); otherwise all of them. */ |
| [`doWork`](android/app/src/main/java/dev/pulse/player/sync/SyncWorker.kt#L40) |  | Syncs every paired computer (or one): round 1 visits each, round 2 passes later computers' changes back to earlier ones; saves a summary. |
| [`One`](android/app/src/main/java/dev/pulse/player/sync/SyncWorker.kt#L86) | class | Result of syncing one computer: ok (with counts) or failed (with a message). |
| [`syncOne`](android/app/src/main/java/dev/pulse/player/sync/SyncWorker.kt#L89) |  | Finds the computer on any of its addresses and runs one sync with it. */ |
| [`fail1`](android/app/src/main/java/dev/pulse/player/sync/SyncWorker.kt#L117) |  | Records a computer's failure on its slot. |
| [`askAboutRemovals`](android/app/src/main/java/dev/pulse/player/sync/SyncWorker.kt#L123) |  | "3 songs were removed on Pulse on Laptop": tapping opens Pulse, which asks remove or keep. */ |
| [`notify`](android/app/src/main/java/dev/pulse/player/sync/SyncWorker.kt#L135) |  | Updates the foreground notification. |
| [`info`](android/app/src/main/java/dev/pulse/player/sync/SyncWorker.kt#L139) |  | Foreground notification with progress. |

#### [`ui/Components.kt`](android/app/src/main/java/dev/pulse/player/ui/Components.kt)

| Name | | What it does |
|---|---|---|
| [`Artwork`](android/app/src/main/java/dev/pulse/player/ui/Components.kt#L25) |  | Cover art with a gradient + note fallback (Coil). |
| [`formatTime`](android/app/src/main/java/dev/pulse/player/ui/Components.kt#L45) |  | m:ss / h:mm:ss. |

#### [`ui/CoverDialog.kt`](android/app/src/main/java/dev/pulse/player/ui/CoverDialog.kt)

| Name | | What it does |
|---|---|---|
| [`CoverDialog`](android/app/src/main/java/dev/pulse/player/ui/CoverDialog.kt#L30) |  | Cover art picker: covers found online (Apple Music, Deezer), or an image from the phone. */ |

#### [`ui/DuplicatesDialog.kt`](android/app/src/main/java/dev/pulse/player/ui/DuplicatesDialog.kt)

| Name | | What it does |
|---|---|---|
| [`DuplicatesDialog`](android/app/src/main/java/dev/pulse/player/ui/DuplicatesDialog.kt#L18) |  | Songs that are in the library more than once. The best copy of each is kept; ticked ones are removed (here and, by sync, everywhere). */ |

#### [`ui/HeldRemovalsDialog.kt`](android/app/src/main/java/dev/pulse/player/ui/HeldRemovalsDialog.kt)

| Name | | What it does |
|---|---|---|
| [`HeldRemovalsDialog`](android/app/src/main/java/dev/pulse/player/ui/HeldRemovalsDialog.kt#L20) |  | A computer removed songs this phone still has: remove them here too, or keep them (they're sent back on the next sync). Nothing is removed from the phone until you choose. Songs you remove on the phone don't ask. |

#### [`ui/LibraryScreen.kt`](android/app/src/main/java/dev/pulse/player/ui/LibraryScreen.kt)

| Name | | What it does |
|---|---|---|
| [`LibraryScreen`](android/app/src/main/java/dev/pulse/player/ui/LibraryScreen.kt#L38) |  | Library list: header menu, filter, tabs (songs / liked / playlists), downloads, songs. |
| [`withAudioAccess`](android/app/src/main/java/dev/pulse/player/ui/LibraryScreen.kt#L64) |  | Requests READ_MEDIA_AUDIO (or storage on older Android) before an import, then continues either way. |
| [`SectionLabel`](android/app/src/main/java/dev/pulse/player/ui/LibraryScreen.kt#L262) |  | Small upper-case section heading. |
| [`TrackRow`](android/app/src/main/java/dev/pulse/player/ui/LibraryScreen.kt#L268) |  | One song row with like/lyrics badges and its menu (like, add to playlist, move, remove, lyrics, delete). |
| [`DownloadRow`](android/app/src/main/java/dev/pulse/player/ui/LibraryScreen.kt#L339) |  | One download with status, progress and cancel/dismiss. |
| [`EmptyState`](android/app/src/main/java/dev/pulse/player/ui/LibraryScreen.kt#L374) |  | Empty library / no-match message. |
| [`StorageInfoDialog`](android/app/src/main/java/dev/pulse/player/ui/LibraryScreen.kt#L396) |  | "Where are my songs?" explanation with a rescan button. |
| [`UpdateCard`](android/app/src/main/java/dev/pulse/player/ui/LibraryScreen.kt#L422) |  | A new version is out: what's new, and one tap to download and install it. */ |

#### [`ui/LibraryViewModel.kt`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt)

| Name | | What it does |
|---|---|---|
| [`SearchUi`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L39) | class | Online search screen state. |
| [`DownloadUi`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L48) | class | A download as shown in the list (from WorkManager progress/output). |
| [`LibraryViewModel`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L57) | class | State and actions for the library, search, downloads, lyrics, import, playlists and likes. |
| [`checkForUpdate`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L70) |  | Checks latest.json (quietly every 12 h, or now from the menu). |
| [`installUpdate`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L71) |  | Asks for the "install apps" permission if needed, then downloads and installs the update. |
| [`grantLrc`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L78) |  | Saves the picked Music/Pulse folder for .lrc files and writes/reads them right away. |
| [`lrcAsked`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L90) |  | Remembers that the one-time .lrc folder question was answered. |
| [`stopLrc`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L91) |  | Stops writing .lrc files. |
| [`openCover`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L100) |  | Opens the cover picker for a song and searches online. |
| [`closeCover`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L106) |  | Closes the cover picker. |
| [`applyCover`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L107) |  | Downloads the chosen online cover and saves it. |
| [`pickCover`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L114) |  | Saves an image picked from the phone as the cover. |
| [`refreshHeld`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L125) |  | Reloads the songs a computer removed that wait for remove or keep. |
| [`removeHeld`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L127) |  | Remove them here too (and remember it, like any removal). */ |
| [`keepHeld`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L137) |  | Keep them: they count as added again, and the next sync sends them back to the computer. */ |
| [`laterHeld`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L147) |  | asked again after the next sync or when Pulse opens |
| [`findDuplicates`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L152) |  | Looks for songs that are in the library twice and opens the duplicates dialog. |
| [`closeDuplicates`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L161) |  | Closes the duplicates dialog. |
| [`removeDuplicates`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L162) |  | Removes the ticked copies (a normal removal, so other devices follow). |
| [`findMissingCovers`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L171) |  | Finds covers for every song without one, with progress in the header. |
| [`searchOnline`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L220) |  | Runs a YouTube/SoundCloud search (cancels the previous one). |
| [`setSearchQuery`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L242) |  | Updates the query text. |
| [`download`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L244) |  | Queues a search hit for download. |
| [`observeTrack`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L250) |  | Flow of one track (for the player screen). |
| [`Tab`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L253) | class | ── Liked songs + playlists ── |
| [`playlistTracks`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L259) |  | Flow of a playlist and its tracks in order. |
| [`toggleLike`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L265) |  | Flips liked and stamps `likedAt`. |
| [`createPlaylist`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L267) |  | Creates a playlist (optionally with songs, optionally opening it). |
| [`addToPlaylist`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L273) |  | Adds songs not already present. |
| [`removeFromPlaylist`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L279) |  | Removes one song from a playlist. |
| [`movePlaylistItem`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L283) |  | Moves a song up/down within a playlist. |
| [`renamePlaylist`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L288) |  | Renames a playlist. |
| [`deletePlaylist`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L293) |  | Kept as a tombstone so the deletion reaches your computer on the next sync. */ |
| [`submit`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L301) |  | Accepts raw pasted/shared text; pulls the first URL out of it. */ |
| [`play`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L309) |  | Plays a list from an index. |
| [`shuffleAll`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L310) |  | Shuffles the whole library. |
| [`fetchLyrics`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L315) |  | Looks up one song's lyrics now and reports the outcome. |
| [`fetchAllLyrics`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L333) |  | Runs as a background job; progress + result come back through WorkManager. */ |
| [`delete`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L377) |  | Pulse's own files are deleted, others only leave the library; either way the song stays removed (rescans, sync). */ |
| [`importFiles`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L381) |  | Imports picked documents. |
| [`importFolder`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L382) |  | Imports a picked folder tree. |
| [`rescan`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L383) |  | Rescans Music/Pulse and imported folders. |
| [`cancelDownload`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L392) |  | Cancels a download job. |
| [`clearFailed`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L393) |  | Clears finished/failed jobs. |
| [`updateEngine`](android/app/src/main/java/dev/pulse/player/ui/LibraryViewModel.kt#L396) |  | Sites change constantly; updating yt-dlp in-app fixes most "download failed" errors. */ |

#### [`ui/NowPlaying.kt`](android/app/src/main/java/dev/pulse/player/ui/NowPlaying.kt)

| Name | | What it does |
|---|---|---|
| [`rememberPosition`](android/app/src/main/java/dev/pulse/player/ui/NowPlaying.kt#L61) |  | Polls the controller's (interpolated) position; fast while playing, slow while paused. */ |
| [`MiniPlayer`](android/app/src/main/java/dev/pulse/player/ui/NowPlaying.kt#L75) |  | Bottom bar: art, title, progress, play/pause, next. |
| [`NowPlayingScreen`](android/app/src/main/java/dev/pulse/player/ui/NowPlaying.kt#L108) |  | Full-screen player: blurred art background, like, lyrics toggle, seek bar, controls. A Surface blocks taps behind it. |
| [`LyricsPane`](android/app/src/main/java/dev/pulse/player/ui/NowPlaying.kt#L229) |  | Synced lyrics, plain lyrics, or a "find lyrics" prompt. |
| [`SyncedLyrics`](android/app/src/main/java/dev/pulse/player/ui/NowPlaying.kt#L253) |  | Auto-scrolling highlighted lyrics (pauses 3 s after the user scrolls; tap a line to seek). |
| [`AddLinkSheet`](android/app/src/main/java/dev/pulse/player/ui/NowPlaying.kt#L310) |  | Bottom sheet for pasting a link (pre-filled from the clipboard). |

#### [`ui/Playlists.kt`](android/app/src/main/java/dev/pulse/player/ui/Playlists.kt)

| Name | | What it does |
|---|---|---|
| [`LibraryTabs`](android/app/src/main/java/dev/pulse/player/ui/Playlists.kt#L27) |  | Songs / Liked / Playlists chips. |
| [`PlaylistRow`](android/app/src/main/java/dev/pulse/player/ui/Playlists.kt#L35) |  | Playlist entry with cover and count. |
| [`NameDialog`](android/app/src/main/java/dev/pulse/player/ui/Playlists.kt#L54) |  | Name entry for new / renamed playlists. */ |
| [`AddToPlaylistDialog`](android/app/src/main/java/dev/pulse/player/ui/Playlists.kt#L66) |  | Pick a playlist (or create one) for a song. |
| [`PlaylistScreen`](android/app/src/main/java/dev/pulse/player/ui/Playlists.kt#L91) |  | Playlist page: play, shuffle, rename, delete, reorder, remove. |

#### [`ui/SearchScreen.kt`](android/app/src/main/java/dev/pulse/player/ui/SearchScreen.kt)

| Name | | What it does |
|---|---|---|
| [`SearchScreen`](android/app/src/main/java/dev/pulse/player/ui/SearchScreen.kt#L37) |  | Online search page. |
| [`submit`](android/app/src/main/java/dev/pulse/player/ui/SearchScreen.kt#L46) |  | Hides the keyboard and searches. |
| [`RowState`](android/app/src/main/java/dev/pulse/player/ui/SearchScreen.kt#L132) | class | idle / queued / in library. |
| [`Centered`](android/app/src/main/java/dev/pulse/player/ui/SearchScreen.kt#L135) |  | Centered column helper. |
| [`ResultRow`](android/app/src/main/java/dev/pulse/player/ui/SearchScreen.kt#L143) |  | One search result with its download button state. |

#### [`ui/ShareScreen.kt`](android/app/src/main/java/dev/pulse/player/ui/ShareScreen.kt)

| Name | | What it does |
|---|---|---|
| [`ShareState`](android/app/src/main/java/dev/pulse/player/ui/ShareScreen.kt#L46) | class | Phone-to-phone screen state: idle, starting, hosting (code, guest, activity), joining (progress), finished. |
| [`Idle`](android/app/src/main/java/dev/pulse/player/ui/ShareScreen.kt#L47) | class | Choosing host or join. |
| [`Starting`](android/app/src/main/java/dev/pulse/player/ui/ShareScreen.kt#L48) | class | Starting the host server. |
| [`Hosting`](android/app/src/main/java/dev/pulse/player/ui/ShareScreen.kt#L49) | class | Showing the code; waiting for or serving the other phone. |
| [`Joining`](android/app/src/main/java/dev/pulse/player/ui/ShareScreen.kt#L50) | class | Syncing with a hosting phone. |
| [`Finished`](android/app/src/main/java/dev/pulse/player/ui/ShareScreen.kt#L51) | class | The result line. |
| [`ShareViewModel`](android/app/src/main/java/dev/pulse/player/ui/ShareScreen.kt#L55) | class | Phone-to-phone: host a one-time session (merge everything, or send a selection) or join one. */ |
| [`startDiscovery`](android/app/src/main/java/dev/pulse/player/ui/ShareScreen.kt#L68) |  | Looks for phones hosting a session (`_pulse-share._tcp`). |
| [`host`](android/app/src/main/java/dev/pulse/player/ui/ShareScreen.kt#L70) |  | Starts a PhoneHost on AndroidSyncLocal (selection mapped from track ids to sync keys) and announces it with NSD. |
| [`stopHost`](android/app/src/main/java/dev/pulse/player/ui/ShareScreen.kt#L95) |  | Stops the server and the announcement. |
| [`reset`](android/app/src/main/java/dev/pulse/player/ui/ShareScreen.kt#L96) |  | Back to the start. |
| [`onCleared`](android/app/src/main/java/dev/pulse/player/ui/ShareScreen.kt#L121) |  | Stops hosting and discovery when the screen goes away. |
| [`localAddresses`](android/app/src/main/java/dev/pulse/player/ui/ShareScreen.kt#L123) |  | This phone's IPv4 addresses, shown for manual joining. |
| [`ShareScreen`](android/app/src/main/java/dev/pulse/player/ui/ShareScreen.kt#L130) |  | Phone to phone: host (merge or send a selection) or join a nearby phone; keeps the screen on during a session. |
| [`Choice`](android/app/src/main/java/dev/pulse/player/ui/ShareScreen.kt#L216) |  | A big host option row. |
| [`SelectionPicker`](android/app/src/main/java/dev/pulse/player/ui/ShareScreen.kt#L224) |  | Pick playlists and songs to send (songs in picked playlists are included automatically). |
| [`PickRow`](android/app/src/main/java/dev/pulse/player/ui/ShareScreen.kt#L259) |  | A checkbox row in the picker. |
| [`JoinDialog`](android/app/src/main/java/dev/pulse/player/ui/ShareScreen.kt#L268) |  | Type the code shown on the hosting phone. |
| [`ShareManualDialog`](android/app/src/main/java/dev/pulse/player/ui/ShareScreen.kt#L297) |  | Type a hosting phone's address:port when discovery doesn't find it. |

#### [`ui/SyncScreen.kt`](android/app/src/main/java/dev/pulse/player/ui/SyncScreen.kt)

| Name | | What it does |
|---|---|---|
| [`SyncUi`](android/app/src/main/java/dev/pulse/player/ui/SyncScreen.kt#L43) | class | Sync job state for the screen. |
| [`SyncViewModel`](android/app/src/main/java/dev/pulse/player/ui/SyncScreen.kt#L45) | class | Paired computers, pairing more, discovery, sync job progress, addresses and preferences. |
| [`reload`](android/app/src/main/java/dev/pulse/player/ui/SyncScreen.kt#L55) |  | Re-reads slots and the last summary after a sync. |
| [`startDiscovery`](android/app/src/main/java/dev/pulse/player/ui/SyncScreen.kt#L66) |  | Starts looking for computers over mDNS. |
| [`onCleared`](android/app/src/main/java/dev/pulse/player/ui/SyncScreen.kt#L67) |  | Stops discovery. |
| [`pair`](android/app/src/main/java/dev/pulse/player/ui/SyncScreen.kt#L70) |  | Returns an error message, or null on success (then syncs with the new computer). */ |
| [`syncAll`](android/app/src/main/java/dev/pulse/player/ui/SyncScreen.kt#L81) |  | Syncs with every paired computer. |
| [`syncOne`](android/app/src/main/java/dev/pulse/player/ui/SyncScreen.kt#L82) |  | Syncs with one computer. |
| [`unpair`](android/app/src/main/java/dev/pulse/player/ui/SyncScreen.kt#L83) |  | Forgets one computer. |
| [`makeMain`](android/app/src/main/java/dev/pulse/player/ui/SyncScreen.kt#L84) |  | Moves a computer to the top. |
| [`addAddress`](android/app/src/main/java/dev/pulse/player/ui/SyncScreen.kt#L87) |  | Adds an address (Tailscale IP or name, a new IP…) and checks it right away. No pairing code: the computer must prove itself. */ |
| [`removeAddress`](android/app/src/main/java/dev/pulse/player/ui/SyncScreen.kt#L98) |  | Removes an alternative address and refreshes the list. |
| [`setAuto`](android/app/src/main/java/dev/pulse/player/ui/SyncScreen.kt#L99) |  | Toggles automatic sync on launch. |
| [`setAutoData`](android/app/src/main/java/dev/pulse/player/ui/SyncScreen.kt#L101) |  | Turns automatic syncs on mobile data on or off. |
| [`SyncScreen`](android/app/src/main/java/dev/pulse/player/ui/SyncScreen.kt#L105) |  | Sync all, one card per computer, pair another, auto-sync, and the way into Phone to phone. Unpaired: instructions, discovered computers, manual address. |
| [`ComputerCard`](android/app/src/main/java/dev/pulse/player/ui/SyncScreen.kt#L220) |  | One paired computer: status, last result, and (expanded) addresses, sync just this one, make main, unpair. |
| [`CodeDialog`](android/app/src/main/java/dev/pulse/player/ui/SyncScreen.kt#L267) |  | 6-digit code entry; pairs and starts the first sync. |
| [`AddressDialog`](android/app/src/main/java/dev/pulse/player/ui/SyncScreen.kt#L298) |  | Dialog for typing an extra address (Tailscale IP/name or host:port). |
| [`ManualDialog`](android/app/src/main/java/dev/pulse/player/ui/SyncScreen.kt#L319) |  | host:port entry when discovery doesn't find the computer. |

#### [`ui/theme/Theme.kt`](android/app/src/main/java/dev/pulse/player/ui/theme/Theme.kt)

| Name | | What it does |
|---|---|---|
| [`PulseTheme`](android/app/src/main/java/dev/pulse/player/ui/theme/Theme.kt#L44) |  | Dark Material 3 colour scheme and type scale. |

#### [`update/Updater.kt`](android/app/src/main/java/dev/pulse/player/update/Updater.kt)

| Name | | What it does |
|---|---|---|
| [`Updater`](android/app/src/main/java/dev/pulse/player/update/Updater.kt#L27) | class | Updates for the Android app: checks latest.json (at most every 12 hours), downloads the APK for this phone, verifies it, and hands it to Android's installer. The library, likes and lyrics stay: it's an in-place update, which needs every release signed with the same key (see the release workflow's signing secrets). |
| [`State`](android/app/src/main/java/dev/pulse/player/update/Updater.kt#L28) | class | Update card state: idle, available, downloading (progress), installing, failed. |
| [`Idle`](android/app/src/main/java/dev/pulse/player/update/Updater.kt#L29) | class | Up to date (or dismissed). |
| [`Available`](android/app/src/main/java/dev/pulse/player/update/Updater.kt#L30) | class | A newer version is out. |
| [`Downloading`](android/app/src/main/java/dev/pulse/player/update/Updater.kt#L31) | class | Downloading the APK. |
| [`Installing`](android/app/src/main/java/dev/pulse/player/update/Updater.kt#L32) | class | Handed to Android's installer. |
| [`Failed`](android/app/src/main/java/dev/pulse/player/update/Updater.kt#L33) | class | Something went wrong (e.g. signed with a different key); says what to do. |
| [`check`](android/app/src/main/java/dev/pulse/player/update/Updater.kt#L39) |  | Checks latest.json; quiet checks happen at most every 12 hours. */ |
| [`later`](android/app/src/main/java/dev/pulse/player/update/Updater.kt#L52) |  | Hides this version's card. |
| [`canInstall`](android/app/src/main/java/dev/pulse/player/update/Updater.kt#L55) |  | Android asks once whether Pulse may install apps; this opens that switch. */ |
| [`openInstallPermission`](android/app/src/main/java/dev/pulse/player/update/Updater.kt#L56) |  | Opens Android's "install unknown apps" switch for Pulse. |
| [`install`](android/app/src/main/java/dev/pulse/player/update/Updater.kt#L61) |  | Downloads, verifies and installs the update (Android shows its own confirmation). */ |
| [`commit`](android/app/src/main/java/dev/pulse/player/update/Updater.kt#L84) |  | Writes the APK into a PackageInstaller session and commits it; a receiver shows Android's confirmation and reports failures. |
| [`openPage`](android/app/src/main/java/dev/pulse/player/update/Updater.kt#L121) |  | Opens the release page in the browser. |

#### [`update/Updates.kt`](android/app/src/main/java/dev/pulse/player/update/Updates.kt)

| Name | | What it does |
|---|---|---|
| [`Updates`](android/app/src/main/java/dev/pulse/player/update/Updates.kt#L13) | class | The plain parts of updating (unit-tested on the JVM): reading latest.json, comparing versions, picking the APK for this phone's CPU, and checking a download against the release checksum. |
| [`Asset`](android/app/src/main/java/dev/pulse/player/update/Updates.kt#L18) | class | A release file: name, URL, size, SHA-256. |
| [`Release`](android/app/src/main/java/dev/pulse/player/update/Updates.kt#L19) | class | What latest.json says: version, notes, page, and the APK for this phone. |
| [`compare`](android/app/src/main/java/dev/pulse/player/update/Updates.kt#L22) |  | 1 if a > b, -1 if a < b, 0 if equal ("1.10.0" > "1.9.2"; a pre-release is older than its release). */ |
| [`parse`](android/app/src/main/java/dev/pulse/player/update/Updates.kt#L23) |  | latest.json → Release, picking the APK for the first ABI this phone supports. |
| [`parse`](android/app/src/main/java/dev/pulse/player/update/Updates.kt#L33) |  | The release's APK for the first ABI this phone supports (e.g. arm64-v8a), or null. */ |
| [`saveVerified`](android/app/src/main/java/dev/pulse/player/update/Updates.kt#L43) |  | Copies [input] to [dest] with progress, then checks size and SHA-256. Throws if they don't match. */ |

### iPhone

#### [`Core/Demo.swift`](ios/Pulse/Core/Demo.swift)

| Name | | What it does |
|---|---|---|
| [`Demo`](ios/Pulse/Core/Demo.swift#L5) | class | `-demo` launch argument: a throwaway library with three generated tones (UI tests, screenshots). |
| [`seed`](ios/Pulse/Core/Demo.swift#L14) |  | Adds three generated songs (one liked, one with synced lyrics) and a playlist. |
| [`cover`](ios/Pulse/Core/Demo.swift#L35) |  | A generated cover: gradient with rings. |
| [`wav`](ios/Pulse/Core/Demo.swift#L52) |  | 16-bit mono PCM sine wave, gently faded. |

#### [`Core/Importer.swift`](ios/Pulse/Core/Importer.swift)

| Name | | What it does |
|---|---|---|
| [`Importer`](ios/Pulse/Core/Importer.swift#L7) | class | Brings audio into the library: files picked in the Files app, shared to Pulse, or dropped into the Pulse folder. |
| [`Report`](ios/Pulse/Core/Importer.swift#L13) | class | What an import did: songs added, lyric files attached, files skipped. |
| [`importFiles`](ios/Pulse/Core/Importer.swift#L23) |  | Copies picked files into the Pulse folder and adds them. `.lrc` files attach to the song with the same name. |
| [`scanFolder`](ios/Pulse/Core/Importer.swift#L51) |  | Picks up songs dropped into the Pulse folder (Files app, Finder/iTunes file sharing). |
| [`add`](ios/Pulse/Core/Importer.swift#L66) |  | Reads tags + artwork for a file already in the Pulse folder and adds it. |
| [`splitName`](ios/Pulse/Core/Importer.swift#L98) |  | "Artist - Title" from a file name (the dash must be outside brackets). |
| [`apply`](ios/Pulse/Core/Importer.swift#L115) |  | Stores LRC text as synced lyrics, or as plain text when it has no timestamps. |
| [`attachLrc`](ios/Pulse/Core/Importer.swift#L120) |  | Attaches an .lrc file to the song with the same file name. |

#### [`Core/Library.swift`](ios/Pulse/Core/Library.swift)

| Name | | What it does |
|---|---|---|
| [`Library`](ios/Pulse/Core/Library.swift#L7) | class | The library: tracks + playlists in one JSON file (atomic writes), audio in Documents/Pulse. |
| [`Saved`](ios/Pulse/Core/Library.swift#L31) | class | The on-disk shape of library.json. |
| [`load`](ios/Pulse/Core/Library.swift#L33) |  | Reads library.json; an unreadable file is moved aside rather than overwritten. |
| [`changed`](ios/Pulse/Core/Library.swift#L43) |  | Debounced (300 ms) atomic save. |
| [`flush`](ios/Pulse/Core/Library.swift#L54) |  | Saves immediately (on background, after a sync). |
| [`reindex`](ios/Pulse/Core/Library.swift#L58) |  | Rebuilds the id → index lookup after a change. |
| [`track`](ios/Pulse/Core/Library.swift#L61) |  | MARK: tracks |
| [`url`](ios/Pulse/Core/Library.swift#L62) |  | Full path of a song's audio file. |
| [`artURL`](ios/Pulse/Core/Library.swift#L63) |  | Full path of a song's cover art, if any. |
| [`upsert`](ios/Pulse/Core/Library.swift#L65) |  | Adds a song (newest first) or replaces it by id. |
| [`update`](ios/Pulse/Core/Library.swift#L69) |  | Edits one song in place and saves. |
| [`toggleLike`](ios/Pulse/Core/Library.swift#L73) |  | Likes/unlikes and stamps `likedAt` so the newest choice wins in a sync. |
| [`countPlay`](ios/Pulse/Core/Library.swift#L74) |  | Adds one play. |
| [`remove`](ios/Pulse/Core/Library.swift#L79) |  | Deletes the song and its file (everything in Pulse's folder belongs to Pulse) and drops it from playlists. record: also remember the removal so other devices remove it and don't send it back (off when the removal came from another device). Removing one of two copies of the same file removes nothing elsewhere. |
| [`touchAdded`](ios/Pulse/Core/Library.swift#L112) |  | "Keep" for songs removed elsewhere: they count as added again now, so the next sync sends them back. |
| [`setRemoved`](ios/Pulse/Core/Library.swift#L117) |  | Replaces the removal list (after a sync merged it). |
| [`forgetRemoval`](ios/Pulse/Core/Library.swift#L118) |  | Drops a key from the removal list (the song was received again on purpose). |
| [`contentHash`](ios/Pulse/Core/Library.swift#L121) |  | Content fingerprint of a song's file (worked out off the main thread, cached until the file's size changes). |
| [`playlist`](ios/Pulse/Core/Library.swift#L133) |  | MARK: playlists |
| [`tracks`](ios/Pulse/Core/Library.swift#L134) |  | The songs of a playlist, in order (missing ones skipped). |
| [`createPlaylist`](ios/Pulse/Core/Library.swift#L136) |  | Makes a playlist (default name "Playlist N"). |
| [`editPlaylist`](ios/Pulse/Core/Library.swift#L140) |  | Edits a playlist and stamps `updatedAt`. |
| [`add`](ios/Pulse/Core/Library.swift#L145) |  | Returns how many songs were new to the playlist. |
| [`deletePlaylist`](ios/Pulse/Core/Library.swift#L150) |  | Turns a playlist into a tombstone (`deletedAt`) so the deletion syncs. |
| [`setSyncKey`](ios/Pulse/Core/Library.swift#L156) |  | MARK: sync helpers (used by IOSSyncLocal) |
| [`putPlaylist`](ios/Pulse/Core/Library.swift#L157) |  | Inserts or replaces a playlist exactly as given (used when applying a sync). |
| [`uniqueFileName`](ios/Pulse/Core/Library.swift#L163) |  | A unique, filesystem-safe "Artist - Title.ext" in the Pulse folder. |
| [`writeLrc`](ios/Pulse/Core/Library.swift#L175) |  | MARK: lyrics files Keeps a .lrc next to the song in the Pulse folder (visible in the Files app; read back if the library is ever rebuilt). |
| [`imageExt`](ios/Pulse/Core/Library.swift#L182) |  | MARK: cover art |
| [`setArt`](ios/Pulse/Core/Library.swift#L190) |  | Saves image data as a song's cover (new file each time, so nothing shows a stale image) and stamps artAt. |
| [`artImage`](ios/Pulse/Core/Library.swift#L203) |  | Loads a song's cover art, cached in memory. |

#### [`Core/Lookup.swift`](ios/Pulse/Core/Lookup.swift)

| Name | | What it does |
|---|---|---|
| [`Lookup`](ios/Pulse/Core/Lookup.swift#L7) | class | Finding the real song behind a title. Downloads often come from channels that aren't the artist ("Lofi Beats Channel", "XYZ VEVO"), and titles carry noise ("(Official Video)", "[Lyrics]", "\| 4K"). `plan` turns a title + artist into an ordered list of searches; lyrics and artwork both use it. Same rules and test cases as the desktop and Android apps (desktop/test/fixtures/lookup-cases.json). |
| [`Plan`](ios/Pulse/Core/Lookup.swift#L8) | class | Ordered searches: [title, artist] pairs, then titles on their own. |
| [`Cover`](ios/Pulse/Core/Lookup.swift#L9) | class | A cover candidate: big image, thumbnail, title, artist, album, source. |
| [`dashIndex`](ios/Pulse/Core/Lookup.swift#L31) |  | Index of the first " - " (or en/em dash) outside (…)/[…], or nil. |
| [`cleanTitle`](ios/Pulse/Core/Lookup.swift#L44) |  | Title without video noise, features or promo tails. |
| [`cleanArtist`](ios/Pulse/Core/Lookup.swift#L45) |  | Artist without channel suffixes; empty when unknown. |
| [`plan`](ios/Pulse/Core/Lookup.swift#L47) |  | The ordered searches for a song (same rules as desktop lookupPlan). |
| [`add`](ios/Pulse/Core/Lookup.swift#L50) |  | Adds a [title, artist] search to the plan unless it's already there. |
| [`norm`](ios/Pulse/Core/Lookup.swift#L64) |  | Lower-case, accent-free, punctuation-free text for comparing titles. |
| [`sameTitle`](ios/Pulse/Core/Lookup.swift#L68) |  | Loose title match: same words, or one contains the other. |
| [`Rec`](ios/Pulse/Core/Lookup.swift#L75) | class | MARK: lyrics (LRCLIB) |
| [`url`](ios/Pulse/Core/Lookup.swift#L80) |  | Builds a URL with query items. |
| [`findLyrics`](ios/Pulse/Core/Lookup.swift#L86) |  | Lyrics following the plan. Network failures throw, so nothing is marked "not found" by mistake. |
| [`Itunes`](ios/Pulse/Core/Lookup.swift#L110) | class | MARK: artwork (Apple Music, then Deezer) |
| [`Deezer`](ios/Pulse/Core/Lookup.swift#L111) | class | Deezer search response. |
| [`findArtwork`](ios/Pulse/Core/Lookup.swift#L114) |  | Up to `limit` cover candidates, best first, one per album. |

#### [`Core/Lyrics.swift`](ios/Pulse/Core/Lyrics.swift)

| Name | | What it does |
|---|---|---|
| [`LyricLine`](ios/Pulse/Core/Lyrics.swift#L3) | class | One timed lyric line (ms, text). |
| [`Lrc`](ios/Pulse/Core/Lyrics.swift#L6) | class | LRC parsing: same behaviour (and test cases) as the Android and desktop apps. |
| [`parse`](ios/Pulse/Core/Lyrics.swift#L10) |  | Parses LRC text into timed lines: several stamps per line, 1–3 digit fractions, `[offset:]` tag. |
| [`activeIndex`](ios/Pulse/Core/Lyrics.swift#L35) |  | Last line whose time ≤ position, or -1 before the first line. |
| [`LrcLib`](ios/Pulse/Core/Lyrics.swift#L44) | class | LRCLIB client (free, open lyrics database). Network failures throw, so a song is never marked "no lyrics" by mistake. Lyrics from LRCLIB (free, open, synced). The search itself is in `Lookup`. |
| [`Result`](ios/Pulse/Core/Lyrics.swift#L45) | class | Lyrics found on LRCLIB: synced and/or plain text. |
| [`find`](ios/Pulse/Core/Lyrics.swift#L47) |  | Exact match, then "Artist - Title" from the title, then title only with a matching length. |
| [`LyricsService`](ios/Pulse/Core/Lyrics.swift#L54) | class | Fetches and stores lyrics; batches run 3 at a time with a retry pass for network failures. |
| [`Outcome`](ios/Pulse/Core/Lyrics.swift#L55) | class | Result of one lookup: found, not found, or failed (network). |
| [`fetch`](ios/Pulse/Core/Lyrics.swift#L59) |  | Looks up one song and stores the lyrics with a `lyricsAt` stamp ("not found" is never stamped). |
| [`fetchMissing`](ios/Pulse/Core/Lyrics.swift#L73) |  | Returns (found, notFound, failed). |

#### [`Core/Models.swift`](ios/Pulse/Core/Models.swift)

| Name | | What it does |
|---|---|---|
| [`nowMs`](ios/Pulse/Core/Models.swift#L4) |  | Milliseconds since 1970: the same clock the other Pulse apps use for sync stamps. |
| [`LyricsState`](ios/Pulse/Core/Models.swift#L6) | class | Lyrics lookup state: not fetched, found, or not found (same numbers as the other apps). |
| [`Origin`](ios/Pulse/Core/Models.swift#L8) | class | Where a song came from: imported from Files, or synced from the computer. |
| [`Track`](ios/Pulse/Core/Models.swift#L15) | class | A song: tags, file name in the Pulse folder, art, lyrics (+ timing offset), like and play counts, with ms stamps used by sync. |
| [`Playlist`](ios/Pulse/Core/Models.swift#L47) | class | A playlist. A deleted playlist stays as a tombstone (`deletedAt`) so the deletion reaches your computer. |
| [`new`](ios/Pulse/Core/Models.swift#L55) |  | Creates a playlist with a fresh `pl_` id. |

#### [`Core/Player.swift`](ios/Pulse/Core/Player.swift)

| Name | | What it does |
|---|---|---|
| [`PlaybackClock`](ios/Pulse/Core/Player.swift#L8) | class | Playback position, kept separate so only progress bars and lyrics re-render ten times a second. |
| [`Player`](ios/Pulse/Core/Player.swift#L12) | class | The audio engine: AVPlayer, queue, shuffle/repeat, lock screen + Control Center + headphone controls. |
| [`Repeat`](ios/Pulse/Core/Player.swift#L13) | class | Repeat mode: off, all, one. |
| [`tick`](ios/Pulse/Core/Player.swift#L54) |  | Every 100 ms: updates the position clock and counts a play after 30 s (or half the song). |
| [`play`](ios/Pulse/Core/Player.swift#L62) |  | MARK: queue |
| [`toggleShuffle`](ios/Pulse/Core/Player.swift#L71) |  | Shuffle on/off; reshuffles the rest of the queue around the current song. |
| [`reshuffle`](ios/Pulse/Core/Player.swift#L72) |  | Keeps the current song and shuffles (or restores) the order of the others. |
| [`playNext`](ios/Pulse/Core/Player.swift#L77) |  | Inserts songs right after the current one. |
| [`addToQueue`](ios/Pulse/Core/Player.swift#L81) |  | Appends songs to the end of the queue. |
| [`drop`](ios/Pulse/Core/Player.swift#L86) |  | A song was deleted from the library. |
| [`load`](ios/Pulse/Core/Player.swift#L94) |  | Loads the current queue entry into AVPlayer and refreshes Now Playing. |
| [`play`](ios/Pulse/Core/Player.swift#L104) |  | MARK: transport |
| [`pause`](ios/Pulse/Core/Player.swift#L109) |  | Pauses. |
| [`toggle`](ios/Pulse/Core/Player.swift#L110) |  | Play/pause. |
| [`next`](ios/Pulse/Core/Player.swift#L111) |  | Next song; at the end, wraps when repeating (or when you tapped Next), otherwise stops. |
| [`previous`](ios/Pulse/Core/Player.swift#L118) |  | Restarts the song if past 3 s, else goes to the previous one. |
| [`jump`](ios/Pulse/Core/Player.swift#L122) |  | Plays a given queue position. |
| [`seek`](ios/Pulse/Core/Player.swift#L123) |  | Exact seek (ms). |
| [`cycleRepeat`](ios/Pulse/Core/Player.swift#L127) |  | off → all → one → off. |
| [`ended`](ios/Pulse/Core/Player.swift#L129) |  | Song finished: repeat one, or advance. |
| [`setPlaying`](ios/Pulse/Core/Player.swift#L132) |  | Updates the playing flag and the lock-screen rate. |
| [`setupRemoteCommands`](ios/Pulse/Core/Player.swift#L135) |  | MARK: lock screen, Control Center, headphones, CarPlay-style remotes |
| [`updateNowPlaying`](ios/Pulse/Core/Player.swift#L148) |  | Publishes title, artist, album, art, duration, position and rate to the lock screen / Control Center. |

#### [`Core/Updates.swift`](ios/Pulse/Core/Updates.swift)

| Name | | What it does |
|---|---|---|
| [`UpdateChecker`](ios/Pulse/Core/Updates.swift#L7) | class | Checks latest.json (published with every release) for a newer Pulse. A sideloaded iPhone app can't replace itself, so this only tells you, with links to the new .ipa and to Sideloadly. |
| [`Release`](ios/Pulse/Core/Updates.swift#L10) | class | A newer release: version, notes, .ipa link, page. |
| [`compare`](ios/Pulse/Core/Updates.swift#L21) |  | 1 if a > b, -1 if a < b, 0 if equal ("1.10.0" > "1.9.2"; a pre-release is older than its release). |
| [`parse`](ios/Pulse/Core/Updates.swift#L22) |  | Splits a version into numbers and a pre-release tag. |
| [`parse`](ios/Pulse/Core/Updates.swift#L32) |  | latest.json → Release. |
| [`Asset`](ios/Pulse/Core/Updates.swift#L33) | class | A release file in latest.json. |
| [`Latest`](ios/Pulse/Core/Updates.swift#L34) | class | latest.json. |
| [`check`](ios/Pulse/Core/Updates.swift#L41) |  | Checks at most every 12 hours (or now when `force`). |
| [`later`](ios/Pulse/Core/Updates.swift#L50) |  | Hides this version's banner. |

#### [`PulseApp.swift`](ios/Pulse/PulseApp.swift)

| Name | | What it does |
|---|---|---|
| [`AppModel`](ios/Pulse/PulseApp.swift#L5) | class | Everything the views share. |
| [`say`](ios/Pulse/PulseApp.swift#L28) |  | Shows a toast at the top for ~2.6 s. |
| [`delete`](ios/Pulse/PulseApp.swift#L34) |  | Deletes songs: drops them from the play queue, then removes files and playlist entries. |
| [`foreground`](ios/Pulse/PulseApp.swift#L40) |  | App came to the foreground: pick up dropped files, then sync if it's been a while. |
| [`PulseApp`](ios/Pulse/PulseApp.swift#L52) | class | App entry: builds the AppModel (or a seeded demo one with `-demo`), imports files opened in Pulse, and runs `foreground()` whenever the app becomes active. |

#### [`Sync/Discovery.swift`](ios/Pulse/Sync/Discovery.swift)

| Name | | What it does |
|---|---|---|
| [`Discovery`](ios/Pulse/Sync/Discovery.swift#L7) | class | Finds Pulse with Bonjour: computers (_pulse._tcp, published by the desktop hub) by default, or phones hosting a phone-to-phone session (`Discovery.shareType`). |
| [`Found`](ios/Pulse/Sync/Discovery.swift#L13) | class | A Pulse computer on the network: name, IPv4 address, port. |
| [`start`](ios/Pulse/Sync/Discovery.swift#L19) |  | Starts browsing for `_pulse._tcp` (triggers the Local Network prompt the first time). |
| [`stop`](ios/Pulse/Sync/Discovery.swift#L33) |  | Stops browsing and pending lookups. |
| [`update`](ios/Pulse/Sync/Discovery.swift#L38) |  | Drops vanished computers and resolves new ones. |
| [`resolve`](ios/Pulse/Sync/Discovery.swift#L45) |  | Opens a throwaway TCP connection to learn the service's IPv4 address and port. |

#### [`Sync/Keychain.swift`](ios/Pulse/Sync/Keychain.swift)

| Name | | What it does |
|---|---|---|
| [`Keychain`](ios/Pulse/Sync/Keychain.swift#L5) | class | The pairing token lives in the Keychain (this device only). |
| [`get`](ios/Pulse/Sync/Keychain.swift#L7) |  | Reads a string from the Keychain. |

#### [`Sync/PhoneHost.swift`](ios/Pulse/Sync/PhoneHost.swift)

| Name | | What it does |
|---|---|---|
| [`PhoneHost`](ios/Pulse/Sync/PhoneHost.swift#L12) | class | A phone hosting a phone-to-phone session: a small HTTP server speaking the desktop hub's protocol (hello, pair, manifest, file and art GET/PUT, merge, done), so the other phone (iPhone or Android) runs its normal SyncEngine against it. One guest per session, a fresh 6-digit code, and it ends when the guest is done. iOS only keeps it running while Pulse is open on screen. merge: both phones end up with everything (likes, lyrics, playlists: newest wins). send: only the chosen songs/playlists go to the guest; nothing comes back and likes/plays stay separate. |
| [`Mode`](ios/Pulse/Sync/PhoneHost.swift#L13) | class | Session kind: merge (both ways) or send (a selection, one way). |
| [`Selection`](ios/Pulse/Sync/PhoneHost.swift#L14) | class | What a send session shares: song keys and playlist ids. |
| [`Event`](ios/Pulse/Sync/PhoneHost.swift#L15) | class | What the host UI hears: ready (port), joined, activity, finished, failed. |
| [`start`](ios/Pulse/Sync/PhoneHost.swift#L38) |  | Starts listening (any free port) and advertises the session on the Wi-Fi as `_pulse-share._tcp`. |
| [`stop`](ios/Pulse/Sync/PhoneHost.swift#L58) |  | Stops listening. |
| [`Request`](ios/Pulse/Sync/PhoneHost.swift#L61) | class | MARK: HTTP plumbing |
| [`Response`](ios/Pulse/Sync/PhoneHost.swift#L62) | class | An answer: JSON, a file (streamed) or bytes. |
| [`Fail`](ios/Pulse/Sync/PhoneHost.swift#L63) | class | An error answer with a status code. |
| [`receive`](ios/Pulse/Sync/PhoneHost.swift#L65) |  | Awaits the next bytes from a connection. |
| [`send`](ios/Pulse/Sync/PhoneHost.swift#L74) |  | Awaits sending bytes on a connection. |
| [`serve`](ios/Pulse/Sync/PhoneHost.swift#L82) |  | One connection, many requests (keep-alive): a new connection per song costs a round trip and a slow start. Connections are served at the same time (each waits on the network, not on the others). |
| [`respond`](ios/Pulse/Sync/PhoneHost.swift#L134) |  | Writes the status line, headers and body (files in 256 KiB chunks). |
| [`json`](ios/Pulse/Sync/PhoneHost.swift#L150) |  | Any JSON object → Data. |
| [`ok`](ios/Pulse/Sync/PhoneHost.swift#L151) |  | {"ok": true}. |
| [`encode`](ios/Pulse/Sync/PhoneHost.swift#L152) |  | Encodable → JSON response. |
| [`route`](ios/Pulse/Sync/PhoneHost.swift#L155) |  | MARK: routes |
| [`pair`](ios/Pulse/Sync/PhoneHost.swift#L190) |  | Checks the session code (8 tries, one guest) and issues a session token. |
| [`allowed`](ios/Pulse/Sync/PhoneHost.swift#L201) |  | In a send session, only shared songs can be downloaded. |
| [`ManifestOut`](ios/Pulse/Sync/PhoneHost.swift#L203) | class | The manifest this phone serves. |
| [`manifest`](ios/Pulse/Sync/PhoneHost.swift#L204) |  | This phone's songs and playlists; for send only the selection, with likes and plays zeroed. |
| [`UploadMeta`](ios/Pulse/Sync/PhoneHost.swift#L223) | class | Tags sent with an upload in X-Pulse-Meta. |
| [`receiveFile`](ios/Pulse/Sync/PhoneHost.swift#L224) |  | PUT /file (merge only): checks the length and adds the song. |
| [`MergeIn`](ios/Pulse/Sync/PhoneHost.swift#L246) | class | POST /merge body. |
| [`MergeOut`](ios/Pulse/Sync/PhoneHost.swift#L247) | class | POST /merge reply. |
| [`merge`](ios/Pulse/Sync/PhoneHost.swift#L248) |  | Same rules as the hub: newest likes/lyrics, max plays, playlists with tombstones; applied here and returned. |
| [`localIPv4Addresses`](ios/Pulse/Sync/PhoneHost.swift#L266) |  | This phone's IPv4 addresses (shown so the other phone can type one if discovery doesn't find it). |

#### [`Sync/ShareManager.swift`](ios/Pulse/Sync/ShareManager.swift)

| Name | | What it does |
|---|---|---|
| [`ShareManager`](ios/Pulse/Sync/ShareManager.swift#L7) | class | Phone-to-phone: host a one-time session (merge everything, or send a selection) or join one. |
| [`State`](ios/Pulse/Sync/ShareManager.swift#L8) | class | Phone-to-phone screen state: idle, starting, hosting, joining, finished. |
| [`host`](ios/Pulse/Sync/ShareManager.swift#L24) |  | Starts hosting. For `.send`, `songs` are library track ids and `playlists` playlist ids. |
| [`handle`](ios/Pulse/Sync/ShareManager.swift#L40) |  | Turns host events into screen state. |
| [`stopHost`](ios/Pulse/Sync/ShareManager.swift#L61) |  | Stops the server and lets the screen sleep again. |
| [`reset`](ios/Pulse/Sync/ShareManager.swift#L62) |  | Back to the start. |

#### [`Sync/SyncAPI.swift`](ios/Pulse/Sync/SyncAPI.swift)

| Name | | What it does |
|---|---|---|
| [`SyncError`](ios/Pulse/Sync/SyncAPI.swift#L3) | class | An HTTP failure with the hub's message and status code. |
| [`SyncAPI`](ios/Pulse/Sync/SyncAPI.swift#L9) | class | HTTP client for the Pulse hub on your computer (desktop sync.js). Everything but hello/pair carries the device token. |
| [`request`](ios/Pulse/Sync/SyncAPI.swift#L24) |  | Builds a request to `/api/…` with the Bearer token. |
| [`check`](ios/Pulse/Sync/SyncAPI.swift#L31) |  | Throws a SyncError (with the hub's message) for non-2xx replies. |
| [`send`](ios/Pulse/Sync/SyncAPI.swift#L39) |  | Sends a request and decodes the JSON reply. |
| [`post`](ios/Pulse/Sync/SyncAPI.swift#L43) |  | POSTs a JSON body and decodes the reply. |
| [`Hello`](ios/Pulse/Sync/SyncAPI.swift#L51) | class | `kind` is "phone" for a phone hosting a session, whose `mode` is "merge" or "send". |
| [`hello`](ios/Pulse/Sync/SyncAPI.swift#L53) |  | Checks the address really is Pulse. |
| [`pair`](ios/Pulse/Sync/SyncAPI.swift#L59) |  | Returns (token, computer name). |
| [`verify`](ios/Pulse/Sync/SyncAPI.swift#L66) |  | Asks the computer to prove it holds this phone's pairing, without sending the token. Returns the computer's name. |
| [`manifest`](ios/Pulse/Sync/SyncAPI.swift#L77) |  | lite: the song list without lyrics text (hubs that don't know "lite" ignore it and send everything). Answers come gzip'd when the hub can; URLSession unzips them. |
| [`download`](ios/Pulse/Sync/SyncAPI.swift#L84) |  | Streams a song to a temp file (no memory spike for long mixes). |
| [`downloadArt`](ios/Pulse/Sync/SyncAPI.swift#L90) |  | Fetches a song's cover art (false if there is none). |
| [`upload`](ios/Pulse/Sync/SyncAPI.swift#L95) |  | PUTs a song file, with its tags in the base64 `X-Pulse-Meta` header. |
| [`uploadArt`](ios/Pulse/Sync/SyncAPI.swift#L105) |  | artAt: when this cover was chosen (the other side keeps whichever is newest). |
| [`merge`](ios/Pulse/Sync/SyncAPI.swift#L112) |  | Sends this phone's likes/lyrics/playlists; returns the merged result. |
| [`done`](ios/Pulse/Sync/SyncAPI.swift#L118) |  | Tells a hosting phone the session is over (it shows the result and closes). |
| [`Queued`](ios/Pulse/Sync/SyncAPI.swift#L125) | class | Remote downloads & search: run by the computer's downloader. |
| [`requestDownload`](ios/Pulse/Sync/SyncAPI.swift#L126) |  | POST /api/download: asks the computer to download a link. |
| [`jobs`](ios/Pulse/Sync/SyncAPI.swift#L130) |  | GET /api/jobs: the computer's download queue. |
| [`search`](ios/Pulse/Sync/SyncAPI.swift#L134) |  | POST /api/search: search YouTube/SoundCloud on the computer. |

#### [`Sync/SyncEngine.swift`](ios/Pulse/Sync/SyncEngine.swift)

| Name | | What it does |
|---|---|---|
| [`SyncLocal`](ios/Pulse/Sync/SyncEngine.swift#L5) | class | What the engine needs from the phone's library (app: IOSSyncLocal; tests use a fake). |
| [`tracks`](ios/Pulse/Sync/SyncEngine.swift#L6) |  | Every playable song with its sync key and current meta. |
| [`playlists`](ios/Pulse/Sync/SyncEngine.swift#L7) |  | Playlists in wire form, tombstones included. |
| [`audioFile`](ios/Pulse/Sync/SyncEngine.swift#L8) |  | The audio file for a key, to upload. |
| [`art`](ios/Pulse/Sync/SyncEngine.swift#L9) |  | Cover art bytes + MIME type for a key. |
| [`tempFile`](ios/Pulse/Sync/SyncEngine.swift#L10) |  | A temp path for an incoming file. |
| [`saveIncoming`](ios/Pulse/Sync/SyncEngine.swift#L11) |  | Adds a received song to the library. |
| [`applyMeta`](ios/Pulse/Sync/SyncEngine.swift#L12) |  | Applies merged likes/lyrics/plays. |
| [`applyPlaylists`](ios/Pulse/Sync/SyncEngine.swift#L13) |  | Applies merged playlists. |
| [`attachArt`](ios/Pulse/Sync/SyncEngine.swift#L15) |  | Sets the cover of a song that's already here (a newer cover from the other side); artAt is when it was chosen. |
| [`removed`](ios/Pulse/Sync/SyncEngine.swift#L17) |  | Songs removed here or learned from other devices (still in force). |
| [`applyRemoved`](ios/Pulse/Sync/SyncEngine.swift#L19) |  | Replaces the removal list with this merged one and removes the songs it names (unless ours was added after). |
| [`adoptKey`](ios/Pulse/Sync/SyncEngine.swift#L21) |  | The same file is known on the other side by another key: use theirs from now on. |
| [`SyncProgress`](ios/Pulse/Sync/SyncEngine.swift#L24) | class | Current phase and counts, shown in the Computer tab. |
| [`SyncResult`](ios/Pulse/Sync/SyncEngine.swift#L26) | class | What a sync did, with a one-line summary. |
| [`SyncEngine`](ios/Pulse/Sync/SyncEngine.swift#L43) | class | One sync, same steps as Android's SyncEngine: compare → receive → send → merge likes, lyrics & playlists. Song deletions never sync, so nothing is ever lost. |
| [`run`](ios/Pulse/Sync/SyncEngine.swift#L53) |  | receiveOnly: a phone sharing a selection ("send" session): take its songs and playlists, send nothing back, and keep this phone's own likes and play counts. confirmRemovals: songs removed on the other side aren't removed from this phone straight away; they come back in `held` (neither removed nor sent back) until you choose. Removals made on this phone always go through. |
| [`wanted`](ios/Pulse/Sync/SyncEngine.swift#L89) |  | Whether `t` is missing from a library with these keys and hashes, and wasn't removed. |
| [`Outcome`](ios/Pulse/Sync/SyncEngine.swift#L100) | class | Songs move `parallel` at a time: one at a time, every song waits a round trip or more for the last one |
| [`tally`](ios/Pulse/Sync/SyncEngine.swift#L103) |  | Counts one finished transfer (received, sent or failed). |
| [`IOSSyncLocal`](ios/Pulse/Sync/SyncEngine.swift#L193) | class | SyncLocal backed by the app's Library. |
| [`key`](ios/Pulse/Sync/SyncEngine.swift#L198) |  | Sync key per track: its source id for downloads, else a content hash (computed once, off the main thread, then cached). |
| [`keyed`](ios/Pulse/Sync/SyncEngine.swift#L205) |  | All songs whose files exist, with their keys (duplicates of the same file dropped). |
| [`track`](ios/Pulse/Sync/SyncEngine.swift#L212) |  | Finds a local song by sync key. |
| [`tracks`](ios/Pulse/Sync/SyncEngine.swift#L214) |  | Songs with keys, sizes and meta in wire form (hashing is done once and cached). |
| [`removed`](ios/Pulse/Sync/SyncEngine.swift#L226) |  | The removal list, minus removals of songs this phone got again since. |
| [`applyRemoved`](ios/Pulse/Sync/SyncEngine.swift#L231) |  | Takes the merged removal list and removes the songs it names (unless ours is newer). |
| [`adoptKey`](ios/Pulse/Sync/SyncEngine.swift#L241) |  | Uses the other side's key for a song that is the same file. |
| [`playlists`](ios/Pulse/Sync/SyncEngine.swift#L244) |  | Playlists with song ids mapped to sync keys. |
| [`audioFile`](ios/Pulse/Sync/SyncEngine.swift#L250) |  | Finds the song file by sync key. |
| [`art`](ios/Pulse/Sync/SyncEngine.swift#L251) |  | Reads a song's art for upload. |
| [`tempFile`](ios/Pulse/Sync/SyncEngine.swift#L255) |  | A unique temp path for incoming audio/art. |
| [`saveIncoming`](ios/Pulse/Sync/SyncEngine.swift#L258) |  | Moves a received song into the Pulse folder and adds it with its likes, lyrics and art (id from `idForKey`). |
| [`attachArt`](ios/Pulse/Sync/SyncEngine.swift#L279) |  | Attaches art uploaded by another phone. |
| [`applyMeta`](ios/Pulse/Sync/SyncEngine.swift#L284) |  | Writes the merged likes, lyrics, offsets and play counts back onto local songs. |
| [`applyPlaylists`](ios/Pulse/Sync/SyncEngine.swift#L302) |  | Writes merged playlists (keys → local ids), keeping tombstones. |

#### [`Sync/SyncManager.swift`](ios/Pulse/Sync/SyncManager.swift)

| Name | | What it does |
|---|---|---|
| [`SyncManager`](ios/Pulse/Sync/SyncManager.swift#L8) | class | Every computer this iPhone is paired with, syncing with all of them, and their downloads. |
| [`Endpoint`](ios/Pulse/Sync/SyncManager.swift#L10) | class | One way to reach a computer. `kind`: lan, tailscale, other (learned from the computer) or nil; `manual` if you typed it. |
| [`Computer`](ios/Pulse/Sync/SyncManager.swift#L19) | class | A paired computer ("slot"): the address in use, alternatives, its name and last result. Its token is in the Keychain. |
| [`use`](ios/Pulse/Sync/SyncManager.swift#L29) |  | Makes an address the one in use; the old one stays as an alternative. |
| [`learn`](ios/Pulse/Sync/SyncManager.swift#L36) |  | Remembers the addresses the computer reported (Tailscale etc.); typed ones are kept. |
| [`Status`](ios/Pulse/Sync/SyncManager.swift#L46) | class | What we know about a computer right now (not saved). |
| [`LegacyPairing`](ios/Pulse/Sync/SyncManager.swift#L49) | class | Pulse 1.1 saved one pairing like this. |
| [`setSyncOnMobileData`](ios/Pulse/Sync/SyncManager.swift#L63) |  | Turns automatic syncs on mobile data on or off. |
| [`api`](ios/Pulse/Sync/SyncManager.swift#L85) |  | HTTP client for one computer at its current address, with its token. |
| [`keychainToken`](ios/Pulse/Sync/SyncManager.swift#L108) |  | A slot's token from the Keychain. |
| [`migrate`](ios/Pulse/Sync/SyncManager.swift#L111) |  | Turns Pulse 1.1's single pairing into the first slot. |
| [`save`](ios/Pulse/Sync/SyncManager.swift#L125) |  | Stores the pairing (address list included) in UserDefaults. |
| [`edit`](ios/Pulse/Sync/SyncManager.swift#L130) |  | Edits one slot and saves. |
| [`computer`](ios/Pulse/Sync/SyncManager.swift#L134) |  | One slot by id. |
| [`pair`](ios/Pulse/Sync/SyncManager.swift#L138) |  | MARK: pairing Pairs with a computer (another slot; pairing again with the same computer replaces its old slot). |
| [`forget`](ios/Pulse/Sync/SyncManager.swift#L152) |  | Unpairs one computer: drops its slot, token and jobs. |
| [`makeMain`](ios/Pulse/Sync/SyncManager.swift#L159) |  | Moves a computer to the top: it's tried first for downloads and searches. |
| [`endpoints`](ios/Pulse/Sync/SyncManager.swift#L166) |  | MARK: addresses Every address to try for a computer: the one in use, alternatives, and what Bonjour sees on this Wi-Fi. |
| [`addAddress`](ios/Pulse/Sync/SyncManager.swift#L177) |  | Adds an address by hand ("100.101.2.3", "my-pc.tailnet.ts.net:47800"). Port defaults to the current one. |
| [`removeAddress`](ios/Pulse/Sync/SyncManager.swift#L184) |  | Forgets an alternative address. |
| [`parseAddress`](ios/Pulse/Sync/SyncManager.swift#L186) |  | host[:port] (http:// and paths stripped) → Endpoint, or nil if it isn't an address. |
| [`connect`](ios/Pulse/Sync/SyncManager.swift#L199) |  | Finds an address where this computer answers, trying all of them at once. Each must prove it holds this phone's pairing (`/api/verify`) before the token is ever sent there, so adding an address needs no new code: a different machine at that address can't answer. |
| [`refresh`](ios/Pulse/Sync/SyncManager.swift#L229) |  | Checks every computer (on any of its addresses) and what each can do. |
| [`sync`](ios/Pulse/Sync/SyncManager.swift#L236) |  | MARK: sync Syncs with every computer (or just one). Round 1 visits each in turn; round 2 passes what later computers sent on to the earlier ones, so every computer and this phone end up with the same music, likes and playlists. |
| [`syncIfStale`](ios/Pulse/Sync/SyncManager.swift#L241) |  | Syncs unless the last one was under 2 minutes ago. |
| [`cancelSync`](ios/Pulse/Sync/SyncManager.swift#L246) |  | Stops a running sync (finished songs stay). |
| [`runSync`](ios/Pulse/Sync/SyncManager.swift#L248) |  | Syncs each computer in turn (round 2 passes later changes back), keeps the screen awake, records each computer's result, and sums up. |
| [`setHeld`](ios/Pulse/Sync/SyncManager.swift#L317) |  | MARK: songs removed on a computer |
| [`removeHeld`](ios/Pulse/Sync/SyncManager.swift#L319) |  | Remove them here too (and remember it, like any removal). |
| [`keepHeld`](ios/Pulse/Sync/SyncManager.swift#L325) |  | Keep them: they count as added again, and the next sync sends them back. |
| [`requestDownload`](ios/Pulse/Sync/SyncManager.swift#L340) |  | Sends a link to the first computer that answers and can download (main first), then polls jobs. |
| [`search`](ios/Pulse/Sync/SyncManager.swift#L348) |  | Searches through the first computer that answers (main first). |
| [`pollJobs`](ios/Pulse/Sync/SyncManager.swift#L354) |  | Refreshes every reachable computer's download list; a job that newly finished with songs starts a sync with that computer. |
| [`startPolling`](ios/Pulse/Sync/SyncManager.swift#L370) |  | Polls while a computer has active downloads (and briefly after), then stops. |
| [`HeldRemoval`](ios/Pulse/Sync/SyncManager.swift#L385) | class | A song removed on a computer (`from`) that this phone still has. |

#### [`Sync/SyncRules.swift`](ios/Pulse/Sync/SyncRules.swift)

| Name | | What it does |
|---|---|---|
| [`SyncRules`](ios/Pulse/Sync/SyncRules.swift#L5) | class | The sync rules shared by every Pulse app (desktop syncCore.js, Android SyncRules.kt). Same algorithm, same test fixtures. |
| [`contentKey`](ios/Pulse/Sync/SyncRules.swift#L9) |  | Content fingerprint: SHA-1 of the whole file (≤512 KiB) or its first+last 256 KiB, then the size as text. |
| [`isSourceKey`](ios/Pulse/Sync/SyncRules.swift#L28) |  | True for download ids like `Youtube_abc` (not content, local or sync ids). |
| [`sha256Hex`](ios/Pulse/Sync/SyncRules.swift#L32) |  | SHA-256 of a string, as hex (the same as the hub's sha256()). |
| [`deviceId`](ios/Pulse/Sync/SyncRules.swift#L34) |  | Non-secret id the hub uses to find this phone's pairing: first 32 hex of sha256(sha256(token)). |
| [`verifyProof`](ios/Pulse/Sync/SyncRules.swift#L36) |  | What only the real hub (which stores sha256(token)) can answer to a nonce. |
| [`idForKey`](ios/Pulse/Sync/SyncRules.swift#L42) |  | Local track id for a song received from the computer. |
| [`mergeMeta`](ios/Pulse/Sync/SyncRules.swift#L45) |  | Newest wins per field group; an unstamped "no lyrics" never beats real lyrics. |
| [`mergeRemoved`](ios/Pulse/Sync/SyncRules.swift#L57) |  | Merges removal lists: newest removal per key, at most 5000, newest first. |
| [`stillRemoved`](ios/Pulse/Sync/SyncRules.swift#L65) |  | A removal stops counting once that song was added again after it. |
| [`mergePlaylists`](ios/Pulse/Sync/SyncRules.swift#L71) |  | Newest change (edit or deletion) wins; deletions stay as tombstones. |
| [`WireTrack`](ios/Pulse/Sync/SyncRules.swift#L81) | class | A song as listed in the hub's manifest (same JSON fields as desktop and Android). |
| [`WireMeta`](ios/Pulse/Sync/SyncRules.swift#L108) | class | The part of a song that merges (likes, lyrics, plays). |
| [`WirePlaylist`](ios/Pulse/Sync/SyncRules.swift#L142) | class | A playlist on the wire: song keys instead of local ids, plus edit/deletion stamps. |
| [`RemoteAddress`](ios/Pulse/Sync/SyncRules.swift#L152) | class | An address the computer can be reached on (`kind`: lan, tailscale, other). |
| [`Removal`](ios/Pulse/Sync/SyncRules.swift#L154) | class | A song removed on some device; every device keeps the list so it doesn't come back. |
| [`Manifest`](ios/Pulse/Sync/SyncRules.swift#L157) | class | removed is nil when the other side is an older version that doesn't pass removals on. features: what the other side understands ("lite": lyrics text only when needed). |
| [`MergeResult`](ios/Pulse/Sync/SyncRules.swift#L158) | class | POST /api/merge reply: merged song meta and playlists. |
| [`RemoteJob`](ios/Pulse/Sync/SyncRules.swift#L161) | class | A download running on the computer. |
| [`SearchHit`](ios/Pulse/Sync/SyncRules.swift#L178) | class | A search hit found by the computer (YouTube / SoundCloud). |

#### [`Views/ComputerView.swift`](ios/Pulse/Views/ComputerView.swift)

| Name | | What it does |
|---|---|---|
| [`ComputerView`](ios/Pulse/Views/ComputerView.swift#L3) | class | Sync all, the list of computers, pairing another, downloads from every computer, and Phone to phone. |
| [`PairTarget`](ios/Pulse/Views/ComputerView.swift#L10) | class | A computer chosen to pair with. |
| [`row`](ios/Pulse/Views/ComputerView.swift#L76) |  | A computer row: name, MAIN badge, connection dot or last sync. |
| [`icon`](ios/Pulse/Views/ComputerView.swift#L165) |  | Icon for a download state. |
| [`ComputerDetail`](ios/Pulse/Views/ComputerView.swift#L171) | class | One computer: status, its addresses, sync just this one, make main, unpair. |
| [`addresses`](ios/Pulse/Views/ComputerView.swift#L220) |  | A computer's Addresses: the one in use, alternatives (swipe to remove) and "Add address". |
| [`PairSheet`](ios/Pulse/Views/ComputerView.swift#L244) | class | Enter the 6-digit code shown on the computer (and the address, when it wasn't found automatically). |
| [`pair`](ios/Pulse/Views/ComputerView.swift#L290) |  | Parses the address if typed, then pairs with the code (adds a slot). |

#### [`Views/CoverSheet.swift`](ios/Pulse/Views/CoverSheet.swift)

| Name | | What it does |
|---|---|---|
| [`CoverSheet`](ios/Pulse/Views/CoverSheet.swift#L5) | class | Cover art for one song: covers found online (Apple Music, Deezer), or a photo from the library. |
| [`apply`](ios/Pulse/Views/CoverSheet.swift#L69) |  | Downloads the chosen online cover (https, < 15 MB) and saves it. |
| [`finish`](ios/Pulse/Views/CoverSheet.swift#L78) |  | Says how it went, refreshes the lock-screen art and closes. |

#### [`Views/LibraryView.swift`](ios/Pulse/Views/LibraryView.swift)

| Name | | What it does |
|---|---|---|
| [`LibraryView`](ios/Pulse/Views/LibraryView.swift#L4) | class | Songs / Liked / Playlists with search, sort, Files import and batch lyrics. |
| [`Section`](ios/Pulse/Views/LibraryView.swift#L6) | class | Library sections. |
| [`Sort`](ios/Pulse/Views/LibraryView.swift#L7) | class | Sort orders. |
| [`shuffleRow`](ios/Pulse/Views/LibraryView.swift#L82) |  | Play / Shuffle buttons above a list. |
| [`fetchLyrics`](ios/Pulse/Views/LibraryView.swift#L106) |  | Fetches lyrics for every song that has none, with progress, then syncs them. |
| [`SongRow`](ios/Pulse/Views/LibraryView.swift#L118) | class | A song row: art, title, artist, lyrics/like marks, swipe actions and context menu. |
| [`SongMenu`](ios/Pulse/Views/LibraryView.swift#L160) | class | Context menu: play next, queue, add to playlist, like, lyrics, delete. |
| [`UpdateBanner`](ios/Pulse/Views/LibraryView.swift#L193) | class | A new Pulse is out. Sideloaded apps can't update themselves, so: download the .ipa and install it with Sideloadly (it keeps your library when the bundle id stays the same). |

#### [`Views/NowPlayingView.swift`](ios/Pulse/Views/NowPlayingView.swift)

| Name | | What it does |
|---|---|---|
| [`NowPlayingView`](ios/Pulse/Views/NowPlayingView.swift#L4) | class | Full-screen player over blurred art: scrubber, controls, like, lyrics, queue, AirPlay; pull down to close. |
| [`background`](ios/Pulse/Views/NowPlayingView.swift#L57) |  | Blurred cover art (or gradient) behind the player. |
| [`titleRow`](ios/Pulse/Views/NowPlayingView.swift#L84) |  | Title, artist and the like button. |
| [`footer`](ios/Pulse/Views/NowPlayingView.swift#L121) |  | Lyrics toggle and AirPlay picker. |
| [`Scrubber`](ios/Pulse/Views/NowPlayingView.swift#L134) | class | Seek bar that grows while dragged and seeks on release; VoiceOver can adjust it in 10 s steps. |
| [`LyricsPanel`](ios/Pulse/Views/NowPlayingView.swift#L168) | class | Synced lyrics that follow the song; tap a line to jump there. Plain lyrics just scroll. |
| [`synced`](ios/Pulse/Views/NowPlayingView.swift#L187) |  | The scrolling lyric lines: active line bright, follows the song unless you scrolled in the last 3 s, tap to seek. |
| [`nudge`](ios/Pulse/Views/NowPlayingView.swift#L222) |  | Moves the lyrics earlier/later by 250 ms (stamped so it syncs). |
| [`QueueSheet`](ios/Pulse/Views/NowPlayingView.swift#L245) | class | Up next: tap a song to jump to it. |
| [`AirPlayButton`](ios/Pulse/Views/NowPlayingView.swift#L275) | class | The system AirPlay / Bluetooth route picker. |

#### [`Views/PlaylistsView.swift`](ios/Pulse/Views/PlaylistsView.swift)

| Name | | What it does |
|---|---|---|
| [`PlaylistsList`](ios/Pulse/Views/PlaylistsView.swift#L3) | class | Playlist rows plus "New playlist". |
| [`PlaylistCover`](ios/Pulse/Views/PlaylistsView.swift#L37) | class | 2×2 mosaic of the first four covers, or a gradient. |
| [`PlaylistDetail`](ios/Pulse/Views/PlaylistsView.swift#L57) | class | A playlist: play/shuffle, drag to reorder, swipe to remove, rename, add songs, delete. |
| [`AddSongsSheet`](ios/Pulse/Views/PlaylistsView.swift#L116) | class | Multi-select picker for adding library songs to a playlist. |

#### [`Views/RootView.swift`](ios/Pulse/Views/RootView.swift)

| Name | | What it does |
|---|---|---|
| [`RootView`](ios/Pulse/Views/RootView.swift#L3) | class | Tabs (Library, Get music, Computer), toast overlay and the full-screen player. |
| [`withMiniPlayer`](ios/Pulse/Views/RootView.swift#L52) |  | The mini player sits just above the tab bar, and lists scroll clear of it. |
| [`MiniPlayer`](ios/Pulse/Views/RootView.swift#L55) | class | The floating bar above the tabs: art, title, play/pause, next, progress; tap to open the full player. |
| [`MiniProgress`](ios/Pulse/Views/RootView.swift#L90) | class | The thin progress line in the mini player (observes only the clock). |
| [`IdBox`](ios/Pulse/Views/RootView.swift#L102) | class | Lets a plain id drive `.sheet(item:)`. |

#### [`Views/SearchView.swift`](ios/Pulse/Views/SearchView.swift)

| Name | | What it does |
|---|---|---|
| [`SearchView`](ios/Pulse/Views/SearchView.swift#L4) | class | Find music or paste links. Your computer does the downloading (iOS can't run yt-dlp), then sends the songs over Wi-Fi. |
| [`resultRow`](ios/Pulse/Views/SearchView.swift#L84) |  | A search hit with thumbnail and a download button. |
| [`runSearch`](ios/Pulse/Views/SearchView.swift#L104) |  | Searches YouTube or SoundCloud through the computer. |
| [`send`](ios/Pulse/Views/SearchView.swift#L115) |  | Sends one link to the computer to download. |

#### [`Views/ShareView.swift`](ios/Pulse/Views/ShareView.swift)

| Name | | What it does |
|---|---|---|
| [`ShareView`](ios/Pulse/Views/ShareView.swift#L4) | class | Phone to phone: host a session (merge everything, or send a selection) or join one nearby. |
| [`JoinTarget`](ios/Pulse/Views/ShareView.swift#L11) | class | A hosting phone to join. |
| [`choice`](ios/Pulse/Views/ShareView.swift#L65) |  | A big host option row. |
| [`hosting`](ios/Pulse/Views/ShareView.swift#L77) |  | The code, how to join, and the guest's progress. |
| [`joining`](ios/Pulse/Views/ShareView.swift#L95) |  | Progress while syncing with a hosting phone. |
| [`finished`](ios/Pulse/Views/ShareView.swift#L104) |  | The result and Done. |
| [`SelectionPicker`](ios/Pulse/Views/ShareView.swift#L115) | class | Choose songs and playlists to send. |
| [`row`](ios/Pulse/Views/ShareView.swift#L155) |  | A checkbox row in the picker. |
| [`JoinSheet`](ios/Pulse/Views/ShareView.swift#L165) | class | Type the code shown on the hosting phone (and its address when it wasn't found automatically). |

#### [`Views/Theme.swift`](ios/Pulse/Views/Theme.swift)

| Name | | What it does |
|---|---|---|
| [`Theme`](ios/Pulse/Views/Theme.swift#L3) | class | Colours (dark, violet accent) and a stable per-song gradient for songs without art. |
| [`gradient`](ios/Pulse/Views/Theme.swift#L15) |  | A stable gradient per song for when there's no cover art. |
| [`formatTime`](ios/Pulse/Views/Theme.swift#L24) |  | ms → m:ss (or h:mm:ss). |
| [`Artwork`](ios/Pulse/Views/Theme.swift#L29) | class | Cover art, or a gradient with a note when there is none. |
| [`Toast`](ios/Pulse/Views/Theme.swift#L49) | class | The capsule message shown at the top. |
| [`EmptyState`](ios/Pulse/Views/Theme.swift#L59) | class | Icon + title + message for empty lists. |

<sub>1216 functions and classes indexed.</sub>
