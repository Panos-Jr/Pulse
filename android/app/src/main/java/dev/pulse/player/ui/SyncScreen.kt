package dev.pulse.player.ui

import android.app.Application
import android.os.Build
import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dev.pulse.player.sync.*
import dev.pulse.player.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SyncUi(val running: Boolean = false, val phase: String = "", val done: Int = 0, val total: Int = 0)

class SyncViewModel(app: Application) : AndroidViewModel(app) {
    val prefs = SyncPrefs(app)
    private val discovery = Discovery(app)
    val computers = discovery.found
    val paired = MutableStateFlow(prefs.paired)
    val last = MutableStateFlow(prefs.lastSync to prefs.lastResult)
    val auto = MutableStateFlow(prefs.autoSync)
    val extra = MutableStateFlow(prefs.extra)
    /** Status line for the Addresses section. */
    val addrStatus = MutableStateFlow<String?>(null)

    val work = WorkManager.getInstance(app).getWorkInfosForUniqueWorkFlow(SyncWorker.UNIQUE).map { list ->
        val w = list.firstOrNull { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED }
        if (list.any { it.state.isFinished }) { last.value = prefs.lastSync to prefs.lastResult; paired.value = prefs.paired; extra.value = prefs.extra }
        if (w == null) SyncUi() else SyncUi(
            true, w.progress.getString(SyncWorker.KEY_PHASE) ?: if (w.state == WorkInfo.State.ENQUEUED) "Waiting for Wi-Fi…" else "Starting…",
            w.progress.getInt(SyncWorker.KEY_DONE, 0), w.progress.getInt(SyncWorker.KEY_TOTAL, 0),
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, SyncUi())

    fun startDiscovery() = discovery.start()
    override fun onCleared() { discovery.stop() }

    /** Returns an error message, or null on success (then starts the first sync). */
    suspend fun pair(host: String, port: Int, code: String): String? = withContext(Dispatchers.IO) {
        try {
            val api = SyncApi(host.trim(), port)
            api.hello()
            val (token, name) = api.pair(code, "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}")
            prefs.save(host.trim(), port, token, name)
            paired.value = prefs.paired
            SyncWorker.enqueue(getApplication())
            null
        } catch (e: SyncError) { e.message } catch (e: Exception) { "Couldn't reach $host:$port. Same Wi-Fi? Is sync turned on in Pulse on the computer?" }
    }
    fun syncNow() = SyncWorker.enqueue(getApplication())
    fun unpair() { prefs.forget(); paired.value = null; last.value = 0L to null; extra.value = emptyList() }

    /** Adds an address (Tailscale IP or name, a new IP…) and checks it right away. No pairing code: the computer must prove itself. */
    fun addAddress(raw: String): Boolean {
        val p = prefs.paired ?: return false
        val e = Endpoint.parse(raw, p.port) ?: return false
        prefs.addAddress(e); extra.value = prefs.extra
        addrStatus.value = "Checking ${e.id}…"
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { SyncApi(e.host, e.port).verify(p.token) }.isSuccess }
            addrStatus.value = if (ok) "${e.id} works: it's ${p.name}" else "Saved. ${e.id} didn't answer right now; Pulse will try it at each sync"
        }
        return true
    }
    fun removeAddress(e: Endpoint) { prefs.removeAddress(e); extra.value = prefs.extra }
    fun setAuto(v: Boolean) { prefs.autoSync = v; auto.value = v }
}

