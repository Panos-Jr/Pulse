package dev.pulse.player.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.pulse.player.ui.theme.TextDim

/**
 * A computer removed songs this phone still has: remove them here too, or keep them (they're sent back on the next sync).
 * Nothing is removed from the phone until you choose. Songs you remove on the phone don't ask.
 */
@Composable
fun HeldRemovalsDialog(vm: LibraryViewModel) {
    val list by vm.held.collectAsStateWithLifecycle()
    if (list.isEmpty()) return
    val n = list.size
    val from = list.map { it.from }.distinct().joinToString(" and ")
    AlertDialog(
        onDismissRequest = vm::laterHeld,
        title = { Text("$n song${if (n == 1) " was" else "s were"} removed on $from") },
        text = {
            Column {
                Text("Remove ${if (n == 1) "it" else "them"} from this phone too? If you keep ${if (n == 1) "it" else "them"}, " +
                    "${if (n == 1) "it goes" else "they go"} back to the computer on the next sync.", color = TextDim, style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(10.dp))
                LazyColumn(Modifier.heightIn(max = 260.dp)) {
                    items(list) { h ->
                        Column(Modifier.padding(vertical = 5.dp)) {
                            Text(h.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(h.artist, color = TextDim, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = vm::removeHeld) { Text("Remove here too", color = MaterialTheme.colorScheme.error) } },
        dismissButton = {
            Row {
                TextButton(onClick = vm::laterHeld) { Text("Later") }
                TextButton(onClick = vm::keepHeld) { Text("Keep & send back") }
            }
        },
    )
}
