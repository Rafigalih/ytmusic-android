package com.example.ytmusic

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { startKeepAlive() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebHolder.attach(this)
        (webView.parent as? ViewGroup)?.removeView(webView)
        setContentView(webView)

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
    }

    override fun onStart() {
        super.onStart()
        // Kalau pemutar dihentikan lewat tombol Stop di notifikasi, buat ulang
        if (!WebHolder.isAlive) recreate()
    }

    private fun startKeepAlive() {
        ContextCompat.startForegroundService(this, Intent(this, KeepAliveService::class.java))
    }

    override fun onDestroy() {
        // Sengaja TIDAK menghentikan service dan TIDAK menghancurkan WebView:
        // musik tetap jalan walau aplikasi ditutup. Hentikan lewat tombol Stop di notifikasi.
        (webView.parent as? ViewGroup)?.removeView(webView)
        WebHolder.detach(applicationContext)
        super.onDestroy()
    }
}
