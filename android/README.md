# Pulse: a music player for Android

Kotlin · Jetpack Compose · Media3/ExoPlayer · Room · WorkManager · yt-dlp · LRCLIB

## Features
- **Search YouTube and SoundCloud** in the app (globe icon), then tap the download button on any result.
- **Playlists.** YouTube playlist and SoundCloud set links download every song, showing "Song 3 of 25".
  Each song appears in the library as soon as it finishes, and a summary notification says what was saved.
- **Download from a link.** Paste a link or use "Share → Pulse" from YouTube, YouTube Music or SoundCloud
  (and most other sites yt-dlp supports). YouTube/SoundCloud playlist links download every track.
- **Spotify track links.** Spotify audio is DRM-protected, so Pulse reads the song title and artist from the link
  and downloads the best matching audio from YouTube. This is best-effort, and single tracks only.
- **Background playback.** Lock-screen, notification, Bluetooth and headset controls; pauses when headphones are
  unplugged; handles audio focus.
- **Synced lyrics.** The current line is highlighted, the view auto-scrolls (and pauses when you scroll yourself),
  and tapping a line seeks to it.
- **Offline lyrics.** Lyrics are fetched automatically after each download, or per song or for the whole library from the menu.
  They are stored in the database and also as a `.lrc` file next to each song.
- **Download engine that updates itself.** yt-dlp updates on launch (at most every 12 hours). If YouTube still
  refuses a download (HTTP 403 or a bot check), the app switches to the nightly yt-dlp and retries over IPv4.
  The menu option "Update download engine" forces an update. YouTube's challenge is solved with the QuickJS
  engine bundled in the download library.
- **Audio only.** It downloads the best audio stream without re-encoding (Opus or AAC) and never downloads video.

## Sync with Pulse Desktop
⋮ → **Sync with computer**. Pulse finds the computer on your Wi-Fi (or enter its address), and you pair with the code it shows.
Songs, lyrics, liked songs and playlists then sync both ways; automatic syncs run when you open the app on Wi-Fi.
The library now has **Songs / Liked / Playlists** tabs, and ⋮ on any song offers Like and Add to playlist.

## Build
1. Open the `Pulse` folder in Android Studio (Ladybug or newer). It will download Gradle and the SDK.
2. Run on a device or emulator (API 26+). The first launch unpacks the yt-dlp runtime in the background
   (a few seconds), and the first download waits for that to finish.
3. If Studio suggests dependency upgrades, accepting them is fine.

## Where music is stored
- **Downloads** go to `Music/Pulse` on internal storage (named `Artist - Title.m4a` or `.opus`). You can see
  them in any file manager, from a computer and in other music apps.
- **Adding music in bulk:** copy files into `Music/Pulse` and choose ⋮ → **Rescan Music/Pulse** (new files
  are also picked up automatically on launch). Or use ⋮ → **Import files…** / **Import folder…** to add
  music from anywhere. Imported files are linked, not copied.
- A `.lrc` file with the same name as a song in an imported folder is used as its synced lyrics.
- Lyrics and cover art are stored inside the app. Deleting a downloaded song deletes its file; removing an
  imported song only takes it out of the library.

## Structure
```
PulseApp.kt                 app singletons, yt-dlp init off the main thread
data/                       Room: Track entity + DAO
download/DownloadWorker.kt  yt-dlp download as a foreground WorkManager job (survives app close)
download/LinkResolver.kt    URL extraction + Spotify → YouTube matching
download/MetaCleaner.kt     "Artist - Song (Official Video)" → title/artist
lyrics/                     LRCLIB client, LRC parser, offline storage
playback/                   MediaSessionService + controller wrapper
library/                    Music/Pulse storage (MediaStore), bulk import, rescan
ui/                         Compose screens (library, mini player, now playing, lyrics)
```

## Note
Downloading from YouTube, SoundCloud or Spotify can break those services' terms of use. Use it only for content
you have the rights to, such as Creative Commons tracks or your own uploads.

## Sync with Pulse Desktop
⋮ → **Sync with computer**. Pulse finds the computer on your Wi-Fi (or enter its address), and you pair with the code it shows.
Songs, lyrics, liked songs and playlists then sync both ways; automatic syncs run when you open the app on Wi-Fi.
The library now has **Songs / Liked / Playlists** tabs, and ⋮ on any song offers Like and Add to playlist.

## Building in the cloud (no Android Studio needed)
Push this folder to a GitHub repository. The included workflow (`.github/workflows/build.yml`) runs the unit
tests and builds a debug APK on every push. Download it from the run's **Artifacts** section
(`pulse-debug-apk`) and install it on your phone. You may need to allow "Install unknown apps".
