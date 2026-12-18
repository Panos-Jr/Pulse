package dev.pulse.player.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import dev.pulse.player.data.LyricsState
import dev.pulse.player.data.Origin
import dev.pulse.player.library.MusicStore
import dev.pulse.player.data.Track
import dev.pulse.player.ui.theme.*

@Composable
fun LibraryScreen(vm: LibraryViewModel, padding: PaddingValues, onSearchOnline: (String) -> Unit, onOpenSync: () -> Unit = {}) {
    val allShown by vm.tracks.collectAsStateWithLifecycle()
    val tab by vm.tab.collectAsStateWithLifecycle()
    val playlists by vm.playlists.collectAsStateWithLifecycle()
    val everything by vm.allTrackList.collectAsStateWithLifecycle()
    val tracks = if (tab == LibraryViewModel.Tab.LIKED) allShown.filter { it.liked } else allShown
    var addFor by remember { mutableStateOf<Track?>(null) }
    var newPlaylist by remember { mutableStateOf(false) }
    addFor?.let { AddToPlaylistDialog(vm, it) { addFor = null } }
    if (newPlaylist) NameDialog("New playlist", "", "Create", { newPlaylist = false }) { vm.createPlaylist(it, open = true) }
    val downloads by vm.downloads.collectAsStateWithLifecycle()
    val query by vm.query.collectAsStateWithLifecycle()
    val bulk by vm.bulkLyrics.collectAsStateWithLifecycle()
    val busy by vm.lyricsBusy.collectAsStateWithLifecycle()
    val nowId = vm.player.state.collectAsStateWithLifecycle().value.mediaId
    val engineStatus by vm.engineStatus.collectAsStateWithLifecycle()
    val importStatus by vm.importStatus.collectAsStateWithLifecycle()
    val engine = importStatus ?: engineStatus
    var showStorageInfo by remember { mutableStateOf(false) }

    // System pickers for bulk import. Ask for audio access first so imports and rescans see everything.
    var pendingAfterPermission by remember { mutableStateOf<(() -> Unit)?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        pendingAfterPermission?.invoke(); pendingAfterPermission = null
    }
    val ctx = LocalContext.current
    fun withAudioAccess(action: () -> Unit) {
        if (MusicStore.canReadAllAudio(ctx)) action()
        else { pendingAfterPermission = action; permission.launch(AUDIO_PERMISSION) }
    }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { vm.importFiles(it) }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { vm.importFolder(it) }
    val pickLrcFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { vm.grantLrc(it) }
    val lrcOn by vm.lrcEnabled.collectAsStateWithLifecycle()
    val askLrc by vm.askLrc.collectAsStateWithLifecycle()
    val hasSongs = vm.tracks.collectAsStateWithLifecycle().value.isNotEmpty()
    if (askLrc && hasSongs) AlertDialog(
        onDismissRequest = vm::lrcAsked,
        title = { Text("Keep lyrics with your songs") },
        text = { Text("Pulse saves lyrics as .lrc files next to your songs in Music › Pulse, so they're never lost and other players can show them too. " +
            "Android asks you to allow that folder once: tap “Use this folder” on the next screen.") },
        confirmButton = { TextButton(onClick = {
            vm.lrcAsked()
            pickLrcFolder.launch(dev.pulse.player.library.LrcFiles(ctx.applicationContext as dev.pulse.player.PulseApp).initialUri())
        }) { Text("Continue") } },
        dismissButton = { TextButton(onClick = vm::lrcAsked) { Text("Not now") } },
    )

    if (showStorageInfo) StorageInfoDialog(onDismiss = { showStorageInfo = false }, onRescan = { showStorageInfo = false; withAudioAccess(vm::rescan) })
    var menu by remember { mutableStateOf(false) }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            top = padding.calculateTopPadding() + 12.dp,
            bottom = padding.calculateBottomPadding() + 96.dp
        )
    ) {
        item {
            Row(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Library", style = MaterialTheme.typography.displaySmall, modifier = Modifier.weight(1f))
                IconButton(onClick = { onSearchOnline("") }) {
                    Icon(Icons.Rounded.TravelExplore, "Search YouTube & SoundCloud")
                }
                val status = bulk ?: vm.bulkCovers.collectAsStateWithLifecycle().value
                if (status != null) {
                    Text(status, style = MaterialTheme.typography.labelMedium, color = TextDim)
                    Spacer(Modifier.width(8.dp))
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    IconButton(onClick = vm::fetchAllLyrics) {
                        Icon(Icons.Rounded.Subtitles, "Download all lyrics for offline")
                    }
                }
                Box {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, "More") }
                    DropdownMenu(menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = { Text("Import files…") },
                            leadingIcon = { Icon(Icons.Rounded.AudioFile, null) },
                            onClick = { menu = false; withAudioAccess { pickFiles.launch(arrayOf("audio/*")) } })
                        DropdownMenuItem(
                            text = { Text("Import folder…") },
                            leadingIcon = { Icon(Icons.Rounded.CreateNewFolder, null) },
                            onClick = { menu = false; withAudioAccess { pickFolder.launch(null) } })
                        DropdownMenuItem(
                            text = { Text("Rescan Music/Pulse") },
                            leadingIcon = { Icon(Icons.Rounded.Sync, null) },
                            onClick = { menu = false; withAudioAccess(vm::rescan) })
                        DropdownMenuItem(
                            text = { Text("Sync with computer") },
                            leadingIcon = { Icon(Icons.Rounded.Sync, null) },
                            onClick = { menu = false; onOpenSync() })
                        DropdownMenuItem(
                            text = { Text("Where are my songs?") },
                            leadingIcon = { Icon(Icons.Rounded.FolderOpen, null) },
                            onClick = { menu = false; showStorageInfo = true })
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text("Download all lyrics (offline)") },
                            leadingIcon = { Icon(Icons.Rounded.Subtitles, null) },
                            onClick = { menu = false; vm.fetchAllLyrics() })
                        DropdownMenuItem(
                            text = { Text(if (lrcOn) "Stop saving .lrc files" else "Keep lyrics as .lrc files…") },
                            leadingIcon = { Icon(Icons.Rounded.Description, null) },
                            onClick = {
                                menu = false
                                if (lrcOn) vm.stopLrc() else { vm.messages.tryEmit("Choose Music › Pulse, then “Use this folder”"); pickLrcFolder.launch(dev.pulse.player.library.LrcFiles(ctx.applicationContext as dev.pulse.player.PulseApp).initialUri()) }
                            })
                        DropdownMenuItem(
                            text = { Text("Check for updates") },
                            leadingIcon = { Icon(Icons.Rounded.SystemUpdate, null) },
                            onClick = { menu = false; vm.checkForUpdate(force = true) })
                        DropdownMenuItem(
                            text = { Text("Find missing cover art") },
                            leadingIcon = { Icon(Icons.Rounded.Image, null) },
                            onClick = { menu = false; vm.findMissingCovers() })
                        DropdownMenuItem(
                            text = { Text("Find duplicate songs") },
                            leadingIcon = { Icon(Icons.Rounded.ContentCopy, null) },
                            onClick = { menu = false; vm.findDuplicates() })
                        DropdownMenuItem(
                            text = { Text("Update download engine") },
                            leadingIcon = { Icon(Icons.Rounded.Refresh, null) },
                            onClick = { menu = false; vm.updateEngine() })
                    }
                }
            }
        }
        item { UpdateCard(vm) }
        item {
            TextField(
                value = query, onValueChange = { vm.query.value = it },
                placeholder = { Text("Filter your library") },
                leadingIcon = { Icon(Icons.Rounded.Search, null) },
                trailingIcon = {
                    if (query.isNotEmpty()) IconButton(onClick = { vm.query.value = "" }) { Icon(Icons.Rounded.Close, "Clear") }
                },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Surface1, unfocusedContainerColor = Surface1,
                    focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                ),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
            )
        }
        if (query.isNotBlank()) {
            item {
                Row(
                    Modifier.fillMaxWidth().clickable { onSearchOnline(query) }
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Rounded.TravelExplore, null, tint = Accent)
                    Spacer(Modifier.width(14.dp))
                    Text("Search online for “$query”", color = Accent, style = MaterialTheme.typography.titleMedium)
                }
            }
        }
        if (engine != null) {
            item {
                Row(Modifier.padding(horizontal = 20.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(engine!!, style = MaterialTheme.typography.labelMedium, color = TextDim)
                }
            }
        }
        item { LibraryTabs(tab) { vm.tab.value = it } }
        if (tab == LibraryViewModel.Tab.PLAYLISTS) {
            item {
                Row(Modifier.fillMaxWidth().clickable { newPlaylist = true }.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(52.dp).clip(RoundedCornerShape(10.dp)).background(Surface1), contentAlignment = Alignment.Center) { Icon(Icons.Rounded.Add, null, tint = Accent) }
                    Spacer(Modifier.width(14.dp)); Text("New playlist", style = MaterialTheme.typography.titleMedium, color = Accent)
                }
            }
            val byId = everything.associateBy { it.id }
            items(playlists.filter { query.isBlank() || it.name.contains(query, true) }, key = { it.id }) { p ->
                val ids = p.ids
                PlaylistRow(p, ids.count { it in byId }, ids.firstNotNullOfOrNull { byId[it]?.artworkPath }, onClick = { vm.openPlaylist.value = p.id }, modifier = Modifier.animateItem())
            }
            if (playlists.isEmpty()) item { Text("No playlists yet. Make one here, or add songs from ⋮ → Add to playlist.", color = TextDim, modifier = Modifier.padding(20.dp)) }
            return@LazyColumn
        }
        if (tracks.isNotEmpty() && query.isBlank()) {
            item {
                Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = { vm.play(tracks, 0) }, modifier = Modifier.weight(1f).height(48.dp)) {
                        Icon(Icons.Rounded.PlayArrow, null); Spacer(Modifier.width(6.dp)); Text("Play")
                    }
                    FilledTonalButton(onClick = { vm.player.play(tracks, tracks.indices.random(), shuffle = true) }, modifier = Modifier.weight(1f).height(48.dp)) {
                        Icon(Icons.Rounded.Shuffle, null); Spacer(Modifier.width(6.dp)); Text("Shuffle")
                    }
                }
            }
        }
        if (downloads.isNotEmpty() && tab == LibraryViewModel.Tab.SONGS) {
            item { SectionLabel("Downloads") }
            items(downloads, key = { it.id }) { d ->
                DownloadRow(d, onCancel = { vm.cancelDownload(d.id) }, onClear = vm::clearFailed, modifier = Modifier.animateItem())
            }
            item { SectionLabel("Songs") }
        }
        if (tracks.isEmpty() && tab == LibraryViewModel.Tab.LIKED) {
            item { Text("No liked songs yet. Tap ♥ in the player or ⋮ → Like.", color = TextDim, modifier = Modifier.padding(20.dp)) }
        } else if (tracks.isEmpty() && downloads.isEmpty()) {
            item { EmptyState(query.isNotBlank()) }
        }
        items(tracks, key = { it.id }) { t ->
            TrackRow(
                t, playing = t.id == nowId, lyricsLoading = t.id in busy,
                onClick = { vm.play(tracks, tracks.indexOf(t)) },
                onLyrics = { vm.fetchLyrics(t) },
                onDelete = { vm.delete(t) },
                onLike = { vm.toggleLike(t) }, onAddToPlaylist = { addFor = t },
                onCover = { vm.openCover(t) },
                modifier = Modifier.animateItem()
            )
        }
    }
}

