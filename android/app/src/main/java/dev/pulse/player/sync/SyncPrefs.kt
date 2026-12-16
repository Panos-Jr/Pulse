package dev.pulse.player.sync

import android.content.Context
import org.json.JSONArray

/** The paired computer. The token is only valid on your own network and can be revoked from the computer. */
class SyncPrefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("sync", Context.MODE_PRIVATE)
    data class Paired(val host: String, val port: Int, val token: String, val name: String)

    val paired: Paired?
        get() {
            val token = p.getString("token", null) ?: return null
            return Paired(p.getString("host", "")!!, p.getInt("port", 47800), token, p.getString("name", "Computer")!!)
        }
    fun save(host: String, port: Int, token: String, name: String) =
        p.edit().putString("host", host).putInt("port", port).putString("token", token).putString("name", name).apply()
    fun updateAddress(host: String, port: Int) = p.edit().putString("host", host).putInt("port", port).apply()

    /** Other addresses for the computer (learned from it, or typed in). */
    var extra: List<Endpoint>
        get() = runCatching { JSONArray(p.getString("extra", "[]")).let { a -> (0 until a.length()).map { Endpoint.from(a.getJSONObject(it)) } } }.getOrDefault(emptyList())
        set(v) = p.edit().putString("extra", JSONArray(v.map { it.toJson() }).toString()).apply()

    /** Makes an address the one in use; the old one stays as an alternative. */
    fun use(e: Endpoint) {
        val cur = paired ?: return
        if (e.id == "${cur.host}:${cur.port}") return
        val old = Endpoint(cur.host, cur.port)
        extra = listOf(old).filter { o -> extra.none { it.id == o.id } } + extra.filter { it.id != e.id }
        updateAddress(e.host, e.port)
    }
    fun addAddress(e: Endpoint) { val cur = paired ?: return; if (e.id != "${cur.host}:${cur.port}") extra = listOf(e) + extra.filter { it.id != e.id } }
    fun removeAddress(e: Endpoint) { extra = extra.filter { it.id != e.id } }
    /** Remembers what the computer reported (Tailscale etc.); typed addresses are kept. */
    fun learn(addrs: List<Endpoint>) {
        val cur = paired ?: return
        if (addrs.isEmpty()) return
        val learned = addrs.filter { it.id != "${cur.host}:${cur.port}" }.map { it.copy(manual = false) }
        val manual = extra.filter { it.manual }
        val next = manual + learned.filter { l -> manual.none { it.id == l.id } }
        if (next != extra) extra = next
    }
    fun forget() = p.edit().remove("token").remove("extra").remove("lastSync").remove("lastResult").apply()

    var lastSync: Long
        get() = p.getLong("lastSync", 0)
        set(v) = p.edit().putLong("lastSync", v).apply()
    var lastResult: String?
        get() = p.getString("lastResult", null)
        set(v) = p.edit().putString("lastResult", v).apply()
    var autoSync: Boolean
        get() = p.getBoolean("auto", true)
        set(v) = p.edit().putBoolean("auto", v).apply()
}
