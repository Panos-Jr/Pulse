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
        data class Matched(val title: String, val artist: String, val durationSec: Long) : Source {
            val query get() = listOf(artist, title).filter { it.isNotBlank() }.joinToString(" - ")
        }
    }

    private val urlRegex = Regex("""https?://\S+""")
    private val spotifyTrack = Regex("""open\.spotify\.com/(?:intl-[\w-]+/)?track/[A-Za-z0-9]+""")
    private val spotifyAny = Regex("""(?:open\.spotify\.com|spotify\.link)/""")

    fun extractUrl(text: String): String? = urlRegex.find(text)?.value?.trimEnd(')', '.', ',', '"', '\'')

    suspend fun resolve(url: String): Source = withContext(Dispatchers.IO) {
        when {
            spotifyTrack.containsMatchIn(url) -> {
                // A crawler UA gets server-rendered HTML with og/music meta tags
                val html = Http.get(url, userAgent = "facebookexternalhit/1.1")
                    ?: error("Spotify track not found")
                val m = OutputParser.parseSpotify(html) ?: error("Couldn't read that Spotify track")
                Source.Matched(m.title, m.artist, m.durationSec)
            }
            spotifyAny.containsMatchIn(url) ->
                error("Only single Spotify track links are supported (not playlists, albums or short links)")
            else -> Source.Direct(url)
        }
    }
}