@Composable
private fun SectionLabel(text: String) = Text(
    text.uppercase(), style = MaterialTheme.typography.labelMedium, color = TextDim,
    modifier = Modifier.padding(start = 20.dp, top = 16.dp, bottom = 6.dp)
)

@Composable
fun TrackRow(
    t: Track, playing: Boolean, lyricsLoading: Boolean,
    onClick: () -> Unit, onLyrics: () -> Unit, onDelete: () -> Unit,
    onLike: () -> Unit = {}, onAddToPlaylist: () -> Unit = {},
    onRemoveFromPlaylist: (() -> Unit)? = null, onMoveUp: (() -> Unit)? = null, onMoveDown: (() -> Unit)? = null,
    onCover: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    var menu by remember { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current
    Row(
        modifier.fillMaxWidth()
            .clickable { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove); onClick() }
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Artwork(t.artworkPath, 52.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                t.title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleMedium,
                color = if (playing) Accent else Color.White
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (t.liked) {
                    Icon(Icons.Rounded.Favorite, "Liked", tint = Accent, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(5.dp))
                }
                if (t.lyricsState == LyricsState.FOUND) {
                    Icon(Icons.Rounded.Subtitles, "Lyrics available offline", tint = Accent, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(5.dp))
                }
                Text(
                    "${t.artist} · ${formatTime(t.durationMs)}", maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium, color = TextDim
                )
            }
        }
        Box {
            IconButton(onClick = { menu = true }) {
                if (lyricsLoading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Icon(Icons.Rounded.MoreVert, "Options", tint = TextDim)
            }
            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(
                    text = { Text(if (t.liked) "Unlike" else "Like") },
                    leadingIcon = { Icon(if (t.liked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder, null) },
                    onClick = { menu = false; onLike() })
                DropdownMenuItem(
                    text = { Text("Add to playlist…") },
                    leadingIcon = { Icon(Icons.AutoMirrored.Rounded.PlaylistAdd, null) },
                    onClick = { menu = false; onAddToPlaylist() })
                onMoveUp?.let { f -> DropdownMenuItem(text = { Text("Move up") }, leadingIcon = { Icon(Icons.Rounded.ArrowUpward, null) }, onClick = { menu = false; f() }) }
                onMoveDown?.let { f -> DropdownMenuItem(text = { Text("Move down") }, leadingIcon = { Icon(Icons.Rounded.ArrowDownward, null) }, onClick = { menu = false; f() }) }
                onRemoveFromPlaylist?.let { f -> DropdownMenuItem(text = { Text("Remove from playlist") }, leadingIcon = { Icon(Icons.Rounded.RemoveCircleOutline, null) }, onClick = { menu = false; f() }) }
                onCover?.let { f -> DropdownMenuItem(text = { Text(if (t.artworkPath != null) "Change cover art…" else "Find cover art…") }, leadingIcon = { Icon(Icons.Rounded.Image, null) }, onClick = { menu = false; f() }) }
                DropdownMenuItem(
                    text = { Text(if (t.lyricsState == LyricsState.FOUND) "Re-download lyrics" else "Download lyrics") },
                    leadingIcon = { Icon(Icons.Rounded.Subtitles, null) },
                    onClick = { menu = false; onLyrics() })
                DropdownMenuItem(
                    text = { Text(if (t.origin != Origin.IMPORTED) "Delete" else "Remove from library") },
                    leadingIcon = { Icon(if (t.origin != Origin.IMPORTED) Icons.Rounded.Delete else Icons.Rounded.RemoveCircleOutline, null) },
                    onClick = { menu = false; onDelete() })
            }
        }
    }
}

