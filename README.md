<p align="center">
  <img src="docs/icon.png" width="96" alt="Pulse icon">
</p>

<h1 align="center">Pulse</h1>
<p align="center"><b>Paste a link. Keep the song. Sing every word.</b><br>
A music player for Android, iPhone, Windows, macOS and Linux, with downloads from links, offline time-synced lyrics, playlists, and Wi-Fi sync between your phone and computer.</p>

<p align="center">
  <a href="https://github.com/Panos-Jr/Pulse/releases/latest"><b>Download</b></a> ·
  <a href="https://panos-jr.github.io/Pulse/">Website</a> ·
  <a href="ARCHITECTURE.md">How it works</a> ·
  <a href="#build-it-yourself">Build</a>
</p>

<p align="center"><img src="docs/screenshots/now-playing.png" width="860" alt="Pulse playing a song full screen with synced lyrics"></p>

## Features

**Get music**
- Search YouTube and SoundCloud in the app, paste a link, or share one from another app. Whole playlists work too, and arrive as Pulse playlists in their original order.
- Spotify track links are matched to the same song by title, artist and length.
- Audio only, best quality, no re-encoding. Files are named `Artist - Title` in `Music/Pulse`.
- Bring your own music: import files or folders, or just drop them into `Music/Pulse`.

**Lyrics**
- Time-synced lyrics are fetched automatically from [LRCLIB](https://lrclib.net) and stored offline, with a `.lrc` file next to each song.
- The current line highlights as it's sung; tap a line to jump there, and nudge the timing if a song runs early or late.
- Desktop: a floating, see-through karaoke line that sits over everything.

**Listening**
- Liked songs, playlists, play counts and insights.
- Desktop extras: 10-band equalizer, playback speed, sleep timer, mini player, visualizer, a colour theme taken from the cover art, a Ctrl+K command palette, media keys and tray controls.

**Wi-Fi sync**
- Pair your phone and computer once with a 6-digit code. Songs, lyrics, liked songs and playlists then sync both ways over your local network, never through the internet.
- The newest edit wins, playlist deletions sync, and song deletions never do.
- Pair a phone with as many computers as you like: "Sync all" makes every computer and the phone end up with the same music, likes and playlists.
- Phone to phone (iPhone or Android, same Wi-Fi): merge two phones' libraries, or send another phone a few songs or playlists. One phone hosts a short session with a code.
- Away from home: with [Tailscale](https://tailscale.com) on both devices, phones learn the computer's Tailscale address and use it automatically, or you can add any address by hand. The computer has to prove it's the one you paired with before a phone talks to it, so no new code is needed.

**iPhone**
- Library, player with lock-screen and Control Center controls, synced offline lyrics, liked songs, playlists and import from the Files app.
- iOS can't run the download engine, so the iPhone hands links and searches to Pulse on your computer, which downloads them and syncs the songs back over Wi-Fi.

<p align="center">
  <img src="docs/screenshots/playlist.png" width="420" alt="Playlist">
  <img src="docs/screenshots/sync.png" width="420" alt="Phone sync settings">
</p>

## Download

Grab the latest from **[Releases](https://github.com/Panos-Jr/Pulse/releases/latest)**:

| Platform | File | Notes |
|---|---|---|
| Android 8+ | `Pulse-android-arm64-v8a.apk` | Allow "Install unknown apps" when asked |
| Windows 10/11 | `Pulse-Setup-*.exe` or the portable `.zip` | SmartScreen: *More info → Run anyway* (unsigned) |
| macOS (Intel + Apple Silicon) | `Pulse-*-universal.dmg` | First launch: right-click → *Open* (unsigned) |
| Linux | `.AppImage` or `.deb` | `chmod +x Pulse-*.AppImage` |
| iPhone (iOS 17+) | `Pulse-iOS.ipa` | Unsigned: install it from your computer with [Sideloadly](https://sideloadly.io/index.html) using your Apple ID. A free Apple ID needs a re-sign every 7 days |

## How it works

| | Android | iPhone | Desktop |
|---|---|---|---|
| UI | Kotlin, Jetpack Compose | Swift, SwiftUI | Electron, Preact |
| Playback | Media3 / ExoPlayer | AVPlayer + Now Playing / remote commands | HTML audio + Web Audio (EQ, visualizer) |
| Downloads | yt-dlp via youtubedl-android (QuickJS) | Sent to the paired computer | yt-dlp standalone (Electron's Node.js solves YouTube's challenge) |
| Library | Room (SQLite) | JSON + files in the Files app | JSON store |
| Sync | Client: mDNS discovery, background worker | Client: Bonjour discovery | Hub: local HTTP server, pairing, merge, remote downloads |

The download engine updates itself (every 12 hours, falling back to the nightly build if a site changes), so most "download failed" problems fix themselves.

**Deep dive:** [ARCHITECTURE.md](ARCHITECTURE.md) explains every subsystem with diagrams and links each of the ~580 functions to its line in the source.

## Build it yourself

```bash
# Desktop
cd desktop && npm install
npm start                 # run
npm test                  # unit tests
npm run dist:win          # or dist:mac / dist:linux

# Android (JDK 17 + Android SDK)
cd android
./gradlew testDebugUnitTest
./gradlew assembleRelease # APKs in app/build/outputs/apk/release/

# iPhone (macOS + Xcode 16, brew install xcodegen)
cd ios
xcodegen generate && open Pulse.xcodeproj
scripts/ci.sh test        # unit, live-hub and UI tests on a simulator
scripts/ci.sh ipa         # unsigned build/Pulse-iOS.ipa
```

**Releases:** push a tag like `v1.0.1` and [`release.yml`](.github/workflows/release.yml) builds every platform and publishes them.
To sign Android builds with your own key (so updates install over each other), add these repository secrets:
`PULSE_KEYSTORE_BASE64`, `PULSE_KEYSTORE_PASSWORD`, `PULSE_KEY_ALIAS`, `PULSE_KEY_PASSWORD`.

**Website:** [`website/`](website) is published by [`pages.yml`](.github/workflows/pages.yml) once GitHub Pages is set to *Source: GitHub Actions*.

## Repository

```
android/    Pulse for Android
ios/        Pulse for iPhone (XcodeGen project.yml)
desktop/    Pulse for Windows, macOS and Linux
website/    Landing page (GitHub Pages)
docs/       Screenshots
```

---

Downloading from YouTube, SoundCloud or Spotify may break those services' terms of use. Use Pulse for music you have the rights to, such as your own uploads or Creative Commons tracks.
