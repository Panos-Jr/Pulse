package dev.pulse.player.sync

import java.io.File
import java.io.InputStream

/** What the engine needs from the phone's library (Android implementation: AndroidSyncLocal; tests use a fake). */
interface SyncLocal {
    /** Every playable song with its sync key and current likes/lyrics. */
    suspend fun tracks(): List<WireTrack>
    suspend fun playlists(): List<WirePlaylist>
    suspend fun openAudio(key: String): Pair<InputStream, Long>
    suspend fun art(key: String): Pair<ByteArray, String>?
    fun tempFile(ext: String): File
    /** Adds a received song (audio + optional art) to the library. */
    suspend fun saveIncoming(t: WireTrack, audio: File, art: File?)
    suspend fun applyMeta(merged: List<WireTrack>)
    suspend fun applyPlaylists(merged: List<WirePlaylist>)
    /** Sets the cover of a song that is already here (a newer cover from the other side); artAt is when it was chosen. */
    suspend fun attachArt(key: String, art: File, artAt: Long = 0) {}
    /** Songs removed here or learned from other devices (still in force). */
    suspend fun removed(): List<Removal> = emptyList()
    /** Replaces the removal list with this merged one and removes the songs it names (unless ours was added after). */
    suspend fun applyRemoved(all: List<Removal>) {}
    /** The same file is known on the other side by another key: use theirs from now on. */
    suspend fun adoptKey(mine: String, theirs: String) {}
}

data class SyncProgress(val phase: String, val done: Int = 0, val total: Int = 0)
data class SyncResult(
    val received: Int, val sent: Int, val playlists: Int, val failed: Int, val computer: String, val addresses: List<Endpoint> = emptyList(),
    /** Songs the other side removed that are still on this phone, waiting for you to say remove or keep (see confirmRemovals). */
    val held: List<WireTrack> = emptyList(),
) {
    fun summary() = buildString {
        if (received == 0 && sent == 0) append("Everything was already in sync") else {
            append(listOfNotNull(
                received.takeIf { it > 0 }?.let { "$it song${if (it == 1) "" else "s"} received" },
                sent.takeIf { it > 0 }?.let { "$it sent" },
            ).joinToString(", "))
        }
        append(" · $playlists playlist${if (playlists == 1) "" else "s"}")
        if (failed > 0) append(" · $failed failed (will retry next time)")
    }
}

/**
 * One sync: compare libraries → receive what the phone lacks → send what the computer lacks →
 * merge likes, lyrics and playlists (newest edit wins). Songs removed on any device are removed everywhere
 * (the removal list travels with every sync), and the same file is matched by its content whatever its key.
 */
