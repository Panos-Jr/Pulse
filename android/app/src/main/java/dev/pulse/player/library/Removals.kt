package dev.pulse.player.library

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import dev.pulse.player.PulseApp
import dev.pulse.player.data.Origin
import dev.pulse.player.data.Track
import dev.pulse.player.sync.Removal
import dev.pulse.player.sync.SyncRules
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer

/**
 * Removing songs, so that they stay removed:
 *  - Pulse's own files (downloads, songs received by sync) are deleted.
 *  - Every removed file is remembered, so the scan when Pulse opens doesn't add it back
 *    (a file Pulse can't delete, e.g. one copied in from a computer, stays on the phone but out of the library).
 *  - The removal is remembered by song key and passed on in every sync, so your computers remove it too
 *    and don't send it back. Removing one of two copies of the same file removes nothing elsewhere.
 */
class Removals(private val app: PulseApp) {
    private val prefs = app.getSharedPreferences("removals", Context.MODE_PRIVATE)
    private val dao get() = app.db.tracks()

    // ── the list that travels with sync ──
    @Synchronized fun list(): List<Removal> =
        runCatching { Removal.list(JSONArray(prefs.getString("removed", "[]"))) }.getOrDefault(emptyList())
    @Synchronized fun save(list: List<Removal>) {
        prefs.edit().putString("removed", JSONArray(SyncRules.mergeRemoved(list, emptyList()).map { it.toJson() }).toString()).apply()
    }
    fun forget(key: String) { val l = list(); if (l.any { it.key == key }) save(l.filter { it.key != key }) }

    // ── files the scan leaves alone ──
    fun ignored(): Set<String> = prefs.getStringSet("ignored", emptySet()) ?: emptySet()
    @Synchronized fun ignore(uris: Collection<String>) {
        if (uris.isEmpty()) return
        prefs.edit().putStringSet("ignored", (ignored() + uris.map(LocalNames::dedupeKey)).toList().takeLast(20_000).toSet()).apply()
    }
    /** Importing a file by hand brings it back. */
    @Synchronized fun unignore(uris: Collection<String>) {
        val drop = uris.mapTo(HashSet(), LocalNames::dedupeKey)
        val now = ignored()
        if (now.any { it in drop }) prefs.edit().putStringSet("ignored", now - drop).apply()
    }

    /** record = false when the removal came from another device (it's already on the list). */
    suspend fun remove(tracks: List<Track>, record: Boolean = true) = withContext(Dispatchers.IO) {
        if (tracks.isEmpty()) return@withContext
        val ident = if (record) tracks.map { it to identity(it) } else emptyList()
        val ids = tracks.mapTo(HashSet()) { it.id }
        for (t in tracks) {
            dao.delete(t)
            t.artworkPath?.let { runCatching { File(it).delete() } }
            if (t.origin != Origin.IMPORTED) {
                if (t.uri.isNotEmpty()) MusicStore.deleteOwned(app, Uri.parse(t.uri))
                if (t.filePath.isNotEmpty()) runCatching { File(t.filePath).delete() }
            }
        }
        ignore(tracks.mapNotNull { it.uri.ifEmpty { null } })
        for (p in dao.allPlaylistsIncludingDeleted()) if (p.ids.any { it in ids }) dao.upsertPlaylist(p.withIds(p.ids.filter { it !in ids }))
        if (record) {
            val left = dao.all()
            val keys = left.mapNotNullTo(HashSet()) { it.syncKey }
            val hashes = left.mapNotNullTo(HashSet()) { it.contentHash }
            val now = System.currentTimeMillis()
            val add = ident.mapNotNull { (_, id) -> id.first?.takeIf { k -> k !in keys && (id.second == null || id.second !in hashes) }?.let { Removal(it, now) } }
            if (add.isNotEmpty()) save(SyncRules.mergeRemoved(list(), add))
        }
    }

