package dev.pulse.player.sync

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Base64

class SyncError(message: String, val code: Int = 0) : IOException(message)

/** HTTP client for the desktop sync hub (plain JVM: runs in unit tests against the real hub). */
class SyncApi(val host: String, val port: Int, private val token: String? = null) {
    private fun url(path: String) = URL("http://${if (host.contains(':')) "[$host]" else host}:$port/api/$path")
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    /**
     * Connections are kept open and reused (no disconnect() after a request that was read to the end): on a slow link
     * a new connection per song costs a round trip, and a cold connection starts slow.
     */
    private fun open(path: String, method: String = "GET", timeout: Int = 15_000): HttpURLConnection =
        (url(path).openConnection() as HttpURLConnection).apply {
            requestMethod = method; connectTimeout = 6_000; readTimeout = timeout
            token?.let { setRequestProperty("Authorization", "Bearer $it") }
        }

    /** The body as text, unzipped if the other side compressed it. */
    private fun HttpURLConnection.text(): String {
        val raw = inputStream
        val input = if (contentEncoding?.contains("gzip") == true) java.util.zip.GZIPInputStream(raw, 64 * 1024) else raw
        return input.bufferedReader().use { it.readText() }
    }

    private fun HttpURLConnection.check(): HttpURLConnection {
        val code = responseCode
        if (code in 200..299) return this
        val msg = runCatching { JSONObject(errorStream.bufferedReader().readText()).optString("error") }.getOrNull()
        disconnect()
        throw SyncError(msg?.takeIf { it.isNotBlank() } ?: "HTTP $code", code)
    }
    private fun HttpURLConnection.json(): JSONObject = JSONObject(check().text())
    /** gzip: compress the body (only when the other side said it understands it). */
    private fun postJson(path: String, body: JSONObject, timeout: Int = 60_000, gzip: Boolean = false): JSONObject = open(path, "POST", timeout).run {
        doOutput = true; setRequestProperty("Content-Type", "application/json"); setRequestProperty("Accept-Encoding", "gzip")
        var bytes = body.toString().toByteArray()
        if (gzip && bytes.size > 2048) {
            bytes = java.io.ByteArrayOutputStream().also { b -> java.util.zip.GZIPOutputStream(b).use { it.write(bytes) } }.toByteArray()
            setRequestProperty("Content-Encoding", "gzip")
        }
        setFixedLengthStreamingMode(bytes.size)
        outputStream.use { it.write(bytes) }
        json()
    }

    fun hello(): String = info().optString("name", "Computer")
    /** The full hello: name, kind ("phone" for a phone hosting a session), mode ("merge" or "send"), features. */
    fun info(): JSONObject = open("hello", timeout = 5_000).json().also {
        if (it.optString("app") != "pulse") throw SyncError("That isn't Pulse")
    }
    /** Tells a hosting phone the session is over (it shows the result and closes). */
    fun done(received: Int, sent: Int) = runCatching { postJson("done", JSONObject().put("received", received).put("sent", sent), timeout = 5_000) }

    /**
     * Asks the computer to prove it holds this phone's pairing, without sending the token (see the hub's verify()).
     * Returns the computer's name. Lets the phone try any address safely.
     */
    fun verify(token: String): String {
        val nonce = java.security.SecureRandom().let { r -> ByteArray(16).also(r::nextBytes) }.joinToString("") { "%02x".format(it) }
        val r = SyncApi(host, port).postJson("verify", JSONObject().put("id", SyncRules.deviceId(token)).put("nonce", nonce), timeout = 5_000)
        if (r.optString("proof") != SyncRules.verifyProof(token, nonce)) throw SyncError("That isn't the computer this phone paired with")
        return r.optString("name", "Computer")
    }

    /** Returns (token, computer name). */
    fun pair(code: String, device: String): Pair<String, String> =
        postJson("pair", JSONObject().put("code", code.filter(Char::isDigit)).put("device", device)).let { it.getString("token") to it.optString("name") }

    /** lite: ask for the song list without lyrics text (hubs that don't know "lite" ignore it and send everything). */
    fun manifest(lite: Boolean = false): Manifest =
        Manifest.from(open(if (lite) "manifest?lite=1" else "manifest", timeout = 120_000).apply { setRequestProperty("Accept-Encoding", "gzip") }.json())

    fun download(key: String, dest: File) = open("file/${enc(key)}", timeout = 60_000).check().run {
        inputStream.use { input -> dest.outputStream().use { input.copyTo(it, 256 * 1024) } }
    }

    fun downloadArt(key: String, dest: File): Boolean = open("art/${enc(key)}").run {
        if (responseCode != 200) { runCatching { errorStream?.use { it.readBytes() } }; return false }   // read to the end: the connection stays usable
        inputStream.use { input -> dest.outputStream().use { input.copyTo(it) } }
        true
    }

    fun upload(t: WireTrack, input: InputStream, length: Long) = open("file/${enc(t.key)}", "PUT", 120_000).run {
        doOutput = true
        val meta = JSONObject().put("title", t.title).put("artist", t.artist).put("album", t.album ?: JSONObject.NULL)
            .put("durationMs", t.durationMs).put("ext", t.ext).put("hash", t.hash ?: JSONObject.NULL)
        setRequestProperty("X-Pulse-Meta", Base64.getEncoder().encodeToString(meta.toString().toByteArray()))
        setRequestProperty("Content-Type", "application/octet-stream")
        setFixedLengthStreamingMode(length)
        outputStream.use { out -> input.copyTo(out, 256 * 1024) }
        json()
    }

    /** artAt: when this cover was chosen (the other side keeps whichever is newest). */
    fun uploadArt(key: String, bytes: ByteArray, mime: String, artAt: Long = 0) = open("art/${enc(key)}", "PUT").run {
        doOutput = true; setRequestProperty("Content-Type", mime); setFixedLengthStreamingMode(bytes.size)
        if (artAt > 0) setRequestProperty("X-Pulse-Art-At", artAt.toString())
        outputStream.use { it.write(bytes) }
        json()
    }

    /** Sends this phone's likes/lyrics/playlists; the hub keeps the newest of each and returns the result. */
    fun merge(tracks: List<WireTrack>, playlists: List<WirePlaylist>, removed: List<Removal> = emptyList(), gzip: Boolean = false): Manifest = postJson(
        "merge",
        JSONObject().put("tracks", JSONArray(tracks.map { it.toJson() })).put("playlists", JSONArray(playlists.map { it.toJson() }))
            .put("removed", JSONArray(removed.map { it.toJson() })),
        timeout = 120_000, gzip = gzip,
    ).let { Manifest.from(it.put("name", "")) }
}
