package dev.pulse.player

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.pulse.player.ui.*
import dev.pulse.player.ui.theme.Bg
import dev.pulse.player.ui.theme.PulseTheme

class MainActivity : ComponentActivity() {
    private val vm: LibraryViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        when {
            // audio access up front: then songs copied into Music/Pulse show up by themselves on every start
            Build.VERSION.SDK_INT >= 33 -> requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.READ_MEDIA_AUDIO), 0)
            Build.VERSION.SDK_INT in 29..32 -> requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), 0)
            Build.VERSION.SDK_INT < 29 -> requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 0)
        }
        if (savedInstanceState == null) {
            handleShare(intent)
            // Paired with a computer? Catch up quietly in the background (waits for Wi-Fi)
            val sp = dev.pulse.player.sync.SyncPrefs(this)
            if (sp.computers.isNotEmpty() && sp.autoSync) dev.pulse.player.sync.SyncWorker.enqueue(this, wifiOnly = !sp.autoSyncOnData)
        }
        setContent { PulseTheme { Root(vm) } }
    }

    override fun onStart() {
        super.onStart()
        (application as PulseApp).importer.autoScan()   // new files in Music/Pulse, lyrics from .lrc files
        vm.checkForUpdate()
        vm.refreshHeld()
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        (application as PulseApp).importer.autoScan()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    private fun handleShare(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND) {
            intent.getStringExtra(Intent.EXTRA_TEXT)?.let(vm::submit)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Root(vm: LibraryViewModel) {
    val state by vm.player.state.collectAsStateWithLifecycle()
    var showPlayer by rememberSaveable { mutableStateOf(false) }
    var showAdd by rememberSaveable { mutableStateOf(false) }
    var showSearch by rememberSaveable { mutableStateOf(false) }
    var showSync by rememberSaveable { mutableStateOf(false) }
    val openPlaylist by vm.openPlaylist.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(Unit) { vm.messages.collect { snackbar.currentSnackbarData?.dismiss(); snackbar.showSnackbar(it) } }

    Box(Modifier.fillMaxSize()) {
        Scaffold(
            containerColor = Bg,
            snackbarHost = { SnackbarHost(snackbar) },
            floatingActionButton = {
                if (!showSearch && !showSync && openPlaylist == null) FloatingActionButton(
                    onClick = { showAdd = true },
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ) { Icon(Icons.Rounded.Add, "Add music") }
            },
            bottomBar = { if (state.mediaId != null) MiniPlayer(vm) { showPlayer = true } }
        ) { pad ->
            val screen = when { showSync -> "sync"; openPlaylist != null -> "playlist:$openPlaylist"; showSearch -> "search"; else -> "library" }
            AnimatedContent(screen, label = "screen", transitionSpec = { fadeIn() togetherWith fadeOut() }) { s ->
                when {
                    s == "sync" -> SyncScreen(pad, onBack = { showSync = false })
                    s.startsWith("playlist:") -> PlaylistScreen(vm, s.removePrefix("playlist:"), pad, onBack = { vm.openPlaylist.value = null })
                    s == "search" -> SearchScreen(vm, pad, onBack = { showSearch = false })
                    else -> LibraryScreen(vm, pad, onSearchOnline = { q ->
                        if (q.isNotBlank()) vm.searchOnline(q)
                        showSearch = true
                    }, onOpenSync = { showSync = true })
                }
            }
        }

        AnimatedVisibility(
            visible = showPlayer && state.mediaId != null,
            enter = slideInVertically(spring(dampingRatio = 0.85f, stiffness = 500f)) { it } + fadeIn(),
            exit = slideOutVertically { it } + fadeOut(),
        ) { NowPlayingScreen(vm, onClose = { showPlayer = false }) }

        BackHandler(showPlayer) { showPlayer = false }
        BackHandler(showSearch && !showPlayer && openPlaylist == null && !showSync) { showSearch = false }
        BackHandler(openPlaylist != null && !showPlayer && !showSync) { vm.openPlaylist.value = null }
        BackHandler(showSync && !showPlayer) { showSync = false }
        if (showAdd) AddLinkSheet(onDismiss = { showAdd = false }, onSubmit = vm::submit)
        CoverDialog(vm)
        DuplicatesDialog(vm)
        HeldRemovalsDialog(vm)
    }
}
