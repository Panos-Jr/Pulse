package dev.pulse.player

import dev.pulse.player.download.OutputParser
import dev.pulse.player.download.OutputParser.Source
import org.junit.Assert.*
import org.junit.Test

class OutputParserTest {
    private val M = OutputParser.MARK
    private val S = OutputParser.SEP

    @Test fun spotifyRealPage() {
        val html = javaClass.classLoader!!.getResource("spotify_track.html")!!.readText()
        val m = OutputParser.parseSpotify(html)!!
        assertEquals("One More Time", m.title)
        assertEquals("Daft Punk", m.artist)
        assertEquals(320L, m.durationSec)
    }

    @Test fun spotifyFallsBackToDescription() {
        val html = """<meta property="og:title" content="Song &amp; Co"/><meta property="og:description" content="Artist A, Artist B · Album · Song · 2020"/>"""
        assertEquals(OutputParser.SpotifyMeta("Song & Co", "Artist A", 0), OutputParser.parseSpotify(html))
    }

    @Test fun parsesRealSoundCloudDownloadLine() {
        // Captured from yt-dlp 2026.12.12 with the app's exact --print template
        val line = "${M}/m/Soundcloud_2233743020.m4a${S}2233743020${S}Soundcloud${S}Nabil - Tayeh Fel Amaken${S}Nabil${S}Nabil - Tayeh Fel Amaken${S}263.0${S}https://soundcloud.com/x/y"
        val d = OutputParser.parseDownload(line)!!
        assertEquals("Soundcloud_2233743020", d.key)
        assertEquals("Tayeh Fel Amaken", d.title)      // artist prefix stripped
        assertEquals("Nabil", d.artist)
        assertEquals(263_000L, d.durationMs)
    }

    @Test fun youtubeVideoTitleCleaned() {
        val line = "${M}/m/Youtube_A2VpR8HahKc.opus${S}A2VpR8HahKc${S}Youtube${S}Daft Punk - One More Time (Official Audio)${S}Daft Punk${S}NA${S}321${S}NA"
        val d = OutputParser.parseDownload(line)!!
        assertEquals("One More Time" to "Daft Punk", d.title to d.artist)
        assertNull(d.pageUrl)
    }

    @Test fun ignoresNonMarkedAndShortLines() {
        assertNull(OutputParser.parseDownload("[download] 50%"))
        assertNull(OutputParser.parseDownload("${M}a${S}b"))
    }

    @Test fun parsesSearchLines() {
        val sc = OutputParser.parseSearch(
            "${M}163684297${S}Say My Name (feat. Zyra)${S}ODESZA${S}263.002${S}https://soundcloud.com/odesza/say_my_name${S}https://i1.sndcdn.com/artworks-abc-0-original.png",
            Source.SOUNDCLOUD
        )!!
        assertEquals("Soundcloud_163684297", sc.key)
        assertEquals(263L, sc.durationSec)
        assertEquals("https://i1.sndcdn.com/artworks-abc-0-t300x300.png", sc.thumbnail)

        val yt = OutputParser.parseSearch("${M}QMssNXBCCl0${S}Say My Name${S}ODESZA${S}263${S}https://www.youtube.com/watch?v=QMssNXBCCl0${S}NA", Source.YOUTUBE)!!
        assertEquals("https://i.ytimg.com/vi/QMssNXBCCl0/mqdefault.jpg", yt.thumbnail)
        assertEquals("Youtube_QMssNXBCCl0", yt.key)
    }

    @Test fun realErrorsMapToFriendlyMessages() {
        val e403 = "WARNING: [youtube] No supported JavaScript runtime could be found.\nERROR: unable to download video data: HTTP Error 403: Forbidden"
        assertTrue(OutputParser.isYoutubeBlock(e403))
        assertTrue(OutputParser.friendlyError(e403).contains("refused"))

        val bot = "ERROR: [youtube] A2VpR8HahKc: Sign in to confirm you’re not a bot. Use --cookies-from-browser"
        assertTrue(OutputParser.isYoutubeBlock(bot))
        assertTrue(OutputParser.friendlyError(bot).contains("bot check"))

        val drm = "ERROR: [soundcloud] 163684297: This video is DRM protected"
        assertFalse(OutputParser.isYoutubeBlock(drm))
        assertTrue(OutputParser.friendlyError(drm).contains("DRM"))

        assertEquals("Something odd happened", OutputParser.friendlyError("ERROR: [generic] abc: Something odd happened"))
    }

    @Test fun template() = assertEquals("${M}%(a)s$S%(b,c)s", OutputParser.template(listOf("a", "b,c")))
}

class PlaylistParsingTest {
    @Test fun itemLines() {
        // Captured from yt-dlp 2026.12.12 with --no-quiet --newline
        org.junit.Assert.assertEquals(3 to 25, OutputParser.parseItem("[download] Downloading item 3 of 25"))
        org.junit.Assert.assertEquals(1 to 2, OutputParser.parseItem("[download] Downloading video 1 of 2"))
        org.junit.Assert.assertNull(OutputParser.parseItem("[download]   6.7% of ~  11.21KiB at 3.40KiB/s"))
    }
}

class SpotifyListTest {
    private fun fixture(name: String) = generateSequence(java.io.File("").absoluteFile) { it.parentFile }
        .map { java.io.File(it, "desktop/test/fixtures/$name") }.first { it.exists() }.readText()

    @Test fun readsAnAlbumFromTheEmbedPage() {
        val l = OutputParser.parseSpotifyList(fixture("spotify-embed-album.html"))!!
        assertEquals("album", l.type); assertEquals("The Dark Side of the Moon", l.name)
        assertEquals(4, l.tracks.size); assertFalse(l.maybeMore)
        val t = l.tracks[1]
        assertEquals("Breathe (In the Air)", t.title); assertEquals("Pink Floyd", t.artist)
        assertEquals(170L, t.durationSec); assertEquals(2, t.index); assertEquals("2ctvdKmETyOzPb2GiJJT53", t.spotifyId)
    }

    @Test fun aChangedPageIsNull() {
        assertNull(OutputParser.parseSpotifyList("<html>nothing here</html>"))
        assertNull(OutputParser.parseSpotifyList("""<script id="__NEXT_DATA__" type="application/json">{"props":{}}</script>"""))
    }
}
