package dev.pulse.player

import dev.pulse.player.sync.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile

class SyncRulesTest {
    private fun key(name: String): String {
        val f = File(javaClass.classLoader!!.getResource(name)!!.toURI())
        RandomAccessFile(f, "r").use { r ->
            return SyncRules.contentKey(f.length()) { pos, len -> ByteArray(len).also { r.seek(pos); r.readFully(it) } }
        }
    }
    // Same fixtures + expected keys as the desktop's test/sync.test.js: the two apps must agree.
    @Test fun contentKeysMatchDesktop() {
        assertEquals("C_27814271f7dda2c1889bf6cb", key("small.bin"))
        assertEquals("C_9f2ea2f6f5c73b995baff4f7", key("large.bin"))
    }
    /** Same vector as desktop test/syncserver.test.js and the iOS tests. */
    @Test fun verifyVectorMatchesDesktop() {
        assertEquals("dfe7a23fefeea519e9bbfdd1a6be94c4", SyncRules.deviceId("abc"))
        assertEquals("3ac216744eef962ee6f5c24decb5881b74d87fa3f64736ea4e27f4b6485bf7f9", SyncRules.verifyProof("abc", "0123456789abcdef"))
    }

    @Test fun parsesAddresses() {
        assertEquals(Endpoint("100.101.2.3", 47800, "tailscale", true), Endpoint.parse(" 100.101.2.3 ", 47800))
        assertEquals("pc.tailnet.ts.net:47801", Endpoint.parse("http://pc.tailnet.ts.net:47801/", 47800)?.id)
        assertEquals(null, Endpoint.parse("not an address!", 47800))
        assertEquals(null, Endpoint.parse("1.2.3.4:99999", 47800))
    }

    @Test fun keys() {
        assertTrue(SyncRules.isSourceKey("Youtube_dQw4w9WgXcQ")); assertTrue(SyncRules.isSourceKey("Soundcloud_123"))
        assertFalse(SyncRules.isSourceKey("C_abc")); assertFalse(SyncRules.isSourceKey("Local_abc"))
        assertEquals("Sync_C_ab", SyncRules.idForKey("C_ab")); assertEquals("Youtube_x", SyncRules.idForKey("Youtube_x"))
    }
}

/** An in-memory phone library for driving the real SyncEngine. */
class FakePhone(dir: File) : SyncLocal {
    val files = File(dir, "phone").apply { mkdirs() }
    data class Song(var wire: WireTrack, val file: File)
    val songs = LinkedHashMap<String, Song>()
    var lists = mutableListOf<WirePlaylist>()

    fun add(file: File, title: String, artist: String, liked: Boolean = false): String {
        val dest = File(files, file.name).also { file.copyTo(it, true) }
        val key = RandomAccessFile(dest, "r").use { r -> SyncRules.contentKey(dest.length()) { p, l -> ByteArray(l).also { r.seek(p); r.readFully(it) } } }
        songs[key] = Song(WireTrack(key, title, artist, durationMs = 1000, ext = dest.extension, size = dest.length(), liked = liked, likedAt = if (liked) 5000 else 0,
            hash = key, addedAt = 1000), dest)
        return key
    }
    /** A song known by its download id (like a real Pulse download); its hash is still the content's. */
    fun addAs(sourceKey: String, file: File, title: String, addedAt: Long = 1000): String {
        val hash = add(file, title, "Artist")
        songs[sourceKey] = songs.remove(hash)!!.let { it.copy(wire = it.wire.copy(key = sourceKey, addedAt = addedAt)) }
        return sourceKey
    }
    var removedList = mutableListOf<Removal>()
    /** Like Removals.remove in the app: drop it, remember the removal unless another copy of the file is left. */
    fun remove(key: String, at: Long = System.currentTimeMillis()) {
        val s = songs.remove(key)!!
        if (songs.values.none { it.wire.hash == s.wire.hash }) removedList = SyncRules.mergeRemoved(removedList, listOf(Removal(key, at))).toMutableList()
    }
    override suspend fun removed() = removedList.filter { SyncRules.stillRemoved(it, tracks()) }
    override suspend fun applyRemoved(all: List<Removal>) {
        val keep = all.filter { r -> songs[r.key]?.let { it.wire.addedAt <= r.at } ?: true }
        keep.forEach { songs.remove(it.key) }
        removedList = keep.toMutableList()
    }
    override suspend fun adoptKey(mine: String, theirs: String) { songs.remove(mine)?.let { songs[theirs] = it.copy(wire = it.wire.copy(key = theirs)) } }
    override suspend fun tracks() = synchronized(this) { songs.values.map { it.wire } }
    override suspend fun playlists() = lists.toList()
    override suspend fun openAudio(key: String): Pair<InputStream, Long> = synchronized(this) { songs[key]!!.file }.let { it.inputStream() to it.length() }
    val covers = HashMap<String, ByteArray>()
    fun setCover(key: String, bytes: ByteArray, at: Long) { covers[key] = bytes; songs[key]!!.wire = songs[key]!!.wire.copy(hasArt = true, artAt = at) }
    override suspend fun art(key: String): Pair<ByteArray, String>? = covers[key]?.let { it to "image/png" }
    override suspend fun attachArt(key: String, art: File, artAt: Long) {
        val s = songs[key] ?: return
        if (s.wire.hasArt && artAt in 1..s.wire.artAt) return
        covers[key] = art.readBytes(); s.wire = s.wire.copy(hasArt = true, artAt = artAt)
    }
    override fun tempFile(ext: String) = File.createTempFile("inc", ".$ext", files)
    override suspend fun saveIncoming(t: WireTrack, audio: File, art: File?) = synchronized(this) {   // songs arrive several at once
        val dest = File(files, "${t.artist} - ${t.title}.${t.ext}"); audio.copyTo(dest, true)
        if (songs.containsKey(t.key)) return
        songs[t.key] = Song(t.copy(hasArt = art != null, addedAt = System.currentTimeMillis()), dest)
        removedList.removeAll { it.key == t.key }
        if (art != null) covers[t.key] = art.readBytes()
    }
    override suspend fun applyMeta(merged: List<WireTrack>) { merged.forEach { m -> songs[m.key]?.let {
        // lyricsSame (lite merge): ours are still the newest and the text was left out
        it.wire = it.wire.copy(liked = m.liked, likedAt = m.likedAt, lyricsSynced = if (m.lyricsSame) it.wire.lyricsSynced else m.lyricsSynced, lyricsAt = m.lyricsAt, plays = m.plays)
    } } }
    override suspend fun applyPlaylists(merged: List<WirePlaylist>) {   // like the real app: add or update by id
        merged.forEach { p -> lists.removeAll { it.id == p.id }; lists += p }
    }
}

