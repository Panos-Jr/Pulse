package dev.pulse.player.download

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Turns whatever the user pasted into something yt-dlp can fetch.
 * YouTube / SoundCloud / most sites -> passed straight through.
 * Spotify -> audio is DRM-protected, so we read title + artist + length from the page and
 *            pick the YouTube result whose duration matches.
 */
object LinkResolver {
    sealed interface Source {
        data class Direct(val url: String) : Source
        /** A Spotify song, found on YouTube by title, artist and length. */
        data class Matched(val title: String, val artist: String, val durationSec: Long, val spotifyId: String? = null) : Source {
            /** Remembered as the song's source, so the same Spotify song is never downloaded twice. */
            val spotifyUrl get() = spotifyId?.let { "https://open.spotify.com/track/$it" }
            val query get() = listOf(artist, title).filter { it.isNotBlank() }.joinToString(" - ")
        }
        /** A Spotify playlist or album: each song is matched on its own. key: the link without ?si=... */
        data class SpotifyList(val key: String, val list: OutputParser.SpotifyList) : Source
    }

    private val urlRegex = Regex("""https?://\S+""")
    private val spotifyTrack = Regex("""open\.spotify\.com/(?:intl-[\w-]+/)?track/[A-Za-z0-9]+""")
    private val spotifyList = Regex("""open\.spotify\.com/(?:intl-[\w-]+/)?(?:embed/)?(playlist|album)/([A-Za-z0-9]+)""")
    private val spotifyAny = Regex("""(?:open\.spotify\.com|spotify\.link)/""")

    fun extractUrl(text: String): String? = urlRegex.find(text)?.value?.trimEnd(')', '.', ',', '"', '\'')

    suspend fun resolve(url0: String): Source = withContext(Dispatchers.IO) {
        // spotify.link/... short links: find out where they point first
        val url = if (url0.contains("spotify.link/"))
            Http.get(url0, userAgent = "Mozilla/5.0")?.let { Regex("""open\.spotify\.com/[^"'<>\s]+""").find(it)?.value }?.let { "https://" + it.replace("&amp;", "&") } ?: url0
        else url0
        when {
            spotifyTrack.containsMatchIn(url) -> {
                // A crawler UA gets server-rendered HTML with og/music meta tags
                val html = Http.get(url, userAgent = "facebookexternalhit/1.1")
                    ?: error("Spotify track not found")
                val m = OutputParser.parseSpotify(html) ?: error("Couldn't read that Spotify track")
                Source.Matched(m.title, m.artist, m.durationSec, Regex("""track/([A-Za-z0-9]+)""").find(url)?.groupValues?.get(1))
            }
            spotifyList.containsMatchIn(url) -> {
                val (type, id) = spotifyList.find(url)!!.destructured
                val html = Http.get("https://open.spotify.com/embed/$type/$id", userAgent = "Mozilla/5.0")
                    ?: error("Spotify $type not found")
                val list = OutputParser.parseSpotifyList(html)?.takeIf { it.tracks.isNotEmpty() }
                    ?: error("Couldn't read that Spotify $type. Spotify may have changed its page; single songs still work.")
                Source.SpotifyList("https://open.spotify.com/$type/$id", list)
            }
            spotifyAny.containsMatchIn(url) -> error("That Spotify link isn't a song, playlist or album")
            else -> Source.Direct(url)
        }
    }
}
