package dev.pulse.player.library

import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import dev.pulse.player.PulseApp
import dev.pulse.player.data.LyricsState
import dev.pulse.player.data.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Lyrics as .lrc files next to the songs in Music/Pulse, so they survive a reinstall and other players see them.
 * Android only lets apps put audio in Music/ through MediaStore, so this uses a one-time folder grant
 * (the system "Use this folder" screen); with it Pulse can write and read .lrc files there.
 */
class LrcFiles(private val app: PulseApp) {
    private val prefs = app.getSharedPreferences("lrc", 0)
    private val cr get() = app.contentResolver
    private val dao get() = app.db.tracks()

    /** The granted Music/Pulse folder, if any (and still granted). */
    val tree: Uri?
        get() = prefs.getString("tree", null)?.let(Uri::parse)
            ?.takeIf { t -> cr.persistedUriPermissions.any { it.uri == t && it.isWritePermission } }
    val enabled get() = tree != null

    /** Saves the folder the user picked. Returns false if it isn't a Music/Pulse folder. */
    fun grant(t: Uri): Boolean {
        val id = runCatching { DocumentsContract.getTreeDocumentId(t) }.getOrNull() ?: return false
        if (!id.substringAfter(':').trimEnd('/').equals(MusicStore.FOLDER, ignoreCase = true)) return false
        cr.takePersistableUriPermission(t, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        prefs.edit().putString("tree", t.toString()).apply()
        return true
    }
    fun forget() {
        tree?.let { t -> runCatching { cr.releasePersistableUriPermission(t, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } }
        prefs.edit().remove("tree").apply()
    }

    /** Where the system picker should open: Music/Pulse on the phone's main storage. */
    fun initialUri(): Uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:${MusicStore.FOLDER}")

    /** .lrc files in the folder: base name (lowercase) → document id. */
    private fun listing(t: Uri): MutableMap<String, String> {
        val out = HashMap<String, String>()
        runCatching {
            cr.query(DocumentsContract.buildChildDocumentsUriUsingTree(t, DocumentsContract.getTreeDocumentId(t)),
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                while (c.moveToNext()) { val name = c.getString(1) ?: continue; if (LocalNames.isLrc(name)) out[LocalNames.base(name).lowercase()] = c.getString(0) }
            }
        }
        return out
    }

    /** The song's file name without extension (what its .lrc is called). */
    private fun baseName(track: Track): String? {
        val uri = track.uri.takeIf { it.isNotEmpty() }?.let(Uri::parse) ?: return null
        val name = runCatching {
            cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')
        return name?.let(LocalNames::base)
    }
    private fun inPulseFolder(track: Track) = track.uri.startsWith(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI.toString()) ||
        track.uri.contains("Music%2FPulse", ignoreCase = true) || track.uri.contains("/Music/Pulse/")

    private fun text(t: Track) = t.lyricsSynced ?: t.lyricsPlain

    /** Writes (or replaces) one song's .lrc. */
    suspend fun write(track: Track, existing: MutableMap<String, String>? = null): Boolean = withContext(Dispatchers.IO) {
        val t = tree ?: return@withContext false
        val body = text(track) ?: return@withContext false
        if (!inPulseFolder(track)) return@withContext false
        val base = baseName(track) ?: return@withContext false
        val files = existing ?: listing(t)
        val doc = files[base.lowercase()]?.let { DocumentsContract.buildDocumentUriUsingTree(t, it) }
            ?: DocumentsContract.createDocument(cr, DocumentsContract.buildDocumentUriUsingTree(t, DocumentsContract.getTreeDocumentId(t)), "application/octet-stream", "$base.lrc")
                ?.also { files[base.lowercase()] = DocumentsContract.getDocumentId(it) }
            ?: return@withContext false
        runCatching { cr.openOutputStream(doc, "wt")?.use { it.write(body.toByteArray()) } }.isSuccess
    }

    data class Result(val read: Int, val written: Int)

    /**
     * Both directions: songs without lyrics pick them up from their .lrc; songs with lyrics but no .lrc get one.
     * Runs after every rescan (so on each app start) and after syncs and lyric batches.
     */
    suspend fun sync(): Result = withContext(Dispatchers.IO) {
        val t = tree ?: return@withContext Result(0, 0)
        val files = listing(t)
        var read = 0; var written = 0
        for (track in dao.all()) {
            if (!inPulseFolder(track)) continue
            val base = baseName(track)?.lowercase() ?: continue
            val doc = files[base]
            if (track.lyricsState != LyricsState.FOUND && doc != null) {
                val lrc = runCatching { cr.openInputStream(DocumentsContract.buildDocumentUriUsingTree(t, doc))?.bufferedReader()?.use { it.readText() } }.getOrNull()
                if (!lrc.isNullOrBlank()) {
                    val synced = lrc.contains(Regex("""\[\d{1,2}:\d{2}"""))
                    dao.setLyrics(track.id, if (synced) lrc else null, if (synced) null else lrc, LyricsState.FOUND, at = 1)   // from a file: not an edit
                    read++
                }
            } else if (text(track) != null && doc == null) {
                if (write(track, files)) written++
            }
        }
        Result(read, written)
    }
}
