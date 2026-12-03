package com.example.ytmusic

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Sumber musik yang legal untuk diunduh: musik berlisensi Creative Commons / domain publik.
 *  - Internet Archive (tanpa kunci API)
 *  - Jamendo (butuh client_id gratis dari https://developer.jamendo.com)
 */
object MusicSources {

    // Isi dengan client_id Jamendo milikmu (gratis). Kosongkan kalau tidak dipakai.
    const val JAMENDO_CLIENT_ID = ""

    data class Item(
        val source: String,          // "archive" atau "jamendo"
        val id: String,
        val title: String,
        val artist: String,
        val license: String,
        val downloadUrl: String?     // langsung (Jamendo); null untuk Internet Archive (pilih file dulu)
    )

    data class RemoteFile(val name: String, val url: String, val sizeBytes: Long)

    private fun httpGet(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 25000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", "MusicOffline/1.0 (Android)")
        try {
            val code = c.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    private fun licenseLabel(url: String?): String {
        if (url.isNullOrBlank()) return "CC"
        val m = Regex("/licenses/([a-z\\-]+)/([0-9.]+)").find(url)
        if (m != null) return "CC " + m.groupValues[1].uppercase() + " " + m.groupValues[2]
        if (url.contains("publicdomain", ignoreCase = true)) return "Domain publik"
        return "CC"
    }

    private fun firstString(o: JSONObject, key: String): String {
        val v = o.opt(key) ?: return ""
        if (v == JSONObject.NULL) return ""
        if (v is JSONArray) return if (v.length() > 0) v.optString(0) else ""
        return v.toString()
    }

    /** Cari musik berlisensi Creative Commons di Internet Archive. */
    fun searchArchive(query: String): List<Item> {
        val q = "($query) AND mediatype:audio AND licenseurl:*creativecommons*"
        val url = "https://archive.org/advancedsearch.php?q=" + URLEncoder.encode(q, "UTF-8") +
            "&fl%5B%5D=identifier&fl%5B%5D=title&fl%5B%5D=creator&fl%5B%5D=licenseurl" +
            "&rows=30&page=1&output=json&sort%5B%5D=downloads+desc"
        val root = JSONObject(httpGet(url))
        val docs = root.getJSONObject("response").getJSONArray("docs")
        val out = ArrayList<Item>()
        for (i in 0 until docs.length()) {
            val d = docs.getJSONObject(i)
            val id = d.optString("identifier")
            if (id.isEmpty()) continue
            val title = firstString(d, "title").ifBlank { id }
            out.add(
                Item(
                    "archive", id, title, firstString(d, "creator"),
                    licenseLabel(firstString(d, "licenseurl")), null
                )
            )
        }
        return out
    }

    /** Daftar file MP3 dalam satu item Internet Archive. */
    fun archiveFiles(id: String): List<RemoteFile> {
        val encId = URLEncoder.encode(id, "UTF-8")
        val root = JSONObject(httpGet("https://archive.org/metadata/$encId"))
        val files = root.optJSONArray("files") ?: return emptyList()
        val out = ArrayList<RemoteFile>()
        for (i in 0 until files.length()) {
            val f = files.getJSONObject(i)
            val name = f.optString("name")
            if (!name.lowercase().endsWith(".mp3")) continue
            val encName = name.split("/").joinToString("/") {
                URLEncoder.encode(it, "UTF-8").replace("+", "%20")
            }
            out.add(
                RemoteFile(
                    name, "https://archive.org/download/$encId/$encName",
                    f.optString("size").toLongOrNull() ?: 0L
                )
            )
        }
        return out
    }

    /** Cari lagu Creative Commons yang boleh diunduh di Jamendo. */
    fun searchJamendo(query: String, clientId: String): List<Item> {
        val url = "https://api.jamendo.com/v3.0/tracks/?client_id=" + URLEncoder.encode(clientId, "UTF-8") +
            "&format=json&limit=30&audiodownload_allowed=true&order=popularity_total&search=" +
            URLEncoder.encode(query, "UTF-8")
        val root = JSONObject(httpGet(url))
        val headers = root.optJSONObject("headers")
        if (headers != null && headers.optString("status") != "success") {
            throw IOException(headers.optString("error_message").ifBlank { "Jamendo menolak permintaan" })
        }
        val results = root.optJSONArray("results") ?: return emptyList()
        val out = ArrayList<Item>()
        for (i in 0 until results.length()) {
            val r = results.getJSONObject(i)
            val dl = r.optString("audiodownload")
            if (dl.isBlank()) continue
            out.add(
                Item(
                    "jamendo", r.optString("id"), r.optString("name"), r.optString("artist_name"),
                    licenseLabel(r.optString("license_ccurl")), dl
                )
            )
        }
        return out
    }
}
