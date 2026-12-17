package dev.pulse.player.sync

import android.net.Uri
import android.provider.OpenableColumns
import dev.pulse.player.PulseApp
import dev.pulse.player.data.LyricsState
import dev.pulse.player.data.Origin
import dev.pulse.player.data.Playlist
import dev.pulse.player.data.Track
import dev.pulse.player.library.LocalNames
import dev.pulse.player.library.Covers
import dev.pulse.player.library.MusicStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer

/** The phone's library, as the sync engine sees it. */
class AndroidSyncLocal(private val app: PulseApp) : SyncLocal {
    private val dao get() = app.db.tracks()
    private val cr get() = app.contentResolver
    private val keyToTrack = HashMap<String, Track>()
    private val idToKey = HashMap<String, String>()

    private fun uriOf(t: Track): Uri = if (t.uri.isNotEmpty()) Uri.parse(t.uri) else Uri.fromFile(File(t.filePath))

    /** (size, extension) without reading the file. */
    private fun info(t: Track): Pair<Long, String> {
        val uri = uriOf(t)
        val size = runCatching { cr.openFileDescriptor(uri, "r")?.use { it.statSize } }.getOrNull() ?: -1L
        val name = if (uri.scheme == "content") runCatching {
            cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull() else uri.lastPathSegment
        return size to (name?.let(LocalNames::ext)?.takeIf { it.isNotBlank() } ?: "m4a")
    }

    private fun keyOf(t: Track, size: Long): String? {
        t.syncKey?.let { return it }
        if (t.origin == Origin.DOWNLOADED && SyncRules.isSourceKey(t.id)) return t.id
        if (size <= 0) return null
        return runCatching {
            cr.openFileDescriptor(uriOf(t), "r")!!.use { pfd ->
                FileInputStream(pfd.fileDescriptor).channel.use { ch ->
                    SyncRules.contentKey(size) { pos, len ->
                        val buf = ByteBuffer.allocate(len); var p = pos
                        while (buf.hasRemaining()) { val n = ch.read(buf, p); if (n <= 0) break; p += n }
                        buf.array().copyOf(buf.position())
                    }
                }
            }
        }.getOrNull()
    }

    private fun Track.wire(key: String, size: Long, ext: String) = WireTrack(
        key = key, title = title, artist = artist, durationMs = durationMs, ext = ext, size = size,
        hasArt = artworkPath?.let { File(it).exists() } == true, liked = liked, likedAt = likedAt, plays = plays,
        lyricsSynced = lyricsSynced, lyricsPlain = lyricsPlain, lyricsOffsetMs = lyricsOffsetMs, lyricsAt = lyricsAt, artAt = artAt,
    )

    override suspend fun tracks(): List<WireTrack> = withContext(Dispatchers.IO) {
        keyToTrack.clear(); idToKey.clear()
        dao.all().filter { it.uri.isNotEmpty() || it.filePath.isNotEmpty() }.mapNotNull { t ->
            val (size, ext) = info(t)
            if (size <= 0) return@mapNotNull null                  // file gone or unreadable
            val key = keyOf(t, size) ?: return@mapNotNull null
            if (t.syncKey != key) dao.setSyncKey(t.id, key)          // hashed once, then cached
            if (keyToTrack.containsKey(key)) return@mapNotNull null  // same file twice in the library
            keyToTrack[key] = t; idToKey[t.id] = key
            t.wire(key, size, ext)
        }
    }

    override suspend fun playlists(): List<WirePlaylist> = withContext(Dispatchers.IO) {
        dao.allPlaylistsIncludingDeleted().map { p ->
            WirePlaylist(p.id, p.name, p.ids.mapNotNull { idToKey[it] }, p.createdAt, p.updatedAt, p.deletedAt)
        }
    }

    override suspend fun openAudio(key: String): Pair<InputStream, Long> = withContext(Dispatchers.IO) {
        val t = keyToTrack[key] ?: throw SyncError("Unknown song")
        val uri = uriOf(t)
        val len = cr.openFileDescriptor(uri, "r")!!.use { it.statSize }
        (cr.openInputStream(uri) ?: throw SyncError("Can't read file")) to len
    }

    override suspend fun art(key: String): Pair<ByteArray, String>? = withContext(Dispatchers.IO) {
        val f = keyToTrack[key]?.artworkPath?.let(::File)?.takeIf { it.exists() } ?: return@withContext null
        val head = f.inputStream().use { s -> ByteArray(4).also { s.read(it) } }
        f.readBytes() to if (head[0] == 0x89.toByte() && head[1] == 'P'.code.toByte()) "image/png" else "image/jpeg"
    }

    override fun tempFile(ext: String): File =
        File(app.cacheDir, "sync").apply { mkdirs() }.let { File(it, "in_${System.nanoTime()}.$ext") }

    override suspend fun saveIncoming(t: WireTrack, audio: File, art: File?) = withContext(Dispatchers.IO) {
        val id = SyncRules.idForKey(t.key)
        val artFile = art?.let { a -> File(app.importer.artDir, "${Covers.safe(id)}-${t.artAt}.img").also { a.copyTo(it, overwrite = true) } }
        val published = MusicStore.publish(app, audio, t.artist, t.title)
        val uri = published ?: run {   // couldn't reach Music/Pulse: keep a private copy
            val keep = File(app.getExternalFilesDir(null), "library/${LocalNames.fileName(t.artist, t.title, t.ext)}").apply { parentFile?.mkdirs() }
            audio.copyTo(keep, overwrite = true); Uri.fromFile(keep)
        }
        val track = Track(
            id = id, title = t.title, artist = t.artist, durationMs = t.durationMs, artworkPath = artFile?.absolutePath,
            uri = uri.toString(), origin = Origin.SYNCED, syncKey = t.key,
            liked = t.liked, likedAt = t.likedAt, plays = t.plays,
            lyricsSynced = t.lyricsSynced, lyricsPlain = t.lyricsPlain, lyricsOffsetMs = t.lyricsOffsetMs, lyricsAt = t.lyricsAt,
            lyricsState = if (t.lyricsSynced != null || t.lyricsPlain != null) LyricsState.FOUND else LyricsState.NOT_FETCHED,
            artAt = t.artAt,
        )
        dao.upsert(track)
        keyToTrack[t.key] = track; idToKey[id] = t.key
    }

    /** Sync key of a library song (after tracks() ran). */
    fun keyOf(id: String): String? = idToKey[id]

    override suspend fun attachArt(key: String, art: File, artAt: Long): Unit = withContext(Dispatchers.IO) {
        val t = keyToTrack[key] ?: return@withContext
        val hasArt = t.artworkPath?.let { File(it).exists() } == true
        if (hasArt && artAt in 1..t.artAt) return@withContext   // ours is as new or newer
        if (Covers(app).set(t, art.readBytes(), artAt)) keyToTrack[key] = t.copy(artAt = artAt)
    }

    override suspend fun applyMeta(merged: List<WireTrack>) = withContext(Dispatchers.IO) {
        for (m in merged) {
            val t = keyToTrack[m.key] ?: continue
            dao.applySynced(t.id, m.liked, m.likedAt, m.plays, m.lyricsSynced, m.lyricsPlain, m.lyricsOffsetMs, m.lyricsAt)
        }
    }

    override suspend fun applyPlaylists(merged: List<WirePlaylist>) = withContext(Dispatchers.IO) {
        for (p in merged) {
            val ids = p.keys.mapNotNull { keyToTrack[it]?.id }
            dao.upsertPlaylist(
                Playlist(
                    id = p.id, name = p.name, trackIds = if (p.deletedAt != null) "" else ids.joinToString("\n"),
                    createdAt = p.createdAt.takeIf { it > 0 } ?: System.currentTimeMillis(), updatedAt = p.updatedAt, deletedAt = p.deletedAt,
                )
            )
        }
    }
}
