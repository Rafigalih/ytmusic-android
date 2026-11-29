package com.example.ytmusic

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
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
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayInputStream

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { startKeepAlive() }

    private val blockedHosts = listOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "adservice.google.com", "pagead2.googlesyndication.com"
    )
    private val blockedPaths = listOf(
        "/pagead/", "/api/stats/ads", "/ptracking", "get_midroll", "ad_break"
    )

    // 1) Hapus data iklan dari respons YouTube sebelum dipakai pemutar
    // 2) Sembunyikan elemen iklan, mute & lewati iklan yang masih lolos
    private val adScript = """
        (function () {
          if (window.__ytAdBlock) return;
          window.__ytAdBlock = true;

          var KEYS = ['adPlacements', 'playerAds', 'adSlots', 'adBreakHeartbeatParams'];
          function strip(o) {
            if (!o || typeof o !== 'object') return o;
            for (var i = 0; i < KEYS.length; i++) {
              if (KEYS[i] in o) { try { delete o[KEYS[i]]; } catch (e) {} }
            }
            return o;
          }

          var origParse = JSON.parse;
          JSON.parse = function () {
            var r = origParse.apply(this, arguments);
            try {
              if (r && typeof r === 'object') {
                strip(r);
                if (r.playerResponse) strip(r.playerResponse);
              }
            } catch (e) {}
            return r;
          };

          var origFetch = window.fetch;
          window.fetch = function () {
            var args = arguments;
            return origFetch.apply(this, args).then(function (resp) {
              try {
                var url = (typeof args[0] === 'string') ? args[0] : ((args[0] && args[0].url) || '');
                if (url.indexOf('/youtubei/v1/player') !== -1 || url.indexOf('/youtubei/v1/next') !== -1) {
                  return resp.clone().json().then(function (j) {
                    strip(j);
                    return new Response(JSON.stringify(j), {
                      status: resp.status, statusText: resp.statusText, headers: resp.headers
                    });
                  }).catch(function () { return resp; });
                }
              } catch (e) {}
              return resp;
            });
          };

          var s = document.createElement('style');
          s.textContent =
            'ytmusic-mealbar-promo-renderer, ytmusic-statement-banner-renderer,' +
            ' ytmusic-popup-container ytmusic-mealbar-promo-renderer,' +
            ' .ytp-ad-overlay-container, .ytp-ad-module, .video-ads {display:none !important}';
          (document.head || document.documentElement).appendChild(s);

          var mutedByUs = false;
          setInterval(function () {
            var video = document.querySelector('video');
            if (!video) return;
            var isAd = document.querySelector('.ad-showing, .ytp-ad-player-overlay, .ytp-ad-text');
            if (isAd) {
              if (!video.muted) { video.muted = true; mutedByUs = true; }
              if (isFinite(video.duration) && video.duration > 0) video.currentTime = video.duration;
              var skip = document.querySelector('.ytp-ad-skip-button, .ytp-skip-ad-button, .ytp-ad-skip-button-modern');
              if (skip) skip.click();
            } else if (mutedByUs) {
              video.muted = false; mutedByUs = false;
            }
          }, 300);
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
            userAgentString = userAgentString.replace("; wv", "")
        }

        // Jalankan script SEBELUM halaman memuat apa pun (jika didukung WebView-nya)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(
                webView, adScript, setOf("https://music.youtube.com")
            )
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
                startActivity(Intent(Intent.ACTION_VIEW, request.url))
                return true
            }

            // Cadangan kalau document-start script tidak didukung
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                view.evaluateJavascript(adScript, null)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                view.evaluateJavascript(adScript, null)
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        })

        if (savedInstanceState == null) webView.loadUrl("https://music.youtube.com")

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

    override fun onDestroy() {
        stopService(Intent(this, KeepAliveService::class.java))
        webView.destroy()
        super.onDestroy()
    }
}
