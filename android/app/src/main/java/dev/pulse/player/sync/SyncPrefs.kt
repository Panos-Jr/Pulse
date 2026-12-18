package dev.pulse.player.sync

import android.content.Context

/**
 * Paired computers (any number) and sync settings. The first computer is the "main" one.
 * Tokens only work for this phone and can be revoked from each computer.
 */
class SyncPrefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("sync", Context.MODE_PRIVATE)

    init { migrate() }

    /** Pulse 1.1 kept one computer in separate keys: turn it into the first slot. */
    private fun migrate() {
        val token = p.getString("token", null) ?: return
        val old = PairedComputer(
            p.getString("host", "")!!, p.getInt("port", 47800), token, p.getString("name", "Computer")!!,
            emptyList(), p.getLong("lastSync", 0), p.getString("lastResult", null),
        ).let { c -> runCatching { org.json.JSONArray(p.getString("extra", "[]")) }.getOrNull()
            ?.let { a -> c.copy(extra = (0 until a.length()).map { Endpoint.from(a.getJSONObject(it)) }) } ?: c }
        p.edit().putString("computers", PairedComputer.listJson(PairedComputer.added(computers, old)))
            .remove("token").remove("host").remove("port").remove("name").remove("extra").remove("lastSync").remove("lastResult").apply()
    }

    var computers: List<PairedComputer>
        get() = PairedComputer.listFrom(p.getString("computers", null))
        set(v) = p.edit().putString("computers", PairedComputer.listJson(v)).apply()

    fun computer(id: String) = computers.firstOrNull { it.id == id }
    fun add(c: PairedComputer) { computers = PairedComputer.added(computers, c) }
    fun update(id: String, change: (PairedComputer) -> PairedComputer) { computers = computers.map { if (it.id == id) change(it) else it } }
    fun remove(id: String) { computers = computers.filter { it.id != id } }
    /** Moves a computer to the top: it's tried first for everything. */
    fun makeMain(id: String) { val all = computers; computers = all.filter { it.id == id } + all.filter { it.id != id } }

    var autoSync: Boolean
        get() = p.getBoolean("auto", true)
        set(v) = p.edit().putBoolean("auto", v).apply()
    /** Wait for Wi-Fi before syncing automatically (a tap on Sync now always goes straight away). */
    var autoSyncOnData: Boolean
        get() = p.getBoolean("autoData", false)
        set(v) = p.edit().putBoolean("autoData", v).apply()

    /** Songs a computer removed that are still on this phone, waiting for "remove here too" or "keep". */
    var held: List<HeldRemoval>
        get() = runCatching { org.json.JSONArray(p.getString("held", "[]")).let { a -> (0 until a.length()).map { HeldRemoval.from(a.getJSONObject(it)) } } }.getOrDefault(emptyList())
        set(v) = p.edit().putString("held", org.json.JSONArray(v.map { it.toJson() }).toString()).apply()

    /** Summary of the last "sync all". */
    var lastResult: String?
        get() = p.getString("lastAll", null)
        set(v) = p.edit().putString("lastAll", v).apply()
}

/** A song removed on a computer (`from`) that this phone still has. */
data class HeldRemoval(val key: String, val title: String, val artist: String, val from: String) {
    fun toJson(): org.json.JSONObject = org.json.JSONObject().put("key", key).put("title", title).put("artist", artist).put("from", from)
    companion object {
        fun from(o: org.json.JSONObject) = HeldRemoval(o.optString("key"), o.optString("title"), o.optString("artist"), o.optString("from"))
    }
}
