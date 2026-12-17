package dev.pulse.player.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import dev.pulse.player.ui.theme.TextDim

/** Cover art picker: covers found online (Apple Music, Deezer), or an image from the phone. */
@Composable
fun CoverDialog(vm: LibraryViewModel) {
    val t = vm.coverFor.collectAsStateWithLifecycle().value ?: return
    val results by vm.coverResults.collectAsStateWithLifecycle()
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { vm.pickCover(it) }
    AlertDialog(
        onDismissRequest = vm::closeCover,
        title = { Column { Text("Cover art"); Text("${t.title} · ${t.artist}", color = TextDim, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
        text = {
            Box(Modifier.heightIn(min = 140.dp, max = 420.dp)) {
                val r = results
                when {
                    r == null -> Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(); Spacer(Modifier.height(12.dp)); Text("Looking on Apple Music and Deezer…", color = TextDim)
                    }
                    r.isEmpty() -> Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Rounded.Image, null, tint = TextDim, modifier = Modifier.size(40.dp)); Spacer(Modifier.height(8.dp))
                        Text("No covers found online for this song. You can pick an image instead.", color = TextDim, textAlign = TextAlign.Center)
                    }
                    else -> LazyVerticalGrid(GridCells.Adaptive(110.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(r, key = { it.url }) { c ->
                            Column(Modifier.clip(RoundedCornerShape(10.dp)).clickable { vm.applyCover(c.url) }.padding(4.dp)) {
                                AsyncImage(c.thumb.ifEmpty { c.url }, contentDescription = "${c.album ?: c.title} by ${c.artist}", contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(8.dp)))
                                Text(c.album ?: c.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                                Text("${c.artist} · ${c.source}", maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall, color = TextDim)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) {
                Icon(Icons.Rounded.PhotoLibrary, null); Spacer(Modifier.width(6.dp)); Text("Choose image")
            }
        },
        dismissButton = { TextButton(onClick = vm::closeCover) { Text("Cancel") } },
    )
}
