package dev.pulse.player.sync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dev.pulse.player.PulseApp
import dev.pulse.player.R
import dev.pulse.player.lyrics.LyricsWorker

/** Runs one sync in the background (keeps going with the screen off). */
class SyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    companion object {
        const val UNIQUE = "pulse-sync"
        const val KEY_PHASE = "phase"; const val KEY_DONE = "done"; const val KEY_TOTAL = "total"
        const val KEY_RESULT = "result"; const val KEY_ERROR = "error"; const val KEY_ONLY = "only"
        private const val CHANNEL = "sync"; private const val NOTIF = 7_101

        /** wifiOnly: automatic syncs wait for Wi-Fi; a tap on "Sync now" goes straight away. */
        /** only: sync just this computer (slot id); otherwise all of them. */
        fun enqueue(ctx: Context, wifiOnly: Boolean = false, only: String? = null) {
            val req = OneTimeWorkRequestBuilder<SyncWorker>().setInputData(workDataOf(KEY_ONLY to only))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(UNIQUE, ExistingWorkPolicy.KEEP, req)
        }
    }

    override suspend fun doWork(): Result {
        val app = applicationContext as PulseApp
        val prefs = SyncPrefs(app)
        val only = inputData.getString(KEY_ONLY)
        val list = prefs.computers.filter { only == null || it.id == only }
        if (list.isEmpty()) return Result.failure(workDataOf(KEY_ERROR to "Not paired with a computer"))
        runCatching { setForeground(info("Connecting…", 0, 0)) }

        // Round 1 syncs each computer in turn; round 2 passes what later computers sent on to the earlier ones,
        // so every computer (and this phone) ends up with the same music, likes and playlists.
        val reached = mutableListOf<String>()
        var received = 0; var sent = 0; val failed = mutableListOf<String>()
        val held = LinkedHashMap<String, HeldRemoval>()
        for (round in 1..2) {
            val targets = if (round == 1) list else list.filter { it.id in reached }.dropLast(1)
            if (round == 2 && targets.isEmpty()) break
            for (c0 in targets) {
                val c = prefs.computer(c0.id) ?: continue
                when (val r = syncOne(app, prefs, c, list.size > 1)) {
                    is One.Ok -> {
                        if (round == 1) reached += c.id; received += r.result.received; sent += r.result.sent
                        r.result.held.forEach { t -> held.putIfAbsent(t.key, HeldRemoval(t.key, t.title, t.artist, c.name)) }
                    }
                    is One.Failed -> if (round == 1) failed += "${c.name}: ${r.message}"
                }
            }
        }
        if (received > 0) LyricsWorker.enqueue(app, all = false)   // anything that arrived without lyrics
        val summary = when {
            reached.isEmpty() -> failed.joinToString("\n")
            list.size == 1 -> prefs.computer(list[0].id)?.lastResult ?: ""
            else -> buildString {
                append("Synced with ${reached.size} of ${list.size} computers")
                if (received > 0 || sent > 0) append(" · $received received, $sent sent")
                if (failed.isNotEmpty()) append("\n" + failed.joinToString("\n"))
            }
        }
        prefs.lastResult = summary
        if (reached.isNotEmpty()) {
            prefs.held = held.values.toList()   // what the computers we reached still want removed
            if (held.isNotEmpty()) askAboutRemovals(held.values.toList())
        }
        if (reached.isNotEmpty()) runCatching { app.importer.lrcFiles.sync() }   // lyrics that came from the computer get .lrc files too
        return if (reached.isEmpty()) Result.failure(workDataOf(KEY_ERROR to summary)) else Result.success(workDataOf(KEY_RESULT to summary))
    }

    private sealed class One { data class Ok(val result: SyncResult) : One(); data class Failed(val message: String) : One() }

    /** Finds the computer on any of its addresses and runs one sync with it. */
    private suspend fun syncOne(app: PulseApp, prefs: SyncPrefs, c: PairedComputer, several: Boolean): One {
        val label = if (several) "${c.name}: " else ""
        notify(info("${label}connecting…", 0, 0))
        // Try every known address at once (home IP, Tailscale, typed ones); if none answers, look the computer
        // up by name on this Wi-Fi (its IP may have changed). Each must prove it's the paired computer first.
        var hit = SyncConnect.find(c.endpoints, c.token, c.current)
        if (hit == null) Discovery.findOnce(app, c.name)?.let { f -> hit = SyncConnect.find(listOf(Endpoint(f.host, f.port, "lan")), c.token, null) }
        val (endpoint, name) = hit ?: return fail1(prefs, c, "Couldn't reach it on any of its addresses. Is Pulse open on it? Away from home, add its Tailscale address.")
        prefs.update(c.id) { it.use(endpoint).copy(name = name.ifBlank { it.name }) }
        val api = SyncApi(endpoint.host, endpoint.port, c.token)
        return try {
            var last = 0L
            // songs removed on a computer are only removed here after you say so (Pulse asks); removals made here just go through
            val r = SyncEngine(api, AndroidSyncLocal(app)).run(confirmRemovals = true) { p ->
                setProgressAsync(workDataOf(KEY_PHASE to label + p.phase, KEY_DONE to p.done, KEY_TOTAL to p.total))
                val now = System.currentTimeMillis()
                if (now - last > 400) { last = now; notify(info(label + p.phase, p.done, p.total)) }
            }
            prefs.update(c.id) { it.learn(r.addresses).copy(lastSync = System.currentTimeMillis(), lastResult = r.summary()) }
            One.Ok(r)
        } catch (e: SyncError) {
            if (e.code == 401) { prefs.remove(c.id); One.Failed("it no longer knows this phone. Pair again.") }
            else fail1(prefs, c, e.message ?: "Sync failed")
        } catch (e: Exception) {
            fail1(prefs, c, "Sync stopped: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun fail1(prefs: SyncPrefs, c: PairedComputer, msg: String): One {
        prefs.update(c.id) { it.copy(lastResult = msg) }
        return One.Failed(msg)
    }

    /** "3 songs were removed on Pulse on Laptop": tapping opens Pulse, which asks remove or keep. */
    private fun askAboutRemovals(list: List<HeldRemoval>) = runCatching {
        val ctx = applicationContext
        val open = android.app.PendingIntent.getActivity(ctx, 0, ctx.packageManager.getLaunchIntentForPackage(ctx.packageName),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        val from = list.map { it.from }.distinct().joinToString(", ")
        val n = NotificationCompat.Builder(ctx, CHANNEL).setSmallIcon(R.drawable.ic_note)
            .setContentTitle("${list.size} song${if (list.size == 1) " was" else "s were"} removed on $from")
            .setContentText("Open Pulse to remove ${if (list.size == 1) "it" else "them"} here too, or keep ${if (list.size == 1) "it" else "them"}.")
            .setContentIntent(open).setAutoCancel(true).build()
        ctx.getSystemService(NotificationManager::class.java).notify(NOTIF + 1, n)
    }

    private fun notify(i: ForegroundInfo) = runCatching {
        applicationContext.getSystemService(NotificationManager::class.java).notify(NOTIF, i.notification)
    }

    private fun info(text: String, done: Int, total: Int): ForegroundInfo {
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) nm.createNotificationChannel(NotificationChannel(CHANNEL, "Sync", NotificationManager.IMPORTANCE_LOW))
        val n = NotificationCompat.Builder(applicationContext, CHANNEL).setSmallIcon(R.drawable.ic_note)
            .setContentTitle("Pulse sync").setContentText(text).setOngoing(true).setSilent(true)
            .setProgress(total, done, total == 0).build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(NOTIF, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else ForegroundInfo(NOTIF, n)
    }
}
