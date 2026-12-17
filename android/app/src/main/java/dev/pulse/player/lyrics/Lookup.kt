package dev.pulse.player.lyrics

import dev.pulse.player.download.Http
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.max

/**
 * Finding the real song behind a title. Downloads often come from channels that aren't the artist
 * ("Lofi Beats Channel", "XYZ VEVO"), and titles carry noise ("(Official Video)", "[Lyrics]", "| 4K").
 * [plan] turns a title + artist into an ordered list of searches; lyrics and artwork both use it.
 * Same rules and test cases as the desktop and iPhone apps (desktop/test/fixtures/lookup-cases.json).
 * Plain JVM: `get` is injectable for tests.
 */
object Lookup {
    data class Plan(val withArtist: List<Pair<String, String>>, val titleOnly: List<String>)
    data class Cover(val url: String, val thumb: String, val title: String, val artist: String, val album: String?, val source: String)

    private val NOISE = Regex("""\s*[(\[](?:[^)\]]*?\b(?:official|video|audio|lyrics?|lyric\s*video|visuali[sz]er|hd|hq|4k|mv|m/v|free\s*(?:download|dl)|prod\.?|produced|remaster(?:ed)?|explicit|clean|live|full\s*album|ost)\b[^)\]]*?)[)\]]""", RegexOption.IGNORE_CASE)
    private val FEAT = Regex("""\s*[(\[]?\s*\b(?:feat\.?|ft\.?|featuring)\s+[^)\]]*[)\]]?""", RegexOption.IGNORE_CASE)
    private val TAIL = Regex("""\s*(?:\||//|•)\s.*$""")
    private val BARE = Regex("""\s+(?:official\s+(?:music\s+)?(?:video|audio)|(?:official\s+)?lyrics?(?:\s+video)?|full\s+album|ost|soundtrack)$""", RegexOption.IGNORE_CASE)
    private val CHANNEL = Regex("""\s*(?:-\s*Topic|VEVO|Official(?:\s+(?:Channel|Music))?|Music|Records|TV)$""", RegexOption.IGNORE_CASE)
    private val UNKNOWN = Regex("""^(?:unknown(?: artist)?|various artists?|na|)$""", RegexOption.IGNORE_CASE)

    /** Index of the first " - " (or en/em dash) outside (…)/[…], or -1. */
    fun dashIndex(t: String): Int {
        var depth = 0
        for (i in 1 until t.length - 1) {
            val c = t[i]
            when {
                c == '(' || c == '[' -> depth++
                c == ')' || c == ']' -> depth = max(0, depth - 1)
                depth == 0 && c in "-–—" && t[i - 1].isWhitespace() && t[i + 1].isWhitespace() -> return i
            }
        }
        return -1
    }

    private fun squash(s: String) = s.replace(Regex("[\"“”]"), "").replace(Regex("\\s+"), " ").trim()
    fun cleanTitle(t: String) = squash(t.replace(NOISE, "").replace(FEAT, "").replace(TAIL, "")).replace(BARE, "")
    fun cleanArtist(a: String): String { val s = squash(a.replace(FEAT, "").replace(CHANNEL, "")); return if (UNKNOWN.matches(s)) "" else s }

    fun plan(title: String, artist: String): Plan {
        val t = cleanTitle(title); val a = cleanArtist(artist)
        val withArtist = mutableListOf<Pair<String, String>>(); val titleOnly = mutableListOf<String>()
        fun add(tt0: String, aa0: String) {
            val tt = squash(tt0); val aa = cleanArtist(aa0)
            if (tt.isNotEmpty() && aa.isNotEmpty() && withArtist.none { it.first.equals(tt, true) && it.second.equals(aa, true) }) withArtist += tt to aa
        }
        fun only(tt0: String) { val tt = squash(tt0); if (tt.isNotEmpty() && titleOnly.none { it.equals(tt, true) }) titleOnly += tt }
        val i = dashIndex(t)
        if (i > 0) { val left = t.substring(0, i).trim(); val right = t.substring(i + 1).trim(); add(right, left); add(right, a); only(right) }
        add(t, a)
        only(t)
        return Plan(withArtist, titleOnly)
    }

    fun norm(s: String?) = Normalizer.normalize((s ?: "").lowercase(), Normalizer.Form.NFKD)
        .replace(Regex("\\p{M}+"), "").replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
    fun sameTitle(a: String?, b: String?): Boolean {
        val x = norm(cleanTitle(a ?: "")); val y = norm(cleanTitle(b ?: ""))
        return x.isNotEmpty() && y.isNotEmpty() && (x == y || x.contains(y) || y.contains(x))
    }
    private fun close(a: Double, b: Long, tol: Int = 8) = a <= 0 || b <= 0 || abs(a - b) <= tol

    private const val LRCLIB = "https://lrclib.net/api"
    private val web: (String) -> String? = { Http.get(it) }
    private fun enc(s: String) = Http.enc(s)
    private fun has(o: JSONObject?) = o != null && (o.str("syncedLyrics") != null || o.str("plainLyrics") != null || o.optBoolean("instrumental"))
    private fun JSONObject.str(k: String) = optString(k).takeIf { has(k) && !isNull(k) && it.isNotBlank() }
    private fun pick(o: JSONObject) = LrcLib.Result(o.str("syncedLyrics"), o.str("plainLyrics"), o.optBoolean("instrumental"))
    private fun list(body: String?) = body?.let { b -> JSONArray(b).let { a -> (0 until a.length()).map { a.getJSONObject(it) } } } ?: emptyList()
    private val bySynced = compareBy<JSONObject> { if (it.str("syncedLyrics") != null) 0 else 1 }

