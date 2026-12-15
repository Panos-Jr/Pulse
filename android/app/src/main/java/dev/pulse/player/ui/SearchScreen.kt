package dev.pulse.player.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import dev.pulse.player.download.OutputParser.SearchHit
import dev.pulse.player.download.OutputParser.Source
import dev.pulse.player.ui.theme.*

@Composable
fun SearchScreen(vm: LibraryViewModel, padding: PaddingValues, onBack: () -> Unit) {
    val ui by vm.search.collectAsStateWithLifecycle()
    val queued by vm.queued.collectAsStateWithLifecycle()
    val inLibrary by vm.libraryIds.collectAsStateWithLifecycle()
    val engine by vm.engineStatus.collectAsStateWithLifecycle()
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (ui.query.isBlank()) focus.requestFocus() }

    fun submit() { keyboard?.hide(); vm.searchOnline(ui.query) }

    Column(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding())) {
        Row(Modifier.padding(start = 4.dp, end = 16.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") }
            TextField(
                value = ui.query, onValueChange = vm::setSearchQuery,
                placeholder = { Text("Songs, artists…") },
                leadingIcon = { Icon(Icons.Rounded.Search, null) },
                trailingIcon = {
                    if (ui.query.isNotEmpty()) IconButton(onClick = { vm.setSearchQuery(""); focus.requestFocus() }) {
                        Icon(Icons.Rounded.Close, "Clear")
                    }
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { submit() }),
                shape = RoundedCornerShape(14.dp),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Surface1, unfocusedContainerColor = Surface1,
                    focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                ),
                modifier = Modifier.weight(1f).focusRequester(focus)
            )
        }
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Source.entries.forEach { src ->
                FilterChip(
                    selected = ui.source == src,
                    onClick = { if (ui.source != src) vm.searchOnline(ui.query, src) },
                    label = { Text(src.label) },
                )
            }
        }
        if (engine != null) {
            Row(Modifier.padding(horizontal = 20.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text(engine!!, style = MaterialTheme.typography.labelMedium, color = TextDim)
            }
        }

        val state = when {
            ui.loading -> "loading"
            ui.error != null -> "error"
            ui.searched && ui.results.isEmpty() -> "empty"
            ui.results.isEmpty() -> "idle"
            else -> "results"
        }
        AnimatedContent(state, label = "search", transitionSpec = { fadeIn() togetherWith fadeOut() }) { s ->
            when (s) {
                "loading" -> Centered { CircularProgressIndicator() }
                "error" -> Centered {
                    Icon(Icons.Rounded.ErrorOutline, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(40.dp))
                    Spacer(Modifier.height(12.dp))
                    Text(ui.error.orEmpty(), color = TextDim, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(12.dp))
                    FilledTonalButton(onClick = ::submit) { Text("Try again") }
                }
                "empty" -> Centered { Text("No songs found", color = TextDim) }
                "idle" -> Centered {
                    Icon(Icons.Rounded.Search, null, tint = Surface2, modifier = Modifier.size(64.dp))
                    Spacer(Modifier.height(12.dp))
                    Text("Search YouTube or SoundCloud,\nthen tap ↓ to save a song.", color = TextDim, textAlign = TextAlign.Center)
                }
                else -> LazyColumn(
                    Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = padding.calculateBottomPadding() + 16.dp)
                ) {
                    items(ui.results, key = { it.key }) { hit ->
                        ResultRow(
                            hit,
                            state = when {
                                hit.key in inLibrary -> RowState.SAVED
                                hit.key in queued -> RowState.QUEUED
                                else -> RowState.IDLE
                            },
                            onDownload = { vm.download(hit) },
                        )
                    }
                }
            }
        }
    }
}

private enum class RowState { IDLE, QUEUED, SAVED }

@Composable
private fun Centered(content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.fillMaxSize().padding(32.dp),
    verticalArrangement = Arrangement.Center,
    horizontalAlignment = Alignment.CenterHorizontally,
    content = content
)

@Composable
private fun ResultRow(hit: SearchHit, state: RowState, onDownload: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(56.dp).clip(RoundedCornerShape(10.dp))) {
            Artwork(null, 56.dp)
            if (hit.thumbnail != null) AsyncImage(
                model = hit.thumbnail, contentDescription = null,
                contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize()
            )
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(hit.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
            Text(
                listOf(hit.artist, formatTime(hit.durationSec * 1000)).filter { it.isNotBlank() }.joinToString(" · "),
                maxLines = 1, overflow = TextOverflow.Ellipsis, color = TextDim, style = MaterialTheme.typography.bodyMedium
            )
        }
        when (state) {
            RowState.IDLE -> FilledTonalIconButton(onClick = onDownload) { Icon(Icons.Rounded.Download, "Download") }
            RowState.QUEUED -> Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Schedule, "Queued", tint = Accent)
            }
            RowState.SAVED -> Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.CheckCircle, "In library", tint = Accent)
            }
        }
    }
}