class SyncEngine(private val api: SyncApi, private val local: SyncLocal) {
    /**
     * receiveOnly: a phone sharing a selection ("send" session): take its songs and playlists, send nothing back,
     * and keep this phone's own likes and play counts.
     */
    /**
     * confirmRemovals: songs removed on the other side are not removed from this phone straight away; they're returned
     * in [SyncResult.held] (and neither sent back nor removed) until you choose. Removals made on this phone always go through.
     */
    suspend fun run(receiveOnly: Boolean = false, confirmRemovals: Boolean = false, onProgress: (SyncProgress) -> Unit = {}): SyncResult {
        onProgress(SyncProgress("Comparing libraries"))
        val remote = api.manifest()
        // 1. songs removed on either side stay removed (a removal made before a copy was added again doesn't count)
        var held = emptyList<WireTrack>()
        if (!receiveOnly) {
            val removals = SyncRules.mergeRemoved(local.removed(), remote.removed ?: emptyList()).filter { SyncRules.stillRemoved(it, remote.tracks) }
            if (confirmRemovals) {
                val before = local.tracks().associateBy { it.key }
                held = removals.mapNotNull { r -> before[r.key]?.takeIf { it.addedAt <= r.at } }
            }
            val heldKeys = held.mapTo(HashSet()) { it.key }
            local.applyRemoved(removals.filter { it.key !in heldKeys })
        }
        val heldKeys = held.mapTo(HashSet()) { it.key }
        // 2. the same file under different keys (e.g. after a reinstall the phone only knows it by its content): one song
        var mine = local.tracks()
        val theirByHash = remote.tracks.filter { it.hash != null }.associateBy { it.hash!! }
        val theirKeys = remote.tracks.mapTo(HashSet()) { it.key }
        var adopted = false
        for (m in mine) {
            val r = m.hash?.let(theirByHash::get) ?: continue
            if (m.key !in theirKeys && r.key != m.key && mine.none { it.key == r.key }) { local.adoptKey(m.key, r.key); adopted = true }
        }
        if (adopted) mine = local.tracks()
        val gone = if (receiveOnly) emptySet() else local.removed().mapTo(HashSet()) { it.key }
        val myKeys = mine.mapTo(HashSet()) { it.key }
        val myHashes = mine.mapNotNullTo(HashSet()) { it.hash }
        val theirHashes = theirByHash.keys
        val toGet = remote.tracks.filter { it.key !in myKeys && (it.hash == null || it.hash !in myHashes) && it.key !in gone }
        val toSend = if (receiveOnly) emptyList() else mine.filter { it.key !in theirKeys && (it.hash == null || it.hash !in theirHashes) && it.key !in gone && it.key !in heldKeys }
        val total = toGet.size + toSend.size
        var done = 0; var got = 0; var sent = 0; var failed = 0

        for (t in toGet) {
            onProgress(SyncProgress("Receiving “${t.title}”", done, total))
            val audio = local.tempFile(t.ext)
            val art = if (t.hasArt) local.tempFile("img") else null
            try {
                api.download(t.key, audio)
                val hasArt = art != null && runCatching { api.downloadArt(t.key, art) }.getOrDefault(false)
                local.saveIncoming(t, audio, if (hasArt) art else null)
                got++
            } catch (e: Exception) {
                failed++
            } finally {
                audio.delete(); art?.delete()
            }
            done++
        }
        for (t in toSend) {
            onProgress(SyncProgress("Sending “${t.title}”", done, total))
            try {
                val (input, len) = local.openAudio(t.key)
                input.use { api.upload(t, it, len) }
                if (t.hasArt) local.art(t.key)?.let { (bytes, mime) -> runCatching { api.uploadArt(t.key, bytes, mime, t.artAt) } }
                sent++
            } catch (e: Exception) {
                failed++
            }
            done++
        }

        // Covers changed since the last sync (found online or picked by hand): the newest one wins
        val theirs = remote.tracks.associateBy { it.key }
        for (m in mine) {
            val r = theirs[m.key] ?: continue
            try {
                if (r.hasArt && r.artAt > m.artAt) {
                    onProgress(SyncProgress("Updating cover art", done, total))
                    val f = local.tempFile("img")
                    try { if (api.downloadArt(m.key, f)) local.attachArt(m.key, f, r.artAt) } finally { f.delete() }
                } else if (!receiveOnly && m.hasArt && m.artAt > r.artAt) {
                    onProgress(SyncProgress("Updating cover art", done, total))
                    local.art(m.key)?.let { (bytes, mime) -> api.uploadArt(m.key, bytes, mime, m.artAt) }
                }
            } catch (_: Exception) { /* a cover is never worth failing the sync over; next time */ }
        }

        if (receiveOnly) {
            local.applyPlaylists(remote.playlists)
            return SyncResult(got, 0, remote.playlists.count { it.deletedAt == null }, failed, remote.name)
        }
        onProgress(SyncProgress("Merging likes, lyrics & playlists", done, total))
        val merged = api.merge(local.tracks(), local.playlists(), local.removed())
        merged.removed?.let { all -> local.applyRemoved(all.filter { it.key !in heldKeys }) }
        local.applyMeta(merged.tracks)
        local.applyPlaylists(merged.playlists)
        return SyncResult(got, sent, merged.playlists.count { it.deletedAt == null }, failed, remote.name, remote.addresses, held)
    }
}
