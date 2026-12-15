package dev.pulse.player.lyrics

import dev.pulse.player.data.LyricsState
import dev.pulse.player.data.Track
import dev.pulse.player.data.TrackDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

class LyricsRepository(private val dao: TrackDao) {

    enum class Outcome { FOUND, NOT_FOUND, FAILED }
    data class Summary(val found: Int, val notFound: Int, val failed: Int)

    /**
     * FOUND / NOT_FOUND are saved. FAILED (network) leaves the song untouched so it's retried later,
     * instead of being wrongly marked "no lyrics".
     */
    suspend fun fetch(track: Track): Outcome = withContext(Dispatchers.IO) {
        val r = try {
            LrcLib.find(track.title, track.artist, track.durationMs / 1000)
        } catch (e: Exception) {
            return@withContext Outcome.FAILED
        }
        if (r == null || (r.synced == null && r.plain == null && !r.instrumental)) {
            dao.setLyrics(track.id, null, null, LyricsState.NOT_FOUND, at = 0)   // "not found" is no edit: never beats real lyrics in a sync
            return@withContext Outcome.NOT_FOUND
        }
        val plain = r.plain ?: if (r.instrumental) "♪ Instrumental ♪" else null
        dao.setLyrics(track.id, r.synced, plain, LyricsState.FOUND)
        Outcome.FOUND
    }

    /** Batch: 3 at a time, then one slower second pass for anything that hit a network error. */
    suspend fun fetchMissing(
        retryNotFound: Boolean = true,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): Summary = coroutineScope {
        val todo = if (retryNotFound) dao.withoutLyrics() else dao.lyricsNotFetched()
        val done = AtomicInteger()
        val gate = Semaphore(3)
        val outcomes = todo.map { t ->
            async {
                gate.withPermit {
                    fetch(t).also { onProgress(done.incrementAndGet(), todo.size) }
                }
            } 
        }.awaitAll()

        val failed = todo.filterIndexed { i, _ -> outcomes[i] == Outcome.FAILED }
        val second = if (failed.isNotEmpty()) {
            delay(2_000)
            failed.map { t -> fetch(t).also { delay(250) } }
        } else emptyList()

        val all = outcomes.filter { it != Outcome.FAILED } + second
        Summary(
            found = all.count { it == Outcome.FOUND },
            notFound = all.count { it == Outcome.NOT_FOUND },
            failed = second.count { it == Outcome.FAILED },
        )
    }
}
