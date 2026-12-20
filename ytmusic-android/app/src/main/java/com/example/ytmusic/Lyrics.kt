package com.example.ytmusic

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Mengambil lirik bertanda waktu (format LRC) dari LRCLIB (https://lrclib.net), layanan lirik gratis dan terbuka.
 * Yang dikirim hanya judul, nama artis, dan durasi lagu. Dijalankan di thread terpisah (jangan di thread utama).
 */
object LyricsFetcher {
    private const val BASE = "https://lrclib.net/api"
    private const val UA = "YTMusicAndroid/1.3 (https://github.com/Rafigalih/ytmusic-android)"

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun get(url: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 6000
            conn.readTimeout = 6000
            conn.setRequestProperty("User-Agent", UA)
            if (conn.responseCode != 200) null
            else conn.inputStream.bufferedReader().use { it.readText() }
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun firstArtist(a: String): String =
        a.split(",", "&", " feat.", " feat ", " ft.", " ft ", " x ", " X ", " dan ").first().trim()

    // "Judul (Official Video)" / "Judul - Remastered 2023" -> "Judul"
    private fun cleanTitle(t: String): String =
        t.replace(Regex("\\s*[(\\[].*?[)\\]]"), "").replace(Regex("\\s+-\\s+.*$"), "").trim()

    private fun syncedOf(body: String?): String? {
        if (body == null) return null
        return try {
            val s = JSONObject(body).optString("syncedLyrics", "")
            if (s.isBlank()) null else s
        } catch (_: Exception) {
            null
        }
    }

    /** @return teks LRC, atau "" kalau tidak ada lirik bertanda waktu. */
    fun fetch(title: String, artist: String, durationSec: Int): String {
        val a = firstArtist(artist)
        val clean = cleanTitle(title).ifBlank { title }

        // 1) pencocokan tepat
        val dur = if (durationSec > 0) "&duration=$durationSec" else ""
        syncedOf(get("$BASE/get?track_name=${enc(title)}&artist_name=${enc(a)}$dur"))?.let { return it }

        // 2) pencarian; pilih yang durasinya paling dekat (selisih maksimum 6 detik supaya tidak salah lagu)
        for (q in listOf("$clean $a", clean)) {
            val body = get("$BASE/search?q=${enc(q)}") ?: continue
            val arr = try { JSONArray(body) } catch (_: Exception) { continue }
            var best: String? = null
            var bestDiff = Double.MAX_VALUE
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val lrc = o.optString("syncedLyrics", "")
                if (lrc.isBlank() || o.optBoolean("instrumental", false)) continue
                val diff = if (durationSec > 0) Math.abs(o.optDouble("duration", 0.0) - durationSec) else 0.0
                if (durationSec > 0 && diff > 6.0) continue
                if (diff < bestDiff) {
                    bestDiff = diff
                    best = lrc
                }
            }
            if (best != null) return best
        }
        return ""
    }
}
