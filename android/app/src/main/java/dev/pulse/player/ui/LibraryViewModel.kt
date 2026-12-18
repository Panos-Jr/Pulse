package dev.pulse.player.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dev.pulse.player.download.Engine
import dev.pulse.player.download.OnlineSearch
import dev.pulse.player.download.OutputParser.SearchHit
import dev.pulse.player.download.OutputParser.Source
import kotlinx.coroutines.Job
import dev.pulse.player.PulseApp
import dev.pulse.player.data.Origin
import dev.pulse.player.data.Playlist
import dev.pulse.player.data.Track
import dev.pulse.player.library.MusicStore
import dev.pulse.player.lyrics.LyricsRepository
import dev.pulse.player.lyrics.LyricsWorker
import dev.pulse.player.lyrics.Lookup
import dev.pulse.player.library.Covers
import dev.pulse.player.update.Updater
import android.net.Uri
import dev.pulse.player.download.DownloadWorker
import dev.pulse.player.download.LinkResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

data class SearchUi(
    val query: String = "",
    val source: Source = Source.YOUTUBE,
    val loading: Boolean = false,
    val results: List<SearchHit> = emptyList(),
    val error: String? = null,
    val searched: Boolean = false,
)

data class DownloadUi(
    val id: UUID,
    val url: String,
    val title: String?,
    val status: String,
    val progress: Float,      // 0..100, or <0 for indeterminate
    val error: String?,
)

class LibraryViewModel(app: Application) : AndroidViewModel(app) {
    private val pulse = app as PulseApp
    private val dao = pulse.db.tracks()
    private val work = WorkManager.getInstance(app)
    val player = pulse.player

    val query = MutableStateFlow("")
    val messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val lyricsBusy = MutableStateFlow<Set<String>>(emptySet())
    val bulkLyrics = MutableStateFlow<String?>(null)

    // ── updates ──
    val updater by lazy { Updater(pulse) }
    fun checkForUpdate(force: Boolean = false) { viewModelScope.launch { updater.check(force) } }
    fun installUpdate() {
        if (!updater.canInstall()) { messages.tryEmit("Allow Pulse to install updates, then tap Update again"); updater.openInstallPermission(); return }
        viewModelScope.launch { updater.install() }
    }

    // ── .lrc files in Music/Pulse ──
    val lrcEnabled = MutableStateFlow(pulse.importer.lrcFiles.enabled)
    fun grantLrc(tree: android.net.Uri?) {
        if (tree == null) return
        if (!pulse.importer.lrcFiles.grant(tree)) { messages.tryEmit("Pick the Music/Pulse folder so the .lrc files sit next to your songs"); return }
        lrcEnabled.value = true
        viewModelScope.launch {
            val r = pulse.importer.lrcFiles.sync()
            messages.tryEmit("Lyrics are kept as .lrc files now · ${r.written} saved" + if (r.read > 0) ", ${r.read} read back" else "")
        }
    }
    /** .lrc files are on by default: Pulse asks once for the Music/Pulse folder (Android needs that for non-audio files). */
    private val lrcPrefs = pulse.getSharedPreferences("lrc", android.content.Context.MODE_PRIVATE)
    val askLrc = MutableStateFlow(!pulse.importer.lrcFiles.enabled && !lrcPrefs.getBoolean("asked", false))
    fun lrcAsked() { lrcPrefs.edit().putBoolean("asked", true).apply(); askLrc.value = false }
    fun stopLrc() { pulse.importer.lrcFiles.forget(); lrcEnabled.value = false; messages.tryEmit("Pulse no longer writes .lrc files") }

    // ── cover art ──
    private val covers by lazy { Covers(pulse) }
    /** The song whose cover picker is open, and what was found online for it (null = still searching). */
    val coverFor = MutableStateFlow<Track?>(null)
    val coverResults = MutableStateFlow<List<Lookup.Cover>?>(null)
    val bulkCovers = MutableStateFlow<String?>(null)

