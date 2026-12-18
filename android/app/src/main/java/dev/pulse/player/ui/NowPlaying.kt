package dev.pulse.player.ui

import android.os.Build
import android.os.SystemClock
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.Player
import coil3.compose.AsyncImage
import dev.pulse.player.data.LyricsState
import dev.pulse.player.data.Track
import dev.pulse.player.lyrics.LrcParser
import dev.pulse.player.lyrics.LyricLine
import dev.pulse.player.playback.PlayerConnection
import dev.pulse.player.ui.theme.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import java.io.File

/** Polls the controller's (interpolated) position; fast while playing, slow while paused. */
@Composable
private fun rememberPosition(player: PlayerConnection, playing: Boolean, fastMs: Long = 60): State<Long> {
    val pos = remember { mutableLongStateOf(player.positionMs) }
    LaunchedEffect(playing) {
        while (true) {
            pos.longValue = player.positionMs
            delay(if (playing) fastMs else 300)
        }
    }
    return pos
}

// ───────────────────────── Mini player ─────────────────────────

@Composable
fun MiniPlayer(vm: LibraryViewModel, onOpen: () -> Unit) {
    val s by vm.player.state.collectAsStateWithLifecycle()
    val pos by rememberPosition(vm.player, s.isPlaying, 250)
    val haptic = LocalHapticFeedback.current
    Column(
        Modifier.fillMaxWidth().background(Surface1).navigationBarsPadding()
    ) {
        LinearProgressIndicator(
            progress = { if (s.durationMs > 0) pos.toFloat() / s.durationMs else 0f },
            modifier = Modifier.fillMaxWidth().height(2.dp),
            trackColor = Surface2, drawStopIndicator = {}
        )
        Row(
            Modifier.fillMaxWidth().clickable(onClick = onOpen).padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Artwork(s.artwork, 44.dp, 8.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(s.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                Text(s.artist, maxLines = 1, overflow = TextOverflow.Ellipsis, color = TextDim, style = MaterialTheme.typography.bodyMedium)
            }
            IconButton(onClick = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); vm.player.toggle() }) {
                Icon(if (s.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, "Play/pause", Modifier.size(30.dp))
            }
            IconButton(onClick = vm.player::next) { Icon(Icons.Rounded.SkipNext, "Next") }
        }
    }
}

// ───────────────────────── Full player ─────────────────────────

