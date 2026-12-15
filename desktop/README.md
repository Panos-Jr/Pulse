# Pulse Desktop

The desktop companion to Pulse for Android. It runs on Windows, macOS and Linux.

## What it does
- **Search & download:** search YouTube or SoundCloud in the app, or paste any link (songs, playlists,
  Spotify tracks). **Ctrl+V anywhere** downloads a copied link, and you can drag links onto the window.
- **Playlists:** create them, drag songs onto them, reorder by dragging, and export as `.m3u`. A downloaded
  YouTube or SoundCloud playlist becomes a Pulse playlist automatically, in its original order.
- **Synced lyrics:** full-screen karaoke view, click a line to jump there, and a ± sync nudge per song. Lyrics are
  stored offline, saved as `.lrc` next to each song, and you can paste or edit lyrics yourself.
- **Desktop lyrics:** a floating, transparent, always-on-top karaoke line that fills with colour as it's
  sung. Lock it so clicks pass through (Ctrl+Alt+L to toggle).
- **Mini player:** a small always-on-top window with lyrics.
- **Equalizer:** 10 bands, presets and preamp, plus playback speed and a sleep timer (fades out).
- **Visualizer**, and an **accent colour that follows the cover art** of what's playing.
- **System integration:** media keys, the Windows media flyout, macOS Now Playing, Linux MPRIS, and a tray menu
  with controls. Global hotkeys Ctrl+Alt+P / ← / → work even when Pulse isn't focused.
- **Command palette (Ctrl+K):** play anything, run any command, or paste a link.
- **Bulk import:** drop files or folders onto the window. Your **Music/Pulse** folder is watched, so copy music in and it
  appears. Imported files stay where they are.
- **Insights:** library stats, top artists, and lyrics coverage.
- Picks up where you left off: queue, position, volume and EQ are restored on launch.
- The download engine (yt-dlp) is bundled and updates itself. If YouTube blocks a download, Pulse switches
  to the nightly build and retries. Electron's built-in Node.js solves YouTube's challenge, so there's nothing to install.

## Phone sync (Wi-Fi)
Settings → Phone sync → turn it on → **Pair a phone**. On the phone: ⋮ → **Sync with computer**, pick the computer, and type
the 6-digit code. After that, songs, lyrics, liked songs and playlists sync both ways on your local network. Nothing goes
through the internet. Edits go newest-wins, playlist deletions sync, and song deletions never do.
On Windows, allow Pulse on *private* networks when the firewall asks.

## Install
- **Windows:** run `Pulse-Setup.exe` (built by the GitHub workflow), or unzip `Pulse-…-win-x64.zip` and run `Pulse.exe`.
  SmartScreen may warn because the app isn't code-signed: choose *More info → Run anyway*.
- **macOS:** open the `.dmg` (built by the GitHub workflow). The first time, right-click Pulse → *Open*, because it's unsigned.
- **Linux:** `chmod +x Pulse-*.AppImage && ./Pulse-*.AppImage`, or install the `.deb`.

## Develop
```
npm install
npm start          # run
npm test           # unit tests
npm run e2e        # drives the real app with Playwright (needs a display, or xvfb-run)
npm run dist:win   # or dist:mac / dist:linux (each fetches its yt-dlp first)
```
**macOS builds** need a Mac. The easiest route is GitHub: push this folder to a repository, and `.github/workflows/build.yml` builds Windows (installer), macOS (.dmg) and Linux on GitHub's machines. Download them from the run's **Artifacts**.

## Where things live
- Music: `~/Music/Pulse` (you can change this in Settings). Files are named `Artist - Title.ext`, with `.lrc` lyrics next to them.
- Library, settings and cover art are in the app data folder (Settings → App data → Open).

Downloading from YouTube, SoundCloud or Spotify may break their terms. Use it for music you have the rights to.
