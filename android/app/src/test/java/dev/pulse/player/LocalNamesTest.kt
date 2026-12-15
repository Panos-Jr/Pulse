package dev.pulse.player

import dev.pulse.player.library.LocalNames
import org.junit.Assert.*
import org.junit.Test

class LocalNamesTest {
    @Test fun audioDetection() {
        assertTrue(LocalNames.isAudio("Song.MP3")); assertTrue(LocalNames.isAudio("a.b.flac"))
        assertFalse(LocalNames.isAudio("cover.jpg")); assertFalse(LocalNames.isAudio("noext"))
        assertTrue(LocalNames.isLrc("Song.LRC"))
    }
    @Test fun mimeTypes() {
        assertEquals("audio/mp4", LocalNames.mime("m4a")); assertEquals("audio/ogg", LocalNames.mime("opus"))
        assertEquals("audio/mpeg", LocalNames.mime("MP3"))
    }
    @Test fun safeFileNames() {
        assertEquals("Daft Punk - One More Time.m4a", LocalNames.fileName("Daft Punk", "One More Time", "m4a"))
        assertEquals("AC_DC - What_ Why_.opus", LocalNames.fileName("AC/DC", "What? Why?", "opus"))
        assertEquals("Title.mp3", LocalNames.fileName("", "Title", "mp3"))
        assertEquals("Track.mp3", LocalNames.fileName("", "...", "mp3"))
        assertTrue(LocalNames.fileName("a", "x".repeat(300), "m4a").length <= 124)
    }
    @Test fun guessesFromFileNames() {
        assertEquals("One More Time" to "Daft Punk", LocalNames.guessFromFileName("03 - Daft Punk - One More Time.mp3"))
        assertEquals("One More Time" to "Daft Punk", LocalNames.guessFromFileName("Daft_Punk_-_One_More_Time.flac"))
        assertEquals("Song Title" to "", LocalNames.guessFromFileName("07. Song Title.m4a"))
        assertEquals("1999" to "Prince", LocalNames.guessFromFileName("Prince - 1999.mp3"))
        assertEquals("Intro" to "", LocalNames.guessFromFileName("01 Intro.mp3"))
    }
    @Test fun dedupeAcrossMediaVolumes() {
        assertEquals(
            LocalNames.dedupeKey("content://media/external/audio/media/42"),
            LocalNames.dedupeKey("content://media/external_primary/audio/media/42")
        )
        assertEquals(LocalNames.localId("content://media/external/audio/media/42"),
            LocalNames.localId("content://media/external_primary/audio/media/42"))
        assertNotEquals(LocalNames.dedupeKey("content://media/external/audio/media/42"),
            LocalNames.dedupeKey("content://media/external/audio/media/43"))
        val saf = "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2Fa.mp3"
        assertEquals(saf, LocalNames.dedupeKey(saf))
        assertTrue(LocalNames.localId(saf).startsWith("Local_"))
    }
}
