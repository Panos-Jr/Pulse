package dev.pulse.player.library

import dev.pulse.player.download.MetaCleaner
import java.security.MessageDigest

/** Pure file-name helpers (unit-tested on the JVM). */
object LocalNames {
    val AUDIO_EXT = setOf(
        "mp3", "m4a", "aac", "opus", "ogg", "oga", "flac", "wav", "webm", "mka", "wma", "aiff", "aif", "amr", "3gp",
    )

    fun ext(name: String) = name.substringAfterLast('.', "").lowercase()
    fun isAudio(name: String) = ext(name) in AUDIO_EXT
    fun isLrc(name: String) = ext(name) == "lrc"
    fun base(name: String) = name.substringBeforeLast('.')

    fun mime(ext: String) = when (ext.lowercase()) {
        "m4a" -> "audio/mp4"
        "aac" -> "audio/aac"
        "opus", "ogg", "oga" -> "audio/ogg"
        "mp3" -> "audio/mpeg"
        "flac" -> "audio/flac"
        "wav" -> "audio/x-wav"
        "webm" -> "audio/webm"
        "mka" -> "audio/x-matroska"
        else -> "audio/*"
    }

    /** "Artist - Title.ext", safe on every filesystem. */
    fun fileName(artist: String, title: String, ext: String): String {
        val raw = listOf(artist, title).filter { it.isNotBlank() }.joinToString(" - ")
        val clean = raw.replace(Regex("""[\\/:*?"<>|\u0000-\u001F]"""), "_")
            .replace(Regex("""\s+"""), " ").trim().trimEnd('.').take(120).trim()
        return "${clean.ifBlank { "Track" }}.$ext"
    }

    /** Best guess from a file name like "03 - Daft Punk - One More Time.mp3" -> ("One More Time", "Daft Punk"). */
    fun guessFromFileName(name: String): Pair<String, String> {
        val b = base(name).replace('_', ' ')
            .replace(Regex("""^\s*\d{1,3}\s*(?:[-.)]\s*|\s+)"""), "")   // leading track number
            .trim()
        return MetaCleaner.clean(b, "")
    }

    /** Stable key so the same file found via different routes isn't added twice. */
    fun dedupeKey(uri: String): String {
        val m = Regex("""^content://media/[^/]+/(?:audio/media|file)/(\d+)$""").find(uri)
        return if (m != null) "media:${m.groupValues[1]}" else uri
    }

    fun localId(uri: String): String {
        val d = MessageDigest.getInstance("SHA-1").digest(dedupeKey(uri).toByteArray())
        return "Local_" + d.take(8).joinToString("") { "%02x".format(it) }
    }
}
