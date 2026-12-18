package dev.pulse.player.download

/** Pure parsing helpers (no Android dependencies) so they can be unit-tested on the JVM. */
object OutputParser {
    const val MARK = "@@PULSE@@"
    const val SEP = "@@|@@"
    const val NOW = "@@NOW@@"

    private val itemLine = Regex("""\[download] Downloading (?:item|video) (\d+) of (\d+)""")

    /** "[download] Downloading item 3 of 25" -> (3, 25) */
    fun parseItem(line: String): Pair<Int, Int>? =
        itemLine.find(line)?.let { it.groupValues[1].toInt() to it.groupValues[2].toInt() }

    val DOWNLOAD_FIELDS = listOf(
        "filepath", "id", "extractor_key", "title",
        "artists.0,artist,uploader,channel", "track", "duration", "webpage_url",
    )
    val SEARCH_FIELDS = listOf("id", "title", "uploader,channel,artist", "duration", "webpage_url,url")

    fun template(fields: List<String>) = MARK + fields.joinToString(SEP) { "%($it)s" }

    private fun na(s: String?) = s?.takeIf { it.isNotBlank() && it != "NA" }

    // ── Downloads ──────────────────────────────────────────

    data class Downloaded(
        val path: String, val id: String, val extractor: String,
        val title: String, val artist: String, val durationMs: Long, val pageUrl: String?,
    ) { val key get() = "${extractor}_$id" }

    fun parseDownload(line: String): Downloaded? {
        if (!line.startsWith(MARK)) return null
        val p = line.removePrefix(MARK).split(SEP)
        if (p.size < DOWNLOAD_FIELDS.size) return null
        val path = na(p[0]) ?: return null
        val artistMeta = na(p[4]) ?: "Unknown artist"
        // Prefer the clean "track" tag (YouTube Music / SoundCloud), fall back to the video title
        val (title, artist) = MetaCleaner.clean(na(p[5]) ?: na(p[3]) ?: "Unknown", artistMeta)
        return Downloaded(
            path = path, id = na(p[1]) ?: path.hashCode().toString(), extractor = na(p[2]) ?: "Generic",
            title = title, artist = artist,
            durationMs = ((p[6].toDoubleOrNull() ?: 0.0) * 1000).toLong(),
            pageUrl = na(p[7]),
        )
    }

    // ── Search ─────────────────────────────────────────────

    enum class Source(val label: String, val prefix: String, val extractorKey: String) {
        YOUTUBE("YouTube", "ytsearch20:", "Youtube"),
        SOUNDCLOUD("SoundCloud", "scsearch20:", "Soundcloud"),
    }

    data class SearchHit(
        val id: String, val title: String, val artist: String, val durationSec: Long,
        val url: String, val thumbnail: String?, val source: Source,
    ) { val key get() = "${source.extractorKey}_$id" }

    fun parseSearch(line: String, source: Source): SearchHit? {
        if (!line.startsWith(MARK)) return null
        val p = line.removePrefix(MARK).split(SEP)
        if (p.size < SEARCH_FIELDS.size) return null
        val id = na(p[0]) ?: return null
        val url = na(p[4]) ?: return null
        val thumb = when (source) {
            Source.YOUTUBE -> "https://i.ytimg.com/vi/$id/mqdefault.jpg"
            Source.SOUNDCLOUD -> null  // filled from a separate field below if present
        }
        return SearchHit(
            id = id, title = na(p[1]) ?: "Untitled", artist = na(p[2]) ?: "",
            durationSec = p[3].toDoubleOrNull()?.toLong() ?: 0, url = url,
            thumbnail = p.getOrNull(5)?.let(::na)?.replace("-original.", "-t300x300.") ?: thumb,
            source = source,
        )
    }

    // ── Spotify ────────────────────────────────────────────

    data class SpotifyMeta(val title: String, val artist: String, val durationSec: Long)

