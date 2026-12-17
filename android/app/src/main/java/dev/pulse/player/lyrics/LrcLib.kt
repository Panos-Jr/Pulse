package dev.pulse.player.lyrics

/** Lyrics from https://lrclib.net (free, open, no API key, time-synced). The search itself lives in [Lookup]. */
object LrcLib {
    data class Result(val synced: String?, val plain: String?, val instrumental: Boolean)

    /** Exact match, then "Artist - Title" from the title, then title only with a matching length. */
    fun find(title: String, artist: String, durationSec: Long): Result? = Lookup.findLyrics(title, artist, durationSec)
}
