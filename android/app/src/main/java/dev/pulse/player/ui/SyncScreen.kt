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
    val found = discovery.found
    val computers = MutableStateFlow(prefs.computers)
    val lastAll = MutableStateFlow(prefs.lastResult)
    val auto = MutableStateFlow(prefs.autoSync)
    /** Status line under a computer's addresses (slot id → text). */
    val addrStatus = MutableStateFlow<Pair<String, String>?>(null)

    private fun reload() { computers.value = prefs.computers; lastAll.value = prefs.lastResult }

    val work = WorkManager.getInstance(app).getWorkInfosForUniqueWorkFlow(SyncWorker.UNIQUE).map { list ->
        val w = list.firstOrNull { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED }
        if (list.any { it.state.isFinished }) reload()
        if (w == null) SyncUi() else SyncUi(
            true, w.progress.getString(SyncWorker.KEY_PHASE) ?: if (w.state == WorkInfo.State.ENQUEUED) "Waiting for Wi-Fi…" else "Starting…",
            w.progress.getInt(SyncWorker.KEY_DONE, 0), w.progress.getInt(SyncWorker.KEY_TOTAL, 0),
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, SyncUi())

    fun startDiscovery() = discovery.start()
    override fun onCleared() { discovery.stop() }

    /** Returns an error message, or null on success (then syncs with the new computer). */
    suspend fun pair(host: String, port: Int, code: String): String? = withContext(Dispatchers.IO) {
        try {
            val api = SyncApi(host.trim(), port)
            api.hello()
            val (token, name) = api.pair(code, "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}")
            val c = PairedComputer(host.trim(), port, token, name)
            prefs.add(c); reload()
            SyncWorker.enqueue(getApplication(), only = c.id)
            null
        } catch (e: SyncError) { e.message } catch (e: Exception) { "Couldn't reach $host:$port. Same Wi-Fi? Is sync turned on in Pulse on the computer?" }
    }
    fun syncAll() = SyncWorker.enqueue(getApplication())
    fun syncOne(id: String) = SyncWorker.enqueue(getApplication(), only = id)
    fun unpair(id: String) { prefs.remove(id); reload() }
    fun makeMain(id: String) { prefs.makeMain(id); reload() }

    /** Adds an address (Tailscale IP or name, a new IP…) and checks it right away. No pairing code: the computer must prove itself. */
    fun addAddress(id: String, raw: String): Boolean {
        val c = prefs.computer(id) ?: return false
        val e = Endpoint.parse(raw, c.port) ?: return false
        prefs.update(id) { it.addAddress(e) }; reload()
        addrStatus.value = id to "Checking ${e.id}…"
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { SyncApi(e.host, e.port).verify(c.token) }.isSuccess }
            addrStatus.value = id to (if (ok) "${e.id} works: it's ${c.name}" else "Saved. ${e.id} didn't answer right now; Pulse will try it at each sync")
        }
        return true
    }
    fun removeAddress(id: String, e: Endpoint) { prefs.update(id) { it.removeAddress(e) }; reload() }
    fun setAuto(v: Boolean) { prefs.autoSync = v; auto.value = v }
    val autoData = MutableStateFlow(prefs.autoSyncOnData)
    fun setAutoData(v: Boolean) { prefs.autoSyncOnData = v; autoData.value = v }
}