@Composable
private fun DownloadRow(d: DownloadUi, onCancel: () -> Unit, onClear: () -> Unit, modifier: Modifier) {
    val failed = d.error != null
    val progress by animateFloatAsState((d.progress / 100f).coerceIn(0f, 1f), label = "dl")
    Row(
        modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(14.dp)).background(Surface1).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(36.dp).clip(CircleShape).background(Surface2), contentAlignment = Alignment.Center) {
            Icon(if (failed) Icons.Rounded.ErrorOutline else Icons.Rounded.Download, null,
                tint = if (failed) MaterialTheme.colorScheme.error else Accent, modifier = Modifier.size(20.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(d.title ?: d.url.removePrefix("https://").removePrefix("www."), maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(6.dp))
            if (!failed && (d.progress < 0 || d.status.startsWith("Song"))) {
                Text(d.status, style = MaterialTheme.typography.labelMedium, color = TextDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(4.dp))
            }
            if (failed) {
                Text(d.error!!, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
            } else if (d.progress < 0) {
                LinearProgressIndicator(Modifier.fillMaxWidth().clip(CircleShape))
            } else {
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().clip(CircleShape))
            }
        }
        IconButton(onClick = if (failed) onClear else onCancel) { Icon(Icons.Rounded.Close, "Dismiss", tint = TextDim) }
    }
}

