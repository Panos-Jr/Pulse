package dev.pulse.player.download

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

object Http {
    private const val UA = "Pulse/1.0 (https://github.com/your-name/pulse)"

    class HttpError(val code: Int, url: String) : IOException("HTTP $code for $url")

    /**
     * Returns the body, or null on 404. Retries network errors, 429 and 5xx with backoff
     * (mobile networks drop requests a lot, especially in long batches).
     */
    fun get(url: String, userAgent: String = UA, attempts: Int = 3): String? {
        var last: IOException? = null
        repeat(attempts) { i ->
            if (i > 0) Thread.sleep(1000L * (1 shl (i - 1)) + (0..400).random())   // 1s, 2s (+ jitter)
            try {
                return once(url, userAgent)
            } catch (e: HttpError) {
                if (e.code != 429 && e.code < 500) throw e
                last = e
            } catch (e: IOException) {
                last = e
            }
        }
        throw last ?: IOException("Request failed: $url")
    }

    private fun once(url: String, userAgent: String): String? {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 20_000
        conn.setRequestProperty("User-Agent", userAgent)
        conn.setRequestProperty("Accept-Language", "en")
        try {
            val code = conn.responseCode
            if (code == 404) return null
            if (code !in 200..299) throw HttpError(code, url)
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}
