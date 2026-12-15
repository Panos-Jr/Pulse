package dev.pulse.player.sync

import java.security.MessageDigest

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

    /** Local id for a song received from the other device. */
    fun idForKey(key: String) = if (isSourceKey(key)) key else "Sync_$key"
}
