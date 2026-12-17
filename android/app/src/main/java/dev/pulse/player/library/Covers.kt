package dev.pulse.player.library

import android.net.Uri
import dev.pulse.player.PulseApp
import dev.pulse.player.data.Track
import dev.pulse.player.lyrics.Lookup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

/**
 * Cover art: find it online (Apple Music, Deezer via [Lookup]), pick an image, or fill in every missing one.
 * Each change gets a new file name (no stale image caches) and an artAt stamp, so sync passes the newest cover on.
 */
class Covers(private val app: PulseApp) {
    private val dao get() = app.db.tracks()
    data class Summary(val found: Int, val notFound: Int, val failed: Int)

    suspend fun search(t: Track): List<Lookup.Cover> = withContext(Dispatchers.IO) { Lookup.findArtwork(t.title, t.artist, t.durationMs / 1000) }

    /** Saves image bytes as the song's cover. Returns false if it isn't a JPEG/PNG/WebP. */
    suspend fun set(t: Track, bytes: ByteArray, at: Long = System.currentTimeMillis()): Boolean = withContext(Dispatchers.IO) {
        if (sniff(bytes) == null) return@withContext false
        val dest = File(app.importer.artDir, "${safe(t.id)}-$at.img")
        dest.writeBytes(bytes)
        dao.setArt(t.id, dest.absolutePath, at)
        t.artworkPath?.let { old -> File(old).takeIf { it != dest && it.parentFile == app.importer.artDir }?.delete() }
        true
    }

    /** Downloads a cover from a search result (https only, ≤ 15 MB). */
    suspend fun apply(t: Track, url: String): Boolean = withContext(Dispatchers.IO) { set(t, download(url)) }

    /** Uses an image the user picked. */
    suspend fun fromUri(t: Track, uri: Uri): Boolean = withContext(Dispatchers.IO) {
        val bytes = app.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@withContext false
        if (bytes.size > MAX) throw IOException("Image is too large")
        set(t, bytes)
    }

    /** Gives every song without a cover the best match found online (2 at a time). */
    suspend fun findMissing(onProgress: (Int, Int) -> Unit = { _, _ -> }): Summary = coroutineScope {
        val todo = dao.withoutArt()
        val done = AtomicInteger(); val found = AtomicInteger(); val none = AtomicInteger(); val failed = AtomicInteger()
        val gate = Semaphore(2)
        todo.map { t ->
            async(Dispatchers.IO) {
                gate.withPermit {
                    try {
                        val best = search(t).firstOrNull()
                        if (best != null && apply(t, best.url)) found.incrementAndGet() else none.incrementAndGet()
                    } catch (e: Exception) { failed.incrementAndGet() }
                    onProgress(done.incrementAndGet(), todo.size)
                }
            }
        }.awaitAll()
        Summary(found.get(), none.get(), failed.get())
    }

    companion object {
        const val MAX = 15 * 1024 * 1024
        fun sniff(b: ByteArray): String? = when {
            b.size > 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() -> "jpg"
            b.size > 3 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() -> "png"
            b.size > 12 && String(b, 8, 4, Charsets.US_ASCII) == "WEBP" -> "webp"
            else -> null
        }
        fun safe(id: String) = id.replace(Regex("[^\\w-]"), "_").take(80)

        fun download(url: String): ByteArray {
            require(url.startsWith("https://")) { "Not a secure image link" }
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 10_000; c.readTimeout = 30_000
            try {
                if (c.responseCode !in 200..299) throw IOException("Couldn't download the image (${c.responseCode})")
                val out = java.io.ByteArrayOutputStream()
                c.inputStream.use { s ->
                    val buf = ByteArray(64 * 1024)
                    while (true) { val n = s.read(buf); if (n < 0) break; out.write(buf, 0, n); if (out.size() > MAX) throw IOException("Image is too large") }
                }
                return out.toByteArray()
            } finally { c.disconnect() }
        }
    }
}
