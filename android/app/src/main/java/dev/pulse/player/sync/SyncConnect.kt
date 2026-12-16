package dev.pulse.player.sync

import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Finds an address where the paired computer answers, trying them all at once (plain JVM: unit-tested
 * against the real hub). Each address must prove it holds this phone's pairing before the token is sent there,
 * so typed-in addresses (Tailscale, a new IP) need no new pairing code.
 */
object SyncConnect {
    /** Returns the endpoint that answered and the computer's name, or null. `paired` is trusted for Pulse 1.1.0 hubs without /verify. */
    fun find(candidates: List<Endpoint>, token: String, paired: Endpoint?, timeoutMs: Long = 8_000): Pair<Endpoint, String>? {
        if (candidates.isEmpty()) return null
        val pool = Executors.newFixedThreadPool(candidates.size.coerceAtMost(8))
        try {
            val cs = ExecutorCompletionService<Pair<Endpoint, String>?>(pool)
            for (e in candidates) cs.submit {
                val api = SyncApi(e.host, e.port)
                try { e to api.verify(token) } catch (err: SyncError) {
                    if (err.code == 401 && e.id == paired?.id) runCatching { e to api.hello() }.getOrNull() else null
                } catch (_: Exception) { null }
            }
            val deadline = System.currentTimeMillis() + timeoutMs
            repeat(candidates.size) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) return null
                val r = cs.poll(left, TimeUnit.MILLISECONDS)?.get() ?: return@repeat
                return r
            }
            return null
        } finally { pool.shutdownNow() }
    }
}
