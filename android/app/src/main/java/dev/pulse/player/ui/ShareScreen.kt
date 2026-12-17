package dev.pulse.player.ui

import android.app.Application
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.pulse.player.PulseApp
import dev.pulse.player.lyrics.LyricsWorker
import dev.pulse.player.sync.*
import dev.pulse.player.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.NetworkInterface

sealed class ShareState {
    data object Idle : ShareState()
    data object Starting : ShareState()
    data class Hosting(val code: String, val name: String, val addresses: List<String>, val mode: PhoneHost.Mode, val guest: String? = null, val activity: String? = null) : ShareState()
    data class Joining(val phase: String, val done: Int = 0, val total: Int = 0) : ShareState()
    data class Finished(val text: String) : ShareState()
}

/** Phone-to-phone: host a one-time session (merge everything, or send a selection) or join one. */
class ShareViewModel(app: Application) : AndroidViewModel(app) {
    private val pulse = app as PulseApp
    private val discovery = Discovery(app, Discovery.SHARE_TYPE)
    private val advert = ShareAdvert(app)
    private var host: PhoneHost? = null
    val found = discovery.found
    val state = MutableStateFlow<ShareState>(ShareState.Idle)
    val tracks = pulse.db.tracks().observeAll().stateIn(viewModelScope, SharingStarted.Lazily, emptyList())
    val playlists = pulse.db.tracks().observePlaylists().stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    val deviceName: String = runCatching { Settings.Global.getString(app.contentResolver, "device_name") }.getOrNull()?.takeIf { it.isNotBlank() }
        ?: "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"

    fun startDiscovery() = discovery.start()

    fun host(mode: PhoneHost.Mode, trackIds: Set<String> = emptySet(), playlistIds: Set<String> = emptySet()) {
        state.value = ShareState.Starting
        viewModelScope.launch(Dispatchers.IO) {
            val local = AndroidSyncLocal(pulse)
            val selection = if (mode == PhoneHost.Mode.SEND) { local.tracks(); PhoneHost.Selection(trackIds.mapNotNull(local::keyOf).toSet(), playlistIds) } else null
            val h = PhoneHost(local, deviceName, mode, selection) { ev ->
                val s = state.value as? ShareState.Hosting
                when (ev) {
                    is PhoneHost.Event.Joined -> s?.let { state.value = it.copy(guest = ev.device, activity = "Connected") }
                    is PhoneHost.Event.Activity -> s?.let { state.value = it.copy(activity = ev.text) }
                    is PhoneHost.Event.Finished -> {
                        state.value = ShareState.Finished(
                            if (mode == PhoneHost.Mode.SEND) "Sent ${ev.sent} song${if (ev.sent == 1) "" else "s"} to ${s?.guest ?: "the other phone"}"
                            else "Done. ${ev.received} received, ${ev.sent} sent. Both phones now have the same music, likes and playlists.")
                        if (ev.received > 0) LyricsWorker.enqueue(pulse, all = false)
                        stopHost()
                    }
                }
            }
            val port = h.start(); host = h
            advert.start(deviceName, port)
            state.value = ShareState.Hosting(h.code, deviceName, localAddresses().map { "$it:$port" }, mode)
        }
    }

    fun stopHost() { advert.stop(); host?.stop(); host = null }
    fun reset() { stopHost(); state.value = ShareState.Idle }

    /** Joins a session; returns an error message or null. */
    suspend fun join(hostAddr: String, port: Int, code: String): String? = withContext(Dispatchers.IO) {
        try {
            val pub = SyncApi(hostAddr.trim(), port)
            val info = pub.info()
            if (info.optString("kind") != "phone") return@withContext "That's a computer: pair with it in Sync instead."
            val send = info.optString("mode") == "send"
            val (token, name) = pub.pair(code, deviceName)
            state.value = ShareState.Joining("Connecting to $name…")
            viewModelScope.launch(Dispatchers.IO) {
                val api = SyncApi(hostAddr.trim(), port, token)
                state.value = try {
                    val r = SyncEngine(api, AndroidSyncLocal(pulse)).run(receiveOnly = send) { p -> state.value = ShareState.Joining(p.phase, p.done, p.total) }
                    api.done(r.received, r.sent)
                    if (r.received > 0) LyricsWorker.enqueue(pulse, all = false)
                    ShareState.Finished(if (send) "Got ${r.received} song${if (r.received == 1) "" else "s"} from $name" + (if (r.playlists > 0) " and ${r.playlists} playlist${if (r.playlists == 1) "" else "s"}" else "")
                        else "Done with $name. ${r.received} received, ${r.sent} sent" + (if (r.failed > 0) ", ${r.failed} failed" else "") + ".")
                } catch (e: Exception) { ShareState.Finished("The session stopped: ${e.message ?: "connection lost"}") }
            }
            null
        } catch (e: SyncError) { e.message } catch (e: Exception) { "Couldn't reach $hostAddr:$port. Same Wi-Fi?" }
    }