@Composable
fun SyncScreen(padding: PaddingValues, onBack: () -> Unit) {
    val vm: SyncViewModel = viewModel()
    val paired by vm.paired.collectAsStateWithLifecycle()
    val ui by vm.work.collectAsStateWithLifecycle()
    val computers by vm.computers.collectAsStateWithLifecycle()
    val (lastAt, lastResult) = vm.last.collectAsStateWithLifecycle().value
    val auto by vm.auto.collectAsStateWithLifecycle()
    var pairing by remember { mutableStateOf<Computer?>(null) }
    var manual by remember { mutableStateOf(false) }
    var addingAddress by remember { mutableStateOf(false) }
    val extra by vm.extra.collectAsStateWithLifecycle()
    val addrStatus by vm.addrStatus.collectAsStateWithLifecycle()
    if (addingAddress) AddressDialog(onDismiss = { addingAddress = false }) { raw -> if (vm.addAddress(raw)) { addingAddress = false; true } else false }
    LaunchedEffect(paired) { if (paired == null) vm.startDiscovery() }

    pairing?.let { c -> CodeDialog(vm, c, onDismiss = { pairing = null }) }
    if (manual) ManualDialog(onDismiss = { manual = false }) { host, port -> manual = false; pairing = Computer(host, host, port) }

    Column(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding()).verticalScroll(rememberScrollState()).padding(bottom = padding.calculateBottomPadding() + 24.dp)) {
        Row(Modifier.padding(start = 4.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") }
        }
        Column(Modifier.padding(horizontal = 20.dp)) {
            Text("Sync with computer", style = MaterialTheme.typography.displaySmall)
            Spacer(Modifier.height(6.dp))
            Text("Songs, lyrics, liked songs and playlists, both ways, over your Wi-Fi. Nothing goes through the internet, and deleting a song never deletes it on the other device.",
                color = TextDim, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(22.dp))

            val p = paired
            if (p != null) {
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Surface1).padding(18.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(44.dp).clip(CircleShape).background(Surface2), contentAlignment = Alignment.Center) { Icon(Icons.Rounded.Computer, null, tint = Accent) }
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(p.name, style = MaterialTheme.typography.titleMedium)
                            Text(if (lastAt > 0) "Last synced ${DateUtils.getRelativeTimeSpanString(lastAt)}" else "Not synced yet", color = TextDim, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    if (ui.running) {
                        Spacer(Modifier.height(16.dp))
                        Text(ui.phase, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                        Spacer(Modifier.height(8.dp))
                        if (ui.total > 0) LinearProgressIndicator(progress = { ui.done.toFloat() / ui.total }, modifier = Modifier.fillMaxWidth().clip(CircleShape))
                        else LinearProgressIndicator(Modifier.fillMaxWidth().clip(CircleShape))
                    } else lastResult?.let {
                        Spacer(Modifier.height(12.dp))
                        Text(it, color = TextDim, style = MaterialTheme.typography.bodyMedium)
                    }
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = vm::syncNow, enabled = !ui.running, modifier = Modifier.fillMaxWidth().height(50.dp)) {
                        Icon(Icons.Rounded.Sync, null); Spacer(Modifier.width(8.dp)); Text(if (ui.running) "Syncing…" else "Sync now")
                    }
                }
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth().clickable { vm.setAuto(!auto) }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Sync automatically", style = MaterialTheme.typography.titleMedium)
                        Text("When you open Pulse on Wi-Fi", color = TextDim, style = MaterialTheme.typography.bodyMedium)
                    }
                    Switch(checked = auto, onCheckedChange = vm::setAuto)
                }
                Spacer(Modifier.height(8.dp))
                Text("ADDRESSES", style = MaterialTheme.typography.labelMedium, color = TextDim)
                Spacer(Modifier.height(4.dp))
                val all = listOf(Endpoint(p.host, p.port)) + extra
                all.forEachIndexed { i, e ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(if (e.kind == "tailscale") Icons.Rounded.Public else Icons.Rounded.Wifi, null, tint = if (i == 0) Accent else TextDim)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(e.id, style = MaterialTheme.typography.bodyLarge)
                            val note = listOfNotNull(if (i == 0) "Last used" else null, e.label.ifBlank { null }).joinToString(" · ")
                            if (note.isNotEmpty()) Text(note, color = TextDim, style = MaterialTheme.typography.bodySmall)
                        }
                        if (i > 0) IconButton(onClick = { vm.removeAddress(e) }) { Icon(Icons.Rounded.Close, "Remove ${e.id}", tint = TextDim) }
                    }
                }
                addrStatus?.let { Text(it, color = TextDim, style = MaterialTheme.typography.bodySmall) }
                TextButton(onClick = { addingAddress = true }) { Icon(Icons.Rounded.Add, null); Spacer(Modifier.width(6.dp)); Text("Add address") }
                Text("Pulse tries all of these and uses whichever answers. The computer has to prove it's the one you paired with before this phone talks to it, so adding an address needs no new code. With Tailscale on both, sync works away from home.",
                    color = TextDim, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = vm::unpair) { Text("Unpair this computer", color = MaterialTheme.colorScheme.error) }
            } else {
                Text("1. On your computer, open Pulse → Settings → Phone sync and click “Pair a phone”.", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(6.dp))
                Text("2. Pick the computer below and type the 6-digit code it shows.", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(18.dp))
                Text("COMPUTERS ON THIS WI-FI", style = MaterialTheme.typography.labelMedium, color = TextDim)
                Spacer(Modifier.height(6.dp))
                if (computers.isEmpty()) Row(Modifier.padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Spacer(Modifier.width(12.dp))
                    Text("Looking for Pulse on your network…", color = TextDim)
                }
                computers.forEach { c ->
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable { pairing = c }.padding(vertical = 12.dp, horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Computer, null, tint = Accent); Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) { Text(c.name, style = MaterialTheme.typography.titleMedium); Text("${c.host}:${c.port}", color = TextDim, style = MaterialTheme.typography.bodyMedium) }
                        Icon(Icons.Rounded.ChevronRight, null, tint = TextDim)
                    }
                }
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = { manual = true }) { Text("Enter the address manually") }
            }
        }
    }
}