@Composable
fun NowPlayingScreen(vm: LibraryViewModel, onClose: () -> Unit) {
    val s by vm.player.state.collectAsStateWithLifecycle()
    val track by remember(s.mediaId) { s.mediaId?.let(vm::observeTrack) ?: flowOf(null) }
        .collectAsStateWithLifecycle(null)
    val busy by vm.lyricsBusy.collectAsStateWithLifecycle()
    val pos by rememberPosition(vm.player, s.isPlaying)
    var showLyrics by rememberSaveable { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current

    // Surface: sets white as the default icon/text colour, and blocks taps from reaching the library behind
    Surface(color = Bg, contentColor = Color.White, modifier = Modifier.fillMaxSize()) {
    Box(Modifier.fillMaxSize()) {
        // Ambient blurred artwork background (blur is API 31+, older devices just get the dim art)
        if (s.artwork != null) {
            AsyncImage(
                model = File(s.artwork!!), contentDescription = null, contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().scale(1.3f)
                    .then(if (Build.VERSION.SDK_INT >= 31) Modifier.blur(90.dp) else Modifier)
                    .graphicsLayer { alpha = 0.55f }
            )
        }
        Box(Modifier.fillMaxSize().background(
            Brush.verticalGradient(listOf(Bg.copy(alpha = 0.35f), Bg.copy(alpha = 0.75f), Bg))
        ))

        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(horizontal = 24.dp)) {
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onClose) { Icon(Icons.Rounded.KeyboardArrowDown, "Close", Modifier.size(32.dp), tint = Color.White) }
                Spacer(Modifier.weight(1f))
                Text("NOW PLAYING", style = MaterialTheme.typography.labelMedium, color = TextDim, letterSpacing = 2.sp)
                Spacer(Modifier.weight(1f))
                track?.let { t ->
                    IconButton(onClick = { vm.toggleLike(t) }) {
                        Icon(if (t.liked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder, if (t.liked) "Unlike" else "Like",
                            tint = if (t.liked) Accent else Color.White)
                    }
                }
                IconButton(onClick = { showLyrics = !showLyrics }) {
                    Icon(Icons.Rounded.Subtitles, "Lyrics", tint = if (showLyrics) Accent else Color.White)
                }
            }

            AnimatedContent(
                showLyrics, label = "body", modifier = Modifier.weight(1f),
                transitionSpec = { fadeIn() togetherWith fadeOut() }
            ) { lyrics ->
                if (lyrics) {
                    LyricsPane(
                        track, pos, busy = track?.id in busy,
                        onSeek = { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove); vm.player.seekTo(it) },
                        onFetch = { track?.let(vm::fetchLyrics) }
                    )
                } else {
                    val artScale by animateFloatAsState(if (s.isPlaying) 1f else 0.88f, spring(dampingRatio = 0.6f), label = "art")
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Artwork(
                            s.artwork, corner = 20.dp,
                            modifier = Modifier.fillMaxWidth().aspectRatio(1f).scale(artScale)
                                .clickable { showLyrics = true }
                        )
                    }
                }
            }

            Spacer(Modifier.height(20.dp))
            Text(s.title, style = MaterialTheme.typography.headlineSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(s.artist, style = MaterialTheme.typography.titleMedium, color = TextDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(12.dp))

            // Seek bar: local value while dragging so it never fights the player
            var dragging by remember { mutableStateOf<Float?>(null) }
            val dur = s.durationMs.coerceAtLeast(1)
            Slider(
                value = dragging ?: (pos.toFloat() / dur).coerceIn(0f, 1f),
                onValueChange = { dragging = it },
                onValueChangeFinished = { dragging?.let { vm.player.seekTo((it * dur).toLong()) }; dragging = null },
                colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White, inactiveTrackColor = Color.White.copy(alpha = 0.2f))
            )
            Row {
                Text(formatTime(dragging?.let { (it * dur).toLong() } ?: pos), color = TextDim, style = MaterialTheme.typography.labelMedium)
                Spacer(Modifier.weight(1f))
                Text(formatTime(s.durationMs), color = TextDim, style = MaterialTheme.typography.labelMedium)
            }

            Row(
                Modifier.fillMaxWidth().padding(vertical = 16.dp),
                horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = vm.player::toggleShuffle) {
                    Icon(Icons.Rounded.Shuffle, "Shuffle", tint = if (s.shuffle) Accent else Color.White.copy(alpha = 0.7f))
                }
                IconButton(onClick = vm.player::previous, Modifier.size(56.dp)) {
                    Icon(Icons.Rounded.SkipPrevious, "Previous", Modifier.size(40.dp), tint = Color.White)
                }
                val pressScale by animateFloatAsState(if (s.isPlaying) 1f else 1.06f, spring(dampingRatio = 0.5f), label = "pp")
                Box(
                    Modifier.size(76.dp).scale(pressScale).clip(CircleShape).background(Color.White)
                        .clickable { haptic.performHapticFeedback(HapticFeedbackType.LongPress); vm.player.toggle() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(if (s.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, "Play/pause",
                        tint = Bg, modifier = Modifier.size(42.dp))
                }
                IconButton(onClick = vm.player::next, Modifier.size(56.dp)) {
                    Icon(Icons.Rounded.SkipNext, "Next", Modifier.size(40.dp), tint = Color.White)
                }
                IconButton(onClick = vm.player::cycleRepeat) {
                    Icon(
                        if (s.repeatMode == Player.REPEAT_MODE_ONE) Icons.Rounded.RepeatOne else Icons.Rounded.Repeat,
                        "Repeat", tint = if (s.repeatMode != Player.REPEAT_MODE_OFF) Accent else Color.White.copy(alpha = 0.7f)
                    )
                }
            }
        }
    }
    }
}

// ───────────────────────── Lyrics ─────────────────────────

