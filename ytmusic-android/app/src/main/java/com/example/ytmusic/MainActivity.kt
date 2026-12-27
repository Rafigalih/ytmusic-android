package com.example.ytmusic

import android.Manifest
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import org.json.JSONTokener

class MainActivity : AppCompatActivity() {

    private class NavItem(val box: LinearLayout, val icon: ImageView, val label: TextView) {
        var color: Int = 0xFF909090.toInt()
        var anim: ValueAnimator? = null
    }

    private companion object {
        const val COLOR_ON = Color.WHITE
        const val COLOR_OFF = 0xFF909090.toInt()
        const val COLOR_BG = 0xFF0F0F0F.toInt()
        const val COLOR_RED = 0xFFFF0033.toInt()
        const val BAR_DP = 58            // tinggi bilah bawah (dp)
        // Gradien bilah bawah saat menimpa halaman (seperti Spotify): atas BENING -> bawah gelap.
        // Tepi atas sengaja 0x00 agar tidak ada sambungan/garis di tempat bilah mulai. Enam titik (0%..100%) menghasilkan
        // peralihan yang mulus. Nilai = kepekatan 0x00 (bening) .. 0xFF (pekat); naikkan untuk lebih gelap/terbaca.
        val BAR_ALPHAS = intArrayOf(0x00, 0x33, 0x8C, 0xCC, 0xE8, 0xF5)
    }

    private lateinit var root: FrameLayout
    private lateinit var contentBox: FrameLayout
    private lateinit var swipe: SwipeRefreshLayout
    private lateinit var webView: WebView
    private lateinit var barBox: LinearLayout
    private lateinit var divider: View
    private lateinit var bar: LinearLayout
    private lateinit var progress: View
    private var splash: View? = null
    private val items = ArrayList<NavItem>()
    private val handler = Handler(Looper.getMainLooper())
    private var active = 0
    private var navLockUntil = 0L
    private var keyboardUp = false
    private var playerOpen = false          // layar pemutar penuh terbuka -> bilah tidak menimpa halaman
    private var overlayAllowed = true       // jadi false bila mini player tidak mau naik (cadangan aman: bilah solid)
    private var playerOverlayAllowed = true // jadi false bila tab layar pemutar tertutup bilah (bilah solid hanya di layar pemutar)
    private var loadFinished = true
    private var searchTries = 0

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { startKeepAlive() }

    private val stopRefresh = Runnable { swipe.isRefreshing = false }

    // Sinkronkan ulang tab aktif setelah jendela kunci habis (kalau keadaan halaman beda dari tebakan)
    private val resync = Runnable { WebHolder.run("window.__ytResync && window.__ytResync();") }

