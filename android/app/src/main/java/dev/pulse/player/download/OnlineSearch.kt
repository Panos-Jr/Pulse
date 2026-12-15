package dev.pulse.player.download

import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import dev.pulse.player.download.OutputParser.SearchHit
import dev.pulse.player.download.OutputParser.Source
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Searches YouTube / SoundCloud through yt-dlp ("flat" = metadata only, fast, no media requests). */
object OnlineSearch {
    suspend fun search(query: String, source: Source): List<SearchHit> = withContext(Dispatchers.IO) {
        val fields = OutputParser.SEARCH_FIELDS + "thumbnail,thumbnails.-1.url"
        val req = YoutubeDLRequest(source.prefix + query.trim()).apply {
            addOption("--flat-playlist")
            addOption("--ignore-errors")
            // Songs only: skip 30s SoundCloud previews, shorts and hour-long mixes
            addOption("--match-filter", "duration>?40 & duration<?1200")
            addOption("--print", OutputParser.template(fields))
        }
        val out = try {
            YoutubeDL.getInstance().execute(req).out
        } catch (e: YoutubeDL.CanceledException) {
            throw e
        } catch (e: Throwable) {
            // With -i yt-dlp can exit non-zero yet still print results
            (e.message ?: "").also { msg ->
                if (!msg.contains(OutputParser.MARK)) error(OutputParser.friendlyError(msg))
            }
        }
        out.lineSequence().mapNotNull { OutputParser.parseSearch(it.trim(), source) }
            .distinctBy { it.id }.toList()
    }
}
