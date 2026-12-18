package dev.pulse.player.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Environment
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import dev.pulse.player.PulseApp
import dev.pulse.player.R
import dev.pulse.player.data.Origin
import dev.pulse.player.data.Track
import dev.pulse.player.library.MusicStore
import android.net.Uri
import java.io.File
import dev.pulse.player.lyrics.LyricsWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DownloadWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    companion object {
        const val TAG = "pulse-download"
        const val KEY_URL = "url"
        const val KEY_TITLE = "title"
        const val KEY_PROGRESS = "progress"
        const val KEY_STATUS = "status"
        const val KEY_ERROR = "error"
        const val KEY_COUNT = "count"
        private const val CHANNEL = "downloads"

        fun enqueue(ctx: Context, url: String, title: String? = null) {
            val req = OneTimeWorkRequestBuilder<DownloadWorker>()
                .setInputData(workDataOf(KEY_URL to url, KEY_TITLE to title))
                .addTag(TAG)
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(url, ExistingWorkPolicy.KEEP, req)
        }
    }

    private val app get() = applicationContext as PulseApp
    private val notifId = id.hashCode()
    private lateinit var url: String
    private var label: String? = null

    private class Attempt(val saved: Int, val error: String?, val total: Int, val itemErrors: Int)

    private var current: String? = null     // title of the song being downloaded
    private var savedTotal = 0
    private var playlistSize = 1             // largest "item X of N" seen across attempts
    private var alreadyHad = 0
    private val newTracks = ArrayList<Track>()
    private lateinit var source: LinkResolver.Source
    private lateinit var archive: File
    private var lastKey: String? = null      // the library song the last attempt saved (or found already there)

    override suspend fun doWork(): Result {
        url = inputData.getString(KEY_URL) ?: return Result.failure()
        label = inputData.getString(KEY_TITLE)
        report("Preparing", -1f)
        setForeground(foregroundInfo("Preparing…", -1f))

        try { app.engineReady.await() } catch (e: Throwable) {
            return fail("Download engine failed to start: ${e.message}")
        }

        source = try { LinkResolver.resolve(url) } catch (e: Throwable) {
            return fail(e.message ?: "Couldn't read link")
        }
        (source as? LinkResolver.Source.Matched)?.let { label = "${it.artist} – ${it.title}" }

        val dir = File(
            applicationContext.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: applicationContext.filesDir,
            "incoming"
        ).apply { mkdirs() }

        // Per-job archive: a retry skips songs that already finished
        archive = File(applicationContext.cacheDir, "archive-$id.txt")
        (source as? LinkResolver.Source.SpotifyList)?.let { return runSpotifyList(it, dir) }
        var attempt = run(dir, retry = false)

        // YouTube changed something: grab the newest (nightly) yt-dlp and retry the missing songs over IPv4
        if (savedTotal + alreadyHad < attempt.total && OutputParser.isYoutubeBlock(attempt.error)) {
            report("Updating engine & retrying", -1f)
            notify(foregroundInfo("Updating download engine…", -1f))
            Engine.update(applicationContext, YoutubeDL.UpdateChannel.NIGHTLY, force = true)
            attempt = run(dir, retry = true)
        }
        // Spotify: if no result matched the duration closely, take the top hit
        val src = source
        if (savedTotal + alreadyHad == 0 && src is LinkResolver.Source.Matched && !OutputParser.isYoutubeBlock(attempt.error)) {
            source = src.copy(durationSec = 0)
            attempt = run(dir, retry = true)
        }
        archive.delete()

        // Lyrics: right away for a single song; as a background job for playlists
        if (newTracks.size == 1) runCatching { app.lyrics.fetch(newTracks[0]) }
        else if (newTracks.size > 1) LyricsWorker.enqueue(applicationContext, all = false)

        val got = savedTotal + alreadyHad
        if (attempt.total > 1 && got > 0) {
            val missing = (attempt.total - got).coerceAtLeast(0)
            summaryNotification(buildString {
                append("$savedTotal song${if (savedTotal == 1) "" else "s"} saved")
                if (alreadyHad > 0) append(" · $alreadyHad already in library")
                if (missing > 0) append(" · $missing unavailable")
            })
        }

        return if (got > 0) {
            Result.success(workDataOf(KEY_URL to url, KEY_COUNT to savedTotal))
        } else {
            fail(OutputParser.friendlyError(attempt.error ?: "Nothing was downloaded"))
        }
    }

    private fun buildRequest(dir: File, retry: Boolean): YoutubeDLRequest {
        val source = source
        val target = when (source) {
            is LinkResolver.Source.Direct -> source.url
            is LinkResolver.Source.Matched -> if (source.durationSec > 0) "ytsearch6:${source.query}" else "ytsearch1:${source.query}"
            is LinkResolver.Source.SpotifyList -> error("a Spotify list is downloaded song by song")
        }
        return YoutubeDLRequest(target).apply {
            // Audio only, whatever codec is best (usually Opus/AAC). No re-encode = fast + lossless.
            addOption("-f", "bestaudio/best")
            addOption("-x")
            addOption("--embed-metadata")
            addOption("--write-thumbnail")
            addOption("--convert-thumbnails", "jpg")
            addOption("--no-playlist")          // watch?v=..&list=.. -> just that song; /playlist links still work
            addOption("--no-mtime")
            addOption("-i")                      // one broken item doesn't stop a playlist
            addOption("--retries", "5")
            addOption("--fragment-retries", "5")
            addOption("-P", dir.absolutePath)
            addOption("-o", "%(extractor_key)s_%(id)s.%(ext)s")
            addOption("--no-simulate")
            addOption("--print", "after_move:" + OutputParser.template(OutputParser.DOWNLOAD_FIELDS))
            addOption("--print", "before_dl:${OutputParser.NOW}%(title)s")
            // --print silences progress output; turn it back on so we can show % and "song 3 of 25"
            addOption("--no-quiet")
            addOption("--newline")
            addOption("--download-archive", archive.absolutePath)
            if (source is LinkResolver.Source.Matched && source.durationSec > 0) {
                val d = source.durationSec
                addOption("--match-filter", "duration>=${d - 15} & duration<=${d + 15}")
                addOption("--max-downloads", "1")
            }
            if (retry) {
                addOption("-4")                  // IPv6 ranges get blocked more often
                addOption("--no-cache-dir")      // stale player JS cache can cause 403s
            }
        }
    }

    private suspend fun run(dir: File, retry: Boolean): Attempt = coroutineScope {
        val lines = Channel<String>(Channel.UNLIMITED)
        val seen = HashSet<String>()
        // Save each song the moment it finishes, so a long playlist fills the library live
        val consumer = launch {
            for (line in lines) {
                if (!seen.add(line)) continue
                OutputParser.parseDownload(line)?.takeIf { File(it.path).exists() }?.let { save(it) }
            }
        }
        var item = 1
        var total = 1
        var lastNotify = 0L
        var error: String? = null
        withContext(Dispatchers.IO) {
            try {
                val response = YoutubeDL.getInstance().execute(buildRequest(dir, retry), id.toString()) { progress, _, line ->
                    when {
                        line.startsWith(OutputParser.MARK) -> lines.trySend(line)
                        line.startsWith(OutputParser.NOW) -> current = line.removePrefix(OutputParser.NOW).trim()
                        // a Spotify match searches the top results ("item 1 of 6") for one song: that's not a playlist
                        else -> if (source !is LinkResolver.Source.Matched) OutputParser.parseItem(line)?.let { (i, n) ->
                            item = i; total = n; playlistSize = maxOf(playlistSize, n)
                        }
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastNotify > 400) {
                        lastNotify = now
                        val p = progress.coerceIn(0f, 100f)
                        val overall = if (total > 1) ((item - 1) + p / 100f) / total * 100f else progress
                        val status = if (total > 1) "Song $item of $total" + (current?.let { " · $it" } ?: "") else "Downloading"
                        report(status, overall)
                        notify(foregroundInfo(if (total > 1) "Song $item of $total" else "Downloading… ${p.toInt()}%", overall))
                    }
                }
                response.out.lineSequence().filter { it.startsWith(OutputParser.MARK) }.forEach { lines.trySend(it) }
                if (response.err.contains("ERROR")) error = response.err
            } catch (e: Throwable) {
                error = e.message ?: e.javaClass.simpleName
                e.message?.lineSequence()?.filter { it.startsWith(OutputParser.MARK) }?.forEach { lines.trySend(it) }
            }
        }
        lines.close()
        consumer.join()
        val itemErrors = error?.lineSequence()?.count { it.trimStart().startsWith("ERROR") } ?: 0
        Attempt(seen.count { it.startsWith(OutputParser.MARK) }, error, playlistSize, itemErrors)
    }

    /** Moves one finished song into Music/Pulse and adds it to the library. */
    private suspend fun save(d: OutputParser.Downloaded) {
        val audio = File(d.path)
        lastKey = d.key
        val existing = app.db.tracks().get(d.key)
        if (existing != null && existing.uri.isNotEmpty()) {   // already in library: don't duplicate the file
            audio.delete()
            File(audio.parentFile, audio.nameWithoutExtension + ".jpg").delete()
            alreadyHad++
            return
        }
        val thumb = File(audio.parentFile, audio.nameWithoutExtension + ".jpg")
        val artFile = File(app.importer.artDir, "${d.key}.jpg")
        val art = artFile.takeIf { thumb.exists() && (thumb.renameTo(it) || runCatching { thumb.copyTo(it, true); thumb.delete() }.isSuccess) }
        val src = source
        val (title, artist) = if (src is LinkResolver.Source.Matched && src.title.isNotBlank())
            src.title to src.artist.ifBlank { d.artist } else d.title to d.artist

        // Public Music/Pulse folder (falls back to private storage if that fails)
        val published = MusicStore.publish(applicationContext, audio, artist, title)
        val track = Track(
            id = d.key, title = title, artist = artist, durationMs = d.durationMs,
            filePath = if (published == null) audio.absolutePath else "",
            artworkPath = art?.absolutePath,
            sourceUrl = (src as? LinkResolver.Source.Matched)?.spotifyUrl ?: d.pageUrl ?: url,   // Spotify songs: never fetched twice
            uri = (published ?: Uri.fromFile(audio)).toString(),
            origin = Origin.DOWNLOADED,
        )
        app.db.tracks().upsert(track)
        newTracks += track
        savedTotal++
    }

    /**
     * A Spotify playlist or album: each song is matched on YouTube like a single Spotify link and collected in a
     * playlist with Spotify's name and order. Songs already downloaded from Spotify are skipped, so sharing the
     * same link again only fetches what's new.
     */
    private suspend fun runSpotifyList(src: LinkResolver.Source.SpotifyList, dir: File): Result {
        val list = src.list
        label = list.name
        val dao = app.db.tracks()
        val pid = "spotify_" + src.key.substringAfterLast('/')
        val keys = sortedMapOf<Int, String>()
        val missing = ArrayList<String>()
        var updated = false
        suspend fun savePlaylist() {
            val old = dao.playlist(pid)
            val ids = keys.values.toList() + (old?.ids.orEmpty() - keys.values.toSet())
            dao.upsertPlaylist(dev.pulse.player.data.Playlist(id = pid, name = list.name, trackIds = ids.distinct().joinToString("\n"),
                createdAt = old?.createdAt ?: System.currentTimeMillis(), updatedAt = System.currentTimeMillis()))
        }
        for (t in list.tracks) {
            if (isStopped) break
            val name = listOf(t.artist, t.title).filter { it.isNotBlank() }.joinToString(" – ")
            val overall = (t.index - 1) * 100f / list.tracks.size
            report("Song ${t.index} of ${list.tracks.size} · $name", overall)
            notify(foregroundInfo("Song ${t.index} of ${list.tracks.size}", overall))
            val m = LinkResolver.Source.Matched(t.title, t.artist, t.durationSec, t.spotifyId)
            val have = m.spotifyUrl?.let { dao.bySource(it) }
            if (have != null) { alreadyHad++; keys[t.index] = have.id; continue }
            source = m; lastKey = null
            val before = savedTotal + alreadyHad
            var attempt = run(dir, retry = updated)
            if (savedTotal + alreadyHad == before && !updated && OutputParser.isYoutubeBlock(attempt.error)) {
                report("Updating engine & retrying", -1f)
                Engine.update(applicationContext, YoutubeDL.UpdateChannel.NIGHTLY, force = true); updated = true
                attempt = run(dir, retry = true)
            }
            if (savedTotal + alreadyHad == before && t.durationSec > 0 && !OutputParser.isYoutubeBlock(attempt.error)) {
                source = m.copy(durationSec = 0)   // nothing had the right length: take the top hit
                attempt = run(dir, retry = true)
            }
            val key = lastKey
            if (key != null) { keys[t.index] = key; savePlaylist() } else missing += name
        }
        archive.delete()
        if (keys.isNotEmpty()) savePlaylist()
        if (newTracks.isNotEmpty()) LyricsWorker.enqueue(applicationContext, all = false)
        if (savedTotal + alreadyHad == 0) return fail("None of the ${list.tracks.size} songs could be found on YouTube")
        val text = listOfNotNull(
            "$savedTotal saved", alreadyHad.takeIf { it > 0 }?.let { "$it already in library" },
            missing.size.takeIf { it > 0 }?.let { "$it not found: " + missing.joinToString(", ") },
            "Spotify only shares the first 100 songs of a playlist".takeIf { list.maybeMore },
        ).joinToString(" · ")
        summaryNotification(text)
        return Result.success(workDataOf(KEY_URL to url, KEY_COUNT to savedTotal))
    }

    private fun summaryNotification(text: String) {
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        val n = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(R.drawable.ic_note)
            .setContentTitle(label ?: "Playlist downloaded")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(notifId + 1, n) }
    }

    private fun report(status: String, progress: Float) {
        setProgressAsync(workDataOf(KEY_URL to url, KEY_TITLE to label, KEY_STATUS to status, KEY_PROGRESS to progress))
    }

    private fun fail(msg: String) =
        Result.failure(workDataOf(KEY_URL to url, KEY_TITLE to label, KEY_ERROR to msg.take(300)))

    private fun notify(info: ForegroundInfo) {
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        runCatching { nm.notify(info.notificationId, info.notification) }
    }

    private fun foregroundInfo(text: String, progress: Float): ForegroundInfo {
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW))
        }
        val n = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(R.drawable.ic_note)
            .setContentTitle(label ?: "Pulse")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setProgress(100, progress.toInt().coerceIn(0, 100), progress < 0)
            .build()
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(notifId, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else ForegroundInfo(notifId, n)
    }
}