    /** Lyrics following the plan. Network failures throw, so nothing is marked "not found" by mistake. */
    fun findLyrics(title: String, artist: String, durationSec: Long, get: (String) -> String? = web): LrcLib.Result? {
        val p = plan(title, artist)
        for ((t, a) in p.withArtist) {
            val exact = get("$LRCLIB/get?track_name=${enc(t)}&artist_name=${enc(a)}" + if (durationSec > 0) "&duration=$durationSec" else "")?.let(::JSONObject)
            if (has(exact)) return pick(exact!!)
            val best = list(get("$LRCLIB/search?track_name=${enc(t)}&artist_name=${enc(a)}"))
                .filter { has(it) && close(it.optDouble("duration", 0.0), durationSec) }.sortedWith(bySynced).firstOrNull()
            if (best != null) return pick(best)
        }
        // Title only: the uploader probably isn't the artist. Trust it only with a matching length (or an exact title when the length is unknown).
        for (t in p.titleOnly) {
            val best = list(get("$LRCLIB/search?q=${enc(t)}")).filter {
                val name = it.optString("trackName", it.optString("name"))
                has(it) && sameTitle(name, t) && (if (durationSec > 0) close(it.optDouble("duration", 0.0), durationSec, 5) else norm(name) == norm(t))
            }.sortedWith(bySynced).firstOrNull()
            if (best != null) return pick(best)
        }
        return null
    }

    private val VARIANT = Regex("""\b(remix|instrumental|karaoke|acoustic|live|edit|version|cover|sped up|slowed|8d)\b""", RegexOption.IGNORE_CASE)
    private val SIZE = Regex("""/\d+x\d+(bb)?\.(jpg|png)$""", RegexOption.IGNORE_CASE)

    /** Up to [limit] cover candidates (Apple Music, then Deezer), best first, one per album. */
    fun findArtwork(title: String, artist: String, durationSec: Long, limit: Int = 8, get: (String) -> String? = web): List<Cover> {
        val p = plan(title, artist)
        val want = cleanTitle(title)
        val scored = mutableListOf<Pair<Cover, Double>>()
        fun score(c: Cover, d: Double): Double =
            (if (norm(cleanTitle(c.title)) == norm(p.titleOnly.firstOrNull() ?: want)) 4.0 else 0.0) +
            (if (p.withArtist.any { norm(c.artist).contains(norm(it.second)) }) 2.0 else 0.0) +
            (if (durationSec > 0 && d > 0) max(0.0, 1 - abs(d - durationSec) / 10) else 0.0) -
            (if (VARIANT.containsMatchIn(c.title) && !VARIANT.containsMatchIn(want)) 3.0 else 0.0)
        fun push(c: Cover, d: Double) { if (c.url.isNotEmpty() && scored.none { it.first.url == c.url }) scored += c to score(c, d) }
        fun tryAll(term: String, accept: (String, String, Double) -> Boolean) {
            runCatching { get("https://itunes.apple.com/search?term=${enc(term)}&entity=song&limit=15") }.getOrNull()?.let { body ->
                val a = JSONObject(body).optJSONArray("results") ?: JSONArray()
                for (i in 0 until a.length()) {
                    val r = a.getJSONObject(i); val d = r.optDouble("trackTimeMillis", 0.0) / 1000
                    val small = r.optString("artworkUrl100")
                    if (small.isNotEmpty() && accept(r.optString("trackName"), r.optString("artistName"), d))
                        push(Cover(SIZE.replace(small) { m -> "/1200x1200bb.${m.groupValues[2]}" }, small.replace("100x100", "300x300"), r.optString("trackName"), r.optString("artistName"), r.str("collectionName"), "Apple Music"), d)
                }
            }
            runCatching { get("https://api.deezer.com/search?q=${enc(term)}&limit=15") }.getOrNull()?.let { body ->
                val a = JSONObject(body).optJSONArray("data") ?: JSONArray()
                for (i in 0 until a.length()) {
                    val r = a.getJSONObject(i); val al = r.optJSONObject("album") ?: continue
                    val d = r.optDouble("duration", 0.0); val ar = r.optJSONObject("artist")?.optString("name") ?: ""
                    if (accept(r.optString("title"), ar, d)) push(Cover(al.optString("cover_xl"), al.optString("cover_medium"), r.optString("title"), ar, al.str("title"), "Deezer"), d)
                }
            }
        }
        for ((t, a) in p.withArtist) {
            if (scored.size >= limit * 2) break
            tryAll("$a $t") { rt, ra, d -> sameTitle(rt, t) && (norm(ra).contains(norm(a)) || norm(a).contains(norm(ra)) || (durationSec > 0 && close(d, durationSec, 4))) }
        }
        for (t in p.titleOnly) {
            if (scored.size >= limit) break
            tryAll(t) { rt, _, d -> sameTitle(rt, t) && (if (durationSec > 0) close(d, durationSec, 5) else norm(rt) == norm(t)) }
        }
        val seen = HashSet<String>()
        return scored.sortedByDescending { it.second }.map { it.first }
            .filter { seen.add("${norm(it.album ?: it.title)}|${norm(it.artist).substringBefore(' ')}") }.take(limit)
    }
}
