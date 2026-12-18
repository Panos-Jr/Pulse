package dev.pulse.player.library

import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import dev.pulse.player.PulseApp
import dev.pulse.player.data.LyricsState
import dev.pulse.player.data.Origin
import dev.pulse.player.data.Track
import dev.pulse.player.lyrics.LyricsWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Bulk import + folder rescan. Imported files are linked, not copied, so nothing is duplicated:
 *  - picked files / folders: via the system picker (persisted access, survives reboots)
 *  - Music/Pulse: anything copied there (from a PC or file manager) is found by Rescan
 * Runs on the app scope so leaving the screen doesn't stop a big import.
 */
class Importer(private val app: PulseApp) {
    private val dao get() = app.db.tracks()
    private val cr get() = app.contentResolver
    private val mutex = Mutex()

    private val _status = MutableStateFlow<String?>(null)
    val status = _status.asStateFlow()
    val messages = MutableStateFlow<String?>(null)

    val artDir: File get() = File(app.filesDir, "art").apply { mkdirs() }
    val lrcFiles by lazy { LrcFiles(app) }
    private var lastAutoScan = 0L

    /** On every app start: quietly pick up songs copied into Music/Pulse and lyrics from .lrc files (at most once a minute). */
    fun autoScan() {
        if (!MusicStore.canReadAllAudio(app) || System.currentTimeMillis() - lastAutoScan < 60_000) return
        lastAutoScan = System.currentTimeMillis()
        rescan(quiet = true)
    }

    private data class Candidate(val uri: Uri, val name: String, val lrc: Uri? = null,
                                 val title: String? = null, val artist: String? = null, val durationMs: Long = 0)

    // ── Public entry points (fire-and-forget) ───────────────────

