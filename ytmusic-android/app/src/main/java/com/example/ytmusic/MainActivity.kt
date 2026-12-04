package com.example.ytmusic

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.webkit.WebView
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

    private class NavItem(val box: LinearLayout, val icon: ImageView, val label: TextView)

    private lateinit var root: LinearLayout
    private lateinit var swipe: SwipeRefreshLayout
    private lateinit var webView: WebView
    private lateinit var divider: View
    private lateinit var bar: LinearLayout
    private val items = ArrayList<NavItem>()
    private val handler = Handler(Looper.getMainLooper())
    private var active = 0

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { startKeepAlive() }

    // Menyorot tab yang sedang aktif (Beranda / Telusuri / Koleksi)
    private val navPoll = object : Runnable {
        override fun run() {
            WebHolder.evaluate("window.__navState ? window.__navState() : 'home'") { raw ->
                val s = try { JSONTokener(raw ?: "").nextValue() as? String } catch (_: Exception) { null }
                val idx = when (s) {
                    "library" -> 2
                    "search" -> 1
                    else -> 0
                }
                if (idx != active) setActive(idx)
            }
            handler.postDelayed(this, 700)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density

        webView = WebHolder.attach(this)
        (webView.parent as? ViewGroup)?.removeView(webView)

        // Tarik-untuk-segarkan (lingkaran berputar di atas, seperti aplikasi resmi)
        swipe = SwipeRefreshLayout(this)
        swipe.setColorSchemeColors(0xFFFF0033.toInt())
        swipe.setProgressBackgroundColorSchemeColor(0xFF2A2A2A.toInt())
        swipe.setOnChildScrollUpCallback { _, _ -> !WebHolder.atTop }
        swipe.setOnRefreshListener {
            WebHolder.run("window.__ytRefresh && window.__ytRefresh();")
            handler.postDelayed({ swipe.isRefreshing = false }, 1200)
        }
        swipe.addView(
            webView,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(0xFF0F0F0F.toInt())
        root.addView(swipe, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        divider = View(this)
        divider.setBackgroundColor(0xFF2A2A2A.toInt())
        root.addView(divider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))

        bar = buildBar(d)
        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (58 * d).toInt()))
        setContentView(root)
        setActive(0)

        // Sembunyikan bilah bawah saat keyboard terbuka
        root.viewTreeObserver.addOnGlobalLayoutListener {
            val r = Rect()
            root.getWindowVisibleDisplayFrame(r)
            val h = root.rootView.height
            val keyboard = h - r.bottom > h * 0.15
            bar.visibility = if (keyboard) View.GONE else View.VISIBLE
            divider.visibility = if (keyboard) View.GONE else View.VISIBLE
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Kalau halaman Koleksi Lokal sedang terbuka, tutup itu dulu
                WebHolder.evaluate("window.__ytlClose ? (window.__ytlClose() ? 1 : 0) : 0") { r ->
                    if (r == "1") return@evaluate
                    if (webView.canGoBack()) webView.goBack() else finish()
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
        handler.removeCallbacks(navPoll)
        handler.post(navPoll)
    }

    override fun onStop() {
        KeepAliveService.appVisible = false
        handler.removeCallbacks(navPoll)
        super.onStop()
    }

    // ---------- Bilah bawah ----------
    private fun buildBar(d: Float): LinearLayout {
        val b = LinearLayout(this)
        b.orientation = LinearLayout.HORIZONTAL
        b.setBackgroundColor(0xFF0F0F0F.toInt())
        items.clear()
        addItem(b, d, R.drawable.ic_nav_home, "Beranda") { onNavTap(0) }
        addItem(b, d, R.drawable.ic_nav_search, "Telusuri") { onNavTap(1) }
        addItem(b, d, R.drawable.ic_nav_library, "Koleksi") { onNavTap(2) }
        addItem(b, d, R.drawable.ic_nav_timer, timerLabel()) { showTimerDialog() }
        return b
    }

    private fun addItem(parent: LinearLayout, d: Float, iconRes: Int, label: String, onClick: () -> Unit) {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.gravity = Gravity.CENTER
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
        parent.addView(box, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        items.add(NavItem(box, icon, t))
    }

    private fun setActive(idx: Int) {
        active = idx
        for (i in 0 until items.size) {
            val on = if (i == 3) timerMinutes() > 0 else i == idx
            val c = if (on) Color.WHITE else 0xFF909090.toInt()
            items[i].icon.setColorFilter(c)
            items[i].label.setTextColor(c)
        }
    }

    private fun onNavTap(idx: Int) {
        setActive(idx)
        when (idx) {
            0 -> tapTopBar("home")
            1 -> {
                tapTopBar("search")
                handler.postDelayed({ showKeyboard() }, 350)
            }
            2 -> WebHolder.run("window.__ytlOpen && window.__ytlOpen();")
        }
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

    private fun showKeyboard() {
        webView.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(webView, InputMethodManager.SHOW_IMPLICIT)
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
        swipe.removeView(webView)
        WebHolder.detach(applicationContext)
        super.onDestroy()
    }
}
