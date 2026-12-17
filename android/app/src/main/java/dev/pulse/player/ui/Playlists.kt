package dev.pulse.player.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.pulse.player.data.Playlist
import dev.pulse.player.data.Track
import dev.pulse.player.ui.theme.*

@Composable
fun LibraryTabs(current: LibraryViewModel.Tab, onPick: (LibraryViewModel.Tab) -> Unit) {
    Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(LibraryViewModel.Tab.SONGS to "Songs", LibraryViewModel.Tab.LIKED to "Liked", LibraryViewModel.Tab.PLAYLISTS to "Playlists")
            .forEach { (tab, label) -> FilterChip(selected = current == tab, onClick = { onPick(tab) }, label = { Text(label) }) }
    }
}

@Composable
fun PlaylistRow(p: Playlist, count: Int, art: String?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(52.dp).clip(RoundedCornerShape(10.dp)).background(Surface2), contentAlignment = Alignment.Center) {
            if (art != null) Artwork(art, 52.dp) else Icon(Icons.AutoMirrored.Rounded.QueueMusic, null, tint = Accent)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(p.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("$count song${if (count == 1) "" else "s"}", style = MaterialTheme.typography.bodyMedium, color = TextDim)
        }
        Icon(Icons.Rounded.ChevronRight, null, tint = TextDim)
    }
}

/** Name entry for new / renamed playlists. */
@Composable
fun NameDialog(title: String, initial: String, confirm: String, onDismiss: () -> Unit, onDone: (String) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(value = text, onValueChange = { text = it }, singleLine = true, label = { Text("Name") }) },
        confirmButton = { TextButton(onClick = { onDone(text); onDismiss() }, enabled = text.isNotBlank()) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun AddToPlaylistDialog(vm: LibraryViewModel, track: Track, onDismiss: () -> Unit) {
    val lists by vm.playlists.collectAsStateWithLifecycle()
    var naming by remember { mutableStateOf(false) }
    if (naming) NameDialog("New playlist", "", "Create", onDismiss = onDismiss) { vm.createPlaylist(it, listOf(track.id)) }
    else AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add to playlist") },
        text = {
            Column {
                Row(Modifier.fillMaxWidth().clickable { naming = true }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Add, null, tint = Accent); Spacer(Modifier.width(12.dp)); Text("New playlist…", color = Accent)
                }
                lists.forEach { p ->
                    Row(Modifier.fillMaxWidth().clickable { vm.addToPlaylist(p.id, listOf(track.id)); onDismiss() }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.AutoMirrored.Rounded.QueueMusic, null, tint = TextDim); Spacer(Modifier.width(12.dp))
                        Text(p.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
fun PlaylistScreen(vm: LibraryViewModel, id: String, padding: PaddingValues, onBack: () -> Unit) {
    val data by remember(id) { vm.playlistTracks(id) }.collectAsStateWithLifecycle(null to emptyList())
    val (p, tracks) = data
    val nowId = vm.player.state.collectAsStateWithLifecycle().value.mediaId
    var menu by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var addFor by remember { mutableStateOf<Track?>(null) }
    if (renaming && p != null) NameDialog("Rename playlist", p.name, "Rename", { renaming = false }) { vm.renamePlaylist(id, it) }
    if (confirmDelete && p != null) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text("Delete “${p.name}”?") }, text = { Text("The songs stay in your library.") },
        confirmButton = { TextButton(onClick = { confirmDelete = false; vm.deletePlaylist(id) }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
    )
    addFor?.let { AddToPlaylistDialog(vm, it) { addFor = null } }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding() + 24.dp)) {
        item {
            Row(Modifier.padding(start = 4.dp, end = 8.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") }
                Spacer(Modifier.weight(1f))
                Box {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, "Playlist options") }
                    DropdownMenu(menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text("Rename") }, leadingIcon = { Icon(Icons.Rounded.Edit, null) }, onClick = { menu = false; renaming = true })
                        DropdownMenuItem(text = { Text("Delete playlist") }, leadingIcon = { Icon(Icons.Rounded.Delete, null) }, onClick = { menu = false; confirmDelete = true })
                    }
                }
            }
        }
        item {
            Column(Modifier.padding(horizontal = 20.dp)) {
                Text("PLAYLIST", style = MaterialTheme.typography.labelMedium, color = TextDim)
                Text(p?.name ?: "", style = MaterialTheme.typography.displaySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text("${tracks.size} song${if (tracks.size == 1) "" else "s"}", color = TextDim, style = MaterialTheme.typography.bodyMedium)
            }
        }
        item {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = { vm.play(tracks, 0) }, enabled = tracks.isNotEmpty(), modifier = Modifier.weight(1f).height(48.dp)) {
                    Icon(Icons.Rounded.PlayArrow, null); Spacer(Modifier.width(6.dp)); Text("Play")
                }
                FilledTonalButton(onClick = { vm.player.play(tracks, tracks.indices.random(), shuffle = true) }, enabled = tracks.isNotEmpty(), modifier = Modifier.weight(1f).height(48.dp)) {
                    Icon(Icons.Rounded.Shuffle, null); Spacer(Modifier.width(6.dp)); Text("Shuffle")
                }
            }
        }
        if (tracks.isEmpty()) item {
            Column(Modifier.fillMaxWidth().padding(40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.AutoMirrored.Rounded.PlaylistAdd, null, tint = Surface2, modifier = Modifier.size(64.dp))
                Spacer(Modifier.height(10.dp))
                Text("Empty playlist", style = MaterialTheme.typography.headlineSmall)
                Text("Add songs from your library with ⋮ → Add to playlist.", color = TextDim)
            }
        }
        itemsIndexed(tracks, key = { i, t -> "${t.id}#$i" }) { i, t ->
            TrackRow(
                t, playing = t.id == nowId, lyricsLoading = false,
                onClick = { vm.play(tracks, i) }, onLyrics = { vm.fetchLyrics(t) }, onDelete = { vm.delete(t) },
                onLike = { vm.toggleLike(t) }, onAddToPlaylist = { addFor = t },
                onRemoveFromPlaylist = { vm.removeFromPlaylist(id, t.id) },
                onMoveUp = if (i > 0) ({ vm.movePlaylistItem(id, i, i - 1) }) else null,
                onMoveDown = if (i < tracks.lastIndex) ({ vm.movePlaylistItem(id, i, i + 1) }) else null,
                onCover = { vm.openCover(t) },
                modifier = Modifier.animateItem(),
            )
        }
    }
}
