package dev.pulse.player.lyrics

import dev.pulse.player.download.Http
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/** Client for https://lrclib.net — free, open, no API key, has time-synced lyrics. */
object LrcLib {
    data class Result(val synced: String?, val plain: String?, val instrumental: Boolean)

    private const val BASE = "https://lrclib.net/api"

    fun find(title: String, artist: String, durationSec: Long): Result? =
        exact(title, artist, durationSec) ?: search(title, artist, durationSec)

    private fun exact(title: String, artist: String, durationSec: Long): Result? {
        if (artist.isBlank()) return null
        val q = "track_name=${Http.enc(title)}&artist_name=${Http.enc(artist)}" +
            if (durationSec > 0) "&duration=$durationSec" else ""
        val body = Http.get("$BASE/get?$q") ?: return null
        return parse(JSONObject(body))
    }

    private fun search(title: String, artist: String, durationSec: Long): Result? {
        val q = if (artist.isNotBlank())
            "track_name=${Http.enc(title)}&artist_name=${Http.enc(artist)}"
        else "q=${Http.enc(title)}"
        val arr = JSONArray(Http.get("$BASE/search?$q") ?: return null)
        val items = (0 until arr.length()).map { arr.getJSONObject(it) }
        // Prefer synced lyrics whose length is close to our audio
        val best = items.sortedWith(
            compareBy<JSONObject> { if (it.optString("syncedLyrics").isNullOrBlank()) 1 else 0 }
                .thenBy { if (durationSec > 0) abs(it.optDouble("duration", 0.0) - durationSec) else 0.0 }
        ).firstOrNull { durationSec <= 0 || abs(it.optDouble("duration", 0.0) - durationSec) < 8 }
        return best?.let(::parse)
    }

    private fun parse(o: JSONObject) = Result(
        synced = o.optString("syncedLyrics").takeIf { it.isNotBlank() && it != "null" },
        plain = o.optString("plainLyrics").takeIf { it.isNotBlank() && it != "null" },
        instrumental = o.optBoolean("instrumental"),
    )
}
