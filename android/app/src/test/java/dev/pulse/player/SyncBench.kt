package dev.pulse.player

import dev.pulse.player.sync.*
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.DelayQueue
import java.util.concurrent.Delayed
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * A slow network between two ports: rttMs round trip, mbps shared by all connections in each direction
 * (like Wi-Fi, ZeroTier or Tailscale between two places). Counts the bytes that cross it.
 */
class NetSim(private val targetPort: Int, private val rttMs: Long, mbps: Double) {
    private val bytesPerMs = mbps * 1_000_000 / 8 / 1000
    private val linkFree = longArrayOf(0, 0)   // per direction: when the link is free again (ns)
    val up = AtomicLong(); val down = AtomicLong(); val connections = AtomicLong()
    private val server = ServerSocket(0)
    val port get() = server.localPort

    private class Chunk(val at: Long, val data: ByteArray?) : Delayed {
        override fun getDelay(u: TimeUnit) = u.convert(at - System.nanoTime(), TimeUnit.NANOSECONDS)
        override fun compareTo(other: Delayed) = getDelay(TimeUnit.NANOSECONDS).compareTo(other.getDelay(TimeUnit.NANOSECONDS))
    }

    init {
        thread(isDaemon = true) {
            while (true) {
                val c = runCatching { server.accept() }.getOrNull() ?: break
                connections.incrementAndGet()
                thread(isDaemon = true) {
                    Thread.sleep(rttMs)                     // the TCP handshake costs a round trip
                    val t = Socket("127.0.0.1", targetPort)
                    pipe(c.getInputStream(), t.getOutputStream(), 0, up) { runCatching { t.shutdownOutput() } }
                    pipe(t.getInputStream(), c.getOutputStream(), 1, down) { runCatching { c.close() }; runCatching { t.close() } }
                }
            }
        }
    }

    private fun pipe(i: InputStream, o: OutputStream, dir: Int, count: AtomicLong, end: () -> Unit) {
        val q = DelayQueue<Chunk>()
        thread(isDaemon = true) {
            val buf = ByteArray(32 * 1024)
            var last = 0L
            while (true) {
                val n = runCatching { i.read(buf) }.getOrDefault(-1)
                if (n <= 0) { q.put(Chunk(maxOf(last + 1, System.nanoTime() + rttMs * 500_000), null)); break }   // after the last data
                count.addAndGet(n.toLong())
                val sendDone = synchronized(linkFree) {
                    val start = maxOf(System.nanoTime(), linkFree[dir])
                    (start + (n / bytesPerMs * 1_000_000).toLong()).also { linkFree[dir] = it }
                }
                last = sendDone + rttMs * 500_000
                q.put(Chunk(last, buf.copyOf(n)))
            }
        }
        thread(isDaemon = true) {
            while (true) {
                val c = q.take()
                if (c.data == null) { end(); break }
                if (runCatching { o.write(c.data); o.flush() }.isFailure) { end(); break }
            }
        }
    }
    fun close() = server.close()
}

/**
 * Sync speed over a slow link. Off by default (minutes, and needs node): PULSE_BENCH=1 ./gradlew testDebugUnitTest --tests '*SyncBench*'
 * Prints seconds, bytes and connections per scenario.
 */
class SyncBench {
    private val rtt = (System.getenv("BENCH_RTT") ?: "60").toLong()
    private val mbps = (System.getenv("BENCH_MBPS") ?: "50").toDouble()
    private val kb = (System.getenv("BENCH_KB") ?: "1500").toInt()