@Composable
private fun LyricsPane(track: Track?, positionMs: Long, busy: Boolean, onSeek: (Long) -> Unit, onFetch: () -> Unit) {
    val synced = remember(track?.lyricsSynced) { track?.lyricsSynced?.let(LrcParser::parse).orEmpty() }
    when {
        synced.isNotEmpty() -> SyncedLyrics(synced, positionMs + (track?.lyricsOffsetMs ?: 0L), onSeek = { onSeek(it - (track?.lyricsOffsetMs ?: 0L)) })
        track?.lyricsPlain != null -> Text(
            track.lyricsPlain, fontSize = 20.sp, lineHeight = 30.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 24.dp)
        )
        else -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                if (track?.lyricsState == LyricsState.NOT_FOUND) "No lyrics found for this song" else "No lyrics saved yet",
                color = TextDim
            )
            Spacer(Modifier.height(12.dp))
            if (busy) CircularProgressIndicator()
            else FilledTonalButton(onClick = onFetch) {
                Icon(Icons.Rounded.Download, null); Spacer(Modifier.width(6.dp))
                Text(if (track?.lyricsState == LyricsState.NOT_FOUND) "Try again" else "Download lyrics")
            }
        }
    }
}

@Composable
private fun SyncedLyrics(lines: List<LyricLine>, positionMs: Long, onSeek: (Long) -> Unit) {
    // +200ms lead: highlight lands as the word is sung, not after
    val active = LrcParser.activeIndex(lines, positionMs + 200)
    val listState = rememberLazyListState()
    val dragged by listState.interactionSource.collectIsDraggedAsState()
    var lastTouch by remember { mutableLongStateOf(0L) }
    LaunchedEffect(dragged) { lastTouch = SystemClock.uptimeMillis() }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val topPad = maxHeight * 0.32f
        LaunchedEffect(active) {
            // Don't yank the list while the user is browsing lyrics; resume after 3s
            if (active >= 0 && !dragged && SystemClock.uptimeMillis() - lastTouch > 3000) {
                listState.animateScrollToItem(active)
            }
        }
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(top = topPad, bottom = maxHeight * 0.6f),
            modifier = Modifier.fillMaxSize()
                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                .drawWithContent {
                    drawContent()
                    drawRect(
                        Brush.verticalGradient(0f to Color.Transparent, 0.12f to Color.Black, 0.85f to Color.Black, 1f to Color.Transparent),
                        blendMode = BlendMode.DstIn
                    )
                }
        ) {
            itemsIndexed(lines, key = { i, l -> "$i-${l.timeMs}" }) { i, line ->
                val isActive = i == active
                val color by animateColorAsState(
                    when {
                        isActive -> Color.White
                        i < active -> Color.White.copy(alpha = 0.45f)
                        else -> Color.White.copy(alpha = 0.28f)
                    }, label = "c"
                )
                val sc by animateFloatAsState(if (isActive) 1f else 0.94f, spring(dampingRatio = 0.7f), label = "s")
                Text(
                    line.text.ifBlank { "♪" },
                    color = color, fontSize = 26.sp, lineHeight = 34.sp, fontWeight = FontWeight.ExtraBold,
                    modifier = Modifier.fillMaxWidth()
                        .graphicsLayer { scaleX = sc; scaleY = sc; transformOrigin = TransformOrigin(0f, 0.5f) }
                        .clip(MaterialTheme.shapes.small)
                        .clickable { onSeek(line.timeMs) }
                        .padding(vertical = 10.dp)
                )
            }
        }
    }
}

// ───────────────────────── Add link ─────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddLinkSheet(onDismiss: () -> Unit, onSubmit: (String) -> Boolean) {
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    var text by remember { mutableStateOf(clipboard.getText()?.text?.takeIf { it.contains("http") } ?: "") }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Surface1) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 28.dp).imePadding()) {
            Text("Add music", style = MaterialTheme.typography.headlineSmall)
            Text("YouTube, YouTube Music, SoundCloud or a Spotify song, playlist or album link", color = TextDim, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(16.dp))
            OutlinedTextField(
                value = text, onValueChange = { text = it },
                placeholder = { Text("https://…") }, singleLine = true,
                trailingIcon = {
                    IconButton(onClick = { text = clipboard.getText()?.text ?: text }) { Icon(Icons.Rounded.ContentPaste, "Paste") }
                },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = { if (onSubmit(text)) onDismiss() },
                enabled = text.isNotBlank(),
                modifier = Modifier.fillMaxWidth().height(52.dp)
            ) {
                Icon(Icons.Rounded.Download, null); Spacer(Modifier.width(8.dp)); Text("Download")
            }
        }
    }
}
