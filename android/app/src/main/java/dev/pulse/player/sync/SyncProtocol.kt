package dev.pulse.player.sync

import org.json.JSONArray
import org.json.JSONObject

/** One song as the two apps describe it to each other. */
data class WireTrack(
    val key: String, val title: String, val artist: String, val album: String? = null,
    val durationMs: Long = 0, val ext: String = "m4a", val size: Long = 0, val hasArt: Boolean = false,
    val liked: Boolean = false, val likedAt: Long = 0, val plays: Int = 0,
    val lyricsSynced: String? = null, val lyricsPlain: String? = null, val lyricsOffsetMs: Long = 0, val lyricsAt: Long = 0,
    /** When the cover was last changed by hand or found online (0 = never); the newest cover wins in a sync. */
    val artAt: Long = 0,
    /** Content fingerprint of the file, so the same file matches on every device whatever its key (null from old versions). */
    val hash: String? = null,
    /** When this device got the song; a removal made before that no longer applies to it. */
    val addedAt: Long = 0,
    /** Lite merge (see SyncEngine): the lyrics version this phone has, so the hub only sends text it lacks. */
    val lyricsKnownAt: Long? = null,
    /** In a lite merge answer: the phone's lyrics are still the newest; keep them (the text was left out). */
    val lyricsSame: Boolean = false,
) {
    fun toJson() = JSONObject().apply {
        put("key", key); put("title", title); put("artist", artist); put("album", album ?: JSONObject.NULL)
        put("durationMs", durationMs); put("ext", ext); put("size", size); put("hasArt", hasArt)
        put("liked", liked); put("likedAt", likedAt); put("plays", plays)
        put("lyricsSynced", lyricsSynced ?: JSONObject.NULL); put("lyricsPlain", lyricsPlain ?: JSONObject.NULL)
        put("lyricsOffsetMs", lyricsOffsetMs); put("lyricsAt", lyricsAt); put("artAt", artAt)
        put("hash", hash ?: JSONObject.NULL); put("addedAt", addedAt)
        lyricsKnownAt?.let { put("lyricsKnownAt", it) }
    }
    companion object {
        fun from(o: JSONObject) = WireTrack(
            key = o.getString("key"), title = o.str("title") ?: "Unknown", artist = o.str("artist") ?: "Unknown artist",
            album = o.str("album"), durationMs = o.optLong("durationMs"), ext = o.str("ext") ?: "m4a", size = o.optLong("size"),
            hasArt = o.optBoolean("hasArt"), liked = o.optBoolean("liked"), likedAt = o.optLong("likedAt"), plays = o.optInt("plays"),
            lyricsSynced = o.str("lyricsSynced"), lyricsPlain = o.str("lyricsPlain"),
            lyricsOffsetMs = o.optLong("lyricsOffsetMs"), lyricsAt = o.optLong("lyricsAt"), artAt = o.optLong("artAt"),
            hash = o.str("hash"), addedAt = o.optLong("addedAt"), lyricsSame = o.optBoolean("lyricsSame"),
        )
    }
}

data class WirePlaylist(
    val id: String, val name: String, val keys: List<String>, val createdAt: Long, val updatedAt: Long, val deletedAt: Long? = null,
) {
    fun toJson() = JSONObject().apply {
        put("id", id); put("name", name); put("keys", JSONArray(keys)); put("createdAt", createdAt)
        put("updatedAt", updatedAt); put("deletedAt", deletedAt ?: JSONObject.NULL)
    }
    companion object {
        fun from(o: JSONObject) = WirePlaylist(
            id = o.getString("id"), name = o.str("name") ?: "",
            keys = o.optJSONArray("keys")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList(),
            createdAt = o.optLong("createdAt"), updatedAt = o.optLong("updatedAt"),
            deletedAt = if (o.isNull("deletedAt") || !o.has("deletedAt")) null else o.getLong("deletedAt"),
        )
    }
}

/** One way to reach the computer. kind: lan, tailscale, other (reported by the computer) or null; manual if typed in. */
data class Endpoint(val host: String, val port: Int, val kind: String? = null, val manual: Boolean = false) {
    val id get() = "$host:$port"
    val label get() = when (kind) { "tailscale" -> "Tailscale"; "lan" -> "Home network"; "other" -> "Other network"; else -> if (manual) "Added by you" else "" }
    fun toJson(): JSONObject = JSONObject().put("host", host).put("port", port).put("kind", kind ?: JSONObject.NULL).put("manual", manual)
    companion object {
        fun from(o: JSONObject) = Endpoint(o.getString("host"), o.getInt("port"), o.str("kind"), o.optBoolean("manual"))
        /** "100.1.2.3", "pc.tailnet.ts.net:47800", "http://10.0.0.2:47800/" → Endpoint, or null if it isn't an address. */
        fun parse(raw: String, defaultPort: Int): Endpoint? {
            var a = raw.trim().removePrefix("http://").removePrefix("https://").substringBefore('/')
            var port = defaultPort
            if (a.count { it == ':' } == 1) { port = a.substringAfter(':').toIntOrNull() ?: return null; a = a.substringBefore(':') }
            if (a.isEmpty() || !Regex("^[A-Za-z0-9.\\-]+$").matches(a) || port !in 1..65535) return null
            return Endpoint(a, port, if (a.startsWith("100.")) "tailscale" else null, manual = true)
        }
    }
}

/** A song removed on some device at a time; every device keeps the list so the song doesn't come back. */
data class Removal(val key: String, val at: Long) {
    fun toJson(): JSONObject = JSONObject().put("key", key).put("at", at)
    companion object {
        fun from(o: JSONObject) = Removal(o.optString("key"), o.optLong("at"))
        fun list(a: JSONArray?) = a?.let { (0 until it.length()).mapNotNull { i -> a.optJSONObject(i)?.let(::from) } } ?: emptyList()
    }
}

data class Manifest(
    val name: String, val tracks: List<WireTrack>, val playlists: List<WirePlaylist>, val addresses: List<Endpoint> = emptyList(),
    /** null: the other side is an older version that doesn't pass removals on. */
    val removed: List<Removal>? = null,
    /** What the other side understands: "gzip" (compressed JSON both ways), "lite" (lyrics only when needed). */
    val features: Set<String> = emptySet(),
) {
    companion object {
        fun from(o: JSONObject) = Manifest(
            removed = if (o.has("removed")) Removal.list(o.optJSONArray("removed")) else null,
            features = o.optJSONArray("features")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() } ?: emptySet(),
            addresses = o.optJSONArray("addresses")?.let { a -> (0 until a.length()).map { Endpoint.from(a.getJSONObject(it)) } } ?: emptyList(),
            name = o.str("name") ?: "Computer",
            tracks = o.optJSONArray("tracks")?.let { a -> (0 until a.length()).map { WireTrack.from(a.getJSONObject(it)) } } ?: emptyList(),
            playlists = o.optJSONArray("playlists")?.let { a -> (0 until a.length()).map { WirePlaylist.from(a.getJSONObject(it)) } } ?: emptyList(),
        )
    }
}

internal fun JSONObject.str(k: String): String? = if (!has(k) || isNull(k)) null else getString(k)
