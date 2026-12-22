package dev.pulse.player.sync

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.SecureRandom
import java.util.Base64
import kotlin.concurrent.thread

/**
 * A phone hosting a phone-to-phone session: a small HTTP server speaking the same protocol as the
 * desktop hub (hello, pair, manifest, file and art GET/PUT, merge), so the other phone runs its normal
 * SyncEngine against it. One guest per session, a fresh 6-digit code, and it ends when the guest is done.
 * Plain JVM (sockets, no Android APIs): unit-tested against the real engine.
 *
 * MERGE: both phones end up with everything (likes, lyrics, playlists merged; newest wins).
 * SEND: only the chosen songs/playlists go to the guest; it sends nothing back and likes/plays stay separate.
 */
class PhoneHost(
    private val local: SyncLocal,
    val name: String,
    val mode: Mode,
    private val selection: Selection? = null,
    private val onEvent: (Event) -> Unit = {},
) {
    enum class Mode(val wire: String) { MERGE("merge"), SEND("send") }
    data class Selection(val keys: Set<String>, val playlistIds: Set<String>)
    sealed class Event {
        data class Joined(val device: String) : Event()
        data class Activity(val text: String) : Event()
        data class Finished(val received: Int, val sent: Int) : Event()
    }

    val code: String = (SecureRandom().nextInt(900_000) + 100_000).toString()
    private var server: ServerSocket? = null
    private var token: String? = null
    private var guest: String? = null
    private var tries = 0
    private var gotFiles = 0; private var servedFiles = 0
    private val lock = Any()   // one request at a time: the guest's engine is sequential anyway
    @Volatile var finished = false; private set
    val port get() = server?.localPort ?: 0

    /** Starts listening on every interface; returns the port. */
    fun start(port: Int = 0): Int {
        val s = ServerSocket(port, 16, InetAddress.getByName("0.0.0.0")); server = s
        thread(name = "pulse-host", isDaemon = true) {
            while (!s.isClosed) {
                val c = try { s.accept() } catch (_: SocketException) { break }
                thread(isDaemon = true) { c.use { runCatching { handle(it) } } }
            }
        }
        return s.localPort
    }
    fun stop() { runCatching { server?.close() }; server = null }

    // ── HTTP ──
    private class Req(val method: String, val path: String, val headers: Map<String, String>, val body: InputStream, val length: Long)

    private fun readLine(i: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = i.read(); if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar()); if (sb.length > 16_384) throw IllegalStateException("header too long")
        }
    }

    /**
     * One connection, many requests (keep-alive): a new connection per song costs a round trip and a slow start.
     * Requests on different connections run at the same time; only the session's state is locked, not the transfers.
     */
    private fun handle(sock: Socket) {
        sock.soTimeout = 120_000; sock.tcpNoDelay = true
        val input = BufferedInputStream(sock.getInputStream(), 64 * 1024)
        val out = java.io.BufferedOutputStream(sock.getOutputStream(), 64 * 1024)
        while (true) {
            val line = readLine(input) ?: return
            if (line.isEmpty()) continue
            val (method, target) = line.split(' ').let { (it.getOrNull(0) ?: "") to (it.getOrNull(1) ?: "/") }
            val headers = HashMap<String, String>()
            while (true) { val h = readLine(input) ?: break; if (h.isEmpty()) break; val i = h.indexOf(':'); if (i > 0) headers[h.substring(0, i).trim().lowercase()] = h.substring(i + 1).trim() }
            val len = headers["content-length"]?.toLongOrNull() ?: 0
            val req = Req(method, target.substringBefore('?'), headers, LimitedStream(input, len), len)
            try { route(req, out) }
            catch (e: HttpFail) { send(out, e.code, JSONObject().put("error", e.message)) }
            catch (e: Exception) { runCatching { send(out, 500, JSONObject().put("error", e.message ?: "Error")) } }
            out.flush()
            runCatching { req.body.skip(Long.MAX_VALUE) }   // whatever the route didn't read: the next request starts after it
            if (headers["connection"].equals("close", ignoreCase = true) || finished) return
        }
    }

    private class HttpFail(val code: Int, msg: String) : Exception(msg)
    private class LimitedStream(private val i: InputStream, private var left: Long) : InputStream() {
        override fun read(): Int = if (left <= 0) -1 else i.read().also { if (it >= 0) left-- }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val n = i.read(b, off, minOf(len.toLong(), left).toInt()); if (n > 0) left -= n; return n
        }
        override fun skip(n: Long): Long {
            var skipped = 0L; val buf = ByteArray(64 * 1024)
            while (left > 0 && skipped < n) { val r = read(buf, 0, buf.size); if (r < 0) break; skipped += r }
            return skipped
        }
    }

    private fun send(out: OutputStream, code: Int, json: JSONObject) {
        val body = json.toString().toByteArray()
        out.write("HTTP/1.1 $code ${if (code < 400) "OK" else "Error"}\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: keep-alive\r\n\r\n".toByteArray())
        out.write(body); out.flush()
    }
    private fun sendStream(out: OutputStream, mime: String, input: InputStream, length: Long) {
        out.write("HTTP/1.1 200 OK\r\nContent-Type: $mime\r\nContent-Length: $length\r\nConnection: keep-alive\r\n\r\n".toByteArray())
        input.use { it.copyTo(out, 256 * 1024) }; out.flush()
    }
    private fun bodyJson(r: Req): JSONObject {
        if (r.length > 64L * 1024 * 1024) throw HttpFail(413, "Too large")
        return JSONObject(r.body.readBytes().toString(Charsets.UTF_8).ifBlank { "{}" })
    }

    // ── routes ──
    private fun route(r: Req, out: OutputStream) {
        val parts = r.path.trim('/').split('/')
        if (parts.getOrNull(0) != "api") throw HttpFail(404, "Unknown route")
        val what = parts.getOrNull(1) ?: ""
        val arg = parts.getOrNull(2)?.let { java.net.URLDecoder.decode(it, "UTF-8") }
        when ("${r.method} $what") {
            "GET hello" -> return send(out, 200, JSONObject().put("app", "pulse").put("protocol", 1).put("name", name)
                .put("kind", "phone").put("mode", mode.wire).put("features", JSONArray()))
            "POST pair" -> return synchronized(lock) { pair(r, out) }
        }
        if (finished) throw HttpFail(410, "This session has ended")
        val auth = r.headers["authorization"]?.removePrefix("Bearer ")?.trim()
        if (token == null || auth != token) throw HttpFail(401, "Not paired")
        when ("${r.method} $what") {
            "GET manifest" -> send(out, 200, synchronized(lock) { manifest() })
            "GET file" -> {
                val key = arg ?: throw HttpFail(400, "Bad key")
                val (input, len) = synchronized(lock) {
                    if (!allowed(key)) throw HttpFail(404, "Unknown song")
                    servedFiles++; onEvent(Event.Activity("Sending songs…"))
                    runBlocking { local.openAudio(key) }
                }
                sendStream(out, "application/octet-stream", input, len)   // the transfer itself isn't locked
            }
            "GET art" -> {
                val key = arg ?: throw HttpFail(400, "Bad key")
                val a = synchronized(lock) { if (allowed(key)) runBlocking { local.art(key) } else null }
                if (a == null) throw HttpFail(404, "No art")
                sendStream(out, a.second, a.first.inputStream(), a.first.size.toLong())
            }
            "PUT file" -> receiveFile(r, out, arg)
            "PUT art" -> synchronized(lock) { receiveArt(r, out, arg) }
            "POST merge" -> synchronized(lock) { merge(r, out) }
            "POST done" -> synchronized(lock) {
                send(out, 200, JSONObject().put("ok", true))
                finished = true
                onEvent(Event.Finished(received = gotFiles, sent = servedFiles))
            }
            else -> throw HttpFail(404, "Unknown route")
        }
    }

    private fun pair(r: Req, out: OutputStream) {
        val b = bodyJson(r)
        if (guest != null) throw HttpFail(409, "Another phone already joined this session")
        if (tries >= 8) throw HttpFail(429, "Too many wrong codes. Start a new session.")
        if (b.optString("code").filter(Char::isDigit) != code) { tries++; throw HttpFail(403, "Wrong code") }
        val t = ByteArray(32).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        token = t; guest = b.optString("device", "A phone").take(80)
        onEvent(Event.Joined(guest!!))
        send(out, 200, JSONObject().put("token", t).put("name", name))
    }

    private var shared: Set<String>? = null
    private val known = HashSet<String>()   // keys and content hashes this phone has (filled by manifest, grows with uploads)
    private fun allowed(key: String) = mode == Mode.MERGE || (shared?.contains(key) == true)

    private fun manifest(): JSONObject = runBlocking {
        var tracks = local.tracks()
        var lists = local.playlists()
        known.clear(); tracks.forEach { known += it.key; it.hash?.let(known::add) }
        if (mode == Mode.SEND) {
            val sel = selection ?: Selection(emptySet(), emptySet())
            lists = lists.filter { it.id in sel.playlistIds && it.deletedAt == null }
            val keys = sel.keys + lists.flatMap { it.keys }
            // only the chosen songs, and none of this phone's likes or play counts
            tracks = tracks.filter { it.key in keys }.map { it.copy(liked = false, likedAt = 0, plays = 0) }
            lists = lists.map { p -> p.copy(keys = p.keys.filter { k -> tracks.any { it.key == k } }) }
            shared = tracks.mapTo(HashSet()) { it.key }
        }
        onEvent(Event.Activity("Comparing libraries…"))
        JSONObject().put("name", name).put("protocol", 1)
            .put("tracks", JSONArray(tracks.map { it.toJson() })).put("playlists", JSONArray(lists.map { it.toJson() }))
            .apply { if (mode == Mode.MERGE) put("removed", JSONArray(local.removed().map { it.toJson() })) }
    }

    private fun receiveFile(r: Req, out: OutputStream, key: String?) {
        if (mode != Mode.MERGE) throw HttpFail(403, "This session only sends songs")
        if (key == null || !Regex("^[\\w-]{3,120}$").matches(key)) throw HttpFail(400, "Bad key")
        val meta = runCatching { JSONObject(String(Base64.getDecoder().decode(r.headers["x-pulse-meta"] ?: ""))) }.getOrDefault(JSONObject())
        val ext = meta.optString("ext").lowercase().takeIf { Regex("^[a-z0-9]{1,5}$").matches(it) } ?: "m4a"
        val tmp = local.tempFile(ext)
        try {
            tmp.outputStream().use { r.body.copyTo(it, 256 * 1024) }   // not locked: several uploads arrive at once
            if (tmp.length() != r.length) throw HttpFail(400, "Upload was cut off")
            val t = WireTrack(key = key, title = meta.optString("title", "Unknown").take(300), artist = meta.optString("artist", "Unknown artist").take(300),
                album = meta.str("album"), durationMs = meta.optLong("durationMs"), ext = ext, size = tmp.length())
            val hash = meta.str("hash")
            synchronized(lock) {
                if (hash == null || hash !in known) { if (known.add(key)) runBlocking { local.saveIncoming(t.copy(hash = hash), tmp, null); hash?.let(known::add) } }
                gotFiles++; onEvent(Event.Activity("Receiving songs…"))
            }
        } finally { tmp.delete() }
        send(out, 200, JSONObject().put("ok", true))
    }

    private fun receiveArt(r: Req, out: OutputStream, key: String?) {
        if (mode != Mode.MERGE || key == null) throw HttpFail(403, "This session only sends songs")
        val tmp = local.tempFile("img")
        try {
            tmp.outputStream().use { r.body.copyTo(it) }
            runBlocking { local.attachArt(key, tmp, r.headers["x-pulse-art-at"]?.toLongOrNull() ?: 0) }
        } finally { tmp.delete() }
        send(out, 200, JSONObject().put("ok", true))
    }

    private fun merge(r: Req, out: OutputStream) {
        val b = bodyJson(r)
        val theirs = b.optJSONArray("tracks")?.let { a -> (0 until a.length()).map { WireTrack.from(a.getJSONObject(it)) } } ?: emptyList()
        val theirLists = b.optJSONArray("playlists")?.let { a -> (0 until a.length()).map { WirePlaylist.from(a.getJSONObject(it)) } } ?: emptyList()
        if (mode != Mode.MERGE) {   // a "send" guest shouldn't merge; answer without touching this phone's library
            return send(out, 200, JSONObject().put("tracks", JSONArray()).put("playlists", JSONArray()))
        }
        val result = runBlocking {
            // songs removed on the other phone are removed here too (and the other way round, via the answer)
            val theirRemoved = Removal.list(b.optJSONArray("removed"))
            val before = local.tracks()
            local.applyRemoved(SyncRules.mergeRemoved(local.removed(), theirRemoved).filter { SyncRules.stillRemoved(it, before) })
            val mine = local.tracks().associateBy { it.key }
            val merged = theirs.mapNotNull { t -> mine[t.key]?.let { SyncRules.mergeMeta(it, t) } }
            local.applyMeta(merged)
            val lists = SyncRules.mergePlaylists(local.playlists(), theirLists)
            local.applyPlaylists(lists)
            Triple(merged, lists, local.removed())
        }
        onEvent(Event.Activity("Merging likes, lyrics & playlists…"))
        send(out, 200, JSONObject().put("tracks", JSONArray(result.first.map { it.toJson() })).put("playlists", JSONArray(result.second.map { it.toJson() }))
            .put("removed", JSONArray(result.third.map { it.toJson() })))
    }
}