    /** Songs that are in the library more than once (see [group]); hashes are worked out (and cached) as needed. */
    suspend fun duplicates(): List<DupGroup> = withContext(Dispatchers.IO) {
        val all = dao.all().filter { it.uri.isNotEmpty() || it.filePath.isNotEmpty() }
        val hashes = HashMap<String, String?>()
        for (t in all) hashes[t.id] = t.contentHash ?: contentHash(app.contentResolver, t)?.also { h ->
            runCatching { app.contentResolver.openFileDescriptor(uriOf(t), "r")?.use { it.statSize } }.getOrNull()?.let { dao.setHash(t.id, h, it) }
        }
        group(all) { hashes[it.id] }
    }

    /** (sync key, content hash) of a song, worked out the same way sync does. */
    private fun identity(t: Track): Pair<String?, String?> {
        val hash = t.contentHash ?: contentHash(app.contentResolver, t)
        val key = t.syncKey ?: if (t.origin == Origin.DOWNLOADED && SyncRules.isSourceKey(t.id)) t.id else hash
        return key to hash
    }

    /** One song that's in the library several times; the copy to keep comes first. exact: they're all the same file. */
    data class DupGroup(val exact: Boolean, val tracks: List<Track>)

    companion object {
        /**
         * Duplicates: the same file (same content hash), or the same title + artist + length within 2 s
         * (copy suffixes like " (1)" or " 2" ignored, so "Higher 2" pairs with "Higher" only if artist and length match). The best copy (liked, lyrics, cover, plays, no " (1)") is first.
         */
        fun group(tracks: List<Track>, hash: (Track) -> String?): List<DupGroup> {
            fun clean(s: String) = s.lowercase().replace(Regex("\\s(\\(\\d+\\)|\\d)\\s*$"), "").replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
            fun score(t: Track) = (if (t.liked) 8.0 else 0.0) + (if (t.lyricsSynced != null) 4.0 else if (t.lyricsPlain != null) 2.0 else 0.0) +
                (if (t.artworkPath != null) 2.0 else 0.0) + minOf(t.plays, 50) / 100.0 - (if (Regex("\\s(\\(\\d+\\)|\\d)\\s*$").containsMatchIn(t.title)) 3.0 else 0.0)
            val parent = HashMap<String, String>(); tracks.forEach { parent[it.id] = it.id }
            fun root(x: String): String { var r = x; while (parent[r] != r) r = parent[r]!!; return r }
            fun join(a: String, b: String) { parent[root(a)] = root(b) }
            val hashes = HashMap<String, String?>()
            val byHash = HashMap<String, String>(); val byName = HashMap<String, MutableList<Track>>()
            for (t in tracks) {
                val h = hash(t).also { hashes[t.id] = it }
                if (h != null) byHash[h]?.let { join(t.id, it) } ?: run { byHash[h] = t.id }
                val k = clean(t.title) + "|" + clean(t.artist)
                val list = byName.getOrPut(k) { mutableListOf() }
                list.firstOrNull { kotlin.math.abs(it.durationMs - t.durationMs) <= 2000 }?.let { join(t.id, it.id) }
                list += t
            }
            return tracks.groupBy { root(it.id) }.values.filter { it.size > 1 }.map { g ->
                DupGroup(exact = g.map { hashes[it.id] }.toSet().let { it.size == 1 && null !in it }, tracks = g.sortedByDescending(::score))
            }
        }

        fun uriOf(t: Track): Uri = if (t.uri.isNotEmpty()) Uri.parse(t.uri) else Uri.fromFile(File(t.filePath))

        /** The shared content fingerprint (see SyncRules.contentKey), or null if the file can't be read. */
        fun contentHash(cr: ContentResolver, t: Track): String? = runCatching {
            cr.openFileDescriptor(uriOf(t), "r")!!.use { pfd ->
                val size = pfd.statSize
                if (size <= 0) return null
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
}