    fun importDocuments(uris: List<Uri>) = launch("Importing") {
        app.removals.unignore(uris.flatMap { listOf(it.toString(), preferMediaUri(it).toString()) })   // picked by hand: bring it back
        val found = uris.mapNotNull { uri ->
            runCatching { cr.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            val name = displayName(uri) ?: return@mapNotNull null
            if (!LocalNames.isAudio(name) && cr.getType(uri)?.startsWith("audio/") != true) return@mapNotNull null
            Candidate(preferMediaUri(uri), name)
        }
        report(add(found), skippedHint = uris.size - found.size)
    }

    fun importFolder(tree: Uri) = launch("Scanning folder") {
        runCatching { cr.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        report(add(walkTree(tree)))
    }

    /** Re-reads Music/Pulse and every imported folder, adds new songs, removes ones that were deleted. */
    fun rescan(quiet: Boolean = false, prune: Boolean = true) = launch(if (quiet) null else "Rescanning") {
        val candidates = MusicStore.scanFolder(app).map {
            Candidate(it.uri, it.name, title = it.title, artist = it.artist, durationMs = it.durationMs)
        } + cr.persistedUriPermissions.filter { isTree(it.uri) && it.uri != lrcFiles.tree }.flatMap { walkTree(it.uri) }   // Music/Pulse itself comes from MediaStore
        val added = add(candidates, quiet)
        val lrc = runCatching { lrcFiles.sync() }.getOrNull()
        var removed = 0
        if (prune) {
            val gone = dao.all().filter { it.uri.isNotEmpty() && MusicStore.presence(app, Uri.parse(it.uri)) == MusicStore.Presence.MISSING }
            if (gone.isNotEmpty()) dao.deleteIds(gone.map { it.id })
            removed = gone.size
        }
        if (!quiet) messages.value = buildString {
            append(if (added == 0) "No new songs found" else "Added $added song${if (added == 1) "" else "s"}")
            if (removed > 0) append(", removed $removed missing")
            if ((lrc?.read ?: 0) > 0) append(", lyrics for ${lrc!!.read} from .lrc files")
            if (!MusicStore.canReadAllAudio(app)) append(" (allow audio access to see files copied from other apps)")
        }
    }

    /** v1 stored downloads in private storage; move them to Music/Pulse so they're visible. */
    fun migrateLegacy() = launch(null) {
        for (t in dao.legacy()) {
            val f = File(t.filePath)
            if (!f.exists()) { dao.delete(t); continue }
            val uri = MusicStore.publish(app, f, t.artist, t.title)
            dao.upsert(t.copy(uri = (uri ?: Uri.fromFile(f)).toString(), filePath = if (uri != null) "" else t.filePath))
            File(f.parentFile, f.nameWithoutExtension + ".lrc").delete()
        }
    }

    // ── Internals ──────────────────────────────────────────────

    private fun launch(label: String?, block: suspend () -> Unit) = app.ioScope.launch {
        mutex.withLock {
            if (label != null) _status.value = "$label…"
            try { block() } catch (e: Exception) {
                if (label != null) messages.value = "Import failed: ${e.message}"
            } finally { _status.value = null }
        }
    }

    private fun report(added: Int, skippedHint: Int = 0) {
        messages.value = buildString {
            append(if (added == 0) "Nothing new to import" else "Imported $added song${if (added == 1) "" else "s"}")
            if (skippedHint > 0) append(" ($skippedHint skipped, not audio)")
        }
    }

    /** Adds candidates not already in the library. Returns how many were added. */
    private suspend fun add(candidates: List<Candidate>, quiet: Boolean = false): Int = withContext(Dispatchers.IO) {
        val known = dao.allUris().mapTo(HashSet(), LocalNames::dedupeKey)
        known += app.removals.ignored()   // songs you removed stay removed
        val fresh = candidates.distinctBy { LocalNames.dedupeKey(it.uri.toString()) }
            .filter { LocalNames.dedupeKey(it.uri.toString()) !in known }
        val batch = ArrayList<Track>()
        fresh.forEachIndexed { i, c ->
            if (!quiet) _status.value = "Importing ${i + 1} / ${fresh.size}"
            readTrack(c)?.let(batch::add)
            if (batch.size >= 25) { dao.upsertAll(batch); batch.clear() }
        }
        if (batch.isNotEmpty()) dao.upsertAll(batch)

        // Lyrics for everything that didn't ship with an .lrc (background job, survives sleep)
        if (fresh.isNotEmpty()) LyricsWorker.enqueue(app, all = false)
        fresh.size
    }

    private fun readTrack(c: Candidate): Track? {
        val uriStr = c.uri.toString()
        val id = LocalNames.localId(uriStr)
        val (guessTitle, guessArtist) = LocalNames.guessFromFileName(c.name)
        var title = c.title; var artist = c.artist; var duration = c.durationMs; var art: String? = null
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(app, c.uri)
            title = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() } ?: title
            artist = (mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                ?: mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST))?.takeIf { it.isNotBlank() } ?: artist
            duration = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: duration
            mmr.embeddedPicture?.let { bytes -> File(artDir, "$id.img").also { it.writeBytes(bytes) }; art = File(artDir, "$id.img").absolutePath }
        } catch (e: Exception) {
            // Unreadable metadata is fine; unreadable *file* means skip it
            if (runCatching { cr.openFileDescriptor(c.uri, "r")?.close() }.isFailure) return null
        } finally {
            runCatching { mmr.release() }
        }
        // MediaStore's TITLE falls back to the file name; prefer our smarter guess in that case
        if (title == null || title == LocalNames.base(c.name)) { title = guessTitle; if (artist == null && guessArtist.isNotBlank()) artist = guessArtist }
        val lrc = c.lrc?.let { u -> runCatching { cr.openInputStream(u)?.bufferedReader()?.use { it.readText() } }.getOrNull() }
            ?.takeIf { it.contains(Regex("""\[\d{1,2}:\d{2}""")) }
        return Track(
            id = id, title = title, artist = artist ?: "Unknown artist", durationMs = duration,
            artworkPath = art, uri = uriStr, origin = Origin.IMPORTED,
            lyricsSynced = lrc, lyricsState = if (lrc != null) LyricsState.FOUND else LyricsState.NOT_FETCHED,
            lyricsAt = if (lrc != null) 1 else 0,
        )
    }

    /** Use the MediaStore URI when we can: no per-file grant needed (the system caps those). */
    private fun preferMediaUri(doc: Uri): Uri =
        if (Build.VERSION.SDK_INT >= 29 && MusicStore.canReadAllAudio(app))
            runCatching { MediaStore.getMediaUri(app, doc) }.getOrNull() ?: doc
        else doc

    private fun displayName(uri: Uri): String? = runCatching {
        cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')

    private fun isTree(uri: Uri) = runCatching { DocumentsContract.getTreeDocumentId(uri); true }.getOrDefault(false)

    /** Fast recursive folder walk with DocumentsContract (DocumentFile is ~10x slower on big folders). */
    private fun walkTree(tree: Uri): List<Candidate> {
        val out = ArrayList<Candidate>()
        val queue = ArrayDeque<String>().apply { add(DocumentsContract.getTreeDocumentId(tree)) }
        val proj = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        while (queue.isNotEmpty()) {
            val parent = queue.removeFirst()
            val audio = ArrayList<Pair<String, String>>()     // docId, name
            val lrcs = HashMap<String, String>()              // base name (lowercase) -> docId
            runCatching {
                cr.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent), proj, null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val docId = c.getString(0); val name = c.getString(1) ?: continue; val mime = c.getString(2)
                        when {
                            mime == DocumentsContract.Document.MIME_TYPE_DIR -> if (!name.startsWith(".")) queue.add(docId)
                            LocalNames.isLrc(name) -> lrcs[LocalNames.base(name).lowercase()] = docId
                            LocalNames.isAudio(name) || mime?.startsWith("audio/") == true -> audio += docId to name
                        }
                    }
                }
            }
            audio.forEach { (docId, name) ->
                val lrc = lrcs[LocalNames.base(name).lowercase()]?.let { DocumentsContract.buildDocumentUriUsingTree(tree, it) }
                out += Candidate(DocumentsContract.buildDocumentUriUsingTree(tree, docId), name, lrc)
            }
        }
        return out
    }
}
