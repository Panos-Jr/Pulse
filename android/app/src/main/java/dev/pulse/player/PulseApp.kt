package dev.pulse.player

import android.app.Application
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import dev.pulse.player.data.AppDatabase
import dev.pulse.player.lyrics.LyricsRepository
import dev.pulse.player.playback.PlayerConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import dev.pulse.player.download.Engine
import dev.pulse.player.library.Importer

class PulseApp : Application() {
    val db by lazy { AppDatabase.build(this) }
    val lyrics by lazy { LyricsRepository(db.tracks()) }
    val player by lazy { PlayerConnection(this, MainScope()) { id -> ioScope.launch { db.tracks().countPlay(id) } } }
    val importer by lazy { Importer(this) }
    val removals by lazy { dev.pulse.player.library.Removals(this) }

    val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** yt-dlp unpacks a Python runtime on first launch; do it off the main thread so startup stays instant. */
    val engineReady = CompletableDeferred<Unit>()

    override fun onCreate() {
        super.onCreate()
        // Move v1 downloads to Music/Pulse, then quietly pick up anything copied into that folder
        importer.migrateLegacy()
        importer.rescan(quiet = true, prune = false)

        ioScope.launch {
            runCatching {
                YoutubeDL.getInstance().init(this@PulseApp)
                FFmpeg.getInstance().init(this@PulseApp)
            }.onSuccess {
                // The bundled yt-dlp is old enough that YouTube rejects it (HTTP 403).
                // Update before the first download/search; give up after 90s if offline.
                withTimeoutOrNull(90_000) { Engine.update(this@PulseApp) }
                engineReady.complete(Unit)
            }.onFailure { engineReady.completeExceptionally(it) }
        }
    }
}