    fun openCover(t: Track) {
        coverFor.value = t; coverResults.value = null
        viewModelScope.launch {
            coverResults.value = runCatching { covers.search(t) }.getOrDefault(emptyList())
        }
    }
    fun closeCover() { coverFor.value = null; coverResults.value = null }
    fun applyCover(url: String) {
        val t = coverFor.value ?: return; closeCover()
        viewModelScope.launch {
            val ok = runCatching { covers.apply(t, url) }.getOrDefault(false)
            messages.tryEmit(if (ok) "Cover art updated" else "Couldn't use that image")
        }
    }
    fun pickCover(uri: android.net.Uri?) {
        val t = coverFor.value ?: return; closeCover()
        if (uri == null) return
        viewModelScope.launch {
            val ok = runCatching { covers.fromUri(t, uri) }.getOrDefault(false)
            messages.tryEmit(if (ok) "Cover art updated" else "That isn't a JPEG, PNG or WebP image")
        }
    }
    // ── Songs removed on a computer, waiting for a decision ──
    val held = MutableStateFlow<List<dev.pulse.player.sync.HeldRemoval>>(emptyList())
    private val syncPrefs by lazy { dev.pulse.player.sync.SyncPrefs(pulse) }
    fun refreshHeld() { held.value = syncPrefs.held }
    /** Remove them here too (and remember it, like any removal). */
    fun removeHeld() {
        val keys = held.value.mapTo(HashSet()) { it.key }
        syncPrefs.held = emptyList(); held.value = emptyList()
        viewModelScope.launch(Dispatchers.IO) {
            val gone = dao.all().filter { it.syncKey in keys }
            pulse.removals.remove(gone)
            messages.tryEmit("Removed ${gone.size} song${if (gone.size == 1) "" else "s"}")
        }
    }
    /** Keep them: they count as added again, and the next sync sends them back to the computer. */
    fun keepHeld() {
        val keys = held.value.mapTo(HashSet()) { it.key }
        syncPrefs.held = emptyList(); held.value = emptyList()
        viewModelScope.launch(Dispatchers.IO) {
            val keep = dao.all().filter { it.syncKey in keys }
            dao.touchAdded(keep.map { it.id }, System.currentTimeMillis())
            dev.pulse.player.sync.SyncWorker.enqueue(pulse)
            messages.tryEmit("Keeping ${keep.size} song${if (keep.size == 1) "" else "s"} · sending ${if (keep.size == 1) "it" else "them"} back")
        }
    }
    fun laterHeld() { held.value = emptyList() }   // asked again after the next sync or when Pulse opens

    // ── Duplicates ──
    val duplicates = MutableStateFlow<List<dev.pulse.player.library.Removals.DupGroup>?>(null)
    val findingDuplicates = MutableStateFlow(false)
    fun findDuplicates() {
        if (findingDuplicates.value) return
        findingDuplicates.value = true
        viewModelScope.launch {
            val g = runCatching { pulse.removals.duplicates() }.getOrDefault(emptyList())
            findingDuplicates.value = false
            if (g.isEmpty()) messages.tryEmit("No duplicate songs found") else duplicates.value = g
        }
    }
    fun closeDuplicates() { duplicates.value = null }
    fun removeDuplicates(ids: Set<String>) {
        val gone = duplicates.value.orEmpty().flatMap { it.tracks }.filter { it.id in ids }
        duplicates.value = null
        viewModelScope.launch(Dispatchers.IO) {
            pulse.removals.remove(gone)
            messages.tryEmit("Removed ${gone.size} duplicate${if (gone.size == 1) "" else "s"}")
        }
    }

    fun findMissingCovers() {
        if (bulkCovers.value != null) return
        bulkCovers.value = "Covers…"
        viewModelScope.launch {
            val r = covers.findMissing { d, n -> bulkCovers.value = "Covers $d/$n" }
            bulkCovers.value = null
            messages.tryEmit(if (r.found + r.notFound + r.failed == 0) "Every song already has cover art"
                else listOfNotNull("Covers: ${r.found} found", r.notFound.takeIf { it > 0 }?.let { "$it not online" }, r.failed.takeIf { it > 0 }?.let { "$it failed" }).joinToString(" · "))
        }
    }

