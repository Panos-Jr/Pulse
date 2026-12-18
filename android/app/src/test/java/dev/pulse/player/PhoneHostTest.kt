package dev.pulse.player

import dev.pulse.player.sync.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

/** Phone ↔ phone over real sockets: PhoneHost on one fake phone, the normal SyncEngine on the other. */
class PhoneHostTest {
    private fun song(dir: File, name: String) = File(dir, "$name.m4a").apply { writeBytes(Random.nextBytes(40_000 + Random.nextInt(30_000))) }

    private fun setup(): Triple<FakePhone, FakePhone, Map<String, String>> {
        val tmp = Files.createTempDirectory("p2p").toFile()
        val a = FakePhone(File(tmp, "a")); val b = FakePhone(File(tmp, "b"))
        val src = File(tmp, "src").apply { mkdirs() }
        val k = mapOf(
            "a1" to a.add(song(src, "a1"), "Song A1", "Artist A", liked = true),
            "a2" to a.add(song(src, "a2"), "Song A2", "Artist A"),
            "a3" to a.add(song(src, "a3"), "Private A3", "Artist A"),
            "b1" to b.add(song(src, "b1"), "Song B1", "Artist B", liked = true),
        )
        a.lists = mutableListOf(WirePlaylist("pl_a", "Road trip", listOf(k["a1"]!!), 1, 10))
        b.lists = mutableListOf(WirePlaylist("pl_b", "Gym", listOf(k["b1"]!!), 2, 20))
        return Triple(a, b, k)
    }

    @Test fun mergeSessionGivesBothPhonesEverything() = runBlocking {
        val (a, b, k) = setup()
        val events = mutableListOf<PhoneHost.Event>()
        val host = PhoneHost(a, "Alex's Pixel", PhoneHost.Mode.MERGE) { synchronized(events) { events += it } }
        val port = host.start()
        try {
            val pub = SyncApi("127.0.0.1", port)
            val info = pub.info()
            assertEquals("phone", info.getString("kind")); assertEquals("merge", info.getString("mode"))
            try { pub.pair("000000".takeIf { it != host.code } ?: "111111", "x"); fail("wrong code") } catch (e: SyncError) { assertEquals(403, e.code) }
            val (token, name) = pub.pair(host.code, "Sam's iPhone")
            assertEquals("Alex's Pixel", name)
            try { pub.pair(host.code, "Third phone"); fail("second guest") } catch (e: SyncError) { assertEquals(409, e.code) }
            try { pub.manifest(); fail("no token") } catch (e: SyncError) { assertEquals(401, e.code) }

            val api = SyncApi("127.0.0.1", port, token)
            val r = SyncEngine(api, b).run()
            assertEquals(3, r.received); assertEquals(1, r.sent); assertEquals(0, r.failed)
            api.done(r.received, r.sent)

            // B has A's songs, byte for byte, with A's like; A has B's song and like
            for (key in listOf("a1", "a2", "a3")) assertArrayEquals(a.songs[k[key]]!!.file.readBytes(), b.songs[k[key]]!!.file.readBytes())
            assertTrue(b.songs[k["a1"]]!!.wire.liked)
            assertArrayEquals(b.songs[k["b1"]]!!.file.readBytes(), a.songs[k["b1"]]!!.file.readBytes())
            assertTrue(a.songs[k["b1"]]!!.wire.liked)
            assertEquals(setOf("Road trip", "Gym"), a.lists.map { it.name }.toSet())
            assertEquals(setOf("Road trip", "Gym"), b.lists.map { it.name }.toSet())

            assertTrue(host.finished)
            assertTrue(events.any { it is PhoneHost.Event.Joined && it.device == "Sam's iPhone" })
            assertEquals(PhoneHost.Event.Finished(received = 1, sent = 3), events.last { it is PhoneHost.Event.Finished })
            try { api.manifest(); fail("session over") } catch (e: SyncError) { assertEquals(410, e.code) }
        } finally { host.stop() }
    }

    private suspend fun session(host: FakePhone, guest: FakePhone, confirm: Boolean = false): SyncResult {
        val h = PhoneHost(host, "Host", PhoneHost.Mode.MERGE) {}
        val port = h.start()
        try {
            val (token, _) = SyncApi("127.0.0.1", port).pair(h.code, "Guest")
            return SyncEngine(SyncApi("127.0.0.1", port, token), guest).run(confirmRemovals = confirm)
        } finally { h.stop() }
    }

    @Test fun aRemovedSongStaysRemovedOnBothSides() = runBlocking {
        val (a, b, k) = setup()
        session(a, b)
        assertTrue(k["a2"] in a.songs && k["a2"] in b.songs)
        b.remove(k["a2"]!!)                       // removed on the guest…
        val r = session(a, b)
        assertEquals(0, r.received)                // …isn't sent back to it,
        assertFalse(k["a2"] in a.songs)            // and is removed on the host too
        a.remove(k["b1"]!!)                        // the other way round
        session(a, b)
        assertFalse(k["b1"] in b.songs)
        assertEquals(setOf(k["a2"], k["b1"]), a.removedList.map { it.key }.toSet())
        assertEquals(a.removedList.map { it.key }.toSet(), b.removedList.map { it.key }.toSet())
    }

