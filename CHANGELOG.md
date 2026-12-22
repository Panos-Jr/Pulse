# Changelog

Each section is shown in the apps' update prompt and on the release page.

## 1.4.0

- New: **computer to computer sync.** On one computer, go to Settings → Sync → **Pair a phone or computer**. On the other, go to Settings → **Connect to a computer**, pick it (or type its address; a Tailscale or ZeroTier address works too) and enter the code. Songs, likes, lyrics, playlists, covers and removals sync both ways, with the same rules as phones. It syncs when Pulse starts, every 30 minutes, and on Sync now. Removals made on the other computer ask first: **Remove here too** or **Keep & send back**.
- **Much faster sync**, measured on a simulated 60 ms, 50 Mbit/s link (like Wi-Fi between rooms, or ZeroTier):
  - Songs move 4 at a time over connections that stay open, instead of one at a time with a new connection each.
  - Computer → phone, 42 songs: 14.5 s → 10.3 s, which is basically the link's limit. Phone ↔ phone merge: 17.0 s → 10.7 s.
  - First sync of 3000 songs: 229 s → 49 s.
  - A sync where nothing changed, with 3000 songs: 4.1 s and 20.5 MB → 0.4 s and 0.2 MB. Song lists are now compressed, and lyrics only travel when the other side lacks them.
  - The computer no longer rechecks every file for every song it sends.
  - Android reads all file sizes in one query and skips database writes for songs that didn't change.
  - A phone hosting a phone-to-phone session keeps connections open and serves several songs at once.
- iPhone: tapping Sync while a sync was already running now runs another sync right after. Before, that request was dropped.

## 1.3.4

- Spotify links download one song again. To find the song on YouTube, Pulse checks the top 6 search results for one with the right length. That search was counted as a 6-song playlist: it showed "1 of 6", created a playlist, and if any error came up, it retried and saved a second, different match. Desktop and Android.
- New: Spotify **playlists and albums**. Pulse matches each song on YouTube the same way, by title, artist and length, and saves them as a playlist with Spotify's name and order. Songs it can't find are listed by name. Pasting the same link again only fetches songs that aren't in your library yet. Spotify shares the whole album, but only the first 100 songs of a playlist without an account. Desktop and Android; the iPhone gets this through your computer. spotify.link short links work too.

## 1.3.3

- Desktop: the mini player's play button is round again. With the new volume control the buttons were being squeezed; now they keep their size and the controls use the full width. (Nothing changed in the phone apps: they share the version number.)

## 1.3.2

- Phone: when a computer removed songs that are still on your phone, Pulse asks first: **Remove here too**, or **Keep & send back** (they go back to the computer). Nothing is removed from the phone until you choose. Songs you remove on the phone still go through without asking.
- Phone: new **Sync on mobile data** setting. It's off by default, so automatic syncs wait for Wi-Fi. Sync now always works on any connection.
- iPhone: your paired computers are kept even if you delete and reinstall the app.
- Desktop: pairing a phone again (for example after reinstalling Pulse on it) replaces its old entry instead of adding a second one.
- Android: Pulse asks once for the Music/Pulse folder, so lyrics are kept as .lrc files next to your songs by default.
- Desktop: the mini player has a volume control (slider, mute, or scroll).
- Desktop: "Finding lyrics 0 / 1" no longer sticks in the title bar, and lyric and artwork searches no longer get blocked after it.
- Desktop: the volume slider (and every other setting) updates straight away again.

## 1.3.1

- Songs you remove stay removed. The removal is passed on in every sync, so your computers and phones remove the song too instead of sending it back. A song you download again later comes back as normal.
- No more duplicate copies after syncing. The same file is now recognised on every device by its content, even after a reinstall when the phone has forgotten where a song came from. A transfer that timed out and was retried is saved only once.
- Android: the scan when Pulse opens no longer brings back songs you removed.
- New: **Find duplicates** (desktop: Settings or the library menu; Android: ⋮ menu). It lists songs that are in your library twice (the same file, or the same title, artist and length, including "Faint (1)" or "Higher 2" style copies) and keeps the best copy of each.
- Desktop: opening Settings no longer freezes the rest of the window (buttons, highlights and the volume slider stopped updating until a restart).
- Desktop: a problem in one screen now shows a message there instead of freezing the whole app.

## 1.3.0
- Cover art: find it online (Apple Music, Deezer) or choose your own image, on every app; changes sync
- Lyrics and covers are found even when the uploader isn't the artist (title-only search, matched by length)
- Updates: Pulse checks for new versions; desktop installs with one click, Android downloads and installs the new version
- Phones scan the Pulse folder when they open and keep lyrics as .lrc files next to the songs
- Bigger, easier "back to full player" button in the mini player

## 1.2.0
- Pair a phone with several computers; "Sync all" makes them all match
- Phone to phone: merge two phones, or send a selection (iPhone and Android)
- Full-screen player fits any window size

## 1.1.1
- Alternative addresses (Tailscale) with a challenge–response check
- iPhone full-screen player fix for large cover art

## 1.1.0
- Pulse for iPhone (sideload with Sideloadly); downloads run on your computer

## 1.0.0
- First release: desktop, Android, Wi-Fi sync, synced lyrics