    private val allTracks = dao.observeAll()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val tracks = combine(allTracks, query) { list, q ->
        if (q.isBlank()) list
        else list.filter { it.title.contains(q, true) || it.artist.contains(q, true) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val downloads = work.getWorkInfosByTagFlow(DownloadWorker.TAG).map { infos ->
        infos.filter { it.state != WorkInfo.State.SUCCEEDED && it.state != WorkInfo.State.CANCELLED }
            .map { w ->
                val failed = w.state == WorkInfo.State.FAILED
                DownloadUi(
                    id = w.id,
                    url = w.progress.getString(DownloadWorker.KEY_URL)
                        ?: w.outputData.getString(DownloadWorker.KEY_URL) ?: "Link",
                    title = w.progress.getString(DownloadWorker.KEY_TITLE)
                        ?: w.outputData.getString(DownloadWorker.KEY_TITLE),
                    status = when {
                        failed -> "Failed"
                        w.state == WorkInfo.State.ENQUEUED || w.state == WorkInfo.State.BLOCKED -> "Waiting"
                        else -> w.progress.getString(DownloadWorker.KEY_STATUS) ?: "Starting"
                    },
                    progress = w.progress.getFloat(DownloadWorker.KEY_PROGRESS, -1f),
                    error = w.outputData.getString(DownloadWorker.KEY_ERROR),
                )
            }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val engineStatus = Engine.status

    // ── Online search ──
    val search = MutableStateFlow(SearchUi())
    val queued = MutableStateFlow<Set<String>>(emptySet())
    val libraryIds = allTracks.map { list -> list.mapTo(HashSet()) { it.id } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())
    private var searchJob: Job? = null

    fun searchOnline(query: String, source: Source = search.value.source) {
        val q = query.trim()
        search.update { it.copy(query = query, source = source) }
        if (q.isEmpty()) return
        searchJob?.cancel()
        search.update { it.copy(loading = true, error = null) }
        searchJob = viewModelScope.launch {
            val r = runCatching {
                pulse.engineReady.await()
                OnlineSearch.search(q, source)
            }
            if (r.exceptionOrNull() is kotlinx.coroutines.CancellationException) return@launch
            search.update {
                it.copy(
                    loading = false, searched = true,
                    results = r.getOrDefault(emptyList()),
                    error = r.exceptionOrNull()?.let { e -> e.message ?: "Search failed" },
                )
            }
        }
    }

    fun setSearchQuery(q: String) = search.update { it.copy(query = q) }

    fun download(hit: SearchHit) {
        DownloadWorker.enqueue(getApplication(), hit.url, "${hit.artist} – ${hit.title}".trim(' ', '–'))
        queued.update { it + hit.key }
        messages.tryEmit("Downloading “${hit.title}”")
    }

    fun observeTrack(id: String): Flow<Track?> = dao.observe(id)

    // ── Liked songs + playlists ──
    enum class Tab { SONGS, LIKED, PLAYLISTS }
    val tab = MutableStateFlow(Tab.SONGS)
    val openPlaylist = MutableStateFlow<String?>(null)
    val playlists = dao.observePlaylists().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val allTrackList get() = allTracks

    fun playlistTracks(id: String): Flow<Pair<Playlist?, List<Track>>> =
        combine(dao.observePlaylist(id), allTracks) { p, all ->
            val byId = all.associateBy { it.id }
            p to (p?.ids?.mapNotNull { byId[it] } ?: emptyList())
        }

    fun toggleLike(t: Track) = viewModelScope.launch { dao.setLiked(t.id, !t.liked) }

    fun createPlaylist(name: String, ids: List<String> = emptyList(), open: Boolean = false) = viewModelScope.launch {
        val p = Playlist.new(name.trim().ifBlank { "Playlist ${playlists.value.size + 1}" }, ids)
        dao.upsertPlaylist(p)
        messages.tryEmit(if (ids.isEmpty()) "Created “${p.name}”" else "Added to “${p.name}”")
        if (open) openPlaylist.value = p.id
    }
    fun addToPlaylist(pid: String, ids: List<String>) = viewModelScope.launch {
        val p = dao.playlist(pid) ?: return@launch
        val fresh = ids.filter { it !in p.ids }
        if (fresh.isNotEmpty()) dao.upsertPlaylist(p.withIds(p.ids + fresh))
        messages.tryEmit(if (fresh.isEmpty()) "Already in “${p.name}”" else "Added to “${p.name}”")
    }
    fun removeFromPlaylist(pid: String, id: String) = viewModelScope.launch {
        val p = dao.playlist(pid) ?: return@launch
        dao.upsertPlaylist(p.withIds(p.ids - id))
    }
    fun movePlaylistItem(pid: String, from: Int, to: Int) = viewModelScope.launch {
        val p = dao.playlist(pid) ?: return@launch
        val l = p.ids.toMutableList(); if (from !in l.indices || to !in l.indices) return@launch
        l.add(to, l.removeAt(from)); dao.upsertPlaylist(p.withIds(l))
    }
    fun renamePlaylist(pid: String, name: String) = viewModelScope.launch {
        val p = dao.playlist(pid) ?: return@launch
        if (name.isNotBlank()) dao.upsertPlaylist(p.copy(name = name.trim(), updatedAt = System.currentTimeMillis()))
    }
    /** Kept as a tombstone so the deletion reaches your computer on the next sync. */
    fun deletePlaylist(pid: String) = viewModelScope.launch {
        val p = dao.playlist(pid) ?: return@launch
        dao.upsertPlaylist(p.copy(trackIds = "", deletedAt = System.currentTimeMillis()))
        if (openPlaylist.value == pid) openPlaylist.value = null
        messages.tryEmit("Deleted “${p.name}”")
    }

    /** Accepts raw pasted/shared text; pulls the first URL out of it. */
    fun submit(text: String): Boolean {
        val url = LinkResolver.extractUrl(text)
        if (url == null) { messages.tryEmit("That doesn't look like a link"); return false }
        DownloadWorker.enqueue(getApplication(), url)
        messages.tryEmit("Downloading…")
        return true
    }

    fun play(list: List<Track>, index: Int) = player.play(list, index)
    fun shuffleAll() {
        val all = allTracks.value
        if (all.isNotEmpty()) player.play(all, all.indices.random(), shuffle = true)
    }

    fun fetchLyrics(t: Track) {
        if (t.id in lyricsBusy.value) return
        lyricsBusy.update { it + t.id }
        viewModelScope.launch {
            val r = pulse.lyrics.fetch(t)
            lyricsBusy.update { it - t.id }
            if (r == LyricsRepository.Outcome.FOUND) pulse.db.tracks().get(t.id)?.let { runCatching { pulse.importer.lrcFiles.write(it) } }
            messages.tryEmit(
                when (r) {
                    LyricsRepository.Outcome.FOUND -> "Lyrics saved for offline"
                    LyricsRepository.Outcome.NOT_FOUND -> "No lyrics found for “${t.title}”"
                    LyricsRepository.Outcome.FAILED -> "Couldn't reach the lyrics server — check your connection"
                }
            )
        }
    }

    /** Runs as a background job; progress + result come back through WorkManager. */
    fun fetchAllLyrics() {
        bulkLyrics.value = "Starting…"
        LyricsWorker.enqueue(getApplication(), all = true)
    }

    init {
        // a sync that finished while Pulse is open may have songs to ask about
        viewModelScope.launch {
            work.getWorkInfosForUniqueWorkFlow(dev.pulse.player.sync.SyncWorker.UNIQUE).collect { infos ->
                if (infos.any { it.state.isFinished }) refreshHeld()
            }
        }
        viewModelScope.launch {
            var seen: MutableSet<UUID>? = null    // jobs finished before this screen opened aren't reported
            work.getWorkInfosForUniqueWorkFlow(LyricsWorker.UNIQUE).collect { infos ->
                val running = infos.firstOrNull { it.state == WorkInfo.State.RUNNING }
                val waiting = infos.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
                bulkLyrics.value = when {
                    running != null -> {
                        val d = running.progress.getInt(LyricsWorker.KEY_DONE, 0)
                        val t = running.progress.getInt(LyricsWorker.KEY_TOTAL, 0)
                        if (t > 0) "$d / $t" else "Starting…"
                    }
                    waiting -> "Waiting for network…"
                    else -> null
                }
                val finished = infos.filter { it.state == WorkInfo.State.SUCCEEDED }
                val known = seen
                if (known == null) { seen = finished.mapTo(HashSet()) { it.id }; return@collect }
                finished.filter { known.add(it.id) }.lastOrNull()?.let { w ->
                    val f = w.outputData.getInt(LyricsWorker.KEY_FOUND, 0)
                    val n = w.outputData.getInt(LyricsWorker.KEY_NOT_FOUND, 0)
                    val x = w.outputData.getInt(LyricsWorker.KEY_FAILED, 0)
                    messages.tryEmit(buildString {
                        append(if (f == 0) "No new lyrics found" else "Saved lyrics for $f song${if (f == 1) "" else "s"}")
                        if (n > 0) append(" · $n not available online")
                        if (x > 0) append(" · $x failed (network)")
                    })
                }
            }
        }
    }

    /** Pulse's own files are deleted, others only leave the library; either way the song stays removed (rescans, sync). */
    fun delete(t: Track) = viewModelScope.launch(Dispatchers.IO) { pulse.removals.remove(listOf(t)) }

    // ── Import / rescan ──
    val importStatus = pulse.importer.status
    fun importFiles(uris: List<Uri>) { if (uris.isNotEmpty()) pulse.importer.importDocuments(uris) }
    fun importFolder(tree: Uri?) { if (tree != null) pulse.importer.importFolder(tree) }
    fun rescan() { pulse.importer.rescan() }

    init {
        // Relay importer results to the snackbar
        viewModelScope.launch {
            pulse.importer.messages.collect { m -> if (m != null) { messages.tryEmit(m); pulse.importer.messages.value = null } }
        }
    }

    fun cancelDownload(id: UUID) { work.cancelWorkById(id) }
    fun clearFailed() { work.pruneWork() }

    /** Sites change constantly; updating yt-dlp in-app fixes most "download failed" errors. */
    fun updateEngine() = viewModelScope.launch {
        runCatching { pulse.engineReady.await() }
        messages.tryEmit(
            when (val r = Engine.update(getApplication(), force = true)) {
                is Engine.Result.Updated -> "Engine updated to ${r.version ?: "latest"}"
                is Engine.Result.UpToDate -> "Engine up to date (${r.version ?: "latest"})"
                is Engine.Result.Failed -> "Update failed: ${r.error}"
                Engine.Result.Skipped -> "Engine up to date"
            }
        )
    }
}