@Composable
private fun EmptyState(searching: Boolean) {
    Column(
        Modifier.fillMaxWidth().padding(top = 80.dp, start = 40.dp, end = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(Icons.Rounded.LibraryMusic, null, tint = Surface2, modifier = Modifier.size(72.dp))
        Spacer(Modifier.height(16.dp))
        Text(if (searching) "Not in your library" else "Your library is empty", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(6.dp))
        Text(
            if (searching) "Tap “Search online” above to find it on YouTube or SoundCloud."
            else "Search with the globe icon, tap + to paste a YouTube, SoundCloud or Spotify link, or share one straight from those apps.",
            color = TextDim, style = MaterialTheme.typography.bodyMedium,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
    }
}

private val AUDIO_PERMISSION =
    if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE

@Composable
private fun StorageInfoDialog(onDismiss: () -> Unit, onRescan: () -> Unit) = AlertDialog(
    onDismissRequest = onDismiss,
    icon = { Icon(Icons.Rounded.FolderOpen, null) },
    title = { Text("Where your songs live") },
    text = {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Downloads are saved to:")
            Text(
                "Internal storage › ${MusicStore.FOLDER}",
                fontWeight = FontWeight.SemiBold, color = Accent
            )
            Text(
                "To add music in bulk, copy files into that folder from a computer or a file manager, then tap Rescan. " +
                    "Or use Import files / Import folder to add music from anywhere. Imported songs stay where they are, " +
                    "so nothing is copied twice. If a folder has .lrc files with the same names, they're used as synced lyrics.",
                color = TextDim
            )
            Text("Lyrics and cover art are stored inside the app, so they work offline.", color = TextDim)
        }
    },
    confirmButton = { TextButton(onClick = onRescan) { Text("Rescan now") } },
    dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
)

/** A new version is out: what's new, and one tap to download and install it. */
@Composable
private fun UpdateCard(vm: LibraryViewModel) {
    val st by vm.updater.state.collectAsStateWithLifecycle()
    val s = st
    if (s is dev.pulse.player.update.Updater.State.Idle) return
    val rel = when (s) {
        is dev.pulse.player.update.Updater.State.Available -> s.release
        is dev.pulse.player.update.Updater.State.Downloading -> s.release
        is dev.pulse.player.update.Updater.State.Installing -> s.release
        is dev.pulse.player.update.Updater.State.Failed -> s.release
        else -> null
    }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp).fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Surface1).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.AutoAwesome, null, tint = Accent); Spacer(Modifier.width(10.dp))
            Text(if (rel != null) "Pulse ${rel.version} is here" else "Updates", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            if (s is dev.pulse.player.update.Updater.State.Available || s is dev.pulse.player.update.Updater.State.Failed)
                IconButton(onClick = vm.updater::later, modifier = Modifier.size(32.dp)) { Icon(Icons.Rounded.Close, "Later", tint = TextDim) }
        }
        rel?.notes?.lines()?.map { it.removePrefix("- ").removePrefix("* ").trim() }?.filter { it.isNotEmpty() }?.take(4)?.forEach {
            Text("• $it", color = TextDim, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 4.dp))
        }
        Spacer(Modifier.height(10.dp))
        when (s) {
            is dev.pulse.player.update.Updater.State.Downloading -> {
                Text("Downloading ${(s.progress * 100).toInt()}%", style = MaterialTheme.typography.bodySmall, color = TextDim)
                LinearProgressIndicator(progress = { s.progress }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp).clip(CircleShape))
            }
            is dev.pulse.player.update.Updater.State.Installing -> Text("Confirm the install when Android asks. Pulse reopens as the new version.", color = TextDim, style = MaterialTheme.typography.bodySmall)
            is dev.pulse.player.update.Updater.State.Failed -> {
                Text(s.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                if (rel != null) Row(Modifier.padding(top = 8.dp)) {
                    Button(onClick = vm::installUpdate) { Text("Try again") }
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = { vm.updater.openPage(rel.page) }) { Text("Open download page") }
                }
            }
            else -> Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { rel?.let { vm.updater.openPage(it.page) } }) { Text("What's new") }
                Spacer(Modifier.weight(1f))
                Button(onClick = vm::installUpdate) { Icon(Icons.Rounded.SystemUpdate, null); Spacer(Modifier.width(6.dp)); Text("Update") }
            }
        }
    }
}