/**
 * Real phone ↔ desktop sync: the Kotlin SyncEngine against the desktop's actual Node sync hub.
 * Run with PULSE_SYNC="port:code:/path/to/audio" (scripts/sync-test-server.js prints port + code).
 */
class SyncIntegrationTest {
    @Test fun fullSyncBothWays() = runBlocking {
        val env = System.getenv("PULSE_SYNC")
        assumeTrue("set PULSE_SYNC to run against a live desktop hub", env != null)
        val (port, code, audioDir) = env!!.split(":", limit = 3)
        val tmp = createTempDir("phone")
        val phone = FakePhone(tmp)
        val mine = File(audioDir).listFiles { f -> f.extension == "m4a" }!!.sortedBy { it.name }.first()
        val myKey = phone.add(mine, "Phone Song", "Phone Artist", liked = true)
        phone.lists += WirePlaylist("pl_phone", "On The Go", listOf(myKey), 1, 6000)

        // pair
        val pub = SyncApi("127.0.0.1", port.toInt())
        assertTrue(pub.hello().startsWith("Pulse on"))
        try { pub.pair("000000", "x"); if (code != "000000") fail("wrong code accepted") } catch (e: SyncError) { assertEquals(403, e.code) }
        val (token, name) = pub.pair(code, "Test Phone")
        try { pub.manifest(); fail("unauthenticated manifest") } catch (e: SyncError) { assertEquals(401, e.code) }
        val api = SyncApi("127.0.0.1", port.toInt(), token)

        // the hub proves it holds our pairing; an unknown token gets nothing
        assertEquals(name, pub.verify(token))
        try { pub.verify("not-a-real-token"); fail("unknown device verified") } catch (e: SyncError) { assertEquals(404, e.code) }
        // paired address is dead (home IP while out); the alternative answers and wins
        val dead = Endpoint("127.0.0.1", 9)   // nothing listens on port 9
        val alt = Endpoint("127.0.0.1", port.toInt(), manual = true)
        assertEquals(alt to name, SyncConnect.find(listOf(dead, alt), token, dead))
        assertEquals(null, SyncConnect.find(listOf(dead), token, dead, timeoutMs = 3_000))

        // first sync
        val r1 = SyncEngine(api, phone).run()
        println("sync 1 with $name: ${r1.summary()}")
        assertEquals(2, r1.received); assertEquals(1, r1.sent); assertEquals(0, r1.failed)
        val desk = phone.songs["Youtube_desk1"]!!
        assertTrue("desktop song arrived with its file", desk.file.length() > 1000)
        assertEquals("[00:01.00]from the desktop", desk.wire.lyricsSynced)
        assertTrue("desktop like kept", desk.wire.liked)
        assertEquals(setOf("Desk Mix", "On The Go"), phone.lists.filter { it.deletedAt == null }.map { it.name }.toSet())
        assertEquals(listOf("Youtube_desk1"), phone.lists.first { it.name == "Desk Mix" }.keys.take(1))

        val m = api.manifest()
        assertEquals(3, m.tracks.size)
        val up = m.tracks.first { it.key == myKey }
        assertEquals("Phone Song", up.title); assertTrue("phone like reached desktop", up.liked)
        assertEquals(listOf(myKey), m.playlists.first { it.name == "On The Go" }.keys)

        // second sync: nothing to move
        val r2 = SyncEngine(api, phone).run()
        assertEquals(0, r2.received); assertEquals(0, r2.sent)

        // edits on the phone: unlike the desktop song (newer), delete the playlist; both must reach the desktop
        phone.songs["Youtube_desk1"]!!.let { it.wire = it.wire.copy(liked = false, likedAt = System.currentTimeMillis()) }
        phone.lists = phone.lists.map { if (it.id == "pl_phone") it.copy(keys = emptyList(), deletedAt = System.currentTimeMillis()) else it }.toMutableList()
        SyncEngine(api, phone).run()
        val m3 = api.manifest()
        assertFalse(m3.tracks.first { it.key == "Youtube_desk1" }.liked)
        assertNotNull(m3.playlists.first { it.id == "pl_phone" }.deletedAt)
        assertFalse(m3.playlists.any { it.name == "On The Go" && it.deletedAt == null })
        println("sync 3: unlike + playlist deletion reached the desktop")
    }
}