    override fun onCleared() { stopHost(); discovery.stop() }

    private fun localAddresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>().map { it.hostAddress!! }
    }.getOrDefault(emptyList())
}

@Composable
fun ShareScreen(padding: PaddingValues, onBack: () -> Unit) {
    val vm: ShareViewModel = viewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    var picking by remember { mutableStateOf(false) }
    var joinTarget by remember { mutableStateOf<Computer?>(null) }
    var manual by remember { mutableStateOf(false) }
    val view = LocalView.current
    DisposableEffect(state is ShareState.Hosting || state is ShareState.Joining) {
        view.keepScreenOn = state is ShareState.Hosting || state is ShareState.Joining   // the session needs this phone awake
        onDispose { view.keepScreenOn = false }
    }
    LaunchedEffect(Unit) { vm.startDiscovery() }
    joinTarget?.let { t -> JoinDialog(vm, t) { joinTarget = null } }
    if (manual) ShareManualDialog(onDismiss = { manual = false }) { h, p -> manual = false; joinTarget = Computer(h, h, p) }
    if (picking) { SelectionPicker(vm, onCancel = { picking = false }) { ids, pls -> picking = false; vm.host(PhoneHost.Mode.SEND, ids, pls) }; return }

    Column(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding())) {
        Row(Modifier.padding(start = 4.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { vm.reset(); onBack() }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") }
        }
        Column(Modifier.padding(horizontal = 20.dp).weight(1f)) {
            Text("Phone to phone", style = MaterialTheme.typography.displaySmall)
            Spacer(Modifier.height(16.dp))
            when (val s = state) {
                ShareState.Idle -> {
                    Text("HOST ON THIS PHONE", style = MaterialTheme.typography.labelMedium, color = TextDim)
                    Spacer(Modifier.height(8.dp))
                    Choice(Icons.Rounded.SyncAlt, "Merge everything", "Both phones end up with the same songs, likes, lyrics and playlists. For your own two phones.") { vm.host(PhoneHost.Mode.MERGE) }
                    Spacer(Modifier.height(10.dp))
                    Choice(Icons.Rounded.Send, "Send a selection", "Pick songs or playlists to give the other phone. Nothing comes back, and your likes stay yours.") { picking = true }
                    Spacer(Modifier.height(24.dp))
                    Text("JOIN A PHONE NEARBY", style = MaterialTheme.typography.labelMedium, color = TextDim)
                    val found by vm.found.collectAsStateWithLifecycle()
                    if (found.isEmpty()) Row(Modifier.padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Spacer(Modifier.width(12.dp))
                        Text("Looking for a phone hosting a session…", color = TextDim)
                    }
                    found.forEach { c ->
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable { joinTarget = c }.padding(vertical = 12.dp, horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.PhoneAndroid, null, tint = Accent); Spacer(Modifier.width(14.dp))
                            Text(c.name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                            Text("Join", color = Accent)
                        }
                    }
                    TextButton(onClick = { manual = true }) { Text("Enter the address manually") }
                }
                ShareState.Starting -> Box(Modifier.fillMaxWidth().padding(40.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                is ShareState.Hosting -> Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                    Text(if (s.mode == PhoneHost.Mode.MERGE) "Merging everything" else "Sending a selection", color = Accent, style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(18.dp))
                    Text(s.code.chunked(3).joinToString(" "), fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 46.sp, letterSpacing = 4.sp)
                    Spacer(Modifier.height(12.dp))
                    Text("On the other phone: Pulse → Sync → Phone to phone → join “${s.name}” and type this code.", color = TextDim, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(8.dp))
                    if (s.addresses.isNotEmpty()) Text("Address: ${s.addresses.joinToString("  ·  ")}", color = TextDim, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(24.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (s.guest == null) { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Spacer(Modifier.width(10.dp)); Text("Waiting for the other phone…") }
                        else { Icon(Icons.Rounded.CheckCircle, null, tint = Accent2); Spacer(Modifier.width(10.dp)); Text("${s.guest}: ${s.activity ?: "connected"}") }
                    }
                    Spacer(Modifier.height(10.dp))
                    Text("Keep Pulse open on this phone until it's done.", color = TextDim, style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(20.dp))
                    OutlinedButton(onClick = vm::reset) { Text("Stop session") }
                }
                is ShareState.Joining -> Column {
                    Text(s.phase, maxLines = 1)
                    Spacer(Modifier.height(8.dp))
                    if (s.total > 0) LinearProgressIndicator(progress = { s.done.toFloat() / s.total }, modifier = Modifier.fillMaxWidth().clip(CircleShape))
                    else LinearProgressIndicator(Modifier.fillMaxWidth().clip(CircleShape))
                    Spacer(Modifier.height(10.dp))
                    Text("Keep Pulse open on both phones.", color = TextDim, style = MaterialTheme.typography.bodySmall)
                }
                is ShareState.Finished -> Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth().padding(top = 20.dp)) {
                    Icon(Icons.Rounded.CheckCircle, null, tint = Accent2, modifier = Modifier.size(56.dp))
                    Spacer(Modifier.height(12.dp))
                    Text(s.text, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(20.dp))
                    Button(onClick = vm::reset) { Text("Done") }
                }
            }
        }
    }
}

@Composable
private fun Choice(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, text: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Surface1).clickable(onClick = onClick).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = Accent); Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) { Text(title, style = MaterialTheme.typography.titleMedium); Text(text, color = TextDim, style = MaterialTheme.typography.bodyMedium) }
    }
}

