package dev.pulse.player.download

/** Turns "Artist - Song (Official Music Video) [HD]" into ("Song", "Artist"). */
object MetaCleaner {
    private val noise = Regex(
        """\s*[(\[](?:[^)\]]*?\b(?:official|video|audio|lyrics?|visuali[sz]er|hd|hq|4k|mv|m/v|free\s*(?:download|dl))\b[^)\]]*?)[)\]]""",
        RegexOption.IGNORE_CASE
    )
    private val channelSuffix = Regex("""\s*(?:-\s*Topic|VEVO|Official)$""", RegexOption.IGNORE_CASE)

    fun clean(rawTitle: String, uploader: String): Pair<String, String> {
        val t = rawTitle.replace(noise, "").replace(Regex("""\s+"""), " ").trim()
        val i = dashOutsideBrackets(t)
        return if (i > 0) {
            t.substring(i + 1).trim() to t.substring(0, i).trim()
        } else {
            t to uploader.replace(channelSuffix, "").trim()
        }
    }

    /** First " - " that isn't inside (…) or […]: "Beat [ Happy - Travel ]" has no artist separator. */
    private fun dashOutsideBrackets(t: String): Int {
        var depth = 0
        for (i in 1 until t.length - 1) {
            when (val c = t[i]) {
                '(', '[' -> depth++
                ')', ']' -> depth = maxOf(0, depth - 1)
                else -> if (depth == 0 && c in "-–—" && t[i - 1].isWhitespace() && t[i + 1].isWhitespace()) return i
            }
        }
        return -1
    }
}