    // Coba fokuskan kolom cari beberapa kali (situs kadang belum siap), lalu tampilkan keyboard
    private val searchRetry = object : Runnable {
        override fun run() {
            WebHolder.evaluate("window.__ytFocusSearch ? window.__ytFocusSearch() : 0") { r ->
                if (r == "1") {
                    showKeyboard()
                } else if (r == "2") {
                    // hasil pencarian sedang ditampilkan: tidak perlu keyboard
                } else if (++searchTries < 8) {
                    handler.postDelayed(this, 200)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        val fresh = !WebHolder.isAlive   // true = baru dibuka dingin: tampilkan layar pembuka

        webView = WebHolder.attach(this)
        (webView.parent as? ViewGroup)?.removeView(webView)

        // Tarik-untuk-segarkan (lingkaran berputar di atas, seperti aplikasi resmi)
        swipe = SwipeRefreshLayout(this)
        swipe.setColorSchemeColors(COLOR_RED)
        swipe.setProgressBackgroundColorSchemeColor(0xFF2A2A2A.toInt())
        swipe.setDistanceToTriggerSync((88 * d).toInt())   // sedikit lebih jauh supaya tidak salah picu
        swipe.setOnChildScrollUpCallback { _, _ -> !WebHolder.atTop }
        swipe.setOnRefreshListener { startRefresh() }
        swipe.addView(
            webView,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        // Area isi: halaman + (layar pembuka) + garis progres tipis di paling atas
        contentBox = FrameLayout(this)
        val content = contentBox
        content.addView(
            swipe,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        if (fresh) {
            val s = FrameLayout(this)
            s.setBackgroundColor(COLOR_BG)
            s.isClickable = true
            val logo = ImageView(this)
            logo.setImageResource(R.drawable.logo)
            logo.alpha = 0f
            logo.animate().alpha(1f).setDuration(300).start()
            s.addView(logo, FrameLayout.LayoutParams((140 * d).toInt(), (140 * d).toInt(), Gravity.CENTER))
            content.addView(
                s,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
            splash = s
            handler.postDelayed({ hideSplash() }, 6000) // jaring pengaman kalau jaringan lambat
        }
        progress = View(this)
        progress.setBackgroundColor(COLOR_RED)
        progress.pivotX = 0f
        progress.scaleX = 0f
        progress.alpha = 0f
        content.addView(
            progress,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (2.5f * d).toInt(), Gravity.TOP)
        )

        // Halaman memenuhi layar; bilah bawah ditaruh di atasnya (semi-transparan) sehingga isi halaman terlihat samar di baliknya
        root = FrameLayout(this)
        root.setBackgroundColor(COLOR_BG)
        root.addView(
            content,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        divider = View(this)
        divider.setBackgroundColor(0x33FFFFFF)
        bar = buildBar(d)
        barBox = LinearLayout(this)
        barBox.orientation = LinearLayout.VERTICAL
        barBox.addView(divider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))
        barBox.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (BAR_DP * d).toInt()))
        root.addView(
            barBox,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        )
        setContentView(root)
        applyBarMode()
        setActive(0, false)

        // Sembunyikan bilah bawah (dengan animasi halus) saat keyboard terbuka
        root.viewTreeObserver.addOnGlobalLayoutListener {
            val r = Rect()
            root.getWindowVisibleDisplayFrame(r)
            val h = root.rootView.height
            val keyboard = h - r.bottom > h * 0.15
            if (keyboard != keyboardUp) {
                keyboardUp = keyboard
                animateBar(!keyboard)
                applyBarMode()
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!WebHolder.isAlive) {
                    finish()
                    return
                }
                // Koleksi Lokal / menu kiri yang sedang terbuka ditutup dulu, baru mundur halaman
                WebHolder.evaluate("window.__ytBack ? (window.__ytBack() ? 1 : 0) : 0") { r ->
                    if (r == "1") return@evaluate
                    if (webView.canGoBack()) webView.goBack() else moveTaskToBack(true)
                }
            }
        })

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startKeepAlive()
        }

        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    // Dibuka dari notifikasi "Lanjutkan pemutaran?"
    private fun handleIntent(i: Intent?) {
        val it = i ?: return
        if (it.getBooleanExtra("ask_continue", false)) {
            it.removeExtra("ask_continue")
            showAskDialog()
        }
    }

    override fun onStart() {
        super.onStart()
        KeepAliveService.appVisible = true
        // Kalau pemutar dihentikan lewat tombol Stop di notifikasi, buat ulang
        if (!WebHolder.isAlive) {
            recreate()
            return
        }
        // Halaman yang MENGABARI kita (bukan kita yang bertanya tiap 700 md): hemat CPU dan tanpa jeda
        WebHolder.onNav = { s -> onNavFromPage(s) }
        WebHolder.onProgress = { p -> onLoadProgress(p) }
        WebHolder.onPageDone = {
            if (swipe.isRefreshing) {
                handler.removeCallbacks(stopRefresh)
                handler.postDelayed(stopRefresh, 250)
            }
            pushBarToPage()   // halaman baru dimuat: pasang ulang tinggi bilah
        }
        WebHolder.onPlayer = { open ->
            if (playerOpen != open) {
                playerOpen = open
                applyBarMode()
            }
        }
        WebHolder.onOverlayFail = {
            if (overlayAllowed) {
                overlayAllowed = false
                applyBarMode()
            }
        }
        WebHolder.onPlayerOverlayFail = {
            if (playerOverlayAllowed) {
                playerOverlayAllowed = false
                applyBarMode()
            }
        }
        WebHolder.onTick = { bar.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
        WebHolder.onLost = { restart -> if (restart) recreate() else finishAndRemoveTask() }
        WebHolder.run("window.__ytActive = true; window.__ytResync && window.__ytResync();")
        applyBarMode()
        handler.removeCallbacks(barSync)
        handler.postDelayed(barSync, 3000)
    }

    override fun onStop() {
        KeepAliveService.appVisible = false
        handler.removeCallbacks(searchRetry)
        handler.removeCallbacks(resync)
        handler.removeCallbacks(barSync)
        WebHolder.onNav = null
        WebHolder.onProgress = null
        WebHolder.onPageDone = null
        WebHolder.onTick = null
        WebHolder.onLost = null
        WebHolder.onPlayer = null
        WebHolder.onOverlayFail = null
        WebHolder.onPlayerOverlayFail = null
        // Di latar belakang tidak ada tampilan yang perlu dirapikan -> jeda pekerjaan UI di halaman (hemat baterai)
        WebHolder.run("window.__ytActive = false;")
        CookieManager.getInstance().flush()   // simpan sesi/cookie
        super.onStop()
    }

    // ---------- Bilah bawah ----------
    private fun buildBar(d: Float): LinearLayout {
        val b = LinearLayout(this)
        b.orientation = LinearLayout.HORIZONTAL
        items.clear()
        addItem(b, d, R.drawable.ic_nav_home, "Beranda") { onNavTap(0) }
        addItem(b, d, R.drawable.ic_nav_search, "Telusuri", {
            // Tahan lama: tampilkan info struktur halaman (untuk membantu menyesuaikan tampilan pencarian)
            bar.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            WebHolder.run("window.__ytDebugSearch && window.__ytDebugSearch();")
        }) { onNavTap(1) }
        addItem(b, d, R.drawable.ic_nav_library, "Koleksi") { onNavTap(2) }
        addItem(b, d, R.drawable.ic_nav_timer, timerLabel()) { showTimerDialog() }
        return b
    }

    private fun addItem(
        parent: LinearLayout, d: Float, iconRes: Int, label: String,
        onLong: (() -> Unit)? = null, onClick: () -> Unit
    ) {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.gravity = Gravity.CENTER
        // Efek riak saat disentuh + dibaca oleh pembaca layar
        val tv = TypedValue()
        if (theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true) && tv.resourceId != 0) {
            box.setBackgroundResource(tv.resourceId)
        }
        box.isClickable = true
        box.contentDescription = label
        val icon = ImageView(this)
        icon.setImageResource(iconRes)
        box.addView(icon, LinearLayout.LayoutParams((24 * d).toInt(), (24 * d).toInt()))
        val t = TextView(this)
        t.text = label
        t.textSize = 10f
        t.gravity = Gravity.CENTER
        t.setPadding(0, (2 * d).toInt(), 0, 0)
        box.addView(t)
        box.setOnClickListener { onClick() }
        if (onLong != null) box.setOnLongClickListener { onLong(); true }
        parent.addView(box, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        items.add(NavItem(box, icon, t))
    }

    private fun tint(ni: NavItem, c: Int) {
        ni.color = c
        ni.icon.setColorFilter(c)
        ni.label.setTextColor(c)
    }

    // Warna berpindah halus + ikon yang aktif sedikit membesar
    private fun paint(ni: NavItem, on: Boolean, animate: Boolean) {
        val to = if (on) COLOR_ON else COLOR_OFF
        val scale = if (on) 1.1f else 1f
        ni.anim?.cancel()
        if (!animate) {
            tint(ni, to)
            ni.icon.scaleX = scale
            ni.icon.scaleY = scale
            return
        }
        if (ni.color != to) {
            val a = ValueAnimator.ofArgb(ni.color, to)
            a.duration = 200
            a.addUpdateListener { v -> tint(ni, v.animatedValue as Int) }
            a.start()
            ni.anim = a
        }
        ni.icon.animate().scaleX(scale).scaleY(scale).setDuration(200).start()
    }

    private fun setActive(idx: Int, animate: Boolean = true) {
        active = idx
        for (i in 0 until items.size) {
            val on = if (i == 3) timerMinutes() > 0 else i == idx
            paint(items[i], on, animate)
        }
    }

    private fun animateBar(show: Boolean) {
        val d = resources.displayMetrics.density
        barBox.animate().cancel()
        if (show) {
            barBox.visibility = View.VISIBLE
            barBox.alpha = 0f
            barBox.translationY = 12 * d
            barBox.animate().alpha(1f).translationY(0f).setDuration(180).start()
        } else {
            barBox.animate().alpha(0f).translationY(12 * d).setDuration(120).withEndAction {
                if (keyboardUp) barBox.visibility = View.GONE
            }.start()
        }
    }

    // Bilah menimpa halaman (semi-transparan) kecuali saat layar pemutar penuh terbuka, keyboard muncul,
    // atau mini player gagal naik di atas bilah; pada kasus itu bilah solid dan halaman berhenti di atasnya.
    private fun overlayActive() = overlayAllowed && !keyboardUp && (!playerOpen || playerOverlayAllowed)

    private fun applyBarMode() {
        if (!::barBox.isInitialized) return
        val d = resources.displayMetrics.density
        val overlay = overlayActive()
        if (overlay) {
            // gradien tanpa garis pembatas; pembatas tetap menempati 1px (INVISIBLE) supaya tinggi bilah tidak berubah
            barBox.background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                IntArray(BAR_ALPHAS.size) { Color.argb(BAR_ALPHAS[it], 15, 15, 15) }
            )
            divider.visibility = View.INVISIBLE
        } else {
            barBox.setBackgroundColor(COLOR_BG)
            divider.visibility = View.VISIBLE
        }
        val lp = contentBox.layoutParams as FrameLayout.LayoutParams
        val margin = if (keyboardUp || overlay) 0 else ((BAR_DP * d).toInt() + 1)
        if (lp.bottomMargin != margin) {
            lp.bottomMargin = margin
            contentBox.layoutParams = lp
        }
        pushBarToPage()
    }

    // Jaring pengaman: kirim ulang tinggi bilah tiap 3 detik selama aplikasi terlihat (halaman bisa dimuat ulang / skrip dimulai
    // ulang tanpa sempat menerima nilainya, sehingga mini player tertinggal di bawah bilah)
    private val barSync = object : Runnable {
        override fun run() {
            pushBarToPage()
            handler.postDelayed(this, 3000)
        }
    }

    // Beri tahu halaman tinggi bilah (px CSS = dp) agar mini player dan panel kustom naik di atasnya
    private fun pushBarToPage() {
        val px = if (overlayActive()) BAR_DP else 0
        WebHolder.run("window.__ytSetBar && window.__ytSetBar($px);")
    }

    // Tab berubah dari sisi halaman (mis. pindah ke hasil pencarian, atau Koleksi ditutup dengan tombol Kembali)
    private fun onNavFromPage(s: String) {
        // Sesaat setelah ketukan pengguna, abaikan laporan halaman supaya sorotan tidak berkedip balik
        if (SystemClock.uptimeMillis() < navLockUntil) return
        val idx = when (s) {
            "library" -> 2
            "search" -> 1
            else -> 0
        }
        if (idx != active) setActive(idx)
    }

    private fun onNavTap(idx: Int) {
        val again = idx == active
        navLockUntil = SystemClock.uptimeMillis() + 900
        handler.removeCallbacks(searchRetry)
        bar.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        setActive(idx)
        when (idx) {
            0 -> goHome()
            1 -> {
                // Layar pencarian tersendiri (tidak lagi memakai kolom cari bawaan situs yang sering tampil rusak)
                WebHolder.evaluate("window.__ytSearchOpen ? (window.__ytSearchOpen() ? 1 : 0) : 0") { r ->
                    if (r != "1") tapTopBar("search")   // cadangan: cara lama bila layar pencarian tidak tersedia
                }
                focusSearch()
            }
            2 -> WebHolder.run("window.__ytlOpen && window.__ytlOpen();")
        }
        handler.removeCallbacks(resync)
        handler.postDelayed(resync, 1100)
    }

    private fun isHomeUrl(u: String?): Boolean {
        if (u == null) return false
        val uri = android.net.Uri.parse(u)
        if (uri.host != "music.youtube.com") return false
        val p = uri.path ?: ""
        return p == "" || p == "/"
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(webView.windowToken, 0)
    }

    // Beranda: kembali ke halaman Beranda yang SUDAH ada di riwayat (sebelum pencarian / lagu dibuka),
    // lewat mundur riwayat di dokumen yang sama, jadi musik tidak terputus dan isi Beranda kembali seperti semula.
    private fun goHome() {
        WebHolder.run("window.__ytSrForget && window.__ytSrForget(); window.__ytlClose && window.__ytlClose(); var a = document.activeElement; if (a && a.blur) a.blur();")
        hideKeyboard()
        if (!WebHolder.isAlive) return
        val list = webView.copyBackForwardList()
        val cur = list.currentIndex
        if (isHomeUrl(list.currentItem?.url)) {
            // Sudah di Beranda: gulir halus ke atas
            WebHolder.run("window.__ytScrollTop && window.__ytScrollTop();")
            return
        }
        val base = maxOf(WebHolder.docBaseIndex, 0)
        for (i in cur - 1 downTo base) {
            if (isHomeUrl(list.getItemAtIndex(i)?.url)) {
                webView.goBackOrForward(i - cur)
                return
            }
        }
        // Tidak ada Beranda di riwayat: ketuk logo / navigasi situs
        tapTopBar("home")
    }

    // Ketukan nyata pada tombol di bilah atas halaman (logo / ikon cari), supaya situs bereaksi seperti disentuh jari
    private fun tapTopBar(kind: String) {
        WebHolder.run("window.__ytlClose && window.__ytlClose();")
        WebHolder.evaluate("window.__rectOf ? window.__rectOf('$kind') : ''") { raw ->
            val s = try { JSONTokener(raw ?: "").nextValue() as? String } catch (_: Exception) { null }
            val p = s?.split(",")
            var done = false
            if (p != null && p.size >= 4) {
                try {
                    val d = resources.displayMetrics.density
                    val x = (p[0].toFloat() + p[2].toFloat() / 2f) * d
                    val y = (p[1].toFloat() + p[3].toFloat() / 2f) * d
                    syntheticTap(x, y)
                    done = true
                } catch (_: Exception) {
                }
            }
            if (!done) WebHolder.run("window.__ytFallback && window.__ytFallback('$kind');")
        }
    }

    private fun syntheticTap(x: Float, y: Float) {
        val down = SystemClock.uptimeMillis()
        val e1 = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x, y, 0)
        webView.dispatchTouchEvent(e1)
        e1.recycle()
        handler.postDelayed({
            val e2 = MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, 0)
            webView.dispatchTouchEvent(e2)
            e2.recycle()
        }, 60)
    }

    private fun focusSearch() {
        searchTries = 0
        handler.removeCallbacks(searchRetry)
        handler.postDelayed(searchRetry, 250)
    }

    private fun showKeyboard() {
        webView.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(webView, InputMethodManager.SHOW_IMPLICIT)
    }

    // ---------- Umpan balik muat halaman ----------
    private fun onLoadProgress(p: Int) {
        if (p < 100) {
            if (loadFinished) {            // muatan baru: mulai dari kiri lagi
                progress.animate().cancel()
                progress.scaleX = 0f
                loadFinished = false
            }
            progress.alpha = 1f
            progress.animate().scaleX(p / 100f).setDuration(150).start()
        } else {
            loadFinished = true
            progress.animate().scaleX(1f).setDuration(120).withEndAction {
                progress.animate().alpha(0f).setDuration(240).withEndAction { progress.scaleX = 0f }.start()
            }.start()
            hideSplash()
        }
    }

    private fun hideSplash() {
        val s = splash ?: return
        splash = null
        s.animate().alpha(0f).setDuration(280).withEndAction {
            (s.parent as? ViewGroup)?.removeView(s)
        }.start()
    }

    private fun startRefresh() {
        handler.removeCallbacks(stopRefresh)
        handler.postDelayed(stopRefresh, 8000)   // batas aman kalau halaman tidak kunjung selesai
        WebHolder.evaluate("window.__ytRefresh ? window.__ytRefresh() : 'none'") { r ->
            // Tanpa muat ulang (musik sedang main): putaran cukup singkat, tidak menggantung 1,2 detik
            if (r == null || !r.contains("reload")) {
                handler.removeCallbacks(stopRefresh)
                handler.postDelayed(stopRefresh, 700)
            }
        }
    }

    // ---------- Pengingat "Lanjutkan pemutaran?" ----------
    private fun timerMinutes(): Int =
        getSharedPreferences("ytm_settings", MODE_PRIVATE).getInt("ask_minutes", 0)

    private fun timerLabel(): String {
        val m = timerMinutes()
        return if (m > 0) "$m mnt" else "Timer"
    }

    private fun showTimerDialog() {
        val values = intArrayOf(0, 15, 30, 60)
        val names = arrayOf<CharSequence>("Mati", "15 menit", "30 menit", "60 menit")
        val found = values.indexOf(timerMinutes())
        val cur = if (found < 0) 0 else found
        AlertDialog.Builder(this)
            .setTitle("Tanya \"Lanjutkan pemutaran?\" setelah")
            .setSingleChoiceItems(names, cur) { dialog, which ->
                getSharedPreferences("ytm_settings", MODE_PRIVATE).edit()
                    .putInt("ask_minutes", values[which]).apply()
                items[3].label.text = timerLabel()
                items[3].box.contentDescription = timerLabel()
                setActive(active)
                dialog.dismiss()
                val msg = if (values[which] == 0) {
                    "Pengingat dimatikan"
                } else {
                    "Musik dijeda otomatis setelah ${values[which]} menit diputar terus-menerus"
                }
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun showAskDialog() {
        AlertDialog.Builder(this)
            .setTitle("Lanjutkan pemutaran?")
            .setMessage("Pemutaran dijeda otomatis karena musik sudah diputar cukup lama.")
            .setPositiveButton("Lanjutkan") { _, _ -> sendService(KeepAliveService.ACTION_CONTINUE) }
            .setNegativeButton("Tutup") { _, _ -> sendService(KeepAliveService.ACTION_DISMISS_ASK) }
            .show()
    }

    private fun sendService(action: String) {
        ContextCompat.startForegroundService(
            this, Intent(this, KeepAliveService::class.java).setAction(action)
        )
    }

    private fun startKeepAlive() {
        ContextCompat.startForegroundService(this, Intent(this, KeepAliveService::class.java))
    }

    override fun onDestroy() {
        // Sengaja TIDAK menghentikan service dan TIDAK menghancurkan WebView:
        // musik tetap jalan walau aplikasi ditutup. Hentikan lewat tombol Stop di notifikasi.
        handler.removeCallbacksAndMessages(null)
        WebHolder.onNav = null
        WebHolder.onProgress = null
        WebHolder.onPageDone = null
        WebHolder.onTick = null
        WebHolder.onLost = null
        WebHolder.onPlayer = null
        WebHolder.onOverlayFail = null
        WebHolder.onPlayerOverlayFail = null
        swipe.removeView(webView)
        WebHolder.detach(applicationContext)
        super.onDestroy()
    }
}
