package dev.pulse.player.sync

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentLinkedQueue

data class Computer(val name: String, val host: String, val port: Int)

/**
 * Finds Pulse on the same Wi-Fi: computers ("_pulse._tcp", the default) or phones hosting a
 * phone-to-phone session (SHARE_TYPE).
 */
class Discovery(ctx: Context, private val type: String = COMPUTER_TYPE) {
    private val nsd = ctx.getSystemService(NsdManager::class.java)
    private val _found = MutableStateFlow<List<Computer>>(emptyList())
    val found = _found.asStateFlow()
    private var listener: NsdManager.DiscoveryListener? = null
    private val queue = ConcurrentLinkedQueue<NsdServiceInfo>()
    @Volatile private var resolving = false

    fun start() {
        if (listener != null) return
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onStartDiscoveryFailed(t: String, code: Int) { listener = null }
            override fun onStopDiscoveryFailed(t: String, code: Int) {}
            override fun onServiceFound(s: NsdServiceInfo) { queue.add(s); next() }
            override fun onServiceLost(s: NsdServiceInfo) { _found.value = _found.value.filter { it.name != s.serviceName } }
        }
        listener = l
        runCatching { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, l) }.onFailure { listener = null }
    }

    fun stop() { listener?.let { runCatching { nsd.stopServiceDiscovery(it) } }; listener = null }

    // Older Android can resolve only one service at a time
    @Suppress("DEPRECATION")
    private fun next() {
        if (resolving) return
        val s = queue.poll() ?: return
        resolving = true
        nsd.resolveService(s, object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, code: Int) { resolving = false; next() }
            override fun onServiceResolved(info: NsdServiceInfo) {
                val host = info.host?.hostAddress
                if (host != null) {
                    val c = Computer(info.serviceName, host.substringBefore('%'), info.port)
                    _found.value = (_found.value.filter { it.name != c.name } + c).sortedBy { it.name }
                }
                resolving = false; next()
            }
        })
    }

    companion object {
        const val COMPUTER_TYPE = "_pulse._tcp."
        const val SHARE_TYPE = "_pulse-share._tcp."

        /** Used when a paired computer's address changed. */
        suspend fun findOnce(ctx: Context, name: String): Computer? {
            val d = Discovery(ctx)
            return try {
                d.start()
                withTimeoutOrNull(6_000) { d.found.first { list -> list.any { it.name == name } } }?.firstOrNull { it.name == name }
            } finally { delay(50); d.stop() }
        }
    }
}

/** Announces a phone-to-phone session on the Wi-Fi so the other phone finds it. */
class ShareAdvert(ctx: Context) {
    private val nsd = ctx.getSystemService(NsdManager::class.java)
    private var reg: NsdManager.RegistrationListener? = null
    fun start(name: String, port: Int) {
        stop()
        val info = NsdServiceInfo().apply { serviceName = name; serviceType = Discovery.SHARE_TYPE; setPort(port) }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) {}
            override fun onRegistrationFailed(i: NsdServiceInfo, code: Int) {}
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, code: Int) {}
        }
        reg = l
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l) }.onFailure { reg = null }
    }
    fun stop() { reg?.let { runCatching { nsd.unregisterService(it) } }; reg = null }
}
