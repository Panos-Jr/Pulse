package dev.pulse.player

import dev.pulse.player.download.MetaCleaner
import dev.pulse.player.lyrics.LrcParser
import org.junit.Assert.assertEquals
import org.junit.Test

class LrcParserTest {
    @Test fun parsesStandardLines() {
        val l = LrcParser.parse("[ar:X]\n[00:12.34]Hello\n[01:02.5]World\n[00:00]Start")
        assertEquals(listOf(0L, 12_340L, 62_500L), l.map { it.timeMs })
        assertEquals(listOf("Start", "Hello", "World"), l.map { it.text })
    }
    @Test fun fractionFormats() {
        assertEquals(5_123L, LrcParser.parse("[00:05.123]a").single().timeMs)
        assertEquals(5_120L, LrcParser.parse("[00:05:12]a").single().timeMs)
    }
    @Test fun multipleStampsOnOneLine() =
        assertEquals(listOf(10_000L, 40_000L), LrcParser.parse("[00:10.00][00:40.00]Chorus").map { it.timeMs })
    @Test fun offsetTag() = assertEquals(9_500L, LrcParser.parse("[offset:+500]\n[00:10.00]x").single().timeMs)
    @Test fun metadataIgnored() = assertEquals(0, LrcParser.parse("[ti:Title]\n[length: 03:20]").size)
    @Test fun crlf() = assertEquals("a", LrcParser.parse("[00:01.00]a\r\n").single().text)
    @Test fun activeIndex() {
        val l = LrcParser.parse("[00:01.00]a\n[00:05.00]b\n[00:09.00]c")
        assertEquals(-1, LrcParser.activeIndex(l, 500))
        assertEquals(0, LrcParser.activeIndex(l, 1_000))
        assertEquals(1, LrcParser.activeIndex(l, 8_999))
        assertEquals(2, LrcParser.activeIndex(l, 999_999))
        assertEquals(-1, LrcParser.activeIndex(emptyList(), 100))
    }
}

class MetaCleanerTest {
    private fun c(t: String, u: String) = MetaCleaner.clean(t, u)
    @Test fun dash() = assertEquals("Blinding Lights" to "The Weeknd", c("The Weeknd - Blinding Lights (Official Video)", "x"))
    @Test fun brackets() = assertEquals("Song" to "Artist", c("Artist – Song [Official Audio] (Lyrics)", "x"))
    @Test fun featKept() = assertEquals("Song (feat. Someone)" to "Artist", c("Artist - Song (feat. Someone)", "x"))
    @Test fun remixKept() = assertEquals("Song (Remix)" to "Artist", c("Artist - Song (Remix)", "x"))
    @Test fun wholeWordsOnly() = assertEquals("Song (feat. Audiomachine)" to "Artist", c("Artist - Song (feat. Audiomachine)", "x"))
    @Test fun topic() = assertEquals("Song" to "Artist", c("Song (Official Music Video)", "Artist - Topic"))
    @Test fun vevo() = assertEquals("Song" to "Adele", c("Song", "AdeleVEVO"))
    @Test fun dashInsideBracketsIgnored() = assertEquals(
        "Bicycles Lofi Beat ~ FREE [ Happy - Travel - Vlog ]" to "Scandinavianz",
        c("Bicycles (Free download) Lofi Beat ~ FREE [ Happy - Travel - Vlog ]", "Scandinavianz"))
    @Test fun hyphenNotSplit() = assertEquals("Hip-Hop Song" to "Uploader", c("Hip-Hop Song", "Uploader"))
}