    private fun hub(port: Int, songs: Int, kb: Int, lyrics: Int): Process {
        val script = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "desktop/scripts/sync-test-server.js") }.first { it.exists() }
        val p = ProcessBuilder("node", script.path).apply {
            environment().putAll(mapOf("PORT" to "$port", "BENCH_SONGS" to "$songs", "BENCH_KB" to "$kb", "BENCH_LYRICS" to "$lyrics"))
            redirectError(File("/tmp/bench-hub.err"))
        }.start()
        val line = p.inputStream.bufferedReader().readLine()
        hubCode = Regex("\"code\":\"(\\d+)\"").find(line)!!.groupValues[1]
        return p
    }
    private var hubCode = ""

    private fun report(name: String, net: NetSim, ms: Long, extra: String = "") {
        val mb = (net.up.get() + net.down.get()) / 1e6
        println("BENCH %-44s %6.1f s  %7.1f MB  %4d connections  %s".format(name, ms / 1000.0, mb, net.connections.get(), extra))
        net.up.set(0); net.down.set(0); net.connections.set(0)
    }
    private inline fun <T> timed(block: () -> T): Pair<T, Long> { val t = System.currentTimeMillis(); val r = block(); return r to System.currentTimeMillis() - t }

    @Test fun phoneAndComputer() = runBlocking {
        assumeTrue(System.getenv("PULSE_BENCH") == "1")
        val tmp = Files.createTempDirectory("bench").toFile()
        val hub = hub(47871, songs = 40, kb = kb, lyrics = 2000)
        try {
            val net = NetSim(47871, rtt, mbps)
            println("BENCH link: ${rtt} ms round trip, $mbps Mbit/s; songs ${kb} KB")
            val (token, _) = SyncApi("127.0.0.1", net.port).pair(hubCode, "Bench")
            val api = SyncApi("127.0.0.1", net.port, token)
            val phone = FakePhone(File(tmp, "phone"))
            var (r, ms) = timed { SyncEngine(api, phone).run() }
            report("computer → phone, ${r.received} new songs", net, ms)
            val withLyrics = phone.songs.values.count { it.wire.lyricsSynced?.startsWith("[00:00.00]line 0") == true }
            check(withLyrics == 40) { "lyrics missing: $withLyrics of 40" }   // lite: they come with the merge
            val src = File(tmp, "src").apply { mkdirs() }
            repeat(20) { phone.add(File(src, "up$it.m4a").apply { writeBytes(Random.nextBytes(kb * 1024)) }, "Up $it", "Phone Artist") }
            timed { SyncEngine(api, phone).run() }.let { (r2, t) -> report("phone → computer, ${r2.sent} new songs", net, t) }
            check(api.manifest().tracks.size == 62) { "the computer doesn't list every song it received" }
            timed { SyncEngine(api, phone).run() }.let { (_, t) -> report("nothing changed (62 songs)", net, t) }
            net.close()
        } finally { hub.destroy() }
        // a big library where nothing changed: what every automatic sync costs
        val big = hub(47872, songs = 3000, kb = 1, lyrics = 2000)
        try {
            val net = NetSim(47872, rtt, mbps)
            val (token, _) = SyncApi("127.0.0.1", net.port).pair(hubCode, "Bench")
            val api = SyncApi("127.0.0.1", net.port, token)
            val phone = FakePhone(File(tmp, "phone2"))
            timed { SyncEngine(api, phone).run() }.let { (r, t) -> report("first sync of 3000 tiny songs (${r.received})", net, t) }
            timed { SyncEngine(api, phone).run() }.let { (_, t) -> report("nothing changed (3000 songs with lyrics)", net, t) }
            check(phone.songs.values.count { it.wire.lyricsSynced?.startsWith("[00:00.00]line 0") == true } == 3000) { "lyrics lost" }
            net.close()
        } finally { big.destroy() }
    }

    @Test fun phoneAndPhone() = runBlocking {
        assumeTrue(System.getenv("PULSE_BENCH") == "1")
        val tmp = Files.createTempDirectory("bench").toFile()
        val src = File(tmp, "src").apply { mkdirs() }
        val a = FakePhone(File(tmp, "a")); val b = FakePhone(File(tmp, "b"))
        repeat(30) { a.add(File(src, "a$it.m4a").apply { writeBytes(Random.nextBytes(kb * 1024)) }, "A $it", "Artist A") }
        repeat(15) { b.add(File(src, "b$it.m4a").apply { writeBytes(Random.nextBytes(kb * 1024)) }, "B $it", "Artist B") }
        val host = PhoneHost(a, "Host", PhoneHost.Mode.MERGE) {}
        val port = host.start()
        try {
            val net = NetSim(port, rtt, mbps)
            val (token, _) = SyncApi("127.0.0.1", net.port).pair(host.code, "Guest")
            val (r, ms) = timed { SyncEngine(SyncApi("127.0.0.1", net.port, token), b).run() }
            report("phone ↔ phone merge (${r.received} in, ${r.sent} out)", net, ms)
            net.close()
        } finally { host.stop() }
    }
}