    @Test fun removalsFromTheOtherSideWaitForYourChoice() = runBlocking {
        val (a, b, k) = setup()
        session(a, b)
        a.remove(k["a2"]!!)                                      // removed on the "computer"
        val r = session(a, b, confirm = true)
        assertEquals(listOf(k["a2"]), r.held.map { it.key })     // the phone asks…
        assertTrue(k["a2"] in b.songs)                          // …keeps it meanwhile…
        assertFalse(k["a2"] in a.songs)                         // …and doesn't send it back unasked
        // "Keep & send back": it counts as added again now
        b.songs[k["a2"]!!]!!.let { it.wire = it.wire.copy(addedAt = System.currentTimeMillis() + 1000) }
        val r2 = session(a, b, confirm = true)
        assertTrue(r2.held.isEmpty()); assertEquals(1, r2.sent)
        assertTrue(k["a2"] in a.songs)
        assertTrue(a.removedList.none { it.key == k["a2"] })
        // a removal made on the phone itself just goes through
        b.remove(k["a1"]!!)
        assertTrue(session(a, b, confirm = true).held.isEmpty())
        assertFalse(k["a1"] in a.songs)
    }

    @Test fun aSongAddedAgainAfterItsRemovalComesBack() = runBlocking {
        val (a, b, k) = setup()
        b.removedList = mutableListOf(Removal(k["a1"]!!, 500))   // removed long ago; A has a copy added after (1000)
        session(a, b)
        assertTrue(k["a1"] in b.songs)
        assertTrue(b.removedList.none { it.key == k["a1"] })
    }

    @Test fun theSameFileUnderAnotherKeyIsOneSong() = runBlocking {
        val tmp = Files.createTempDirectory("p2p").toFile()
        val a = FakePhone(File(tmp, "a")); val b = FakePhone(File(tmp, "b"))
        val f = song(File(tmp, "src").apply { mkdirs() }, "x")
        a.addAs("Youtube_abc", f, "Faint")          // downloaded on A
        val hash = b.add(f, "Faint", "Artist")      // B lost the download id (reinstall) and knows it by content
        val r = session(a, b)
        assertEquals(0, r.received); assertEquals(0, r.sent)
        assertEquals(setOf("Youtube_abc"), b.songs.keys)   // B uses A's key from now on
        assertEquals(setOf("Youtube_abc"), a.songs.keys)
        assertFalse(hash in b.songs)
    }

    @Test fun sendSessionSharesOnlyTheSelection() = runBlocking {
        val (a, b, k) = setup()
        val host = PhoneHost(a, "Alex's Pixel", PhoneHost.Mode.SEND, PhoneHost.Selection(keys = setOf(k["a2"]!!), playlistIds = setOf("pl_a")))
        val port = host.start()
        try {
            val pub = SyncApi("127.0.0.1", port)
            assertEquals("send", pub.info().getString("mode"))
            val (token, _) = pub.pair(host.code, "Sam's iPhone")
            val api = SyncApi("127.0.0.1", port, token)
            val r = SyncEngine(api, b).run(receiveOnly = true)
            assertEquals(2, r.received); assertEquals(0, r.sent)
            assertEquals(setOf(k["a1"], k["a2"], k["b1"]), b.songs.keys)      // a2 + a1 (in the shared playlist), not a3
            assertFalse("the sender's likes stay theirs", b.songs[k["a1"]]!!.wire.liked)
            assertEquals(setOf("Gym", "Road trip"), b.lists.map { it.name }.toSet())
            assertEquals(setOf(k["a1"], k["a2"], k["a3"]), a.songs.keys)      // nothing came back
            assertEquals(listOf("Road trip"), a.lists.map { it.name })
            try { api.download(k["a3"]!!, File.createTempFile("dl-", ".m4a")); fail("unshared song served") } catch (e: SyncError) { assertEquals(404, e.code) }
            try { api.upload(b.songs[k["b1"]]!!.wire, b.songs[k["b1"]]!!.file.inputStream(), b.songs[k["b1"]]!!.file.length()); fail("upload accepted") }
            catch (e: SyncError) { assertEquals(403, e.code) }
        } finally { host.stop() }
    }

    @Test fun tooManyWrongCodesLocksTheSession() {
        val tmp = Files.createTempDirectory("p2p").toFile()
        val host = PhoneHost(FakePhone(tmp), "P", PhoneHost.Mode.MERGE); val port = host.start()
        try {
            val pub = SyncApi("127.0.0.1", port)
            val wrong = if (host.code == "123456") "654321" else "123456"
            repeat(8) { runCatching { pub.pair(wrong, "x") } }
            try { pub.pair(host.code, "x"); fail("locked") } catch (e: SyncError) { assertEquals(429, e.code) }
        } finally { host.stop() }
    }
}

