package dev.pulse.player.sync

import org.json.JSONArray
import org.json.JSONObject

/**
 * One paired computer ("slot"). A phone can pair with any number of computers; each has its own token,
 * addresses and last result. Plain JVM so the rules are unit-tested.
 */
data class PairedComputer(
    val host: String, val port: Int, val token: String, val name: String,
    val extra: List<Endpoint> = emptyList(),
    val lastSync: Long = 0, val lastResult: String? = null,
) {
    /** Stable slot id: derived from the token, so it's unique per pairing and reveals nothing. */
    val id get() = SyncRules.deviceId(token)
    val current get() = Endpoint(host, port)
    /** The address in use first, then the alternatives. */
    val endpoints get() = listOf(current) + extra.filter { it.id != current.id }

    /** Makes an address the one in use; the old one stays as an alternative. */
    fun use(e: Endpoint): PairedComputer {
        if (e.id == current.id) return this
        val rest = extra.filter { it.id != e.id }
        return copy(host = e.host, port = e.port, extra = (if (rest.any { it.id == current.id }) rest else listOf(current) + rest))
    }
    fun addAddress(e: Endpoint) = if (e.id == current.id) this else copy(extra = listOf(e) + extra.filter { it.id != e.id })
    fun removeAddress(e: Endpoint) = copy(extra = extra.filter { it.id != e.id })
    /** Remembers what the computer reported (Tailscale etc.); typed addresses are kept. */
    fun learn(addrs: List<Endpoint>): PairedComputer {
        if (addrs.isEmpty()) return this
        val learned = addrs.filter { it.id != current.id }.map { it.copy(manual = false) }
        val manual = extra.filter { it.manual }
        return copy(extra = manual + learned.filter { l -> manual.none { it.id == l.id } })
    }

    fun toJson(): JSONObject = JSONObject().put("host", host).put("port", port).put("token", token).put("name", name)
        .put("extra", JSONArray(extra.map { it.toJson() })).put("lastSync", lastSync).put("lastResult", lastResult ?: JSONObject.NULL)

    companion object {
        fun from(o: JSONObject) = PairedComputer(
            o.getString("host"), o.getInt("port"), o.getString("token"), o.optString("name", "Computer"),
            o.optJSONArray("extra")?.let { a -> (0 until a.length()).map { Endpoint.from(a.getJSONObject(it)) } } ?: emptyList(),
            o.optLong("lastSync"), o.str("lastResult"),
        )
        fun listFrom(json: String?): List<PairedComputer> = runCatching {
            JSONArray(json ?: "[]").let { a -> (0 until a.length()).map { from(a.getJSONObject(it)) } }
        }.getOrDefault(emptyList())
        fun listJson(list: List<PairedComputer>) = JSONArray(list.map { it.toJson() }).toString()

        /** Adds a new pairing; pairing again with the same computer (same name) replaces its old slot. */
        fun added(list: List<PairedComputer>, c: PairedComputer) = list.filter { it.name != c.name && it.id != c.id } + c
    }
}
