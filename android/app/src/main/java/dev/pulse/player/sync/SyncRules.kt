package dev.pulse.player.sync

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Same rules as the desktop app's syncCore.js (shared test fixtures keep them identical). */
object SyncRules {
    const val CHUNK = 256 * 1024

    /** Content fingerprint: whole file if ≤512 KiB, else first+last 256 KiB; then the size as text. */
    fun contentKey(size: Long, readAt: (pos: Long, len: Int) -> ByteArray): String {
        val md = MessageDigest.getInstance("SHA-1")
        if (size <= 2L * CHUNK) md.update(readAt(0, size.toInt()))
        else { md.update(readAt(0, CHUNK)); md.update(readAt(size - CHUNK, CHUNK)) }
        md.update(size.toString().toByteArray(Charsets.UTF_8))
        return "C_" + md.digest().joinToString("") { "%02x".format(it) }.take(24)
    }

    private val sourceKey = Regex("""^(Youtube|Soundcloud|Bandcamp|Vimeo|Generic|[A-Z][A-Za-z]+)_[\w-]+$""")
    fun isSourceKey(k: String?) = k != null && !k.startsWith("C_") && !k.startsWith("Local_") && !k.startsWith("Sync_") && sourceKey.matches(k)

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    fun sha256Hex(s: String) = hex(MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)))
    /** Non-secret id the hub uses to find this phone's pairing: first 32 hex of sha256(sha256(token)). */
    fun deviceId(token: String) = sha256Hex(sha256Hex(token)).take(32)
    /** What only the real hub (which stores sha256(token)) can answer to a nonce. */
    fun verifyProof(token: String, nonce: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(sha256Hex(token).toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return hex(mac.doFinal("pulse-verify:$nonce".toByteArray(Charsets.UTF_8)))
    }

    /** Newest wins per field group (same as the hub's mergeMeta); an unstamped "no lyrics" never beats real lyrics. */
    fun mergeMeta(a: WireTrack, b: WireTrack): WireTrack {
        val like = if (b.likedAt > a.likedAt) b else a
        fun has(t: WireTrack) = !t.lyricsSynced.isNullOrEmpty() || !t.lyricsPlain.isNullOrEmpty()
        var lyr = if (b.lyricsAt > a.lyricsAt) b else a
        val other = if (lyr === a) b else a
        if (!has(lyr) && has(other) && lyr.lyricsAt <= 0) lyr = other
        return a.copy(liked = like.liked, likedAt = like.likedAt, lyricsSynced = lyr.lyricsSynced?.ifEmpty { null }, lyricsPlain = lyr.lyricsPlain?.ifEmpty { null },
            lyricsOffsetMs = lyr.lyricsOffsetMs, lyricsAt = lyr.lyricsAt, plays = maxOf(a.plays, b.plays))
    }

    /** Newest change (edit or deletion) wins; deletions stay as tombstones. */
    fun mergePlaylists(local: List<WirePlaylist>, remote: List<WirePlaylist>): List<WirePlaylist> {
        fun stamp(p: WirePlaylist) = maxOf(p.updatedAt, p.deletedAt ?: 0)
        val out = LinkedHashMap<String, WirePlaylist>(); local.forEach { out.putIfAbsent(it.id, it) }
        for (r in remote) { val l = out[r.id]; if (l == null || stamp(r) > stamp(l)) out[r.id] = r }
        return out.values.sortedBy { it.createdAt }
    }

    /** Removed songs: newest removal per key wins; at most MAX_REMOVED are kept (newest first). Same as syncCore.js. */
    const val MAX_REMOVED = 5000
    fun mergeRemoved(a: List<Removal>, b: List<Removal>): List<Removal> {
        val m = HashMap<String, Long>()
        for (r in a + b) if (r.key.isNotEmpty() && r.at > 0) m[r.key] = maxOf(m[r.key] ?: 0, r.at)
        return m.map { Removal(it.key, it.value) }.sortedByDescending { it.at }.take(MAX_REMOVED)
    }
    /** A removal stops counting once that song was added again after it. */
    fun stillRemoved(r: Removal, copies: List<WireTrack>) = copies.none { it.key == r.key && it.addedAt > r.at }

    /** Local id for a song received from the other device. */
    fun idForKey(key: String) = if (isSourceKey(key)) key else "Sync_$key"
}
