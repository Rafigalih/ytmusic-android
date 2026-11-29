package com.example.ytmusic

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayInputStream

/** Menyimpan satu WebView yang tetap hidup walau Activity ditutup (selama service berjalan). */
object WebHolder {

    private const val START_URL = "https://music.youtube.com"

    // true  = semua lagu diputar sebagai audio saja (bisa jalan di latar belakang)
    // false = klip video tetap tampil, tapi akan terjeda saat aplikasi di latar belakang
    private const val AUDIO_ONLY = true

    private var webView: WebView? = null
    private var wrapper: MutableContextWrapper? = null

    val isAlive: Boolean get() = webView != null

    private val blockedHosts = listOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "adservice.google.com", "pagead2.googlesyndication.com"
    )
    private val blockedPaths = listOf(
        "/pagead/", "/api/stats/ads", "/ptracking", "get_midroll", "ad_break"
    )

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
                    try {
                      var th = j && j.videoDetails && j.videoDetails.thumbnail && j.videoDetails.thumbnail.thumbnails;
                      if (th && th.length) window.__ytCover = th[th.length - 1].url;
                    } catch (e) {}
                    try {
                      var sd = j && j.streamingData;
                      if (window.__AUDIO_ONLY && sd && sd.adaptiveFormats) {
                        var aud = sd.adaptiveFormats.filter(function (f) {
                          return f.mimeType && f.mimeType.indexOf('audio/') === 0;
                        });
                        if (aud.length) {
                          sd.adaptiveFormats = aud;
                          if (sd.formats) sd.formats = [];
                        }
                      }
                    } catch (e) {}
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
            ' .ytp-ad-overlay-container, .ytp-ad-module, .video-ads,' +
            ' ytmusic-nav-bar .sign-in-link, ytmusic-nav-bar a[href*="ServiceLogin"] {display:none !important}';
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

    // Supaya halaman mengira selalu "terlihat" (tidak menjeda saat di latar belakang)
    // + cadangan: kalau lagu selesai dan tidak lanjut sendiri, tekan tombol Next
    private val bgScript = """
        (function () {
          if (window.__ytBg) return;
          window.__ytBg = true;
          try {
            Object.defineProperty(document, 'hidden', { get: function () { return false; }, configurable: true });
            Object.defineProperty(document, 'visibilityState', { get: function () { return 'visible'; }, configurable: true });
          } catch (e) {}
          var stop = function (e) { e.stopImmediatePropagation(); };
          document.addEventListener('visibilitychange', stop, true);
          window.addEventListener('visibilitychange', stop, true);

          document.addEventListener('ended', function (e) {
            if (!e.target || e.target.tagName !== 'VIDEO') return;
            setTimeout(function () {
              var v = document.querySelector('video');
              if (v && (v.ended || (v.paused && v.duration && v.currentTime >= v.duration - 1))) {
                var n = document.querySelector('.next-button');
                if (n) n.click();
              }
            }, 2500);
          }, true);
          // Mode audio: tampilkan sampul lagu di area video yang kosong
          setInterval(function () {
            if (!window.__AUDIO_ONLY) return;
            var v = document.querySelector('video');
            if (!v) return;
            var img = document.querySelector('ytmusic-player-bar img.image');
            var url = (img && img.src) ? img.src : (window.__ytCover || '');
            if (!url) return;
            url = url.replace(/=w\d+-h\d+[^&?]*/, '=w720-h720-l90-rj');
            if (v.getAttribute('poster') !== url) v.setAttribute('poster', url);
            v.style.objectFit = 'contain';
          }, 700);
        })();
    """.trimIndent()

    private val pageScript = "window.__AUDIO_ONLY = $AUDIO_ONLY;\n" + adScript + "\n" + bgScript

    /** Ambil WebView (buat kalau belum ada) dan pasangkan ke Activity. */
    fun attach(activity: Context): WebView {
        val existing = webView
        if (existing != null) {
            wrapper?.baseContext = activity
            return existing
        }
        val w = MutableContextWrapper(activity)
        val wv = WebView(w)
        wrapper = w
        webView = wv
        configure(wv)
        wv.loadUrl(START_URL)
        return wv
    }

    /** Lepas dari Activity supaya tidak bocor memori, tapi WebView tetap hidup. */
    fun detach(appContext: Context) {
        wrapper?.baseContext = appContext
    }

    fun run(js: String) {
        val wv = webView ?: return
        wv.post { wv.evaluateJavascript(js, null) }
    }

    fun evaluate(js: String, cb: (String?) -> Unit) {
        val wv = webView ?: return
        wv.post { wv.evaluateJavascript(js) { cb(it) } }
    }

    fun destroy() {
        webView?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            it.destroy()
        }
        webView = null
        wrapper = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configure(wv: WebView) {
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(wv, true)
        }

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            userAgentString = userAgentString.replace("; wv", "")
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(wv, pageScript, setOf(START_URL))
        }

        wv.webChromeClient = WebChromeClient()
        wv.webViewClient = object : WebViewClient() {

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
                if (host == "accounts.google.com") return true // blokir halaman login
                val internal = host.endsWith("youtube.com") || host.endsWith("google.com") ||
                    host.endsWith("gstatic.com")
                if (internal) return false
                view.context.startActivity(
                    Intent(Intent.ACTION_VIEW, request.url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                return true
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                view.evaluateJavascript(pageScript, null)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                view.evaluateJavascript(pageScript, null)
            }
        }
    }
}
