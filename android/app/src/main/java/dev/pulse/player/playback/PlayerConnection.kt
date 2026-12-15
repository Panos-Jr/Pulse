package dev.pulse.player.playback

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import dev.pulse.player.data.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import java.io.File

data class PlayerState(
    val mediaId: String? = null,
    val title: String = "",
    val artist: String = "",
    val artwork: String? = null,
    val isPlaying: Boolean = false,
    val durationMs: Long = 0,
    val shuffle: Boolean = false,
    val repeatMode: Int = Player.REPEAT_MODE_OFF,
)

/** UI-side handle to the playback service. All calls are main-thread. */
class PlayerConnection(ctx: Context, scope: CoroutineScope, private val onTrackStarted: (String) -> Unit = {}) {
    private var lastStarted: String? = null
    private val _state = MutableStateFlow(PlayerState())
    val state = _state.asStateFlow()
    private var controller: MediaController? = null
    private val pending = ArrayList<(MediaController) -> Unit>()

    init {
        scope.launch {
            val token = SessionToken(ctx, ComponentName(ctx, PlaybackService::class.java))
            val c = MediaController.Builder(ctx, token).buildAsync().await()
            controller = c
            c.addListener(object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) = publish(player)
            })
            publish(c)
            pending.forEach { it(c) }; pending.clear()
        }
    }

    private fun publish(p: Player) {
        val id = p.currentMediaItem?.mediaId
        if (id != null && p.isPlaying && id != lastStarted) { lastStarted = id; onTrackStarted(id) }   // play count
        val md = p.mediaMetadata
        _state.value = PlayerState(
            mediaId = p.currentMediaItem?.mediaId,
            title = md.title?.toString().orEmpty(),
            artist = md.artist?.toString().orEmpty(),
            artwork = md.artworkUri?.path,
            isPlaying = p.isPlaying,
            durationMs = p.duration.coerceAtLeast(0),
            shuffle = p.shuffleModeEnabled,
            repeatMode = p.repeatMode,
        )
    }

    private fun with(block: (MediaController) -> Unit) {
        controller?.let(block) ?: pending.add(block)
    }

    val positionMs: Long get() = controller?.currentPosition ?: 0L

    fun play(queue: List<Track>, startIndex: Int, shuffle: Boolean = false) = with { c ->
        c.shuffleModeEnabled = shuffle
        c.setMediaItems(queue.map { it.toMediaItem() }, startIndex, 0L)
        c.prepare()
        c.play()
    }

    fun toggle() = with { if (it.isPlaying) it.pause() else { if (it.playbackState == Player.STATE_ENDED) it.seekTo(0, 0); it.play() } }
    fun next() = with { it.seekToNextMediaItem() }
    fun previous() = with { it.seekToPrevious() }   // restarts track if >3s in, like every good player
    fun seekTo(ms: Long) = with { it.seekTo(ms) }
    fun toggleShuffle() = with { it.shuffleModeEnabled = !it.shuffleModeEnabled }
    fun cycleRepeat() = with {
        it.repeatMode = when (it.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
    }
}

fun Track.toMediaItem(): MediaItem = MediaItem.Builder()
    .setMediaId(id)
    .setUri(if (uri.isNotEmpty()) Uri.parse(uri) else Uri.fromFile(File(filePath)))
    .setMediaMetadata(
        MediaMetadata.Builder()
            .setTitle(title)
            .setArtist(artist)
            .setArtworkUri(artworkPath?.let { Uri.fromFile(File(it)) })
            .build()
    )
    .build()