@Composable
private fun SelectionPicker(vm: ShareViewModel, onCancel: () -> Unit, onStart: (Set<String>, Set<String>) -> Unit) {
    val tracks by vm.tracks.collectAsStateWithLifecycle()
    val lists by vm.playlists.collectAsStateWithLifecycle()
    var songs by remember { mutableStateOf(setOf<String>()) }
    var pls by remember { mutableStateOf(setOf<String>()) }
    var q by remember { mutableStateOf("") }
    val fromLists = lists.filter { it.id in pls }.flatMap { it.trackIds.split('\n').filter(String::isNotBlank) }.toSet()
    val count = (songs + fromLists).size
    Column(Modifier.fillMaxSize().background(Bg)) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onCancel) { Icon(Icons.Rounded.Close, "Cancel") }
            Text("Choose what to send", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            Button(enabled = count > 0, onClick = { onStart(songs, pls) }) { Text("Share $count") }
        }
        OutlinedTextField(q, { q = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp), singleLine = true, placeholder = { Text("Search") },
            leadingIcon = { Icon(Icons.Rounded.Search, null) })
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(vertical = 8.dp)) {
            if (q.isBlank() && lists.isNotEmpty()) {
                item { Text("PLAYLISTS", Modifier.padding(16.dp, 8.dp), style = MaterialTheme.typography.labelMedium, color = TextDim) }
                items(lists, key = { "p" + it.id }) { p ->
                    val n = p.trackIds.split('\n').count(String::isNotBlank)
                    PickRow(p.name, "$n songs", p.id in pls) { pls = if (p.id in pls) pls - p.id else pls + p.id }
                }
                item { Text("SONGS", Modifier.padding(16.dp, 8.dp), style = MaterialTheme.typography.labelMedium, color = TextDim) }
            }
            val shown = tracks.filter { q.isBlank() || "${it.title} ${it.artist}".contains(q, ignoreCase = true) }
            items(shown, key = { it.id }) { t ->
                val on = t.id in songs || t.id in fromLists
                PickRow(t.title, t.artist, on, enabled = t.id !in fromLists) { songs = if (t.id in songs) songs - t.id else songs + t.id }
            }
        }
    }
}

@Composable
private fun PickRow(title: String, sub: String, on: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = on, onCheckedChange = if (enabled) ({ onClick() }) else null, enabled = enabled)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) { Text(title, maxLines = 1); Text(sub, color = TextDim, style = MaterialTheme.typography.bodySmall, maxLines = 1) }
    }
}

@Composable
private fun JoinDialog(vm: ShareViewModel, t: Computer, onDismiss: () -> Unit) {
    var code by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Join ${t.name}") },
        text = {
            Column {
                Text("Type the code shown on the other phone.", color = TextDim)
                Spacer(Modifier.height(14.dp))
                OutlinedTextField(value = code, onValueChange = { code = it.filter(Char::isDigit).take(6); error = null }, singleLine = true,
                    textStyle = MaterialTheme.typography.headlineSmall.copy(fontFamily = FontFamily.Monospace, letterSpacing = 8.sp, fontWeight = FontWeight.Bold),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword), placeholder = { Text("000000") })
                error?.let { Spacer(Modifier.height(8.dp)); Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = code.length == 6 && !busy, onClick = {
                busy = true
                scope.launch { val e = vm.join(t.host, t.port, code); busy = false; if (e == null) onDismiss() else error = e }
            }) { if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text("Join") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") } },
    )
}

@Composable
private fun ShareManualDialog(onDismiss: () -> Unit, onDone: (String, Int) -> Unit) {
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Other phone's address") },
        text = {
            Column {
                Text("Shown on the hosting phone, like 192.168.1.23:41234.", color = TextDim)
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(text, { text = it }, singleLine = true, placeholder = { Text("192.168.1.23:41234") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            }
        },
        confirmButton = {
            val e = Endpoint.parse(text, 0)
            TextButton(enabled = e != null && e.port > 0, onClick = { e?.let { onDone(it.host, it.port) } }) { Text("Next") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
