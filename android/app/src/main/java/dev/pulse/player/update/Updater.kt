package dev.pulse.player.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import dev.pulse.player.BuildConfig
import dev.pulse.player.download.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Updates for the Android app: checks latest.json (at most every 12 hours), downloads the APK for this phone,
 * verifies it, and hands it to Android's installer. The library, likes and lyrics stay: it's an in-place update,
 * which needs every release signed with the same key (see the release workflow's signing secrets).
 */
class Updater(private val ctx: Context) {
    sealed class State {
        data object Idle : State()
        data class Available(val release: Updates.Release) : State()
        data class Downloading(val release: Updates.Release, val progress: Float) : State()
        data class Installing(val release: Updates.Release) : State()
        data class Failed(val release: Updates.Release?, val message: String) : State()
    }
    val state = MutableStateFlow<State>(State.Idle)
    private val prefs = ctx.getSharedPreferences("updates", 0)

    /** Checks latest.json; quiet checks happen at most every 12 hours. */
    suspend fun check(force: Boolean = false): State = withContext(Dispatchers.IO) {
        if (!force && System.currentTimeMillis() - prefs.getLong("checkedAt", 0) < 12 * 3600_000L) {
            return@withContext state.value
        }
        val body = runCatching { Http.get("${Updates.LATEST_URL}?t=${System.currentTimeMillis()}") }.getOrNull()
            ?: return@withContext state.value.also { if (force) state.value = State.Failed(null, "Couldn't check for updates") }
        prefs.edit().putLong("checkedAt", System.currentTimeMillis()).apply()
        val r = runCatching { Updates.parse(body, Build.SUPPORTED_ABIS.toList()) }.getOrNull() ?: return@withContext state.value
        state.value = if (Updates.compare(r.version, BuildConfig.VERSION_NAME) > 0 && prefs.getString("skipped", null) != r.version)
            State.Available(r) else State.Idle
        state.value
    }

    fun later() { (state.value as? State.Available)?.let { prefs.edit().putString("skipped", it.release.version).apply() }; state.value = State.Idle }

    /** Android asks once whether Pulse may install apps; this opens that switch. */
    fun canInstall() = Build.VERSION.SDK_INT < 26 || ctx.packageManager.canRequestPackageInstalls()
    fun openInstallPermission() {
        ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Downloads, verifies and installs the update (Android shows its own confirmation). */
    suspend fun install() {
        val rel = when (val s = state.value) { is State.Available -> s.release; is State.Failed -> s.release ?: return; else -> return }
        val apk = rel.apk ?: run { openPage(rel.page); return }
        try {
            state.value = State.Downloading(rel, 0f)
            val file = withContext(Dispatchers.IO) {
                val dir = File(ctx.cacheDir, "updates").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
                val dest = File(dir, apk.name)
                val c = URL(apk.url).openConnection() as HttpURLConnection   // follows GitHub's redirect to its download host
                c.connectTimeout = 15_000; c.readTimeout = 60_000
                try {
                    if (c.responseCode !in 200..299) throw IOException("Download failed (${c.responseCode})")
                    c.inputStream.use { Updates.saveVerified(it, dest, apk) { p -> state.value = State.Downloading(rel, p) } }
                } finally { c.disconnect() }
                dest
            }
            state.value = State.Installing(rel)
            withContext(Dispatchers.IO) { commit(file) }
        } catch (e: Exception) {
            state.value = State.Failed(rel, e.message ?: "Update failed")
        }
    }

    private fun commit(apk: File) {
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(ctx.packageName)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { s ->
            s.openWrite("pulse.apk", 0, apk.length()).use { out -> apk.inputStream().use { it.copyTo(out) }; s.fsync(out) }
            val action = "${ctx.packageName}.UPDATE_STATUS"
            ctx.applicationContext.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                        PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                            @Suppress("DEPRECATION") val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                            confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)?.let(c::startActivity)
                        }
                        PackageInstaller.STATUS_SUCCESS -> c.unregisterReceiver(this)   // Pulse restarts as the new version
                        PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> {
                            c.unregisterReceiver(this)
                            state.value = State.Failed((state.value as? State.Installing)?.release,
                                "This version is signed with a different key, so Android won't update over it. Uninstall Pulse, then install the new version (songs in Music/Pulse stay; sync brings likes and playlists back).")
                        }
                        else -> {
                            c.unregisterReceiver(this)
                            val msg = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                            state.value = State.Failed((state.value as? State.Installing)?.release, if (msg.isNullOrBlank()) "The update was cancelled" else "Update failed: $msg")
                        }
                    }
                }
            }, IntentFilter(action), if (Build.VERSION.SDK_INT >= 33) Context.RECEIVER_NOT_EXPORTED else 0)
            val pi = PendingIntent.getBroadcast(ctx, id, Intent(action).setPackage(ctx.packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0))
            s.commit(pi.intentSender)
        }
    }

    fun openPage(url: String = Updates.RELEASES_URL) {
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
