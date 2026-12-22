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
import dev.pulse.player.library.Removals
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

    /**
     * Size and extension of every song in a single MediaStore query. Asking file by file costs two system calls per
     * song, and a sync lists the library several times: seconds of work on a big library even when nothing changed.
     */
    private fun infoAll(tracks: List<Track>): Map<String, Pair<Long, String>> {
        val byMediaId = HashMap<Long, Pair<Long, String>>()
        runCatching {
            cr.query(android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                arrayOf(android.provider.MediaStore.Audio.Media._ID, android.provider.MediaStore.Audio.Media.SIZE, android.provider.MediaStore.Audio.Media.DISPLAY_NAME),
                null, null, null)?.use { c ->
                while (c.moveToNext()) byMediaId[c.getLong(0)] = c.getLong(1) to (c.getString(2)?.let(LocalNames::ext)?.takeIf { it.isNotBlank() } ?: "m4a")
            }
        }
        return tracks.associate { t ->
            val uri = uriOf(t)
            val fast = if (uri.scheme == "content" && uri.authority == "media") runCatching { byMediaId[android.content.ContentUris.parseId(uri)] }.getOrNull() else null
            t.id to (fast?.takeIf { it.first > 0 } ?: info(t))   // not in MediaStore (or no size there yet): ask the file
        }
    }

    /** Content fingerprint, cached in the database until the file's size changes. */
    private suspend fun hashOf(t: Track, size: Long): String? {
        if (t.contentHash != null && t.hashSize == size) return t.contentHash
        val h = Removals.contentHash(cr, t) ?: return null
        dao.setHash(t.id, h, size)
        return h
    }

    private suspend fun keyOf(t: Track, size: Long): String? {
        t.syncKey?.let { return it }
        if (t.origin == Origin.DOWNLOADED && SyncRules.isSourceKey(t.id)) return t.id
        if (size <= 0) return null
        return hashOf(t, size)
    }

    private fun Track.wire(key: String, size: Long, ext: String, hash: String?) = WireTrack(
        key = key, title = title, artist = artist, durationMs = durationMs, ext = ext, size = size,
        hasArt = artworkPath?.let { File(it).exists() } == true, liked = liked, likedAt = likedAt, plays = plays,
        lyricsSynced = lyricsSynced, lyricsPlain = lyricsPlain, lyricsOffsetMs = lyricsOffsetMs, lyricsAt = lyricsAt, artAt = artAt,
        hash = hash, addedAt = addedAt,
    )

    override suspend fun tracks(): List<WireTrack> = withContext(Dispatchers.IO) {
        keyToTrack.clear(); idToKey.clear()
        val all = dao.all().filter { it.uri.isNotEmpty() || it.filePath.isNotEmpty() }
        val infos = infoAll(all)
        all.mapNotNull { t ->
            val (size, ext) = infos[t.id] ?: (-1L to "m4a")
            if (size <= 0) return@mapNotNull null                  // file gone or unreadable
            val key = keyOf(t, size) ?: return@mapNotNull null
            if (t.syncKey != key) dao.setSyncKey(t.id, key)          // hashed once, then cached
            if (keyToTrack.containsKey(key)) return@mapNotNull null  // same file twice in the library
            keyToTrack[key] = t; idToKey[t.id] = key
            t.wire(key, size, ext, hashOf(t, size))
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
        if (dao.byKey(id, t.key) != null) return@withContext   // already here (a retried transfer): never a second copy
        app.removals.forget(t.key)   // received on purpose, so it's no longer "removed"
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
            artAt = t.artAt, contentHash = t.hash, hashSize = if (t.hash != null) audio.length() else 0,
        )
        dao.upsert(track)
        dao.deleteOthersWithUri(track.uri, id)
        keyToTrack[t.key] = track; idToKey[id] = t.key
    }

    override suspend fun removed(): List<Removal> {
        val copies = keyToTrack.map { (k, t) -> WireTrack(key = k, title = "", artist = "", addedAt = t.addedAt) }
        return app.removals.list().filter { SyncRules.stillRemoved(it, copies) }
    }

    override suspend fun applyRemoved(all: List<Removal>): Unit = withContext(Dispatchers.IO) {
        if (keyToTrack.isEmpty()) tracks()
        val keep = all.filter { r -> keyToTrack[r.key]?.let { it.addedAt <= r.at } ?: true }
        val gone = keep.mapNotNull { keyToTrack[it.key] }
        app.removals.save(keep)
        if (gone.isNotEmpty()) {
            app.removals.remove(gone, record = false)
            gone.forEach { t -> idToKey.remove(t.id)?.let(keyToTrack::remove) }
        }
    }

    override suspend fun adoptKey(mine: String, theirs: String): Unit = withContext(Dispatchers.IO) {
        val t = keyToTrack[mine] ?: return@withContext
        dao.setSyncKey(t.id, theirs)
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
            // lyricsSame: the hub left the text out because ours is still the newest
            val synced = if (m.lyricsSame) t.lyricsSynced else m.lyricsSynced
            val plain = if (m.lyricsSame) t.lyricsPlain else m.lyricsPlain
            val unchanged = t.liked == m.liked && t.likedAt == m.likedAt && t.plays == m.plays && t.lyricsSynced == synced &&
                t.lyricsPlain == plain && t.lyricsOffsetMs == m.lyricsOffsetMs && t.lyricsAt == m.lyricsAt
            if (unchanged) continue   // a database write per song would redraw the library thousands of times
            dao.applySynced(t.id, m.liked, m.likedAt, m.plays, synced, plain, m.lyricsOffsetMs, m.lyricsAt)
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
