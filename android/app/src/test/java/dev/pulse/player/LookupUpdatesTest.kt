package dev.pulse.player

import dev.pulse.player.lyrics.Lookup
import dev.pulse.player.sync.*
import dev.pulse.player.update.Updates
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.random.Random

/** Same cases as the desktop and iPhone: desktop/test/fixtures/lookup-cases.json. */
class LookupTest {
    @Test fun plansMatchTheSharedCases() {
        val f = listOf("../../desktop/test/fixtures/lookup-cases.json", "../desktop/test/fixtures/lookup-cases.json").map(::File).first { it.exists() }
        val cases = JSONArray(f.readText())
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val p = Lookup.plan(c.getString("title"), c.getString("artist"))
            val wa = c.getJSONArray("withArtist").let { a -> (0 until a.length()).map { a.getJSONArray(it).let { x -> x.getString(0) to x.getString(1) } } }
            val to = c.getJSONArray("titleOnly").let { a -> (0 until a.length()).map(a::getString) }
            assertEquals(c.getString("title"), wa, p.withArtist)
            assertEquals(c.getString("title"), to, p.titleOnly)
        }
    }

    @Test fun lyricsFallBackToTheTitleWhenTheUploaderIsntTheArtist() {
        val log = mutableListOf<String>()
        val web: (String) -> String? = { url -> log += url
            when {
                "/get?" in url -> null
                "artist_name=" in url -> "[]"
                "search?q=Mr.+Brightside" in url -> """[{"trackName":"Mr. Brightside","duration":222,"syncedLyrics":"[00:11.34]Coming out of my cage"},{"trackName":"Mr. Brightside","duration":300,"syncedLyrics":"[00:01.00]wrong"}]"""
                else -> null
            }
        }
        assertEquals("[00:11.34]Coming out of my cage", Lookup.findLyrics("Mr. Brightside (Official Music Video)", "RandomUploader123", 223, web)?.synced)
        assertTrue(log.first().contains("RandomUploader123"))
        assertNull("a different length isn't trusted", Lookup.findLyrics("Mr. Brightside", "RandomUploader123", 400, web))
    }

    @Test fun artworkPrefersTheOriginal() {
        val web: (String) -> String? = { url ->
            if ("itunes" in url) """{"results":[
              {"trackName":"Blinding Lights (Remix)","artistName":"The Weeknd","trackTimeMillis":200000,"artworkUrl100":"https://img/remix/100x100bb.jpg"},
              {"trackName":"Blinding Lights","artistName":"The Weeknd","trackTimeMillis":200000,"artworkUrl100":"https://img/orig/100x100bb.jpg","collectionName":"After Hours"},
              {"trackName":"Save Your Tears","artistName":"The Weeknd","trackTimeMillis":215000,"artworkUrl100":"https://img/other/100x100bb.jpg"}]}"""
            else """{"data":[]}"""
        }
        val r = Lookup.findArtwork("Blinding Lights", "The Weeknd - Topic", 200, get = web)
        assertEquals("https://img/orig/1200x1200bb.jpg", r.first().url); assertEquals("After Hours", r.first().album)
        assertEquals("Blinding Lights (Remix)", r.last().title)
        assertTrue(r.none { it.title == "Save Your Tears" })
    }
}

class UpdatesTest {
    @Test fun versionOrder() {
        assertEquals(1, Updates.compare("1.3.0", "1.2.0")); assertEquals(1, Updates.compare("1.10.0", "1.9.9"))
        assertEquals(0, Updates.compare("v1.2.0", "1.2.0")); assertEquals(-1, Updates.compare("1.3.0-beta.1", "1.3.0"))
    }

    @Test fun picksTheApkForThisPhone() {
        val json = """{"version":"1.3.0","notes":"- Covers","page":"https://x","assets":{
            "android-arm64-v8a":{"name":"Pulse-android-arm64-v8a.apk","url":"https://x/a","size":10,"sha256":"ab"},
            "android-armeabi-v7a":{"name":"Pulse-android-armeabi-v7a.apk","url":"https://x/b","size":9,"sha256":"cd"}}}"""
        assertEquals("https://x/a", Updates.parse(json, listOf("arm64-v8a", "armeabi-v7a")).apk?.url)
        assertEquals("https://x/b", Updates.parse(json, listOf("armeabi-v7a", "armeabi")).apk?.url)
        assertNull(Updates.parse(json, listOf("x86")).apk)
        assertEquals("1.3.0", Updates.parse(json, emptyList()).version)
    }

    @Test fun downloadsAreChecked() {
        val dir = Files.createTempDirectory("upd").toFile()
        val good = Random.nextBytes(5000)
        val sha = MessageDigest.getInstance("SHA-256").digest(good).joinToString("") { "%02x".format(it) }
        val asset = Updates.Asset("p.apk", "https://x", good.size.toLong(), sha)
        Updates.saveVerified(good.inputStream(), File(dir, "ok.apk"), asset)
        assertArrayEquals(good, File(dir, "ok.apk").readBytes())
        try { Updates.saveVerified(Random.nextBytes(5000).inputStream(), File(dir, "bad.apk"), asset); fail("tampered file accepted") } catch (e: java.io.IOException) { assertTrue(e.message!!.contains("checksum")) }
        assertFalse(File(dir, "bad.apk").exists())
        try { Updates.saveVerified(good.copyOf(100).inputStream(), File(dir, "short.apk"), asset); fail("short file accepted") } catch (e: java.io.IOException) { assertTrue(e.message!!.contains("incomplete")) }
    }
}

class CoverSyncTest {
    @Test fun theNewestCoverWinsBothWays() = runBlocking {
        val tmp = Files.createTempDirectory("covers").toFile()
        val a = FakePhone(File(tmp, "a")); val b = FakePhone(File(tmp, "b"))
        val song = File(tmp, "s.m4a").apply { writeBytes(Random.nextBytes(30_000)) }
        val other = File(tmp, "o.m4a").apply { writeBytes(Random.nextBytes(30_000)) }
        val k = a.add(song, "Song", "Artist"); b.add(song, "Song", "Artist")
        val k2 = a.add(other, "Other", "Artist"); b.add(other, "Other", "Artist")
        a.setCover(k, byteArrayOf(1, 1, 1), at = 2000); b.setCover(k, byteArrayOf(2, 2, 2), at = 1000)   // A changed it later
        a.setCover(k2, byteArrayOf(3), at = 500); b.setCover(k2, byteArrayOf(4), at = 900)                // B changed this one later
        val host = PhoneHost(a, "A", PhoneHost.Mode.MERGE); val port = host.start()
        try {
            val (token, _) = SyncApi("127.0.0.1", port).pair(host.code, "B")
            SyncEngine(SyncApi("127.0.0.1", port, token), b).run()
            assertArrayEquals("B took A's newer cover", byteArrayOf(1, 1, 1), b.covers[k]); assertEquals(2000, b.songs[k]!!.wire.artAt)
            assertArrayEquals("A took B's newer cover", byteArrayOf(4), a.covers[k2]); assertEquals(900, a.songs[k2]!!.wire.artAt)
        } finally { host.stop() }
    }
}
