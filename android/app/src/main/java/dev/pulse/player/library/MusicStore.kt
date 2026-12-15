package dev.pulse.player.library

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileNotFoundException

/** The public "Music/Pulse" folder: visible in file managers, on a computer and in other music apps. */
object MusicStore {
    const val FOLDER = "Music/Pulse"

    private val collection: Uri
        get() = if (Build.VERSION.SDK_INT >= 29)
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        else MediaStore.Audio.Media.EXTERNAL_CONTENT_URI

    @Suppress("DEPRECATION")
    private fun legacyDir() = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "Pulse")

    fun canReadAllAudio(ctx: Context) = ctx.checkSelfPermission(
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
    ) == PackageManager.PERMISSION_GRANTED

    private fun canWriteLegacy(ctx: Context) = Build.VERSION.SDK_INT >= 29 ||
        ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    /** Moves a finished download into Music/Pulse. Returns the playable URI, or null to keep it private. */
    fun publish(ctx: Context, src: File, artist: String, title: String): Uri? {
        val ext = LocalNames.ext(src.name)
        val name = LocalNames.fileName(artist, title, ext)
        if (!canWriteLegacy(ctx)) return null
        return if (Build.VERSION.SDK_INT >= 29) {
            val cr = ctx.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, LocalNames.mime(ext))
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$FOLDER/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
                put(MediaStore.Audio.Media.TITLE, title)
                put(MediaStore.Audio.Media.ARTIST, artist)
            }
            val uri = runCatching { cr.insert(collection, values) }.getOrNull() ?: return null
            try {
                cr.openOutputStream(uri)!!.use { out -> src.inputStream().use { it.copyTo(out) } }
                cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                src.delete()
                uri
            } catch (e: Exception) {
                runCatching { cr.delete(uri, null, null) }
                null
            }
        } else {
            runCatching {
                val dir = legacyDir().apply { mkdirs() }
                var dest = File(dir, name)
                var i = 1
                while (dest.exists()) dest = File(dir, "${LocalNames.base(name)} (${i++}).$ext")
                src.copyTo(dest)
                src.delete()
                MediaScannerConnection.scanFile(ctx, arrayOf(dest.absolutePath), null, null)
                Uri.fromFile(dest)
            }.getOrNull()
        }
    }

    data class Found(val uri: Uri, val name: String, val title: String?, val artist: String?, val durationMs: Long)

    /** Audio files in Music/Pulse. Without the audio permission this only sees files Pulse created. */
    @Suppress("DEPRECATION")
    fun scanFolder(ctx: Context): List<Found> {
        val proj = arrayOf(
            MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.DURATION,
        )
        val (sel, args) = if (Build.VERSION.SDK_INT >= 29)
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?" to arrayOf("$FOLDER/%")
        else "${MediaStore.MediaColumns.DATA} LIKE ?" to arrayOf("%/Music/Pulse/%")
        val out = ArrayList<Found>()
        runCatching {
            ctx.contentResolver.query(collection, proj, sel, args, null)?.use { c ->
                while (c.moveToNext()) {
                    out += Found(
                        uri = ContentUris.withAppendedId(collection, c.getLong(0)),
                        name = c.getString(1) ?: "",
                        title = c.getString(2)?.takeIf { it.isNotBlank() },
                        artist = c.getString(3)?.takeIf { it.isNotBlank() && it != MediaStore.UNKNOWN_STRING },
                        durationMs = c.getLong(4),
                    )
                }
            }
        }
        return out
    }

    /** Deletes a file Pulse created. Silently does nothing for files it can't delete. */
    fun deleteOwned(ctx: Context, uri: Uri) {
        runCatching {
            when (uri.scheme) {
                "content" -> ctx.contentResolver.delete(uri, null, null)
                "file" -> File(uri.path!!).delete()
            }
        }
    }

    enum class Presence { OK, MISSING, UNKNOWN }

    fun presence(ctx: Context, uri: Uri): Presence = try {
        ctx.contentResolver.openFileDescriptor(uri, "r")?.close()
        Presence.OK
    } catch (e: FileNotFoundException) {
        Presence.MISSING
    } catch (e: IllegalArgumentException) {
        Presence.MISSING
    } catch (e: Exception) {
        Presence.UNKNOWN   // e.g. permission revoked: don't drop the user's songs over it
    }
}