class ComputersTest {
    private val pc = PairedComputer("192.168.1.5", 47800, "tok-pc", "Pulse on PC")

    @Test fun addressesSwitchAndLearn() {
        val ts = Endpoint("100.101.2.3", 47800, "tailscale")
        val c = pc.learn(listOf(Endpoint("192.168.1.5", 47800, "lan"), ts)).addAddress(Endpoint("pc.local", 47800, manual = true))
        assertEquals(listOf("pc.local:47800", "100.101.2.3:47800"), c.extra.map { it.id })
        val moved = c.use(ts)
        assertEquals("100.101.2.3:47800", moved.current.id)
        assertTrue("old address kept", moved.extra.any { it.id == "192.168.1.5:47800" })
        assertEquals(moved.endpoints.map { it.id }.toSet().size, moved.endpoints.size)
        assertEquals(listOf("pc.local:47800"), c.learn(listOf(ts)).extra.filter { it.manual }.map { it.id })
    }

    @Test fun slotsSurviveJsonAndRepairReplaces() {
        val laptop = PairedComputer("10.0.0.9", 47801, "tok-laptop", "Pulse on Laptop", lastSync = 42, lastResult = "ok")
        var list = PairedComputer.added(PairedComputer.added(emptyList(), pc), laptop)
        assertEquals(list, PairedComputer.listFrom(PairedComputer.listJson(list)))
        assertNotEquals(pc.id, laptop.id)
        list = PairedComputer.added(list, pc.copy(token = "tok-pc-2", host = "192.168.1.6"))   // paired again with the same PC
        assertEquals(listOf("Pulse on Laptop", "Pulse on PC"), list.map { it.name })
        assertEquals("192.168.1.6", list.last().host)
    }

    @Test fun mergeRulesMatchTheHub() {
        val a = WireTrack("k", "T", "A", liked = true, likedAt = 100, lyricsSynced = "[00:01.00]a", lyricsAt = 50, plays = 3)
        val b = WireTrack("k", "T", "A", liked = false, likedAt = 200, lyricsSynced = "[00:01.00]b", lyricsAt = 40, plays = 7)
        val m = SyncRules.mergeMeta(a, b)
        assertFalse(m.liked); assertEquals(200, m.likedAt); assertEquals("[00:01.00]a", m.lyricsSynced); assertEquals(7, m.plays)
        val has = WireTrack("k", "T", "A", lyricsPlain = "words"); val none = WireTrack("k", "T", "A")
        assertEquals("words", SyncRules.mergeMeta(none, has).lyricsPlain); assertEquals("words", SyncRules.mergeMeta(has, none).lyricsPlain)
        val lists = SyncRules.mergePlaylists(listOf(WirePlaylist("p", "Old", listOf(), 1, 10)), listOf(WirePlaylist("p", "", listOf(), 0, 0, deletedAt = 5), WirePlaylist("q", "New", listOf(), 3, 3)))
        assertEquals(listOf("Old", "New"), lists.map { it.name }); assertNull(lists[0].deletedAt)
    }
}

class DuplicatesTest {
    private fun t(id: String, title: String, artist: String = "Linkin Park", ms: Long = 162_000, liked: Boolean = false, lyrics: Boolean = false) =
        dev.pulse.player.data.Track(id = id, title = title, artist = artist, durationMs = ms, artworkPath = null, liked = liked, lyricsPlain = if (lyrics) "x" else null)

    @Test fun groupsCopiesAndKeepsTheBestOne() {
        val tracks = listOf(
            t("1", "Faint (2)"), t("2", "Faint", lyrics = true), t("3", "Faint (1)", ms = 163_000),
            t("4", "Faint", ms = 200_000),                          // a different version (live, 3:20): not a duplicate
            t("5", "Numb", liked = true), t("6", "Numb song copy"), // same file, different names
            t("7", "Higher", "Creed", 326_000), t("8", "Higher 2", "Creed", 326_000),   // a " 2" copy
            t("9", "Song 2", "Blur", 121_000),                     // a real title ending in 2: left alone
        )
        val hash = mapOf("5" to "H", "6" to "H")
        val g = dev.pulse.player.library.Removals.group(tracks) { hash[it.id] }
        assertEquals(3, g.size)
        assertEquals(listOf("7", "8"), g.first { it.tracks.any { t -> t.id == "7" } }.tracks.map { it.id })
        val faint = g.first { it.tracks.size == 3 }
        assertEquals("2", faint.tracks.first().id)                 // lyrics, no " (n)"
        assertFalse(faint.exact)
        val numb = g.first { it.tracks.any { t -> t.id == "5" } }
        assertTrue(numb.exact); assertEquals("5", numb.tracks.first().id)
    }
}
