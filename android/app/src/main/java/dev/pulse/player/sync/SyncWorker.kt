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
        const val KEY_RESULT = "result"; const val KEY_ERROR = "error"
        private const val CHANNEL = "sync"; private const val NOTIF = 7_101

        /** wifiOnly: automatic syncs wait for Wi-Fi; a tap on "Sync now" goes straight away. */
        fun enqueue(ctx: Context, wifiOnly: Boolean = false) {
            val req = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(UNIQUE, ExistingWorkPolicy.KEEP, req)
        }
    }

    override suspend fun doWork(): Result {
        val app = applicationContext as PulseApp
        val prefs = SyncPrefs(app)
        val paired = prefs.paired ?: return Result.failure(workDataOf(KEY_ERROR to "Not paired with a computer"))
        runCatching { setForeground(info("Connecting to ${paired.name}…", 0, 0)) }
        // Try every known address at once (home IP, Tailscale, typed ones); if none answers, look the computer
        // up by name on this Wi-Fi (its IP may have changed). Each must prove it's the paired computer first.
        val current = Endpoint(paired.host, paired.port)
        var hit = SyncConnect.find(listOf(current) + prefs.extra, paired.token, current)
        if (hit == null) Discovery.findOnce(app, paired.name)?.let { f -> hit = SyncConnect.find(listOf(Endpoint(f.host, f.port, "lan")), paired.token, null) }
        val (endpoint, name) = hit ?: return fail(prefs, "Couldn't reach ${paired.name} on any of its addresses. Is Pulse open on it? Away from home, add its Tailscale address in Sync with computer → Addresses.")
        prefs.use(endpoint)
        if (name.isNotBlank() && name != paired.name) prefs.save(endpoint.host, endpoint.port, paired.token, name)
        val api = SyncApi(endpoint.host, endpoint.port, paired.token)
        return try {
            var last = 0L
            val r = SyncEngine(api, AndroidSyncLocal(app)).run { p ->
                setProgressAsync(workDataOf(KEY_PHASE to p.phase, KEY_DONE to p.done, KEY_TOTAL to p.total))
                val now = System.currentTimeMillis()
                if (now - last > 400) { last = now; notify(info(p.phase, p.done, p.total)) }
            }
            prefs.learn(r.addresses)
            prefs.lastSync = System.currentTimeMillis(); prefs.lastResult = r.summary()
            if (r.received > 0) LyricsWorker.enqueue(app, all = false)   // anything that arrived without lyrics
            Result.success(workDataOf(KEY_RESULT to r.summary()))
        } catch (e: SyncError) {
            if (e.code == 401) { prefs.forget(); fail(prefs, "${paired.name} no longer knows this phone. Pair again.") }
            else fail(prefs, e.message ?: "Sync failed")
        } catch (e: Exception) {
            fail(prefs, "Sync stopped: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun fail(prefs: SyncPrefs, msg: String): Result { prefs.lastResult = msg; return Result.failure(workDataOf(KEY_ERROR to msg)) }

    private fun notify(i: ForegroundInfo) = runCatching {
        applicationContext.getSystemService(NotificationManager::class.java).notify(NOTIF, i.notification)
    }

    private fun info(text: String, done: Int, total: Int): ForegroundInfo {
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) nm.createNotificationChannel(NotificationChannel(CHANNEL, "Sync", NotificationManager.IMPORTANCE_LOW))
        val n = NotificationCompat.Builder(applicationContext, CHANNEL).setSmallIcon(R.drawable.ic_note)
            .setContentTitle("Syncing with your computer").setContentText(text).setOngoing(true).setSilent(true)
            .setProgress(total, done, total == 0).build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(NOTIF, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else ForegroundInfo(NOTIF, n)
    }
}
