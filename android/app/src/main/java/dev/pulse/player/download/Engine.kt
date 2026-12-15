package dev.pulse.player.download

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Keeps yt-dlp current. YouTube changes how it signs audio URLs every few weeks; an old yt-dlp
 * gets "HTTP Error 403: Forbidden". The copy bundled in the library is over a year old, so we
 * update on first launch and then at most every 12 hours.
 */
object Engine {
    private const val PREFS = "engine"
    private const val KEY_LAST = "last_update"
    private const val INTERVAL_MS = 12 * 60 * 60 * 1000L

    private val mutex = Mutex()
    private val _status = MutableStateFlow<String?>(null)
    val status = _status.asStateFlow()

    sealed interface Result {
        data object Skipped : Result
        data class Updated(val version: String?) : Result
        data class UpToDate(val version: String?) : Result
        data class Failed(val error: String) : Result
    }

    suspend fun update(
        ctx: Context,
        channel: YoutubeDL.UpdateChannel = YoutubeDL.UpdateChannel.STABLE,
        force: Boolean = false,
    ): Result = mutex.withLock {
        withContext(Dispatchers.IO) {
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            if (!force && now - prefs.getLong(KEY_LAST, 0) < INTERVAL_MS) return@withContext Result.Skipped
            _status.value = "Updating download engine…"
            try {
                val status = YoutubeDL.getInstance().updateYoutubeDL(ctx, channel)
                prefs.edit().putLong(KEY_LAST, now).apply()
                val v = version(ctx)
                if (status == YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE) Result.UpToDate(v) else Result.Updated(v)
            } catch (e: Throwable) {
                Result.Failed(e.message ?: e.javaClass.simpleName)
            } finally {
                _status.value = null
            }
        }
    }

    fun version(ctx: Context): String? = runCatching { YoutubeDL.getInstance().version(ctx) }.getOrNull()
}