    private fun meta(html: String, key: String) =
        Regex("""<meta (?:property|name)="${Regex.escape(key)}" content="([^"]*)"""")
            .find(html)?.groupValues?.get(1)?.let(::decodeEntities)?.trim()?.takeIf { it.isNotEmpty() }

    fun parseSpotify(html: String): SpotifyMeta? {
        val title = meta(html, "og:title") ?: return null
        val artist = meta(html, "music:musician_description")
            ?: meta(html, "og:description")?.split(" · ")?.firstOrNull()
            ?: Regex("""<title>.*? by (.*?) \| Spotify</title>""").find(html)?.groupValues?.get(1)?.let(::decodeEntities)
            ?: ""
        val duration = meta(html, "music:duration")?.toLongOrNull() ?: 0
        return SpotifyMeta(title, artist.split(",").first().trim(), duration)
    }

    /** One song of a Spotify playlist or album. index: its place in the list (1-based). */
    data class SpotifyItem(val spotifyId: String?, val title: String, val artist: String, val durationSec: Long, val index: Int)
    data class SpotifyList(val type: String, val name: String, val tracks: List<SpotifyItem>, val maybeMore: Boolean)

    /**
     * A Spotify playlist or album from its embed page (open.spotify.com/embed/playlist/<id>): name and songs.
     * The page has the whole album, or the first 100 songs of a playlist. Null if the page changed. Same as parse.js.
     */
    fun parseSpotifyList(html: String): SpotifyList? = runCatching {
        val json = Regex("""<script id="__NEXT_DATA__" type="application/json">([\s\S]*?)</script>""").find(html)?.groupValues?.get(1) ?: return null
        val e = org.json.JSONObject(json).getJSONObject("props").getJSONObject("pageProps").getJSONObject("state")
            .getJSONObject("data").getJSONObject("entity")
        val type = e.optString("type")
        if (type != "playlist" && type != "album") return null
        val list = e.optJSONArray("trackList") ?: return null
        val tracks = (0 until list.length()).mapNotNull { i -> list.optJSONObject(i) }
            .filter { it.optString("title").isNotBlank() && it.optString("entityType", "track") == "track" }
            .mapIndexed { i, t ->
                SpotifyItem(
                    spotifyId = t.optString("uri").substringAfterLast(':').ifBlank { null },
                    title = t.optString("title").trim(),
                    artist = t.optString("subtitle").replace('\u00a0', ' ').split(",").first().trim(),
                    durationSec = Math.round(t.optLong("duration") / 1000.0), index = i + 1,
                )
            }
        SpotifyList(type, e.optString("name").ifBlank { e.optString("title", "Spotify playlist") }.trim(), tracks, type == "playlist" && tracks.size >= 100)
    }.getOrNull()

    fun decodeEntities(s: String): String = s
        .replace(Regex("&#(\\d+);")) { it.groupValues[1].toInt().toChar().toString() }
        .replace(Regex("&#x([0-9a-fA-F]+);")) { it.groupValues[1].toInt(16).toChar().toString() }
        .replace("&quot;", "\"").replace("&apos;", "'").replace("&lt;", "<").replace("&gt;", ">")
        .replace("&amp;", "&")

    // ── Errors ─────────────────────────────────────────────

    /** True when the failure looks like YouTube blocking an outdated/unauthenticated client. */
    fun isYoutubeBlock(raw: String?): Boolean {
        val s = raw?.lowercase() ?: return false
        return "403" in s || "not a bot" in s || "requested format is not available" in s ||
            "signature" in s || "challenge" in s || "javascript runtime" in s || "po token" in s ||
            "only images are available" in s
    }

    fun friendlyError(raw: String?): String {
        val s = raw.orEmpty()
        val l = s.lowercase()
        return when {
            "drm protected" in l -> "This track is DRM-protected and can't be downloaded."
            "not a bot" in l -> "YouTube wants a bot check from this network. Wait a bit, or switch between Wi-Fi and mobile data."
            "429" in l || "too many requests" in l -> "Too many requests right now — try again in a few minutes."
            "403" in l -> "YouTube refused the download. The engine was updated — try again shortly."
            "private video" in l || "video unavailable" in l || "not available" in l && "format" !in l ->
                "This track is unavailable, private or blocked in your country."
            "unsupported url" in l -> "That site or link isn't supported."
            "no video formats" in l || "requested format" in l -> "No downloadable audio was found for this link."
            "unable to download webpage" in l || "failed to resolve" in l || "timed out" in l ||
                "network is unreachable" in l || "connection" in l -> "Network problem — check your connection."
            else -> s.lineSequence().lastOrNull { it.contains("ERROR") }
                ?.replace(Regex("""^.*?ERROR:\s*(\[[^\]]+]\s*)?([\w-]+:\s*)?"""), "")
                ?.take(200)
                ?: s.lineSequence().lastOrNull { it.isNotBlank() }?.take(200)
                ?: "Download failed."
        }
    }
}
