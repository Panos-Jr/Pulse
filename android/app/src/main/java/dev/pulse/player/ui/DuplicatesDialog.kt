package dev.pulse.player.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.pulse.player.ui.theme.TextDim

/** Songs that are in the library more than once. The best copy of each is kept; ticked ones are removed (here and, by sync, everywhere). */
@Composable
fun DuplicatesDialog(vm: LibraryViewModel) {
    if (vm.findingDuplicates.collectAsStateWithLifecycle().value) {
        AlertDialog(onDismissRequest = {}, confirmButton = {}, title = { Text("Duplicate songs") },
            text = { Row(verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(24.dp)); Spacer(Modifier.width(16.dp)); Text("Comparing your songs…") } })
        return
    }
    val groups = vm.duplicates.collectAsStateWithLifecycle().value ?: return
    var remove by remember(groups) { mutableStateOf(groups.flatMap { g -> g.tracks.drop(1).map { it.id } }.toSet()) }
    AlertDialog(
        onDismissRequest = vm::closeDuplicates,
        title = { Text("Duplicate songs") },
        text = {
            Column {
                Text("The best copy of each is kept. Ticked songs are removed here and on your other devices.", color = TextDim, style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(8.dp))
                LazyColumn(Modifier.heightIn(max = 440.dp)) {
                    items(groups) { g ->
                        Text(if (g.exact) "SAME FILE" else "SAME SONG, DIFFERENT FILES", color = TextDim, style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
                        for (t in g.tracks) {
                            val on = t.id in remove
                            Row(
                                Modifier.fillMaxWidth().clickable { remove = if (on) remove - t.id else remove + t.id }.padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(checked = on, onCheckedChange = { remove = if (on) remove - t.id else remove + t.id })
                                Artwork(t.artworkPath, size = 36.dp, corner = 6.dp)
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(t.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(listOfNotNull(t.artist, formatTime(t.durationMs), "♥".takeIf { t.liked }, "lyrics".takeIf { t.lyricsSynced != null || t.lyricsPlain != null }).joinToString(" · "),
                                        color = TextDim, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = remove.isNotEmpty(), onClick = { vm.removeDuplicates(remove) }) {
                Text("Remove ${remove.size}", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = vm::closeDuplicates) { Text("Cancel") } },
    )
}