@Composable
fun SyncScreen(padding: PaddingValues, onBack: () -> Unit) {
    var share by remember { mutableStateOf(false) }
    if (share) { ShareScreen(padding, onBack = { share = false }); return }
    val vm: SyncViewModel = viewModel()
    val list by vm.computers.collectAsStateWithLifecycle()
    val ui by vm.work.collectAsStateWithLifecycle()
    val found by vm.found.collectAsStateWithLifecycle()
    val lastAll by vm.lastAll.collectAsStateWithLifecycle()
    val auto by vm.auto.collectAsStateWithLifecycle()
    val autoData by vm.autoData.collectAsStateWithLifecycle()
    val addrStatus by vm.addrStatus.collectAsStateWithLifecycle()
    var pairing by remember { mutableStateOf<Computer?>(null) }
    var manual by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    var addressFor by remember { mutableStateOf<String?>(null) }
    var expanded by remember { mutableStateOf<String?>(null) }
    val showPairing = list.isEmpty() || adding
    LaunchedEffect(showPairing) { if (showPairing) vm.startDiscovery() }

    pairing?.let { c -> CodeDialog(vm, c, onDismiss = { pairing = null }, onPaired = { adding = false }) }
    if (manual) ManualDialog(onDismiss = { manual = false }) { host, port -> manual = false; pairing = Computer(host, host, port) }
    addressFor?.let { id -> AddressDialog(onDismiss = { addressFor = null }) { raw -> if (vm.addAddress(id, raw)) { addressFor = null; true } else false } }

    Column(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding()).verticalScroll(rememberScrollState()).padding(bottom = padding.calculateBottomPadding() + 24.dp)) {
        Row(Modifier.padding(start = 4.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") }
        }
        Column(Modifier.padding(horizontal = 20.dp)) {
            Text("Sync", style = MaterialTheme.typography.displaySmall)
            Spacer(Modifier.height(6.dp))
            Text("Songs, lyrics, liked songs and playlists, both ways, with every computer you pair. Nothing goes through the internet. Songs you remove here are removed on your computers too; songs removed on a computer are only removed here after you say so.",
                color = TextDim, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(22.dp))

            if (list.isNotEmpty()) {
                if (ui.running) {
                    Text(ui.phase, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                    Spacer(Modifier.height(8.dp))
                    if (ui.total > 0) LinearProgressIndicator(progress = { ui.done.toFloat() / ui.total }, modifier = Modifier.fillMaxWidth().clip(CircleShape))
                    else LinearProgressIndicator(Modifier.fillMaxWidth().clip(CircleShape))
                    Spacer(Modifier.height(12.dp))
                } else if (list.size > 1) lastAll?.let { Text(it, color = TextDim, style = MaterialTheme.typography.bodyMedium); Spacer(Modifier.height(12.dp)) }
                Button(onClick = vm::syncAll, enabled = !ui.running, modifier = Modifier.fillMaxWidth().height(50.dp)) {
                    Icon(Icons.Rounded.Sync, null); Spacer(Modifier.width(8.dp))
                    Text(if (ui.running) "Syncing…" else if (list.size > 1) "Sync all ${list.size} computers" else "Sync now")
                }
                Spacer(Modifier.height(16.dp))
                list.forEachIndexed { i, c ->
                    ComputerCard(vm, c, main = i == 0, several = list.size > 1, open = expanded == c.id, running = ui.running,
                        status = addrStatus?.takeIf { it.first == c.id }?.second,
                        onToggle = { expanded = if (expanded == c.id) null else c.id }, onAddAddress = { addressFor = c.id })
                    Spacer(Modifier.height(10.dp))
                }
                if (!adding) TextButton(onClick = { adding = true }) { Icon(Icons.Rounded.Add, null); Spacer(Modifier.width(6.dp)); Text("Pair another computer") }
                Row(Modifier.fillMaxWidth().clickable { vm.setAuto(!auto) }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Sync automatically", style = MaterialTheme.typography.titleMedium)
                        Text(if (autoData) "When you open Pulse" else "When you open Pulse on Wi-Fi", color = TextDim, style = MaterialTheme.typography.bodyMedium)
                    }
                    Switch(checked = auto, onCheckedChange = vm::setAuto)
                }
                if (auto) Row(Modifier.fillMaxWidth().clickable { vm.setAutoData(!autoData) }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Also on mobile data", style = MaterialTheme.typography.titleMedium)
                        Text("Uses your data plan for new songs. Away from home your computer is only reachable with Tailscale or similar. Sync now always works on any connection.",
                            color = TextDim, style = MaterialTheme.typography.bodyMedium)
                    }
                    Switch(checked = autoData, onCheckedChange = vm::setAutoData)
                }
            }

            if (showPairing) {
                Spacer(Modifier.height(8.dp))
                if (adding) Text("PAIR ANOTHER COMPUTER", style = MaterialTheme.typography.labelMedium, color = Accent)
                Text("1. On the computer, open Pulse → Settings → Phone sync and click “Pair a phone”.", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(6.dp))
                Text("2. Pick the computer below and type the 6-digit code it shows.", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(18.dp))
                Text("COMPUTERS ON THIS WI-FI", style = MaterialTheme.typography.labelMedium, color = TextDim)
                Spacer(Modifier.height(6.dp))
                val fresh = found.filter { f -> list.none { it.name == f.name } }
                if (fresh.isEmpty()) Row(Modifier.padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Spacer(Modifier.width(12.dp))
                    Text("Looking for Pulse on your network…", color = TextDim)
                }
                fresh.forEach { c ->
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable { pairing = c }.padding(vertical = 12.dp, horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Computer, null, tint = Accent); Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) { Text(c.name, style = MaterialTheme.typography.titleMedium); Text("${c.host}:${c.port}", color = TextDim, style = MaterialTheme.typography.bodyMedium) }
                        Icon(Icons.Rounded.ChevronRight, null, tint = TextDim)
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row {
                    TextButton(onClick = { manual = true }) { Text("Enter the address manually") }
                    if (adding) TextButton(onClick = { adding = false }) { Text("Cancel") }
                }
            }

            Spacer(Modifier.height(22.dp))
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Surface1).clickable { share = true }.padding(18.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.PhoneAndroid, null, tint = Accent); Spacer(Modifier.width(12.dp))
                    Text("Phone to phone", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    Icon(Icons.Rounded.ChevronRight, null, tint = TextDim)
                }
                Spacer(Modifier.height(6.dp))
                Text("Merge libraries with another phone, or send it a few songs or playlists. Android or iPhone, on the same Wi-Fi, one phone at a time.",
                    color = TextDim, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun ComputerCard(
    vm: SyncViewModel, c: PairedComputer, main: Boolean, several: Boolean, open: Boolean, running: Boolean, status: String?,
    onToggle: () -> Unit, onAddAddress: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Surface1)) {
        Row(Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(44.dp).clip(CircleShape).background(Surface2), contentAlignment = Alignment.Center) { Icon(Icons.Rounded.Computer, null, tint = Accent) }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(c.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, modifier = Modifier.weight(1f, fill = false))
                    if (main && several) { Spacer(Modifier.width(8.dp)); Text("MAIN", color = Accent, style = MaterialTheme.typography.labelSmall) }
                }
                Text(if (c.lastSync > 0) "Last synced ${DateUtils.getRelativeTimeSpanString(c.lastSync)}" else "Not synced yet", color = TextDim, style = MaterialTheme.typography.bodyMedium)
                c.lastResult?.let { Text(it, color = TextDim, style = MaterialTheme.typography.bodySmall, maxLines = 2) }
            }
            Icon(if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, tint = TextDim)
        }
        if (open) Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
            Text("ADDRESSES", style = MaterialTheme.typography.labelMedium, color = TextDim)
            c.endpoints.forEachIndexed { i, e ->
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (e.kind == "tailscale") Icons.Rounded.Public else Icons.Rounded.Wifi, null, tint = if (i == 0) Accent else TextDim)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(e.id, style = MaterialTheme.typography.bodyLarge)
                        val note = listOfNotNull(if (i == 0) "Last used" else null, e.label.ifBlank { null }).joinToString(" · ")
                        if (note.isNotEmpty()) Text(note, color = TextDim, style = MaterialTheme.typography.bodySmall)
                    }
                    if (i > 0) IconButton(onClick = { vm.removeAddress(c.id, e) }) { Icon(Icons.Rounded.Close, "Remove ${e.id}", tint = TextDim) }
                }
            }
            status?.let { Text(it, color = TextDim, style = MaterialTheme.typography.bodySmall) }
            TextButton(onClick = onAddAddress) { Icon(Icons.Rounded.Add, null); Spacer(Modifier.width(6.dp)); Text("Add address") }
            Text("Pulse tries all of these and uses whichever answers. The computer has to prove it's the one you paired with first, so adding an address needs no new code. With Tailscale on both, sync works away from home.",
                color = TextDim, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(6.dp))
            Row {
                if (several) TextButton(onClick = { vm.syncOne(c.id) }, enabled = !running) { Text("Sync just this one") }
                if (several && !main) TextButton(onClick = { vm.makeMain(c.id) }) { Text("Make main") }
            }
            TextButton(onClick = { vm.unpair(c.id) }) { Text("Unpair ${c.name}", color = MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
private fun CodeDialog(vm: SyncViewModel, c: Computer, onDismiss: () -> Unit, onPaired: () -> Unit = {}) {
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
                scope.launch { val e = vm.pair(c.host, c.port, code); busy = false; if (e == null) { onPaired(); onDismiss() } else error = e }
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
