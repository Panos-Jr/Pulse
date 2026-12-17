package dev.pulse.player.lyrics

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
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
import java.util.concurrent.TimeUnit

/**
 * Batch lyrics as a background job: keeps running with the screen off or the app closed,
 * waits for a connection, and retries anything that failed.
 */
class LyricsWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    companion object {
        const val UNIQUE = "lyrics-batch"
        const val KEY_ALL = "all"
        const val KEY_DONE = "done"
        const val KEY_TOTAL = "total"
        const val KEY_FOUND = "found"
        const val KEY_NOT_FOUND = "notFound"
        const val KEY_FAILED = "failed"
        private const val CHANNEL = "lyrics"
        private const val NOTIF_ID = 7_001

        /** [all] = also retry songs previously marked "no lyrics found". */
        fun enqueue(ctx: Context, all: Boolean) {
            val req = OneTimeWorkRequestBuilder<LyricsWorker>()
                .setInputData(workDataOf(KEY_ALL to all))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(UNIQUE, ExistingWorkPolicy.APPEND_OR_REPLACE, req)
        }
    }

    override suspend fun doWork(): Result {
        val app = applicationContext as PulseApp
        val all = inputData.getBoolean(KEY_ALL, false) && runAttemptCount == 0
        runCatching { setForeground(info("Finding lyrics…", 0, 0)) }
        var lastNotify = 0L
        val s = app.lyrics.fetchMissing(retryNotFound = all) { done, total ->
            setProgressAsync(workDataOf(KEY_DONE to done, KEY_TOTAL to total))
            val now = System.currentTimeMillis()
            if (now - lastNotify > 500 || done == total) {
                lastNotify = now
                runCatching {
                    applicationContext.getSystemService(NotificationManager::class.java)
                        .notify(NOTIF_ID, info("Finding lyrics $done / $total", done, total).notification)
                }
            }
        }
        val out = workDataOf(KEY_FOUND to s.found, KEY_NOT_FOUND to s.notFound, KEY_FAILED to s.failed)
        if (s.found > 0) runCatching { app.importer.lrcFiles.sync() }   // keep the .lrc files in Music/Pulse up to date
        return if (s.failed > 0 && runAttemptCount < 4) Result.retry() else Result.success(out)
    }

    private fun info(text: String, done: Int, total: Int): ForegroundInfo {
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Lyrics", NotificationManager.IMPORTANCE_LOW))
        }
        val n = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(R.drawable.ic_note)
            .setContentTitle("Pulse")
            .setContentText(text)
            .setOngoing(true).setSilent(true)
            .setProgress(total, done, total == 0)
            .build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(NOTIF_ID, n)
    }
}