@Composable
private fun CodeDialog(vm: SyncViewModel, c: Computer, onDismiss: () -> Unit) {
    var code by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Pair with ${c.name}") },
        text = {
            Column {
                Text("Type the code shown on your computer.", color = TextDim)
                Spacer(Modifier.height(14.dp))
                OutlinedTextField(
                    value = code, onValueChange = { code = it.filter(Char::isDigit).take(6); error = null }, singleLine = true,
                    textStyle = MaterialTheme.typography.headlineSmall.copy(fontFamily = FontFamily.Monospace, letterSpacing = 8.sp, fontWeight = FontWeight.Bold),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword), placeholder = { Text("000000") },
                )
                error?.let { Spacer(Modifier.height(8.dp)); Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = code.length == 6 && !busy, onClick = {
                busy = true
                scope.launch { val e = vm.pair(c.host, c.port, code); busy = false; if (e == null) onDismiss() else error = e }
            }) { if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text("Pair") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") } },
    )
}

@Composable
private fun AddressDialog(onDismiss: () -> Unit, onAdd: (String) -> Boolean) {
    var text by remember { mutableStateOf("") }
    var bad by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add an address") },
        text = {
            Column {
                Text("Your computer's Tailscale IP or name, or any other address it can be reached on. Its current port is used unless you add :port.", color = TextDim)
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(value = text, onValueChange = { text = it; bad = false }, singleLine = true, isError = bad,
                    placeholder = { Text("100.101.2.3") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    supportingText = { if (bad) Text("That doesn't look like an address") })
            }
        },
        confirmButton = { TextButton(enabled = text.isNotBlank(), onClick = { bad = !onAdd(text) }) { Text("Add") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ManualDialog(onDismiss: () -> Unit, onDone: (String, Int) -> Unit) {
    var text by remember { mutableStateOf("") }
    val host = text.substringBefore(':').trim()
    val port = text.substringAfter(':', "47800").trim().toIntOrNull() ?: 47800
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Computer address") },
        text = {
            Column {
                Text("Shown in Pulse on the computer, under Settings → Phone sync.", color = TextDim)
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(value = text, onValueChange = { text = it }, singleLine = true, placeholder = { Text("192.168.1.20:47800") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            }
        },
        confirmButton = { TextButton(enabled = host.isNotBlank(), onClick = { onDone(host, port) }) { Text("Next") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
