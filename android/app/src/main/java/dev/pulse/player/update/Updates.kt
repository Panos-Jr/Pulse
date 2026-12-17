package dev.pulse.player.update

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/**
 * The plain parts of updating (unit-tested on the JVM): reading latest.json, comparing versions,
 * picking the APK for this phone's CPU, and checking a download against the release checksum.
 */
object Updates {
    /** Published with every release (see scripts/make-latest.js). */
    const val LATEST_URL = "https://github.com/Panos-Jr/Pulse/releases/latest/download/latest.json"
    const val RELEASES_URL = "https://github.com/Panos-Jr/Pulse/releases/latest"

    data class Asset(val name: String, val url: String, val size: Long, val sha256: String)
    data class Release(val version: String, val notes: String, val page: String, val apk: Asset?)

    /** 1 if a > b, -1 if a < b, 0 if equal ("1.10.0" > "1.9.2"; a pre-release is older than its release). */
    fun compare(a: String, b: String): Int {
        fun parse(v: String): Pair<List<Int>, String?> {
            val s = v.removePrefix("v"); val main = s.substringBefore('-'); val pre = s.substringAfter('-', "").ifEmpty { null }
            return main.split('.').map { it.toIntOrNull() ?: 0 } to pre
        }
        val (x, xp) = parse(a); val (y, yp) = parse(b)
        for (i in 0 until 3) { val p = x.getOrElse(i) { 0 }; val q = y.getOrElse(i) { 0 }; if (p != q) return p.compareTo(q).coerceIn(-1, 1) }
        return when { xp == yp -> 0; xp == null -> 1; yp == null -> -1; else -> xp.compareTo(yp).coerceIn(-1, 1) }
    }

    /** The release's APK for the first ABI this phone supports (e.g. arm64-v8a), or null. */
    fun parse(json: String, abis: List<String>): Release {
        val o = JSONObject(json)
        val assets = o.optJSONObject("assets") ?: JSONObject()
        val apk = abis.firstNotNullOfOrNull { abi -> assets.optJSONObject("android-$abi") }?.let {
            Asset(it.getString("name"), it.getString("url"), it.optLong("size"), it.optString("sha256"))
        }
        return Release(o.getString("version"), o.optString("notes"), o.optString("page", RELEASES_URL), apk)
    }

    /** Copies [input] to [dest] with progress, then checks size and SHA-256. Throws if they don't match. */
    fun saveVerified(input: InputStream, dest: File, asset: Asset, onProgress: (Float) -> Unit = {}) {
        val md = MessageDigest.getInstance("SHA-256")
        var got = 0L
        dest.outputStream().use { out ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf); if (n < 0) break
                out.write(buf, 0, n); md.update(buf, 0, n); got += n
                if (asset.size > 0) onProgress(got.toFloat() / asset.size)
            }
        }
        if (asset.size > 0 && got != asset.size) { dest.delete(); throw IOException("The download was incomplete") }
        val hex = md.digest().joinToString("") { "%02x".format(it) }
        if (asset.sha256.isNotEmpty() && !hex.equals(asset.sha256, ignoreCase = true)) { dest.delete(); throw IOException("The download didn't match the release (checksum)") }
    }
}
