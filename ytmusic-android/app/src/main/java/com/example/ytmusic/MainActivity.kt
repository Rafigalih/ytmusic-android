package com.example.ytmusic

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.ByteArrayInputStream

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { startKeepAlive() }

    // Domain & path iklan yang diblokir di level request
    private val blockedHosts = listOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "adservice.google.com", "pagead2.googlesyndication.com"
    )
    private val blockedPaths = listOf(
        "/pagead/", "/api/stats/ads", "/ptracking", "get_midroll", "ad_break"
    )

    // Script yang disuntikkan: sembunyikan banner promo & lewati iklan audio/video
    private val adSkipJs = """
        (function () {
          if (window.__ytAdBlock) return;
          window.__ytAdBlock = true;
          var s = document.createElement('style');
          s.textContent = 'ytmusic-mealbar-promo-renderer, ytmusic-statement-banner-renderer,' +
            ' .ytp-ad-overlay-container, .ytp-ad-module {display:none !important}';
          document.head.appendChild(s);
          var mutedByUs = false;
          setInterval(function () {
            var player = document.querySelector('#movie_player');
            var video = document.querySelector('video');
            if (!video) return;
            var isAd = player && player.classList.contains('ad-showing');
            if (isAd) {
              if (!video.muted) { video.muted = true; mutedByUs = true; }
              if (isFinite(video.duration) && video.duration > 0) video.currentTime = video.duration;
              var skip = document.querySelector('.ytp-ad-skip-button, .ytp-skip-ad-button, .ytp-ad-skip-button-modern');
              if (skip) skip.click();
            } else if (mutedByUs) {
              video.muted = false; mutedByUs = false;
            }
          }, 500);
        })();
    """.trimIndent()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this)
        setContentView(webView)

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            // Hilangkan penanda WebView supaya login Google lebih mungkin diterima
            userAgentString = userAgentString.replace("; wv", "")
        }

        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {

            override fun shouldInterceptRequest(
                view: WebView, request: WebResourceRequest
            ): WebResourceResponse? {
                val url = request.url
                val host = url.host ?: ""
                val path = url.encodedPath ?: ""
                val blocked = blockedHosts.any { host.endsWith(it) } ||
                    blockedPaths.any { path.contains(it) }
                return if (blocked) {
                    WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                } else null
            }

            override fun shouldOverrideUrlLoading(
                view: WebView, request: WebResourceRequest
            ): Boolean {
                val host = request.url.host ?: ""
                val internal = host.endsWith("youtube.com") || host.endsWith("google.com") ||
                    host.endsWith("gstatic.com")
                if (internal) return false
                startActivity(Intent(Intent.ACTION_VIEW, request.url)) // buka di browser
                return true
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                view.evaluateJavascript(adSkipJs, null)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                view.evaluateJavascript(adSkipJs, null)
            }
        }

        // Tombol back: mundur di web dulu, baru keluar
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        })

        if (savedInstanceState == null) webView.loadUrl("https://music.youtube.com")

        // Izin notifikasi (Android 13+) dibutuhkan untuk service latar belakang
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startKeepAlive()
        }
    }

    private fun startKeepAlive() {
        ContextCompat.startForegroundService(this, Intent(this, KeepAliveService::class.java))
    }

    // Sengaja TIDAK memanggil webView.onPause() supaya musik tetap jalan saat layar mati
    override fun onDestroy() {
        stopService(Intent(this, KeepAliveService::class.java))
        webView.destroy()
        super.onDestroy()
    }
}
