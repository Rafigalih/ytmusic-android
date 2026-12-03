package com.example.ytmusic

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.File
import java.util.concurrent.Executors

/**
 * Musik Offline: putar file audio milikmu, dan cari/unduh musik berlisensi bebas
 * (Creative Commons) dari Internet Archive dan Jamendo.
 */
class OfflineActivity : AppCompatActivity() {

    private val io = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var tabCollection: TextView
    private lateinit var tabSearch: TextView
    private lateinit var collectionPane: LinearLayout
    private lateinit var searchPane: LinearLayout
    private lateinit var collectionList: ListView
    private lateinit var searchList: ListView
    private lateinit var collectionAdapter: RowAdapter
    private lateinit var searchAdapter: RowAdapter
    private lateinit var emptyView: TextView
    private lateinit var searchInput: EditText
    private lateinit var status: TextView
    private lateinit var srcArchive: TextView
    private lateinit var srcJamendo: TextView
    private lateinit var miniTitle: TextView
    private lateinit var miniPlay: TextView

    private var files: List<File> = emptyList()
    private var results: List<MusicSources.Item> = emptyList()
    private var source = "archive"

    private val audioExt = setOf("mp3", "m4a", "aac", "ogg", "opus", "wav", "flac")

    private val pickFiles =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) importFiles(uris)
        }

    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshCollection()
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            val t = PlayerState.currentTitle()
            miniTitle.text = if (t.isBlank()) "Belum ada lagu diputar" else t
            miniPlay.text = if (PlayerState.playing) "\u275A\u275A" else "\u25B6"
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()
        val bg = 0xFF121212.toInt()
        val muted = 0xFF9E9E9E.toInt()

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(bg)

        // ----- Header -----
        val header = LinearLayout(this)
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL
        header.setPadding(dp(6), dp(10), dp(12), dp(10))
        val back = TextView(this)
        back.text = "\u2190"
        back.setTextColor(Color.WHITE)
        back.textSize = 22f
        back.setPadding(dp(12), dp(4), dp(12), dp(4))
        back.setOnClickListener { finish() }
        val title = TextView(this)
        title.text = "Musik Offline"
        title.setTextColor(Color.WHITE)
        title.textSize = 19f
        header.addView(back)
        header.addView(title)
        root.addView(header)

        // ----- Tab -----
        val tabs = LinearLayout(this)
        tabs.orientation = LinearLayout.HORIZONTAL
        fun tab(label: String): TextView {
            val t = TextView(this)
            t.text = label
            t.textSize = 15f
            t.gravity = Gravity.CENTER
            t.setPadding(0, dp(12), 0, dp(12))
            t.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            return t
        }
        tabCollection = tab("Koleksi")
        tabSearch = tab("Cari musik")
        tabs.addView(tabCollection)
        tabs.addView(tabSearch)
        root.addView(tabs)

        // ----- Panel Koleksi -----
        collectionPane = LinearLayout(this)
        collectionPane.orientation = LinearLayout.VERTICAL
        val addBtn = TextView(this)
        addBtn.text = "+  Tambah file audio dari HP"
        addBtn.setTextColor(Color.BLACK)
        addBtn.textSize = 14f
        addBtn.gravity = Gravity.CENTER
        addBtn.setBackgroundColor(Color.WHITE)
        addBtn.setPadding(dp(16), dp(10), dp(16), dp(10))
        val addLp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        addLp.setMargins(dp(16), dp(8), dp(16), dp(8))
        addBtn.layoutParams = addLp
        addBtn.setOnClickListener { pickFiles.launch(arrayOf("audio/*")) }
        collectionPane.addView(addBtn)

        emptyView = TextView(this)
        emptyView.setTextColor(muted)
        emptyView.textSize = 14f
        emptyView.gravity = Gravity.CENTER
        emptyView.setPadding(dp(28), dp(40), dp(28), dp(40))
        emptyView.text = "Belum ada musik.\nTambahkan file audio milikmu, atau cari dan unduh musik bebas lisensi di tab \"Cari musik\"."
        collectionPane.addView(emptyView)

        collectionAdapter = RowAdapter(this)
        collectionList = ListView(this)
        collectionList.divider = null
        collectionList.adapter = collectionAdapter
        collectionList.setOnItemClickListener { _, _, pos, _ ->
            if (pos in files.indices) {
                MusicPlayerService.playList(this, files.map { it.absolutePath }, pos)
            }
        }
        collectionList.setOnItemLongClickListener { _, _, pos, _ ->
            if (pos in files.indices) confirmDelete(files[pos])
            true
        }
        collectionPane.addView(collectionList, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(collectionPane, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // ----- Panel Cari -----
        searchPane = LinearLayout(this)
        searchPane.orientation = LinearLayout.VERTICAL
        val srcRow = LinearLayout(this)
        srcRow.orientation = LinearLayout.HORIZONTAL
        srcRow.setPadding(dp(12), dp(8), dp(12), 0)
        fun srcBtn(label: String): TextView {
            val t = TextView(this)
            t.text = label
            t.textSize = 13f
            t.gravity = Gravity.CENTER
            t.setPadding(dp(14), dp(8), dp(14), dp(8))
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.setMargins(dp(4), 0, dp(4), 0)
            t.layoutParams = lp
            return t
        }
        srcArchive = srcBtn("Internet Archive")
        srcJamendo = srcBtn("Jamendo")
        srcArchive.setOnClickListener { source = "archive"; styleSources() }
        srcJamendo.setOnClickListener { source = "jamendo"; styleSources() }
        srcRow.addView(srcArchive)
        srcRow.addView(srcJamendo)
        searchPane.addView(srcRow)

        val inputRow = LinearLayout(this)
        inputRow.orientation = LinearLayout.HORIZONTAL
        inputRow.gravity = Gravity.CENTER_VERTICAL
        inputRow.setPadding(dp(16), dp(8), dp(16), dp(4))
        searchInput = EditText(this)
        searchInput.hint = "Cari lagu, artis, atau genre"
        searchInput.setHintTextColor(muted)
        searchInput.setTextColor(Color.WHITE)
        searchInput.setSingleLine(true)
        searchInput.imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        searchInput.setOnEditorActionListener { _, _, _ -> doSearch(); true }
        inputRow.addView(searchInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val go = TextView(this)
        go.text = "Cari"
        go.setTextColor(Color.BLACK)
        go.setBackgroundColor(Color.WHITE)
        go.setPadding(dp(16), dp(10), dp(16), dp(10))
        go.setOnClickListener { doSearch() }
        val goLp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        goLp.setMargins(dp(8), 0, 0, 0)
        inputRow.addView(go, goLp)
        searchPane.addView(inputRow)

        status = TextView(this)
        status.setTextColor(muted)
        status.textSize = 12f
        status.setPadding(dp(18), dp(2), dp(18), dp(6))
        status.text = "Hanya musik berlisensi bebas (Creative Commons / domain publik)."
        searchPane.addView(status)

        searchAdapter = RowAdapter(this)
        searchList = ListView(this)
        searchList.divider = null
        searchList.adapter = searchAdapter
        searchList.setOnItemClickListener { _, _, pos, _ ->
            val item = results.getOrNull(pos)
            if (item != null) {
                if (item.source == "jamendo") confirmDownload(item) else loadArchiveFiles(item)
            }
        }
        searchPane.addView(searchList, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(searchPane, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // ----- Mini player -----
        val mini = LinearLayout(this)
        mini.orientation = LinearLayout.HORIZONTAL
        mini.gravity = Gravity.CENTER_VERTICAL
        mini.setBackgroundColor(0xFF1E1E1E.toInt())
        mini.setPadding(dp(16), dp(6), dp(8), dp(6))
        miniTitle = TextView(this)
        miniTitle.setTextColor(Color.WHITE)
        miniTitle.textSize = 14f
        miniTitle.maxLines = 1
        miniTitle.ellipsize = TextUtils.TruncateAt.END
        mini.addView(miniTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        fun ctl(label: String, onClick: () -> Unit): TextView {
            val t = TextView(this)
            t.text = label
            t.setTextColor(Color.WHITE)
            t.textSize = 20f
            t.setPadding(dp(14), dp(8), dp(14), dp(8))
            t.setOnClickListener { onClick() }
            return t
        }
        mini.addView(ctl("\u23EE") { if (PlayerState.queue.isNotEmpty()) MusicPlayerService.send(this, MusicPlayerService.ACTION_PREV) })
        miniPlay = ctl("\u25B6") { if (PlayerState.queue.isNotEmpty()) MusicPlayerService.send(this, MusicPlayerService.ACTION_TOGGLE) }
        mini.addView(miniPlay)
        mini.addView(ctl("\u23ED") { if (PlayerState.queue.isNotEmpty()) MusicPlayerService.send(this, MusicPlayerService.ACTION_NEXT) })
        mini.addView(ctl("\u2715") { MusicPlayerService.send(this, MusicPlayerService.ACTION_STOP) })
        root.addView(mini)

        setContentView(root)

        tabCollection.setOnClickListener { showTab(true) }
        tabSearch.setOnClickListener { showTab(false) }
        styleSources()
        showTab(true)

        ContextCompat.registerReceiver(
            this, downloadReceiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    override fun onResume() {
        super.onResume()
        refreshCollection()
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    override fun onDestroy() {
        try { unregisterReceiver(downloadReceiver) } catch (_: Exception) { }
        io.shutdown()
        super.onDestroy()
    }

    // ---------- Tampilan ----------
    private fun showTab(collection: Boolean) {
        collectionPane.visibility = if (collection) View.VISIBLE else View.GONE
        searchPane.visibility = if (collection) View.GONE else View.VISIBLE
        tabCollection.setTextColor(if (collection) Color.WHITE else 0xFF777777.toInt())
        tabSearch.setTextColor(if (collection) 0xFF777777.toInt() else Color.WHITE)
        tabCollection.setBackgroundColor(if (collection) 0xFF262626.toInt() else 0xFF121212.toInt())
        tabSearch.setBackgroundColor(if (collection) 0xFF121212.toInt() else 0xFF262626.toInt())
        if (collection) refreshCollection()
    }

    private fun styleSources() {
        val on = source == "archive"
        srcArchive.setTextColor(if (on) Color.BLACK else Color.WHITE)
        srcArchive.setBackgroundColor(if (on) Color.WHITE else 0xFF2A2A2A.toInt())
        srcJamendo.setTextColor(if (!on) Color.BLACK else Color.WHITE)
        srcJamendo.setBackgroundColor(if (!on) Color.WHITE else 0xFF2A2A2A.toInt())
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    // ---------- Koleksi ----------
    private fun musicDir(): File {
        val ext = getExternalFilesDir(Environment.DIRECTORY_MUSIC)
        if (ext != null) {
            ext.mkdirs()
            return ext
        }
        val f = File(filesDir, "music")
        f.mkdirs()
        return f
    }

    private fun refreshCollection() {
        val list = musicDir().listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in audioExt }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
        files = list
        collectionAdapter.rows = list.map {
            Pair(it.nameWithoutExtension, formatSize(it.length()) + " \u2022 " + it.extension.uppercase())
        }
        collectionAdapter.notifyDataSetChanged()
        emptyView.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        collectionList.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun formatSize(bytes: Long): String {
        if (bytes <= 0) return ""
        val mb = bytes / 1048576.0
        return if (mb >= 1) String.format("%.1f MB", mb) else String.format("%d KB", bytes / 1024)
    }

    private fun sanitize(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\n\\r]"), "_").trim().take(120)

    private fun confirmDelete(f: File) {
        AlertDialog.Builder(this)
            .setTitle("Hapus lagu?")
            .setMessage(f.nameWithoutExtension)
            .setPositiveButton("Hapus") { _, _ ->
                if (f.delete()) toast("Dihapus") else toast("Gagal menghapus")
                refreshCollection()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun importFiles(uris: List<Uri>) {
        toast("Menyalin file...")
        io.execute {
            var n = 0
            for (u in uris) {
                try {
                    var name: String? = null
                    contentResolver.query(u, null, null, null, null)?.use { c ->
                        val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (i >= 0 && c.moveToFirst()) name = c.getString(i)
                    }
                    val dest = File(musicDir(), sanitize(name ?: ("audio_" + System.currentTimeMillis() + ".mp3")))
                    if (dest.exists()) continue
                    contentResolver.openInputStream(u)?.use { input ->
                        dest.outputStream().use { out -> input.copyTo(out) }
                    }
                    n++
                } catch (_: Exception) {
                }
            }
            runOnUiThread {
                toast("$n file ditambahkan")
                refreshCollection()
            }
        }
    }

    // ---------- Pencarian & unduhan ----------
    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(searchInput.windowToken, 0)
    }

    private fun doSearch() {
        val q = searchInput.text.toString().trim()
        if (q.isEmpty()) return
        hideKeyboard()
        status.text = "Mencari..."
        searchAdapter.rows = emptyList()
        searchAdapter.notifyDataSetChanged()
        val src = source
        io.execute {
            try {
                val res = if (src == "jamendo") {
                    if (MusicSources.JAMENDO_CLIENT_ID.isBlank()) {
                        throw IllegalStateException(
                            "Isi JAMENDO_CLIENT_ID di MusicSources.kt (gratis di developer.jamendo.com)"
                        )
                    }
                    MusicSources.searchJamendo(q, MusicSources.JAMENDO_CLIENT_ID)
                } else {
                    MusicSources.searchArchive(q)
                }
                runOnUiThread {
                    results = res
                    searchAdapter.rows = res.map {
                        Pair(
                            it.title,
                            listOf(it.artist, it.license).filter { s -> s.isNotBlank() }.joinToString(" \u2022 ")
                        )
                    }
                    searchAdapter.notifyDataSetChanged()
                    status.text = if (res.isEmpty()) "Tidak ada hasil." else "${res.size} hasil \u2022 ketuk untuk mengunduh"
                }
            } catch (e: Exception) {
                runOnUiThread { status.text = "Gagal: " + (e.message ?: e.javaClass.simpleName) }
            }
        }
    }

    private fun licenseNote(): String =
        "Periksa ketentuan lisensinya (misalnya NC = tidak untuk komersial, BY = wajib menyebut pembuat) " +
            "sebelum memakai di luar pemakaian pribadi."

    private fun confirmDownload(item: MusicSources.Item) {
        val url = item.downloadUrl ?: return
        AlertDialog.Builder(this)
            .setTitle(item.title)
            .setMessage(item.artist + "\nLisensi: " + item.license + "\n\n" + licenseNote())
            .setPositiveButton("Unduh") { _, _ ->
                val base = if (item.artist.isBlank()) item.title else item.artist + " - " + item.title
                enqueue(url, "$base.mp3", item.title)
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun loadArchiveFiles(item: MusicSources.Item) {
        status.text = "Memuat daftar file..."
        io.execute {
            try {
                val list = MusicSources.archiveFiles(item.id).take(60)
                runOnUiThread {
                    status.text = "${results.size} hasil \u2022 ketuk untuk mengunduh"
                    if (list.isEmpty()) {
                        toast("Tidak ada file MP3 di item ini")
                    } else {
                        showFileDialog(item, list)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { status.text = "Gagal: " + (e.message ?: e.javaClass.simpleName) }
            }
        }
    }

    private fun showFileDialog(item: MusicSources.Item, list: List<MusicSources.RemoteFile>) {
        val labels = Array<CharSequence>(list.size) { i ->
            val f = list[i]
            f.name.substringAfterLast('/') + if (f.sizeBytes > 0) "  (" + formatSize(f.sizeBytes) + ")" else ""
        }
        val checked = BooleanArray(list.size)
        AlertDialog.Builder(this)
            .setTitle(item.title + " \u2022 " + item.license)
            .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton("Unduh terpilih") { _, _ ->
                var n = 0
                for (i in list.indices) {
                    if (!checked[i]) continue
                    val base = list[i].name.substringAfterLast('/')
                    val name = if (item.artist.isBlank()) base else item.artist + " - " + base
                    enqueue(list[i].url, name, base)
                    n++
                }
                if (n == 0) toast("Belum ada file yang dipilih") else toast(licenseNote())
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun enqueue(url: String, fileName: String, title: String) {
        val dir = getExternalFilesDir(Environment.DIRECTORY_MUSIC)
        if (dir == null) {
            toast("Penyimpanan tidak tersedia")
            return
        }
        dir.mkdirs()
        val safe = sanitize(fileName)
        if (File(dir, safe).exists()) {
            toast("Sudah ada: $safe")
            return
        }
        try {
            val req = DownloadManager.Request(Uri.parse(url))
                .setTitle(title)
                .setDescription("Musik Offline")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalFilesDir(this, Environment.DIRECTORY_MUSIC, safe)
                .addRequestHeader("User-Agent", "MusicOffline/1.0 (Android)")
            (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
            toast("Mengunduh: $title")
        } catch (e: Exception) {
            toast("Gagal memulai unduhan: " + (e.message ?: ""))
        }
    }

    // ---------- Adapter baris ----------
    private class RowAdapter(private val ctx: Context) : BaseAdapter() {
        var rows: List<Pair<String, String>> = emptyList()

        override fun getCount(): Int = rows.size
        override fun getItem(position: Int): Any = rows[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val d = ctx.resources.displayMetrics.density
            val row = LinearLayout(ctx)
            row.orientation = LinearLayout.VERTICAL
            row.setPadding((16 * d).toInt(), (10 * d).toInt(), (16 * d).toInt(), (10 * d).toInt())
            val t = TextView(ctx)
            t.text = rows[position].first
            t.setTextColor(Color.WHITE)
            t.textSize = 15f
            t.maxLines = 2
            t.ellipsize = TextUtils.TruncateAt.END
            val s = TextView(ctx)
            s.text = rows[position].second
            s.setTextColor(0xFFAAAAAA.toInt())
            s.textSize = 12f
            s.maxLines = 1
            s.ellipsize = TextUtils.TruncateAt.END
            row.addView(t)
            row.addView(s)
            return row
        }
    }
}
