package dev.pulse.player.sync

import android.content.Context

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
    fun forget() = p.edit().remove("token").remove("lastSync").remove("lastResult").apply()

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
