package com.example.ytmusic

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.io.ByteArrayInputStream

/** Menyimpan satu WebView yang tetap hidup walau Activity ditutup (selama service berjalan). */
object WebHolder {

    private const val START_URL = "https://music.youtube.com"

    // true  = semua lagu diputar sebagai audio saja (bisa jalan di latar belakang)
    // false = klip video tetap tampil, tapi akan terjeda saat aplikasi di latar belakang
    private const val AUDIO_ONLY = true

    private var webView: WebView? = null
    private var wrapper: MutableContextWrapper? = null
    private var docStartInjected = false

    private val main = Handler(Looper.getMainLooper())

    val isAlive: Boolean get() = webView != null

    // true = halaman ada di paling atas (tarik-untuk-segarkan boleh aktif); diisi script halaman
    @Volatile var atTop: Boolean = true

    // Indeks riwayat tempat dokumen terakhir dimuat penuh. Mundur melewati batas ini berarti
    // memuat ulang situs (musik putus), jadi navigasi Beranda tidak boleh melewatinya.
    @Volatile var docBaseIndex: Int = 0
    private var pendingFullLoad = true

    // Callback ke Activity. Diisi di onStart dan DILEPAS di onStop supaya Activity tidak bocor.
    @Volatile var onNav: ((String) -> Unit)? = null          // tab aktif berubah: home / search / library
    @Volatile var onProgress: ((Int) -> Unit)? = null        // 0..100 progres muat halaman
    @Volatile var onPageDone: (() -> Unit)? = null           // halaman selesai dimuat
    @Volatile var onTick: (() -> Unit)? = null               // getaran halus untuk interaksi di halaman
    @Volatile var onLost: ((Boolean) -> Unit)? = null        // WebView hilang; true = buat ulang, false = tutup
    @Volatile var onPlayer: ((Boolean) -> Unit)? = null      // layar pemutar (/watch) terbuka / tertutup
    @Volatile var onOverlayFail: (() -> Unit)? = null        // mini player tidak mau naik di atas bilah bawah transparan
    @Volatile var onPlayerOverlayFail: (() -> Unit)? = null  // tab di layar pemutar tertutup bilah (bilah solid hanya di layar pemutar)

    class ScrollBridge {
        @JavascriptInterface
        fun setAtTop(v: Boolean) {
            WebHolder.atTop = v
        }

        @JavascriptInterface
        fun setNav(s: String) {
            WebHolder.main.post { WebHolder.onNav?.invoke(s) }
        }

        @JavascriptInterface
        fun setPlayer(open: Boolean) {
            WebHolder.main.post { WebHolder.onPlayer?.invoke(open) }
        }

        @JavascriptInterface
        fun playerOverlayFail() {
            WebHolder.main.post { WebHolder.onPlayerOverlayFail?.invoke() }
        }

        @JavascriptInterface
        fun overlayFail() {
            WebHolder.main.post { WebHolder.onOverlayFail?.invoke() }
        }

        // Bagikan lagu lewat menu berbagi Android (tombol bagikan di mode lirik)
        @JavascriptInterface
        fun share(text: String) {
            WebHolder.main.post {
                try {
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                    val chooser = Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    WebHolder.webView?.context?.startActivity(chooser)
                } catch (_: Exception) {
                }
            }
        }

        @JavascriptInterface
        fun tick() {
            WebHolder.main.post { WebHolder.onTick?.invoke() }
        }

        // Lirik bertanda waktu: diunduh di sini (bukan oleh halaman) supaya tidak terhalang aturan keamanan situs.
        @JavascriptInterface
        fun fetchLyrics(reqId: String, title: String, artist: String, durationSec: Int) {
            Thread {
                val lrc = try { LyricsFetcher.fetch(title, artist, durationSec) } catch (_: Throwable) { "" }
                WebHolder.run(
                    "window.__ytLyrDone && window.__ytLyrDone(" +
                        JSONObject.quote(reqId) + "," + JSONObject.quote(lrc) + ");"
                )
            }.start()
        }
    }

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
          var stripped = false;
          function strip(o) {
            if (!o || typeof o !== 'object') return o;
            for (var i = 0; i < KEYS.length; i++) {
              if (KEYS[i] in o) { try { delete o[KEYS[i]]; stripped = true; } catch (e) {} }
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
            var p = origFetch.apply(this, args);
            var url = '';
            try { url = (typeof args[0] === 'string') ? args[0] : ((args[0] && args[0].url) || ''); } catch (e) {}
            if (url.indexOf('/youtubei/v1/player') === -1 && url.indexOf('/youtubei/v1/next') === -1) return p;
            return p.then(function (resp) {
              try {
                return resp.clone().json().then(function (j) {
                  stripped = false;
                  strip(j);
                  var changed = stripped;
                  try {
                    var th = j && j.videoDetails && j.videoDetails.thumbnail && j.videoDetails.thumbnail.thumbnails;
                    if (th && th.length) window.__ytCover = th[th.length - 1].url;
                  } catch (e) {}
                  try {
                    var vd = j && j.videoDetails;
                    var sd = j && j.streamingData;
                    if (vd && vd.videoId) {
                      window.__ytVideoId = vd.videoId;
                      // lagu berganti: penanda "difilter" milik lagu sebelumnya tidak boleh terbawa
                      // (dulu bisa memicu muat ulang lagu LAIN dan membuat musik mulai dari awal)
                      if (window.__ytFiltered !== vd.videoId) window.__ytFiltered = null;
                    }
                    var skipIds = [];
                    try { skipIds = JSON.parse(localStorage.getItem('yt_nofilter') || '[]'); } catch (e2) {}
                    var isClip = vd && typeof vd.musicVideoType === 'string' &&
                                 vd.musicVideoType !== 'MUSIC_VIDEO_TYPE_ATV';
                    if (window.__AUDIO_ONLY && isClip && sd && sd.adaptiveFormats &&
                        skipIds.indexOf(vd.videoId) < 0) {
                      var aud = sd.adaptiveFormats.filter(function (f) {
                        return f.mimeType && f.mimeType.indexOf('audio/') === 0;
                      });
                      if (aud.length) {
                        sd.adaptiveFormats = aud;
                        if (sd.formats) sd.formats = [];
                        window.__ytFiltered = vd.videoId;
                        changed = true;
                      }
                    }
                  } catch (e) {}
                  // Tidak ada yang diubah (mis. respons /next yang besar): kembalikan aslinya,
                  // tidak perlu serialisasi ulang di thread utama.
                  if (!changed) return resp;
                  return new Response(JSON.stringify(j), {
                    status: resp.status, statusText: resp.statusText, headers: resp.headers
                  });
                }).catch(function () { return resp; });
              } catch (e) {}
              return resp;
            });
          };

          var s = document.createElement('style');
          s.textContent =
            'ytmusic-mealbar-promo-renderer, ytmusic-statement-banner-renderer,' +
            ' ytmusic-popup-container ytmusic-mealbar-promo-renderer,' +
            ' .ytp-ad-overlay-container, .ytp-ad-module, .video-ads,' +
            ' ytmusic-nav-bar .sign-in-link, ytmusic-nav-bar a[href*="ServiceLogin"],' +
            ' ytmusic-nav-bar ytmusic-settings-button {display:none !important}';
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
          }, 400);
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
          // Ketuk mini player untuk membuka layar pemutar: situs memuat ulang lagu dari 0:00 (lalu kadang
          // berhenti di 0:01). Posisi dicatat sebelum ketukan; kalau lagu YANG SAMA melompat ke awal dalam
          // 10 detik, posisinya dikembalikan dan pemutaran dilanjutkan bila tadinya sedang main.
          var resume = null;
          var watchTimer = null;
          function barTitle() {
            var te = document.querySelector('ytmusic-player-bar .title');
            return te ? (te.textContent || '').trim() : '';
          }
          function fmt(t) {
            t = Math.floor(t);
            var m = Math.floor(t / 60), s = t % 60;
            return m + ':' + (s < 10 ? '0' : '') + s;
          }
          function tapOnMiniPlayer(ev) {
            var path = ev.composedPath ? ev.composedPath() : [ev.target];
            var inBar = false, onButton = false;
            for (var i = 0; i < path.length; i++) {
              var n = path[i];
              if (!n || !n.tagName) continue;
              var tg = n.tagName;
              if (tg === 'YTMUSIC-PLAYER-BAR') inBar = true;
              if (tg === 'BUTTON' || tg === 'YT-ICON-BUTTON' || tg === 'TP-YT-PAPER-ICON-BUTTON' ||
                  tg === 'TP-YT-PAPER-SLIDER' || tg === 'YTMUSIC-PLAY-PAUSE-BUTTON') onButton = true;
              if (n.classList && (n.classList.contains('next-button') || n.classList.contains('previous-button') ||
                  n.classList.contains('play-pause-button'))) onButton = true;
            }
            return inBar && !onButton;
          }
          function armResume(ev) {
            if (!tapOnMiniPlayer(ev)) return;
            var v = document.querySelector('video');
            if (!v || !isFinite(v.currentTime) || v.currentTime < 10) return;
            if (resume && Date.now() - resume.armedAt < 1500) return;   // sentuh + klik = satu ketukan
            resume = {
              t: v.currentTime, playing: !v.paused, id: window.__ytVideoId || '', title: barTitle(),
              armedAt: Date.now(), until: Date.now() + 10000, tries: 0, restored: 0
            };
            if (!watchTimer) watchTimer = setInterval(watchResume, 200);
          }
          function stopResume() {
            resume = null;
            if (watchTimer) { clearInterval(watchTimer); watchTimer = null; }
          }
          function watchResume() {
            if (!resume) { stopResume(); return; }
            var now = Date.now();
            if (now > resume.until) { stopResume(); return; }
            var v = document.querySelector('video');
            if (!v) return;
            // lagu lain (diganti pengguna / otomatis) -> batal
            if (resume.id && window.__ytVideoId && window.__ytVideoId !== resume.id) { stopResume(); return; }
            var ttl = barTitle();
            if (resume.title && ttl && ttl !== resume.title) { stopResume(); return; }
            var ct = v.currentTime || 0;
            if (ct < 8 && ct + 5 < resume.t && resume.tries < 4) {
              resume.tries++;
              resume.restored = now;
              resume.until = Math.max(resume.until, now + 4000);
              try { v.currentTime = resume.t; } catch (e) {}
              try { if (window.__ytToast) window.__ytToast('Melanjutkan dari ' + fmt(resume.t)); } catch (e) {}
            }
            // setelah dipulihkan, pastikan tidak tertahan dalam keadaan jeda
            if (resume.restored && resume.playing && v.paused && now - resume.restored > 250) {
              try { v.play(); } catch (e) {}
            }
          }
          document.addEventListener('touchstart', armResume, { capture: true, passive: true });
          document.addEventListener('click', armResume, true);

          // Mode audio: tampilkan sampul lagu di area video yang kosong
          // (hanya perlu saat aplikasi terlihat; di latar belakang dilewati supaya hemat baterai)
          setInterval(function () {
            if (!window.__AUDIO_ONLY || window.__ytActive === false) return;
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

    // Menu kiri bersih, "Koleksi" jadi koleksi lokal, dan perbaikan otomatis kalau klip gagal diputar
    private val localScript = """
        (function () {
          if (window.__ytLocal) return;
          window.__ytLocal = true;

          function active() { return window.__ytActive !== false; }
          function kickNav() { setTimeout(function () { if (window.__ytPushNav) window.__ytPushNav(); }, 30); }
          function tick() { try { AndroidBridge.tick(); } catch (e) {} }

          // Jeda semua pemeriksaan berkala saat kolom teks sedang dipakai mengetik
          window.__ytTyping = false;
          window.__ytTypingAt = 0;
          function isField(el) {
            return el && (el.tagName === 'INPUT' || el.tagName === 'TEXTAREA' || el.isContentEditable);
          }
          function srcOf(ev) { return (ev.composedPath && ev.composedPath()[0]) || ev.target; }
          document.addEventListener('focusin', function (ev) {
            if (isField(srcOf(ev))) { window.__ytTyping = true; window.__ytTypingAt = Date.now(); }
          }, true);
          document.addEventListener('focusout', function (ev) {
            if (isField(srcOf(ev))) window.__ytTyping = false;
          }, true);
          document.addEventListener('input', function (ev) {
            if (isField(srcOf(ev))) { window.__ytTyping = true; window.__ytTypingAt = Date.now(); }
          }, true);
          function isTyping() {
            return window.__ytTyping && (Date.now() - window.__ytTypingAt < 20000);
          }

          var KEY = 'yt_local_collection';
          function load() { try { return JSON.parse(localStorage.getItem(KEY) || '[]'); } catch (e) { return []; } }
          function store(l) { try { localStorage.setItem(KEY, JSON.stringify(l)); } catch (e) {} }
          function isSaved(id) { return load().some(function (x) { return x.id === id; }); }

          // --- penyembuhan: kalau klip yang difilter gagal, muat ulang tanpa filter ---
          var healing = false;
          function heal() {
            var id = window.__ytFiltered;
            if (!id || healing) return;
            healing = true;
            try {
              var l = JSON.parse(localStorage.getItem('yt_nofilter') || '[]');
              if (l.indexOf(id) < 0) {
                l.push(id);
                localStorage.setItem('yt_nofilter', JSON.stringify(l.slice(-200)));
                location.href = 'https://music.youtube.com/watch?v=' + id;
              }
            } catch (e) {}
          }
          var RE_ERR = /tidak didukung|Terjadi error|not supported|error occurred/i;

          // Pemeriksaan ringan yang dipicu perubahan halaman (ditahan 250 md), BUKAN pemindaian tiap node.
          // Sebelumnya setiap node baru dibaca textContent-nya saat halaman dirender -> berat dan membuat patah-patah.
          var added = [];
          var pending = false;
          function schedule() {
            if (pending) return;
            pending = true;
            setTimeout(maintain, 250);
          }
          function scanErrors() {
            var list = added;
            added = [];
            if (!window.__ytFiltered) return;
            for (var i = 0; i < list.length; i++) {
              var n = list[i];
              if (!n.isConnected || n.children.length > 12) continue;
              var tx = n.textContent;
              if (tx && tx.length < 400 && RE_ERR.test(tx)) { heal(); return; }
            }
          }
          if (document.documentElement) {
            new MutationObserver(function (muts) {
              if (window.__ytFiltered) {
                for (var i = 0; i < muts.length && added.length < 60; i++) {
                  var nodes = muts[i].addedNodes;
                  for (var k = 0; k < nodes.length && added.length < 60; k++) {
                    if (nodes[k].nodeType === 1) added.push(nodes[k]);
                  }
                }
              }
              schedule();
            }).observe(document.documentElement, { childList: true, subtree: true });
          }
          // Gagal memutar (format tidak didukung / sumber rusak) -> sembuhkan juga
          document.addEventListener('error', function (e) {
            var t = e.target;
            if (window.__ytFiltered && t && t.tagName === 'VIDEO' && t.error &&
                (t.error.code === 3 || t.error.code === 4)) heal();
          }, true);

          // --- gaya ---
          var css = document.createElement('style');
          css.textContent =
            'ytmusic-guide-signin-promo-renderer{display:none!important}' +
            'html{-webkit-tap-highlight-color:transparent}' +
            '#ytl-fab{position:fixed;z-index:2147483000;width:40px;height:40px;border-radius:50%;border:0;touch-action:none;' +
              'background:rgba(40,40,40,.88);color:#fff;font-size:21px;display:none;align-items:center;justify-content:center;padding:0;' +
              'transition:background .2s,color .2s}' +
            '#ytl-fab:active{background:rgba(75,75,75,.95)}' +
            '#ytl-toast{position:fixed;left:50%;bottom:calc(140px + var(--ytl-bar,0px));transform:translateX(-50%);z-index:2147483002;' +
              'background:#eee;color:#111;padding:10px 16px;border-radius:8px;font:14px Roboto,Arial,sans-serif;' +
              'opacity:0;visibility:hidden;pointer-events:none;transition:opacity .2s,visibility 0s linear .2s}' +
            '#ytl-toast.show{opacity:1;visibility:visible;transition:opacity .2s,visibility 0s}' +
            '#ytl-page{position:fixed;left:0;top:0;right:0;bottom:0;z-index:2147483001;background:#0b0b0b;color:#fff;' +
              'overflow-y:auto;font-family:Roboto,Arial,sans-serif;overscroll-behavior:contain;padding-bottom:calc(24px + var(--ytl-bar,0px));' +
              'visibility:hidden;opacity:0;transform:translateY(28px);' +
              'transition:transform .3s cubic-bezier(.2,.8,.2,1),opacity .22s ease,visibility 0s linear .3s}' +
            '#ytl-page.open{visibility:visible;opacity:1;transform:none;' +
              'transition:transform .3s cubic-bezier(.2,.8,.2,1),opacity .22s ease,visibility 0s}' +
            '#ytl-head{position:sticky;top:0;z-index:1;background:#0b0b0b;padding:14px 12px;display:flex;align-items:center;gap:8px;' +
              'font-size:19px;font-weight:600;border-bottom:1px solid #222}' +
            '#ytl-head button{background:none;border:0;color:#fff;font-size:22px;padding:4px 8px;transition:opacity .15s}' +
            '#ytl-head button:active{opacity:.55}' +
            '#ytl-head .sp{flex:1}' +
            '#ytl-head .play{font-size:14px;background:#fff;color:#000;border-radius:18px;padding:8px 14px}' +
            '.ytl-item{display:flex;align-items:center;gap:12px;padding:10px 16px;' +
              'transition:background .15s,opacity .18s,transform .18s;animation:ytlRow .28s ease-out backwards}' +
            '.ytl-item:active{background:#1a1a1a}' +
            '.ytl-item.gone{opacity:0;transform:translateX(32px)}' +
            '@keyframes ytlRow{from{opacity:0;transform:translateY(10px)}to{opacity:1;transform:none}}' +
            '.ytl-item img{width:50px;height:50px;border-radius:4px;object-fit:cover;background:#222}' +
            '.ytl-item .t{flex:1;min-width:0}' +
            '.ytl-item .t b{display:block;font-weight:500;font-size:15px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}' +
            '.ytl-item .t span{color:#aaa;font-size:13px}' +
            '.ytl-del{background:none;border:0;color:#888;font-size:20px;padding:6px 10px}' +
            '.ytl-del:active{color:#fff}' +
            '.ytl-chip{border-radius:999px!important;background-color:#212121!important;color:#fff!important;' +
              'border:0!important;transition:background-color .15s,color .15s}' +
            '.ytl-chip *{color:inherit!important;background:transparent!important;border-color:transparent!important}' +
            '.ytl-chip.ytl-chip-on{background-color:#fff!important;color:#000!important}' +
            'ytmusic-responsive-list-item-renderer{border-radius:12px;transition:background-color .15s}' +
            'ytmusic-responsive-list-item-renderer:active{background-color:#1d1d1d}' +
            '@media (min-width:600px){ytmusic-search-box{max-width:620px;margin-left:auto;margin-right:auto}}' +
            'html.ytl-ov ytmusic-player-bar{bottom:var(--ytl-bar,0px)!important}' +
            'html.ytl-card ytmusic-player-bar{clip-path:inset(0 8px round 10px)!important;background-color:var(--ytl-mini,#2b2b2b)!important;' +
              'transition:background-color .4s ease}' +
            'html.ytl-card ytmusic-player-bar::after{content:"";position:absolute;left:16px;top:50%;width:48px;height:48px;' +
              'margin-top:-24px;border-radius:6px;background:var(--ytl-cover,none) center/cover no-repeat;z-index:10;' +
              'pointer-events:none}' +
            'html.ytl-behind ytmusic-player-page{opacity:0!important}' +
            'html.ytl-behind #player-bar-background{background:transparent!important;box-shadow:none!important}' +
            'html.ytl-ov ytmusic-player-page{padding-bottom:var(--ytl-bar,0px)!important;box-sizing:border-box!important}' +
            '.ytl-eq{position:absolute;left:0;top:0;right:0;bottom:0;z-index:3;display:flex;align-items:flex-end;justify-content:center;gap:3px;' +
              'padding-bottom:calc((100% - 16px) / 2);background:rgba(0,0,0,.5);border-radius:inherit;pointer-events:none}' +
            '.ytl-eq i{display:block;width:4px;height:16px;border-radius:2px;background:#ff4e6a;transform-origin:bottom;' +
              'animation:ytlEq .9s ease-in-out infinite}' +
            '.ytl-eq i:nth-child(2){animation-duration:.7s;animation-delay:-.45s}' +
            '.ytl-eq i:nth-child(3){animation-duration:1.1s;animation-delay:-.2s}' +
            '.ytl-eq.paused i{animation-play-state:paused;transform:scaleY(.55)}' +
            '@keyframes ytlEq{0%,100%{transform:scaleY(.25)}50%{transform:scaleY(1)}}' +
            '#ytl-sr .thw,#ytl-page .thw{position:relative;flex:none;line-height:0;border-radius:8px}' +
            'html.ytl-quiet ytmusic-player-page{opacity:0!important;pointer-events:none!important;transition:none!important}' +
            '#ytl-sr{position:fixed;left:0;top:0;right:0;bottom:0;z-index:2147482998;background:#0f0f0f;color:#fff;' +
              'font-family:Roboto,Arial,sans-serif;display:flex;flex-direction:column;padding-top:env(safe-area-inset-top,0px);' +
              'visibility:hidden;opacity:0;transform:translateY(16px);' +
              'transition:transform .24s cubic-bezier(.2,.8,.2,1),opacity .18s ease,visibility 0s linear .24s}' +
            '#ytl-sr.open{visibility:visible;opacity:1;transform:none;' +
              'transition:transform .24s cubic-bezier(.2,.8,.2,1),opacity .18s ease,visibility 0s}' +
            '#ytl-sr .pill{flex:none;display:flex;align-items:center;gap:2px;margin:10px 12px 6px;min-height:48px;' +
              'border-radius:999px;background:#212121;padding:0 6px}' +
            '#ytl-sr .pill input{flex:1;min-width:0;background:transparent;border:0;outline:0;color:#fff;font-size:16px;padding:12px 4px}' +
            '#ytl-sr .pill input::placeholder{color:rgba(255,255,255,.55)}' +
            '#ytl-sr .ic{background:none;border:0;padding:10px;line-height:0;border-radius:50%}' +
            '#ytl-sr .ic:active{background:rgba(255,255,255,.14)}' +
            '#ytl-sr .chips{flex:none;display:flex;gap:8px;overflow-x:auto;padding:6px 12px 8px}' +
            '#ytl-sr .chips::-webkit-scrollbar{display:none}' +
            '#ytl-sr .chip{flex:none;border:0;border-radius:999px;background:#212121;color:#fff;font-size:14px;padding:8px 16px;' +
              'white-space:nowrap;transition:background-color .15s,color .15s}' +
            '#ytl-sr .chip.on{background:#fff;color:#000}' +
            '#ytl-sr .body{flex:1;min-height:0;overflow-y:auto;padding-bottom:calc(24px + var(--ytl-bar,0px));overscroll-behavior:contain}' +
            '#ytl-sr .row{display:flex;align-items:center;gap:12px;padding:8px 6px 8px 16px;transition:background .15s}' +
            '#ytl-sr .row:active{background:#1d1d1d}' +
            '#ytl-sr .row .rt{flex:1;min-width:0}' +
            '#ytl-sr .row .rt b{display:block;font-weight:500;font-size:15px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}' +
            '#ytl-sr .row .rt span{display:block;color:#aaa;font-size:13px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}' +
            '#ytl-sr .row img{width:52px;height:52px;border-radius:8px;object-fit:cover;background:#222;flex:none}' +
            '#ytl-sr .row img.round{border-radius:50%}' +
            '#ytl-sr .row .lead{flex:none;line-height:0;opacity:.7;width:24px;text-align:center}' +
            '#ytl-sr .sec{display:flex;align-items:center;justify-content:space-between;padding:14px 16px 4px;color:#aaa;font-size:13px}' +
            '#ytl-sr .sec button{background:none;border:0;color:#aaa;font-size:13px;padding:4px 0}' +
            '#ytl-sr .msg{padding:40px 24px;text-align:center;color:#aaa;line-height:1.5}' +
            '#ytl-lyr{position:fixed;left:0;top:0;right:0;bottom:0;z-index:2147482999;background:#333;color:#fff;' +
              'font-family:Roboto,Arial,sans-serif;display:flex;flex-direction:column;padding-top:env(safe-area-inset-top,0px);' +
              'visibility:hidden;opacity:0;transform:translateY(24px);' +
              'transition:transform .28s cubic-bezier(.2,.8,.2,1),opacity .2s ease,visibility 0s linear .28s}' +
            '#ytl-lyr.open{visibility:visible;opacity:1;transform:none;' +
              'transition:transform .28s cubic-bezier(.2,.8,.2,1),opacity .2s ease,visibility 0s}' +
            '#ytl-lyr .head{display:flex;align-items:center;padding:10px 6px 6px;flex:none}' +
            '#ytl-lyr .ic{background:none;border:0;padding:10px;line-height:0;border-radius:50%}' +
            '#ytl-lyr .ic:active{background:rgba(255,255,255,.14)}' +
            '#ytl-lyr .tt{flex:1;min-width:0;text-align:center}' +
            '#ytl-lyr .tt b{display:block;font-size:14px;font-weight:700;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}' +
            '#ytl-lyr .tt span{display:block;font-size:13px;color:rgba(255,255,255,.8);white-space:nowrap;overflow:hidden;text-overflow:ellipsis}' +
            '#ytl-lyr .list{position:relative;flex:1;min-height:0;overflow-y:auto;padding:30vh 22px 45vh;overscroll-behavior:contain;' +
              '-webkit-mask-image:linear-gradient(to bottom,transparent 0,#000 7%,#000 90%,transparent 100%);' +
              'mask-image:linear-gradient(to bottom,transparent 0,#000 7%,#000 90%,transparent 100%)}' +
            '#ytl-lyr .ly-line{font-size:var(--lysz,22px);line-height:1.28;font-weight:700;color:rgba(255,255,255,.68);' +
              'width:73.5%;padding:16px 0;transform-origin:left center;' +
              'transition:transform .22s cubic-bezier(.2,.8,.2,1),color .15s linear}' +
            '#ytl-lyr .ly-line:active{color:#fff}' +
            '#ytl-lyr .ly-line.on{transform:scale(1.36);color:#fff}' +
            '#ytl-lyr .bot{flex:none;padding:6px 18px calc(14px + var(--ytl-bar,0px))}' +
            '#ytl-lyr .sk{position:relative;height:26px;touch-action:none}' +
            '#ytl-lyr .trk{position:absolute;left:0;right:0;top:11px;height:4px;border-radius:2px;background:rgba(255,255,255,.28)}' +
            '#ytl-lyr .fill{position:absolute;left:0;top:0;bottom:0;width:0;border-radius:2px;background:#fff}' +
            '#ytl-lyr .dot{position:absolute;top:-4px;left:0;width:12px;height:12px;margin-left:-6px;border-radius:50%;background:#fff}' +
            '#ytl-lyr .times{display:flex;justify-content:space-between;font-size:11px;color:rgba(255,255,255,.75)}' +
            '#ytl-lyr .ctl{position:relative;display:flex;align-items:center;justify-content:center;padding-top:12px}' +
            '#ytl-lyr .pp{width:72px;height:72px;border:0;border-radius:50%;background:#fff;line-height:0;' +
              'display:flex;align-items:center;justify-content:center}' +
            '#ytl-lyr .pp path{fill:#000!important}' +
            '#ytl-lyr .pp:active{background:#e6e6e6}' +
            '#ytl-lyr .share{position:absolute;right:-8px;top:34px}' +
            '#ytl-lyr .menu{position:absolute;top:56px;right:10px;z-index:3;background:#1f1f1f;border-radius:12px;padding:10px 12px;' +
              'display:none;font-size:13px;box-shadow:0 4px 18px rgba(0,0,0,.5)}' +
            '#ytl-lyr .menu.show{display:block}' +
            '#ytl-lyr .menu .row{display:flex;align-items:center;gap:8px;margin-top:6px}' +
            '#ytl-lyr .menu button{background:#333;border:0;color:#fff;font-size:18px;width:34px;height:34px;border-radius:50%}' +
            '#ytl-lyr .menu button:active{background:#444}' +
            '#ytl-lyr .menu .hint{color:rgba(255,255,255,.6);font-size:11px;margin-top:6px;max-width:190px}' +
            '#ytl-lyr .menu .sec{margin-top:12px}' +
            '.ytl-empty{padding:40px 24px;color:#aaa;text-align:center;line-height:1.5}';
          (document.head || document.documentElement).appendChild(css);

          var toastEl = document.createElement('div');
          toastEl.id = 'ytl-toast';
          document.documentElement.appendChild(toastEl);
          var toastTimer = null;
          function toast(msg) {
            toastEl.textContent = msg;
            toastEl.classList.add('show');
            clearTimeout(toastTimer);
            toastTimer = setTimeout(function () { toastEl.classList.remove('show'); }, 1800);
          }

          window.__ytToast = toast;

          // --- info lagu yang sedang diputar ---
          function currentTrack() {
            var id = new URLSearchParams(location.search).get('v') || window.__ytVideoId;
            if (!id) return null;
            var te = document.querySelector('ytmusic-player-bar .title');
            var be = document.querySelector('ytmusic-player-bar .byline');
            var img = document.querySelector('ytmusic-player-bar img.image');
            var title = te ? te.textContent.trim() : '';
            if (!title) return null;
            var artist = be ? be.textContent.trim().split('\u2022')[0].trim() : '';
            var thumb = (img && img.src) ? img.src.replace(/=w\d+-h\d+[^&?]*/, '=w120-h120-l90-rj') : '';
            return { id: id, title: title, artist: artist, thumb: thumb };
          }

          var isOpen = false;

          // --- tombol simpan (hati) ---
          var fab = document.createElement('button');
          fab.id = 'ytl-fab';
          fab.textContent = '\u2661';
          fab.addEventListener('click', function () {
            if (fab.__justDragged) return;
            var t = currentTrack();
            if (!t) return;
            var l = load();
            var idx = -1;
            for (var i = 0; i < l.length; i++) { if (l[i].id === t.id) idx = i; }
            if (idx >= 0) { l.splice(idx, 1); store(l); toast('Dihapus dari Koleksi'); }
            else { l.unshift(t); store(l); toast('Disimpan ke Koleksi'); }
            tick();
            refresh();
            try { fab.animate([{ transform: 'scale(1)' }, { transform: 'scale(1.3)' }, { transform: 'scale(1)' }], { duration: 240, easing: 'ease-out' }); } catch (e) {}
          });
          document.documentElement.appendChild(fab);

          // posisi tombol: bisa digeser, disimpan di HP
          var pos = null;
          try { pos = JSON.parse(localStorage.getItem('yt_fab_pos') || 'null'); } catch (e) {}
          function applyPos() {
            var W = window.innerWidth, H = window.innerHeight;
            var x = pos ? pos.x : W - 54;
            var bp = barPx();
            var y = pos ? pos.y : H - 136 - bp;
            x = Math.min(Math.max(0, x), W - 40);
            y = Math.min(Math.max(0, y), H - 40 - bp);
            fab.style.left = x + 'px';
            fab.style.top = y + 'px';
            fab.style.right = 'auto';
            fab.style.bottom = 'auto';
          }
          var drag = null;
          fab.addEventListener('touchstart', function (e) {
            var t = e.touches[0];
            var r = fab.getBoundingClientRect();
            drag = { dx: t.clientX - r.left, dy: t.clientY - r.top, sx: t.clientX, sy: t.clientY, moved: false };
          }, { passive: true });
          fab.addEventListener('touchmove', function (e) {
            if (!drag) return;
            var t = e.touches[0];
            if (Math.abs(t.clientX - drag.sx) + Math.abs(t.clientY - drag.sy) > 8) drag.moved = true;
            if (drag.moved) {
              pos = { x: t.clientX - drag.dx, y: t.clientY - drag.dy };
              applyPos();
              e.preventDefault();
            }
          }, { passive: false });
          fab.addEventListener('touchend', function () {
            if (drag && drag.moved) {
              try { localStorage.setItem('yt_fab_pos', JSON.stringify(pos)); } catch (e) {}
              fab.__justDragged = true;
              setTimeout(function () { fab.__justDragged = false; }, 300);
            }
            drag = null;
          }, { passive: true });
          window.addEventListener('resize', applyPos);

          // ---- bilah bawah transparan: halaman memanjang sampai di bawah bilah; mini player dinaikkan seukuran bilah ----
          function barPx() {
            var v = parseFloat(document.documentElement.style.getPropertyValue('--ytl-bar'));
            return isFinite(v) ? v : 0;
          }
          var ovBadSince = 0;    // sejak kapan mini player terlihat menimpa bilah (0 = aman)
          // Mini player HARUS berada di atas bilah. Kalau ternyata tidak naik (nama elemen situs berbeda),
          // aplikasi diminta kembali ke bilah solid supaya tombol pemutar tidak tertutup.
          // ===== Mini player melayang di atas bilah (seperti Spotify) =====
          // Letak mini player DIUKUR lalu digeser (properti CSS "translate") sampai tepi bawahnya tepat di atas bilah + celah 8px.
          // Tidak bergantung pada cara situs menempatkannya (fixed/absolute/relative); bagian "fixed" di dalamnya ikut bergeser
          // karena kontainernya menjadi acuan posisi. Aturan CSS tetap dipakai hanya untuk tampilan kartu (sudut bulat + warna).
          var MINI_GAP = 8;
          var canTranslate = false;
          try { canTranslate = !!(window.CSS && CSS.supports && CSS.supports('translate', '0 0')); } catch (e) {}
          function playerUnion(pb) {
            var r = pb.getBoundingClientRect();
            if (r.width < 20 || r.height < 20 || r.top >= window.innerHeight - 10) return null;     // tidak tampil
            var bottom = r.bottom;
            var parts = pb.querySelectorAll('*');
            for (var i = 0; i < parts.length && i < 150; i++) {
              var pr = parts[i].getBoundingClientRect();
              if (pr.width > 8 && pr.height > 8 && pr.top < window.innerHeight && pr.bottom > bottom) bottom = pr.bottom;
            }
            return { host: r, bottom: bottom };
          }
          function clearLift(pb) {
            pb.__ytlTy = 0;
            pb.style.removeProperty('translate');
            if (!canTranslate) pb.style.removeProperty('transform');
          }
          // pembungkus selebar mini player yang berlatar sendiri menutupi warna kartu -> dibuat transparan
          function flattenPlayerBg(pb, hostW) {
            var now = Date.now();
            if (now - (pb.__ytlFlatAt || 0) < 1000) return;
            pb.__ytlFlatAt = now;
            var parts = pb.querySelectorAll('*');
            for (var i = 0; i < parts.length && i < 150; i++) {
              var d = parts[i];
              if (d.__ytlTr) continue;
              var r = d.getBoundingClientRect();
              if (r.width >= hostW * 0.9 && r.height >= 40) {
                d.__ytlTr = true;
                d.style.setProperty('background', 'transparent', 'important');
              }
            }
          }
          // Bisa ada lebih dari satu elemen mini player di halaman (mis. satu tersembunyi, satu tampil): semuanya diukur sendiri-sendiri.
          function allPlayerBars() { return document.querySelectorAll('ytmusic-player-bar'); }
          function liftOne(pb, want) {
            var cur = pb.__ytlTy || 0;
            if (want === 0) { if (cur) clearLift(pb); return false; }
            var u = playerUnion(pb);
            if (!u) return false;
            var delta = u.bottom - (window.innerHeight - want);
            if (Math.abs(delta) > 0.5) {
              var ty = Math.max(0, Math.min(400, cur + delta));
              if (Math.abs(ty - cur) > 0.5) {
                pb.__ytlTy = ty;
                if (canTranslate) pb.style.setProperty('translate', '0 ' + (-ty) + 'px', 'important');
                else pb.style.setProperty('transform', 'translateY(' + (-ty) + 'px)', 'important');
              }
            }
            flattenPlayerBg(pb, u.host.width);
            return true;
          }
          // Sampul digambar sendiri di dalam kartu; sampul asli yang tertinggal di bawah bilah disembunyikan.
          var hiddenThumbs = [];
          function syncCover(bars, want) {
            var u = null;
            for (var b = 0; want && b < bars.length && !u; b++) { u = playerUnion(bars[b]); }
            var hide = [];
            if (u) {
              var els = document.querySelectorAll('ytmusic-player-page img, ytmusic-player-page video, ytmusic-player img, ' +
                'ytmusic-player video, #song-image');
              for (var i = 0; i < els.length; i++) {
                var r = els[i].getBoundingClientRect();
                if (r.width > 8 && r.width <= 200 && r.left < 100 && r.top >= window.innerHeight - want - 4) {
                  var box = els[i];
                  while (box.parentElement) {
                    var pr = box.parentElement.getBoundingClientRect();
                    if (pr.width > 200 || pr.height > 200) break;
                    box = box.parentElement;
                  }
                  hide.push(box);
                }
              }
            }
            for (var k = 0; k < hiddenThumbs.length; k++) {
              if (hide.indexOf(hiddenThumbs[k]) < 0) hiddenThumbs[k].style.removeProperty('opacity');
            }
            for (var h = 0; h < hide.length; h++) hide[h].style.setProperty('opacity', '0', 'important');
            hiddenThumbs = hide;

            // sampul = lapisan milik kartu itu sendiri (CSS), jadi ikut bergeser dan tidak bisa tertutup / terhapus
            var t = u ? currentTrack() : null;
            var url = '';
            if (u) {
              try { url = navigator.mediaSession.metadata.artwork[0].src || ''; } catch (e) {}
              if (!url) url = (t && t.thumb) || window.__ytCover || '';
            }
            if (!url) return;                       // belum ada: pertahankan sampul terakhir
            var val = 'url("' + url + '")';
            var root = document.documentElement;
            if (root.style.getPropertyValue('--ytl-cover') !== val) root.style.setProperty('--ytl-cover', val);
          }
          // Latar bawaan mini player (di luar kartu) tertinggal di dasar halaman dan membuat bilah bawah tampak solid.
          // Semua lapisan yang hanya menempati dasar layar dibuat transparan; dikembalikan saat tidak diperlukan.
          var cleared = [], clearedAt = 0;
          function clearBackdrop(want) {
            var root = document.documentElement;
            if (want) root.classList.add('ytl-behind'); else root.classList.remove('ytl-behind');
            var now = Date.now();
            if (!want) {
              for (var c = 0; c < cleared.length; c++) {
                cleared[c].__ytlClear = false;
                cleared[c].style.removeProperty('background');
                cleared[c].style.removeProperty('box-shadow');
              }
              cleared = [];
              return;
            }
            if (now - clearedAt < 700 || !document.body) return;
            clearedAt = now;
            var H = window.innerHeight, W = window.innerWidth;
            (function walk(el, depth) {
              for (var i = 0; i < el.children.length; i++) {
                var n = el.children[i];
                if (n.tagName === 'YTMUSIC-PLAYER-BAR' || (n.id && n.id.indexOf('ytl-') === 0)) continue;
                var r = n.getBoundingClientRect();
                if (!n.__ytlClear && r.width >= W * 0.8 && r.height > 0 && r.top >= H - 170 && r.top < H) {
                  n.__ytlClear = true;
                  n.style.setProperty('background', 'transparent', 'important');
                  n.style.setProperty('box-shadow', 'none', 'important');
                  cleared.push(n);
                }
                if (depth < 6) walk(n, depth + 1);
              }
            })(document.body, 0);
          }
          function liftPlayerBar() {
            var bars = allPlayerBars();
            if (!bars.length) return;
            var v = barPx();
            var want = (v > 0 && location.pathname !== '/watch') ? v + MINI_GAP : 0;
            var any = false;
            for (var i = 0; i < bars.length; i++) { if (liftOne(bars[i], want)) any = true; }
            syncCover(bars, want);
            clearBackdrop(want);
            var root = document.documentElement;
            if (any) root.classList.add('ytl-card'); else root.classList.remove('ytl-card');
          }
          setInterval(function () { if (active()) liftPlayerBar(); }, 150);

          // Warna kartu mini player = warna dominan sampul (gelap & pekat, seperti Spotify). Dihitung dari gambar kecil lewat canvas;
          // bila gambar tidak boleh dibaca (aturan lintas-situs), dipakai abu gelap.
          var miniColorFor = '', miniColorBusy = false;
          function setMiniColor(c) { document.documentElement.style.setProperty('--ytl-mini', c || '#2b2b2b'); }
          function miniColorFrom(d) {
            var r = 0, g = 0, b = 0, w = 0;
            for (var i = 0; i < d.length; i += 4) {
              if (d[i + 3] < 128) continue;
              var R = d[i], G = d[i + 1], B = d[i + 2];
              var mx = Math.max(R, G, B), mn = Math.min(R, G, B);
              var sat = mx ? (mx - mn) / mx : 0;
              var wt = 0.05 + sat * sat * (mx / 255);          // piksel berwarna cerah lebih menentukan daripada yang kelabu/gelap
              r += R * wt; g += G * wt; b += B * wt; w += wt;
            }
            if (!w) return null;
            r = r / w / 255; g = g / w / 255; b = b / w / 255;
            var hi = Math.max(r, g, b), lo = Math.min(r, g, b), l = (hi + lo) / 2, h = 0, sa = 0;
            if (hi !== lo) {
              var dd = hi - lo;
              sa = l > 0.5 ? dd / (2 - hi - lo) : dd / (hi + lo);
              if (hi === r) h = (g - b) / dd + (g < b ? 6 : 0);
              else if (hi === g) h = (b - r) / dd + 2;
              else h = (r - g) / dd + 4;
              h *= 60;
            }
            sa = sa < 0.1 ? sa : Math.min(0.85, Math.max(sa, 0.45));
            return 'hsl(' + Math.round(h) + ',' + Math.round(sa * 100) + '%,28%)';
          }
          function updateMiniColor() {
            var url = '';
            try {
              var m = navigator.mediaSession && navigator.mediaSession.metadata;
              if (m && m.artwork && m.artwork.length) url = m.artwork[0].src || '';
            } catch (e) {}
            if (!url) {
              var im = document.querySelector('ytmusic-player-bar img.image');
              if (im && im.src) url = im.src;
            }
            if (!url || url === miniColorFor || miniColorBusy) return;
            miniColorFor = url;
            miniColorBusy = true;
            var img = new Image();
            img.crossOrigin = 'anonymous';
            img.onload = function () {
              miniColorBusy = false;
              try {
                var c = document.createElement('canvas');
                c.width = 16; c.height = 16;
                var g2 = c.getContext('2d');
                g2.drawImage(img, 0, 0, 16, 16);
                setMiniColor(miniColorFrom(g2.getImageData(0, 0, 16, 16).data));
              } catch (e) { setMiniColor(null); }
            };
            img.onerror = function () { miniColorBusy = false; setMiniColor(null); };
            img.src = url.replace(/=w\d+-h\d+[^&?]*/, '=w60-h60-l90-rj');
          }

          // Di layar pemutar (/watch) deretan tab (Berikutnya/Lirik/...) ada di dasar layar: harus naik di atas bilah.
          // Bila tidak (tata letak situs berbeda), bilah kembali solid HANYA di layar pemutar.
          var pFail = 0;
          function checkPlayerOverlay(v) {
            var tabs = document.querySelectorAll('tp-yt-paper-tab, [role="tab"]');
            var lowest = -1;
            for (var i = 0; i < tabs.length; i++) {
              var r = tabs[i].getBoundingClientRect();
              if (r.width > 4 && r.height > 4 && r.top < window.innerHeight && r.bottom > lowest) lowest = r.bottom;
            }
            if (lowest < 0) { pFail = 0; return; }
            if (window.innerHeight - lowest >= v - 4) { pFail = 0; return; }
            if (++pFail >= 3) { pFail = 0; try { AndroidBridge.playerOverlayFail(); } catch (e) {} }
          }
          function checkOverlay() {
            var v = barPx();
            if (v > 0 && location.pathname === '/watch') {
              ovBadSince = 0;
              if (!window.__ytQuiet) checkPlayerOverlay(v);    // layar yang disembunyikan sesaat tidak dinilai
              return;
            }
            pFail = 0;
            if (v <= 0 || window.__ytQuiet) { ovBadSince = 0; return; }
            liftPlayerBar();                                    // ukur setelah posisinya diperbarui
            // setiap mini player yang tampil (kontainer + semua bagiannya) harus berada di atas bilah
            var bars = allPlayerBars(), bad = false, seen = false;
            for (var i = 0; i < bars.length; i++) {
              var u = playerUnion(bars[i]);
              if (!u) continue;
              seen = true;
              if (window.innerHeight - u.bottom < v - 4) bad = true;
            }
            if (!seen || !bad) { ovBadSince = 0; return; }
            // Saat lagu baru diputar, mini player masih beranimasi masuk: jangan langsung menyerah ke bilah solid.
            // Baru menyerah kalau masih menimpa bilah setelah 4 detik.
            if (!ovBadSince) { ovBadSince = Date.now(); return; }
            if (Date.now() - ovBadSince >= 4000) { ovBadSince = 0; try { AndroidBridge.overlayFail(); } catch (e) {} }
          }
          function verifyBurst() {
            [350, 800, 1400].forEach(function (ms) { setTimeout(checkOverlay, ms); });
          }
          // dipanggil aplikasi: px > 0 = bilah menimpa halaman; 0 = bilah di bawah halaman
          window.__ytSetBar = function (px) {
            var root = document.documentElement;
            // aplikasi mengirim ulang nilai yang sama tiap beberapa detik (jaring pengaman) -> tidak perlu bekerja lagi
            if (barPx() === px && root.classList.contains('ytl-ov') === (px > 0)) return;
            root.style.setProperty('--ytl-bar', px + 'px');
            if (px > 0) root.classList.add('ytl-ov'); else root.classList.remove('ytl-ov');
            ovBadSince = 0;
            setTimeout(function () { liftPlayerBar(); }, 0);
            if (px > 0) verifyBurst();
            setTimeout(function () { schedule(); }, 0);
          };

          function refresh() {
            var t = isOpen ? null : currentTrack();
            if (!t) { fab.style.display = 'none'; return; }
            fab.style.display = 'flex';
            if (!drag) applyPos();
            var s = isSaved(t.id);
            fab.textContent = s ? '\u2665' : '\u2661';
            fab.style.color = s ? '#ff4e6a' : '#fff';
          }

          // --- halaman Koleksi Lokal ---
          var page = document.createElement('div');
          page.id = 'ytl-page';
          document.documentElement.appendChild(page);

          // ===== Putar TANPA membuka layar pemutar (seperti Spotify) =====
          // Mengetuk lagu di daftar langsung memutar dan memunculkan mini player; layar pemutar baru terbuka bila mini
          // player diketuk. Situs selalu membuka layar pemutar untuk lagu yang diketuk, jadi layar itu disembunyikan
          // sebentar lalu aplikasi kembali ke halaman sebelumnya begitu lagunya mulai (musik tetap berjalan).
          // Lagu yang SAMA dengan yang sedang diputar tidak diproses ulang sama sekali (situs akan memulainya dari 0:00).
          var quiet = null, quietTimer = null, tapStart = null;
          window.__ytQuiet = false;
          var ROW_TAGS = { 'YTMUSIC-RESPONSIVE-LIST-ITEM-RENDERER': 1, 'YTMUSIC-TWO-ROW-ITEM-RENDERER': 1 };
          var SKIP_TAGS = { 'BUTTON': 1, 'TP-YT-PAPER-ICON-BUTTON': 1, 'YT-ICON-BUTTON': 1, 'YTMUSIC-MENU-RENDERER': 1, 'YTMUSIC-TOGGLE-BUTTON-RENDERER': 1 };

          function quietStop() {
            quiet = null;
            window.__ytQuiet = false;
            document.documentElement.classList.remove('ytl-quiet');
            if (quietTimer) { clearInterval(quietTimer); quietTimer = null; }
          }
          function quietStart(id) {
            if (quiet && quiet.id === id) return;
            quiet = { id: id, t0: Date.now(), seen: 0, backing: false };
            window.__ytQuiet = true;                         // bilah bawah native tidak ikut berganti mode
            document.documentElement.classList.add('ytl-quiet');
            if (!quietTimer) quietTimer = setInterval(quietTick, 60);
          }
          function quietTick() {
            if (!quiet) { quietStop(); return; }
            var now = Date.now();
            if (now - quiet.t0 > 4500) { quietStop(); return; }          // jaring pengaman: tampilkan apa adanya
            if (quiet.backing) { if (location.pathname !== '/watch') quietStop(); return; }
            var onWatch = location.pathname === '/watch' && new URLSearchParams(location.search).get('v') === quiet.id;
            if (!onWatch) return;
            if (!quiet.seen) quiet.seen = now;
            var v = document.querySelector('video');
            var started = v && !v.paused && v.currentTime > 0.05 && v.readyState >= 2;
            if (started || now - quiet.seen > 2000) {
              quiet.backing = true;
              try { history.back(); } catch (e) { quietStop(); }       // kembali ke halaman sebelumnya; mini player tetap muncul
            }
          }
          function rowVideoId(row) {
            var id = '';
            try {
              var d = row.data;
              if (d) {
                id = (d.playlistItemData && d.playlistItemData.videoId) ||
                     (d.navigationEndpoint && d.navigationEndpoint.watchEndpoint && d.navigationEndpoint.watchEndpoint.videoId) || '';
              }
            } catch (e) {}
            if (!id && row.querySelector) {
              var a = row.querySelector('a[href*="watch?v="]');
              var m = a ? /[?&]v=([\w-]{6,})/.exec(a.getAttribute('href') || '') : null;
              if (m) id = m[1];
            }
            return id;
          }
          // id lagu yang diketuk di sebuah baris/kartu daftar (null bila bukan lagu, mis. tombol menu atau tautan artis)
          function tappedSong(ev) {
            if (location.pathname === '/watch') return null;
            var path = ev.composedPath ? ev.composedPath() : [ev.target];
            var row = null;
            for (var i = 0; i < path.length; i++) {
              var n = path[i];
              if (!n || !n.tagName) continue;
              if (n.id === 'ytl-sr' || n.id === 'ytl-page' || n.id === 'ytl-lyr') return null;
              if (ROW_TAGS[n.tagName]) { row = n; break; }
              if (SKIP_TAGS[n.tagName]) return null;
              if (n.tagName === 'A') {
                var h = (n.getAttribute && n.getAttribute('href')) || '';
                if (h && !/[?&]v=/.test(h)) return null;       // tautan artis / album di dalam baris
              }
            }
            return row ? (rowVideoId(row) || null) : null;
          }
          function onSongTap(ev) {
            var id = tappedSong(ev);
            if (!id) return;
            var v = document.querySelector('video');
            if (id === window.__ytVideoId && v && !v.ended) {
              ev.stopPropagation();
              ev.stopImmediatePropagation();
              if (ev.cancelable) ev.preventDefault();
              if (v.paused) { try { v.play(); } catch (e) {} }
              return;
            }
            quietStart(id);                                     // lagu lain: biarkan situs menavigasi, tetapi diam-diam
          }
          document.addEventListener('touchstart', function (ev) {
            var t = ev.touches && ev.touches[0];
            tapStart = t ? { x: t.clientX, y: t.clientY, t: Date.now() } : null;
          }, { capture: true, passive: true });
          document.addEventListener('touchend', function (ev) {
            var t = ev.changedTouches && ev.changedTouches[0];
            if (!tapStart || !t) return;
            if (Math.abs(t.clientX - tapStart.x) < 12 && Math.abs(t.clientY - tapStart.y) < 12 && Date.now() - tapStart.t < 600) onSongTap(ev);
          }, { capture: true, passive: false });
          document.addEventListener('click', onSongTap, true);

          // Putar lagu tertentu (Koleksi, hasil pencarian): tanpa membuka layar pemutar bila sedang di halaman lain.
          // Cara halus lewat router situs; bila alamat tidak berpindah, cadangan: muat ulang halaman.
          function play(id) {
            var v0 = document.querySelector('video');
            if (id === window.__ytVideoId && v0 && !v0.ended) {     // lagu yang sama: lanjutkan, jangan mulai dari awal
              if (v0.paused) { try { v0.play(); } catch (e) {} }
              return;
            }
            if (location.pathname === '/watch') { if (isOpen) closePage(); if (srOpen) closeSearch(); }
            else quietStart(id);
            try {
              var app = document.querySelector('ytmusic-app');
              if (app) {
                app.dispatchEvent(new CustomEvent('yt-navigate', {
                  bubbles: true, composed: true,
                  detail: { endpoint: {
                    commandMetadata: { webCommandMetadata: { url: '/watch?v=' + id, webPageType: 'WEB_PAGE_TYPE_WATCH' } },
                    watchEndpoint: { videoId: id }
                  } }
                }));
              }
            } catch (e) {}
            setTimeout(function () {
              var done = (quiet && quiet.seen) || window.__ytVideoId === id || new URLSearchParams(location.search).get('v') === id;
              if (!done) { quietStop(); location.href = 'https://music.youtube.com/watch?v=' + id; }
            }, 1800);
          }
          // Koleksi / pencarian berhenti DI ATAS mini player supaya kontrol lagu tetap terlihat
          function bottomAboveMini() {
            var b = 0, ada = false;
            var H = window.innerHeight;
            var maks = barPx() + MINI_GAP + 90;          // mini player tidak pernah setinggi lebih dari ini dari dasar layar
            var bars = allPlayerBars();
            for (var i = 0; i < bars.length; i++) {
              var r = bars[i].getBoundingClientRect();
              if (r.width <= 20 || r.height <= 20 || r.top >= H - 10) continue;
              ada = true;
              // elemen mini player yang posisinya jauh di atas diabaikan: dulu membuat pencarian/Koleksi mengerut
              if (H - r.top <= maks) b = Math.max(b, H - r.top);
            }
            if (ada && !b) b = barPx() + MINI_GAP + 64;
            return b;
          }
          function pageFixBottom() { page.style.bottom = bottomAboveMini() + 'px'; }

          function render() {
            page.textContent = '';
            var head = document.createElement('div');
            head.id = 'ytl-head';
            var back = document.createElement('button');
            back.textContent = '\u2190';
            back.addEventListener('click', closePage);
            var ttl = document.createElement('span');
            ttl.textContent = 'Koleksi Lokal';
            var sp = document.createElement('span');
            sp.className = 'sp';
            head.appendChild(back); head.appendChild(ttl); head.appendChild(sp);
            var l = load();
            if (l.length) {
              var pa = document.createElement('button');
              pa.className = 'play';
              pa.textContent = 'Putar';
              // baca ulang daftar saat diketuk, supaya tidak memutar lagu yang sudah dihapus
              pa.addEventListener('click', function () { var c = load(); if (c.length) play(c[0].id); });
              head.appendChild(pa);
            }
            page.appendChild(head);

            if (!l.length) {
              var em = document.createElement('div');
              em.className = 'ytl-empty';
              em.textContent = 'Belum ada lagu. Putar lagu, lalu ketuk tombol hati (\u2661) untuk menyimpannya di sini.';
              page.appendChild(em);
              return;
            }
            l.forEach(function (it, idx) {
              var row = document.createElement('div');
              row.className = 'ytl-item';
              row.style.animationDelay = (Math.min(idx, 10) * 22) + 'ms';
              var im = document.createElement('img');
              im.decoding = 'async';
              if (it.thumb) im.src = it.thumb;
              var tx = document.createElement('div');
              tx.className = 't';
              var b = document.createElement('b');
              b.textContent = it.title;
              var sa = document.createElement('span');
              sa.textContent = it.artist;
              tx.appendChild(b); tx.appendChild(sa);
              var del = document.createElement('button');
              del.className = 'ytl-del';
              del.textContent = '\u2715';
              del.addEventListener('click', function (ev) {
                ev.stopPropagation();
                store(load().filter(function (x) { return x.id !== it.id; }));
                row.classList.add('gone');
                setTimeout(function () {
                  if (row.parentNode) row.parentNode.removeChild(row);
                  if (!load().length) render();
                }, 190);
              });
              row.addEventListener('click', function () { play(it.id); });
              var tw = mkDiv('thw');
              tw.appendChild(im);
              row.__vid = it.id;
              row.appendChild(tw); row.appendChild(tx); row.appendChild(del);
              page.appendChild(row);
            });
          }

          function openPage() {
            if (isOpen) return;   // sudah terbuka: jangan render ulang (animasi masuk tidak berulang)
            if (srOpen) closeSearch();
            srReturn = false;
            try {
              var d = document.querySelector('tp-yt-app-drawer');
              if (d && d.opened) { if (d.close) d.close(); else d.opened = false; }
            } catch (e) {}
            render();
            page.scrollTop = 0;
            isOpen = true;
            pageFixBottom();
            fab.style.display = 'none';
            void page.offsetWidth; // paksa gaya awal terhitung dulu supaya animasi masuk berjalan
            page.classList.add('open');
            kickNav();
          }
          function closePage() {
            isOpen = false;
            page.classList.remove('open');
            refresh();
            kickNav();
          }
          window.__ytlOpen = openPage;
          window.__ytlIsOpen = function () { return isOpen; };
          window.__ytlClose = function () {
            var r = false;
            if (srOpen) { closeSearch(); r = true; }       // tombol Kembali menutup layar pencarian dulu
            if (lyrShown) { dismissLyr(); r = true; }      // tombol Kembali menutup mode lirik dulu
            if (isOpen) { closePage(); r = true; }
            return r;
          };

          // ===== Layar pencarian tersendiri =====
          // Kolom cari bawaan situs sering tampil rusak (ikon menumpuk, bingkai kotak). Mengetuk "Telusuri" kini membuka
          // layar ini: pil dengan panah kembali di dalamnya, riwayat, saran, chip filter, dan hasil yang bisa langsung diputar.
          var srOpen = false, srMode = 'hist', srQuery = '', srFilter = '', srReqId = 0, srSuggTimer = 0;
          var srItems = null, srReturn = false, srReturnUntil = 0, srWasWatch = false;
          var SR_HINT = 'Cari lagu, artis, album, lirik...';
          var SR_FILTERS = [['', 'Semua'], ['II', 'Lagu'], ['IQ', 'Video'], ['IY', 'Album'], ['Ig', 'Artis'], ['Io', 'Playlist']];
          var P_BACK = 'M20 11H7.83l5.59-5.59L12 4l-8 8 8 8 1.41-1.41L7.83 13H20v-2z';
          var P_CLEAR = 'M19 6.41L17.59 5 12 10.59 6.41 5 5 6.41 10.59 12 5 17.59 6.41 19 12 13.41 17.59 19 19 17.59 13.41 12z';
          var P_CLOCK = 'M13 3a9 9 0 0 0-9 9H1l3.89 3.89.07.14L9 12H6c0-3.87 3.13-7 7-7s7 3.13 7 7-3.13 7-7 7c-1.93 0-3.68-.79-4.94-2.06l-1.42 1.42A8.954 8.954 0 0 0 13 21a9 9 0 0 0 0-18zm-1 5v5l4.28 2.54.72-1.21-3.5-2.08V8H12z';
          var P_SEARCH = 'M15.5 14h-.79l-.28-.27A6.471 6.471 0 0 0 16 9.5 6.5 6.5 0 1 0 9.5 16c1.61 0 3.09-.59 4.23-1.57l.27.28v.79l5 4.99L20.49 19l-4.99-5zm-6 0C7.01 14 5 11.99 5 9.5S7.01 5 9.5 5 14 7.01 14 9.5 11.99 14 9.5 14z';
          var P_FILL = 'M5 15h2V8.41L18.59 20 20 18.59 8.41 7H15V5H5v10z';

          function srHistGet() {
            try { var a = JSON.parse(localStorage.getItem('yt_hist') || '[]'); return Array.isArray(a) ? a : []; } catch (e) { return []; }
          }
          function srHistSet(a) { try { localStorage.setItem('yt_hist', JSON.stringify(a.slice(0, 15))); } catch (e) {} }
          function srHistAdd(q) {
            var a = srHistGet().filter(function (x) { return String(x).toLowerCase() !== q.toLowerCase(); });
            a.unshift(q);
            srHistSet(a);
          }

          var sr = mkDiv('');
          sr.id = 'ytl-sr';
          var srPill = mkDiv('pill');
          var srBack = mkIcon('ic', P_BACK, 24);
          var srInput = document.createElement('input');
          srInput.type = 'text';
          srInput.placeholder = SR_HINT;
          srInput.setAttribute('enterkeyhint', 'search');
          srInput.setAttribute('autocomplete', 'off');
          srInput.setAttribute('autocapitalize', 'off');
          srInput.setAttribute('spellcheck', 'false');
          var srClear = mkIcon('ic', P_CLEAR, 22);
          srClear.style.display = 'none';
          srPill.appendChild(srBack);
          srPill.appendChild(srInput);
          srPill.appendChild(srClear);
          var srChips = mkDiv('chips');
          var srChipEls = [];
          SR_FILTERS.forEach(function (f) {
            var c = document.createElement('button');
            c.className = 'chip' + (f[0] === srFilter ? ' on' : '');
            c.textContent = f[1];
            c.addEventListener('click', function () {
              srFilter = f[0];
              srChipEls.forEach(function (e, i) {
                if (SR_FILTERS[i][0] === srFilter) e.classList.add('on'); else e.classList.remove('on');
              });
              if (srQuery) runSearch(srQuery);            // ganti filter -> cari ulang dengan filter itu
            });
            srChips.appendChild(c);
            srChipEls.push(c);
          });
          var srBody = mkDiv('body');
          sr.appendChild(srPill);
          sr.appendChild(srChips);
          sr.appendChild(srBody);
          document.documentElement.appendChild(sr);

          function srMsg(text) {
            srBody.textContent = '';
            var d = mkDiv('msg');
            d.textContent = text;
            srBody.appendChild(d);
          }
          // layar pencarian berhenti DI ATAS mini player supaya kontrol lagu tetap terlihat (seperti aplikasi resmi)
          function srFixBottom() { sr.style.bottom = bottomAboveMini() + 'px'; }
          function srIconEl(d) {
            var w = mkDiv('lead');
            var ic = mkIcon('', d, 22);
            ic.style.cssText = 'background:none;border:0;padding:0;line-height:0';
            w.appendChild(ic);
            return w;
          }
          function srFillBtn(text) {
            var b = mkIcon('ic', P_FILL, 22);
            b.addEventListener('click', function (ev) {      // salin teks ke kolom cari tanpa mencari
              ev.stopPropagation();
              srInput.value = text;
              onType();
              try { srInput.focus(); } catch (e) {}
            });
            return b;
          }
          function srTextRow(text, leadPath, onDelete) {
            var row = mkDiv('row');
            row.appendChild(srIconEl(leadPath));
            var rt = mkDiv('rt');
            var b = document.createElement('b');
            b.textContent = text;
            rt.appendChild(b);
            row.appendChild(rt);
            row.appendChild(srFillBtn(text));
            if (onDelete) {
              var x = mkIcon('ic', P_CLEAR, 20);
              x.addEventListener('click', function (ev) { ev.stopPropagation(); onDelete(); });
              row.appendChild(x);
            }
            row.addEventListener('click', function () { submitQuery(text); });
            return row;
          }
          function showHist() {
            srMode = 'hist';
            srBody.textContent = '';
            var h = srHistGet();
            if (!h.length) { srMsg('Cari lagu, artis, album, atau lirik.'); return; }
            var sec = mkDiv('sec');
            var lb = document.createElement('span');
            lb.textContent = 'Pencarian terakhir';
            var all = document.createElement('button');
            all.textContent = 'Hapus semua';
            all.addEventListener('click', function () { srHistSet([]); showHist(); });
            sec.appendChild(lb);
            sec.appendChild(all);
            srBody.appendChild(sec);
            h.forEach(function (t) {
              srBody.appendChild(srTextRow(t, P_CLOCK, function () {
                srHistSet(srHistGet().filter(function (x) { return x !== t; }));
                showHist();
              }));
            });
          }
          function showSuggestions(list) {
            srMode = 'sugg';
            srBody.textContent = '';
            if (!list.length) { srMsg('Tekan Enter untuk mencari "' + srQuery + '"'); return; }
            list.forEach(function (it) { srBody.appendChild(srTextRow(it.text, it.hist ? P_CLOCK : P_SEARCH, null)); });
          }

          // ---- akses data situs (sama dengan yang dipakai halaman) ----
          function innertube(path, body) {
            var key = '', ctxo = null;
            try {
              var cfg = window.ytcfg;
              if (cfg && cfg.get) { key = cfg.get('INNERTUBE_API_KEY') || ''; ctxo = cfg.get('INNERTUBE_CONTEXT') || null; }
            } catch (e) {}
            if (!ctxo) ctxo = { client: { clientName: 'WEB_REMIX', clientVersion: '1.20241203.01.00', hl: 'id', gl: 'ID' } };
            var payload = { context: ctxo };
            for (var k in body) payload[k] = body[k];
            var url = path + '?prettyPrint=false' + (key ? '&key=' + encodeURIComponent(key) : '');
            return fetch(url, {
              method: 'POST', credentials: 'include',
              headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(payload)
            }).then(function (r) {
              if (!r.ok) throw new Error('http ' + r.status);
              return r.json();
            });
          }
          function runsText(x) {
            var rr = x && x.runs, t = '';
            if (!rr) return '';
            for (var i = 0; i < rr.length; i++) t += rr[i].text || '';
            return t;
          }
          function firstKey(o, key, d) {
            if (!o || typeof o !== 'object' || d > 14) return undefined;
            if (Object.prototype.hasOwnProperty.call(o, key)) return o[key];
            for (var k in o) {
              var r = firstKey(o[k], key, d + 1);
              if (r !== undefined) return r;
            }
            return undefined;
          }
          function collect(o, names, out, d) {
            if (!o || typeof o !== 'object' || d > 40) return;
            if (Array.isArray(o)) { for (var i = 0; i < o.length; i++) collect(o[i], names, out, d + 1); return; }
            for (var k in o) {
              if (names.indexOf(k) >= 0) out.push({ k: k, v: o[k] });
              collect(o[k], names, out, d + 1);
            }
          }
          function parseSuggestions(j) {
            var found = [];
            collect(j, ['searchSuggestionRenderer', 'historySuggestionRenderer'], found, 0);
            var out = [], seen = {};
            for (var i = 0; i < found.length && out.length < 8; i++) {
              var v = found[i].v;
              var text = runsText(v.suggestion) || firstKey(v, 'query', 6) || '';
              if (!text || seen[text.toLowerCase()]) continue;
              seen[text.toLowerCase()] = 1;
              out.push({ text: text, hist: found[i].k === 'historySuggestionRenderer' });
            }
            return out;
          }
          function thumbOf(o) {
            var t = firstKey(o, 'thumbnails', 8);
            return (t && t.length) ? (t[Math.min(1, t.length - 1)].url || '') : '';
          }
          function classify(vid, bid) {
            if (vid) return 'song';
            if (!bid) return 'other';
            if (bid.indexOf('UC') === 0) return 'artist';
            if (bid.indexOf('MPRE') === 0 || bid.indexOf('OLAK') === 0) return 'album';
            return 'playlist';
          }
          function parseRow(r) {
            var cols = r.flexColumns || [];
            function col(i) {
              var c = cols[i] && cols[i].musicResponsiveListItemFlexColumnRenderer;
              return c ? runsText(c.text) : '';
            }
            var vid = (r.playlistItemData && r.playlistItemData.videoId) || firstKey(r.overlay || {}, 'videoId', 12) || '';
            var nav = r.navigationEndpoint || {};
            var bid = (nav.browseEndpoint && nav.browseEndpoint.browseId) || '';
            var title = col(0);
            if (!title || (!vid && !bid)) return null;
            return { title: title, sub: col(1), thumb: thumbOf(r), vid: vid, bid: bid, kind: classify(vid, bid) };
          }
          function parseCard(c) {
            var title = runsText(c.title);
            var vid = firstKey(c.title || {}, 'videoId', 8) || firstKey(c.onTap || {}, 'videoId', 8) || '';
            var bid = firstKey(c.title || {}, 'browseId', 8) || '';
            if (!title || (!vid && !bid)) return null;
            return { title: title, sub: runsText(c.subtitle), thumb: thumbOf(c.thumbnail || {}), vid: vid, bid: bid, kind: classify(vid, bid) };
          }
          function parseResults(j) {
            var found = [];
            collect(j, ['musicResponsiveListItemRenderer', 'musicCardShelfRenderer'], found, 0);
            var out = [], seen = {};
            for (var i = 0; i < found.length && out.length < 40; i++) {
              var it = found[i].k === 'musicCardShelfRenderer' ? parseCard(found[i].v) : parseRow(found[i].v);
              if (!it) continue;
              var key = it.vid || it.bid || it.title;
              if (seen[key]) continue;
              seen[key] = 1;
              out.push(it);
            }
            return out;
          }

          // ---- navigasi lewat router situs, dengan cadangan muat ulang ----
          function ytNavigate(endpoint, isDone, fallbackUrl) {
            try {
              var app = document.querySelector('ytmusic-app');
              if (app) app.dispatchEvent(new CustomEvent('yt-navigate', { bubbles: true, composed: true, detail: { endpoint: endpoint } }));
            } catch (e) {}
            setTimeout(function () { if (!isDone()) location.href = fallbackUrl; }, 1500);
          }
          function openYtmSearch(q) {
            var enc = encodeURIComponent(q);
            ytNavigate({
              commandMetadata: { webCommandMetadata: { url: '/search?q=' + enc, webPageType: 'WEB_PAGE_TYPE_SEARCH' } },
              searchEndpoint: { query: q }
            }, function () { return (location.pathname || '').indexOf('/search') === 0; }, '/search?q=' + enc);
          }
          function openBrowse(bid) {
            ytNavigate({
              commandMetadata: { webCommandMetadata: { url: '/browse/' + bid, webPageType: 'WEB_PAGE_TYPE_BROWSE' } },
              browseEndpoint: { browseId: bid }
            }, function () {
              var p = location.pathname || '';
              return p.indexOf('/browse') === 0 || p.indexOf('/channel') === 0 || p.indexOf('/playlist') === 0;
            }, '/browse/' + bid);
          }
          function openItem(it) {
            if (it.vid) { try { srInput.blur(); } catch (e) {} play(it.vid); return; }   // layar pencarian tetap terbuka
            closeSearch();
            if (it.bid) openBrowse(it.bid);
          }

          function renderResults(items) {
            srMode = 'res';
            srItems = items;
            srBody.textContent = '';
            items.forEach(function (it) {
              var row = mkDiv('row');
              var im = document.createElement('img');
              im.decoding = 'async';
              if (it.kind === 'artist') im.className = 'round';
              if (it.thumb) im.src = it.thumb;
              var rt = mkDiv('rt');
              var b = document.createElement('b');
              b.textContent = it.title;
              var sp = document.createElement('span');
              sp.textContent = it.sub;
              rt.appendChild(b);
              rt.appendChild(sp);
              var tw = mkDiv('thw');
              tw.appendChild(im);
              row.__vid = it.vid || '';
              row.appendChild(tw);
              row.appendChild(rt);
              row.addEventListener('click', function () { openItem(it); });
              srBody.appendChild(row);
            });
            srBody.scrollTop = 0;
          }
          function runSearch(q) {
            var id = ++srReqId;
            srMode = 'res';
            srItems = null;
            srMsg('Mencari\u2026');
            var body = { query: q };
            if (srFilter) body.params = 'EgWKAQ' + srFilter + 'AWoMEA4QChADEAQQCRAF';
            innertube('/youtubei/v1/search', body).then(function (j) {
              if (id !== srReqId || !srOpen) return;
              var items = parseResults(j);
              if (!items.length) {
                if (j && j.contents) { srMsg('Tidak ada hasil untuk "' + q + '"'); return; }
                throw new Error('format');
              }
              renderResults(items);
            }).catch(function () {
              if (id !== srReqId || !srOpen) return;
              closeSearch();             // cadangan: serahkan ke halaman hasil pencarian situs sendiri
              openYtmSearch(q);
            });
          }
          function submitQuery(q) {
            q = String(q || '').trim();
            if (!q) return;
            srInput.value = q;
            srQuery = q;
            srClear.style.display = 'block';
            try { srInput.blur(); } catch (e) {}
            srHistAdd(q);
            runSearch(q);
          }
          function onType() {
            var v = srInput.value;
            srQuery = v.trim();
            srClear.style.display = v ? 'block' : 'none';
            if (srSuggTimer) clearTimeout(srSuggTimer);
            srReqId++;
            if (!srQuery) { srItems = null; showHist(); return; }
            var qq = srQuery;
            var mine = srHistGet().filter(function (x) { return String(x).toLowerCase().indexOf(qq.toLowerCase()) >= 0; })
              .slice(0, 3).map(function (t) { return { text: t, hist: true }; });
            showSuggestions(mine);
            srSuggTimer = setTimeout(function () {
              innertube('/youtubei/v1/music/get_search_suggestions', { input: qq }).then(function (j) {
                if (!srOpen || srInput.value.trim() !== qq || srMode !== 'sugg') return;
                var list = mine.slice();
                parseSuggestions(j).forEach(function (s) {
                  for (var i = 0; i < list.length; i++) { if (list[i].text.toLowerCase() === s.text.toLowerCase()) return; }
                  list.push(s);
                });
                showSuggestions(list.slice(0, 10));
              }).catch(function () {});
            }, 180);
          }

          srBack.addEventListener('click', function () { closeSearch(); });
          srClear.addEventListener('click', function () {
            srInput.value = '';
            onType();
            try { srInput.focus(); } catch (e) {}
          });
          srInput.addEventListener('input', onType);
          srInput.addEventListener('keydown', function (ev) {
            if (ev.key === 'Enter' || ev.keyCode === 13) {
              if (ev.preventDefault) ev.preventDefault();
              submitQuery(srInput.value);
            }
          });
          // menggulir daftar -> keyboard turun
          srBody.addEventListener('touchstart', function () {
            if (document.activeElement === srInput) { try { srInput.blur(); } catch (e) {} }
          }, { passive: true });

          function openSearch(prefill) {
            if (srOpen) { try { srInput.focus(); } catch (e) {} return true; }
            if (isOpen) closePage();
            if (typeof prefill === 'string' && prefill.trim()) {
              srInput.value = prefill.trim();
              srQuery = prefill.trim();
              srItems = null;
              srClear.style.display = 'block';
              srOpen = true;
              onType();                      // tampilkan saran untuk teks itu
            } else {
              srOpen = true;
              if (srItems && srQuery) { srInput.value = srQuery; srClear.style.display = 'block'; renderResults(srItems); }
              else { srInput.value = ''; srQuery = ''; srClear.style.display = 'none'; showHist(); }
            }
            srFixBottom();
            void sr.offsetWidth;
            sr.classList.add('open');
            kickNav();
            if (srMode !== 'res') { try { srInput.focus(); } catch (e) {} }
            return true;
          }
          function closeSearch() {
            if (!srOpen) return;
            srOpen = false;
            srReqId++;
            sr.classList.remove('open');
            try { srInput.blur(); } catch (e) {}
            kickNav();
            refresh();
          }
          window.__ytSearchOpen = function () { return openSearch(null); };
          window.__ytSearchIsOpen = function () { return srOpen; };
          // 1 = kolom terfokus (native lalu menampilkan keyboard), 2 = hasil sedang ditampilkan (tidak perlu keyboard), null = layar tertutup
          window.__ytSearchFocus = function () {
            if (!srOpen) return null;
            if (srMode === 'res' && srQuery) return 2;
            try { srInput.focus(); } catch (e) {}
            return (document.activeElement === srInput) ? 1 : 0;
          };
          window.__ytSrForget = function () { srReturn = false; };

          // Kolom cari bawaan situs dialihkan ke layar ini (ketukan pada ikon/kolom cari, atau fokus pada kolomnya)
          document.addEventListener('click', function (ev) {
            if (srOpen) return;
            var path = ev.composedPath ? ev.composedPath() : [ev.target];
            var inNav = false, hit = false;
            for (var i = 0; i < path.length; i++) {
              var n = path[i];
              if (!n || !n.tagName) continue;
              if (n.tagName === 'YTMUSIC-NAV-BAR') inNav = true;
              if (n.tagName === 'YTMUSIC-SEARCH-BOX') hit = true;
              if (n.getAttribute && /^(Telusuri|Cari|Search)/i.test(n.getAttribute('aria-label') || '')) hit = true;
            }
            if (inNav && hit) {
              ev.preventDefault();
              ev.stopPropagation();
              ev.stopImmediatePropagation();
              var q = '';
              if ((location.pathname || '').indexOf('/search') === 0) q = new URLSearchParams(location.search).get('q') || '';
              openSearch(q);
            }
          }, true);
          document.addEventListener('focusin', function (ev) {
            if (srOpen) return;
            var t = ev.target;
            if (!t || t.tagName !== 'INPUT' || !t.closest) return;
            if (t.closest('#ytl-sr') || t.closest('#ytl-lyr')) return;
            if (t.closest('ytmusic-search-box') || t.closest('ytmusic-nav-bar')) {
              try { t.blur(); } catch (e) {}
              var q = '';
              if ((location.pathname || '').indexOf('/search') === 0) q = new URLSearchParams(location.search).get('q') || '';
              openSearch(q);
            }
          }, true);
          // bagian bawah layar mengikuti mini player yang muncul/hilang
          setInterval(function () {
            if (srOpen) srFixBottom();
            if (isOpen) pageFixBottom();
          }, 300);

          // ===== Lirik tersinkron DI DALAM tab "Lirik" bawaan (sumber: LRCLIB, diunduh oleh aplikasi) =====
          // Panel dipasang tepat di bawah deretan tab (Berikutnya | Lirik | Komentar | Terkait) dan hanya tampil
          // saat tab "Lirik" terpilih DAN lirik tersinkron tersedia. Kalau tidak, lirik biasa milik situs tetap terlihat.
          var lyrCache = {}, lyrAsked = {}, lyrPending = {}, lyrSeq = 0, lyrSeen = { key: '', n: 0 };
          var lyrLines = null, lyrEls = [], lyrIdx = -1, lyrKey = '', lyrShown = false, lyrRaf = 0, lyrTabEl = null;
          var lyrUserUntil = 0, lyrClickSel = false, lyrScrollAnim = 0, lyrDismissed = '', lyrSeeking = false;
          var P_PLAY = 'M8 5v14l11-7z';
          var P_PAUSE = 'M6 19h4V5H6v14zm8-14v14h4V5h-4z';
          // Baris dinyalakan SEDIKIT SEBELUM waktunya (detik) untuk menutup jeda tampilan + jeda keluaran audio.
          // Bisa disetel dengan tombol - / + di pojok panel (tersimpan di HP).
          var lyrOff = 0.5;
          var lyrSize = 22;   // px untuk baris biasa; baris aktif 1,36x. Bisa disetel di menu titik tiga.
          try {
            var sz = parseFloat(localStorage.getItem('yt_lyr_sz'));
            if (isFinite(sz)) lyrSize = Math.max(14, Math.min(36, sz));
          } catch (e) {}
          try {
            var so = parseFloat(localStorage.getItem('yt_lyr_off'));
            if (isFinite(so)) lyrOff = Math.max(-2, Math.min(3, so));
          } catch (e) {}

          // "[01:23.45] teks" -> [{t: detik, text}] urut waktu (satu baris boleh punya beberapa penanda waktu)
          function parseLrc(txt) {
            var out = [];
            var lines = String(txt || '').split(/\r?\n/);
            var re = /\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?\]/g;
            for (var i = 0; i < lines.length; i++) {
              var line = lines[i];
              var stamps = [];
              var m;
              re.lastIndex = 0;
              while ((m = re.exec(line)) !== null) {
                var frac = m[3] ? parseFloat('0.' + m[3]) : 0;
                stamps.push(parseInt(m[1], 10) * 60 + parseInt(m[2], 10) + frac);
              }
              var text = line.replace(/\[[^\]]*\]/g, '').trim();
              if (!stamps.length || !text) continue;
              for (var k = 0; k < stamps.length; k++) out.push({ t: stamps[k], text: text });
            }
            out.sort(function (a, b) { return a.t - b.t; });
            return out;
          }
          window.__ytParseLrc = parseLrc;

          function mkIcon(cls, d, size) {
            var ns = 'http://www.w3.org/2000/svg';
            var b = document.createElement('button');
            if (cls) b.className = cls;
            var sv = document.createElementNS(ns, 'svg');
            sv.setAttribute('viewBox', '0 0 24 24');
            sv.setAttribute('width', String(size || 24));
            sv.setAttribute('height', String(size || 24));
            var pth = document.createElementNS(ns, 'path');
            pth.setAttribute('d', d);
            pth.setAttribute('fill', '#fff');
            sv.appendChild(pth);
            b.appendChild(sv);
            b.__path = pth;
            return b;
          }
          function mkDiv(cls) { var d = document.createElement('div'); d.className = cls; return d; }

          // Layar penuh seperti tampilan lirik aplikasi resmi: header, daftar lirik, bilah progres, putar/jeda, bagikan
          var lyr = mkDiv('');
          lyr.id = 'ytl-lyr';
          var lyrHead = mkDiv('head');
          var bClose = mkIcon('ic', 'M7.41 8.59L12 13.17l4.59-4.58L18 10l-6 6-6-6z', 28);
          var lyrTt = mkDiv('tt');
          var lyrTitle = document.createElement('b');
          var lyrArtist = document.createElement('span');
          lyrTt.appendChild(lyrTitle);
          lyrTt.appendChild(lyrArtist);
          var bMore = mkIcon('ic', 'M12 8c1.1 0 2-.9 2-2s-.9-2-2-2-2 .9-2 2 .9 2 2 2zm0 2c-1.1 0-2 .9-2 2s.9 2 2 2 2-.9 2-2-.9-2-2-2zm0 6c-1.1 0-2 .9-2 2s.9 2 2 2 2-.9 2-2-.9-2-2-2z', 24);
          lyrHead.appendChild(bClose);
          lyrHead.appendChild(lyrTt);
          lyrHead.appendChild(bMore);

          // menu titik tiga: penyetelan sinkron
          var lyrMenu = mkDiv('menu');
          var mLbl = document.createElement('div');
          mLbl.textContent = 'Sinkron lirik';
          var mRow = mkDiv('row');
          var bMinus = document.createElement('button');
          bMinus.textContent = '\u2212';
          var lyrOffLbl = document.createElement('span');
          var bPlus = document.createElement('button');
          bPlus.textContent = '+';
          mRow.appendChild(bMinus);
          mRow.appendChild(lyrOffLbl);
          mRow.appendChild(bPlus);
          var mHint = mkDiv('hint');
          mHint.textContent = 'Naikkan (+) bila lirik terasa telat, turunkan (\u2212) bila terlalu cepat.';
          lyrMenu.appendChild(mLbl);
          lyrMenu.appendChild(mRow);
          lyrMenu.appendChild(mHint);
          var sLbl = mkDiv('sec');
          sLbl.textContent = 'Ukuran teks';
          var sRow = mkDiv('row');
          var bSmaller = document.createElement('button');
          bSmaller.textContent = 'A−';
          var lyrSizeLbl = document.createElement('span');
          var bBigger = document.createElement('button');
          bBigger.textContent = 'A+';
          sRow.appendChild(bSmaller);
          sRow.appendChild(lyrSizeLbl);
          sRow.appendChild(bBigger);
          lyrMenu.appendChild(sLbl);
          lyrMenu.appendChild(sRow);

          var lyrList = mkDiv('list');
          var lyrBot = mkDiv('bot');
          var lyrSk = mkDiv('sk');
          var lyrTrk = mkDiv('trk');
          var lyrFill = mkDiv('fill');
          var lyrDot = mkDiv('dot');
          lyrTrk.appendChild(lyrFill);
          lyrTrk.appendChild(lyrDot);
          lyrSk.appendChild(lyrTrk);
          var lyrTimes = mkDiv('times');
          var lyrCur = document.createElement('span');
          var lyrTot = document.createElement('span');
          lyrTimes.appendChild(lyrCur);
          lyrTimes.appendChild(lyrTot);
          var lyrCtl = mkDiv('ctl');
          var bPP = mkIcon('pp', P_PAUSE, 36);
          var bShare = mkIcon('ic share', 'M18 16.08c-.76 0-1.44.3-1.96.77L8.91 12.7c.05-.23.09-.46.09-.7s-.04-.47-.09-.7l7.05-4.11c.54.5 1.25.81 2.04.81 1.66 0 3-1.34 3-3s-1.34-3-3-3-3 1.34-3 3c0 .24.04.47.09.7L8.04 9.81C7.5 9.31 6.79 9 6 9c-1.66 0-3 1.34-3 3s1.34 3 3 3c.79 0 1.5-.31 2.04-.81l7.12 4.16c-.05.21-.08.43-.08.65 0 1.61 1.31 2.92 2.92 2.92s2.92-1.31 2.92-2.92-1.31-2.92-2.92-2.92z', 24);
          lyrCtl.appendChild(bPP);
          lyrCtl.appendChild(bShare);
          lyrBot.appendChild(lyrSk);
          lyrBot.appendChild(lyrTimes);
          lyrBot.appendChild(lyrCtl);
          lyr.appendChild(lyrHead);
          lyr.appendChild(lyrMenu);
          lyr.appendChild(lyrList);
          lyr.appendChild(lyrBot);
          document.documentElement.appendChild(lyr);

          function setOff(v) {
            lyrOff = Math.max(-2, Math.min(3, Math.round(v * 100) / 100));
            lyrOffLbl.textContent = (lyrOff >= 0 ? '+' : '') + lyrOff.toFixed(2) + ' dtk';
            try { localStorage.setItem('yt_lyr_off', String(lyrOff)); } catch (e) {}
          }
          setOff(lyrOff);
          function setSize(v) {
            lyrSize = Math.max(14, Math.min(36, Math.round(v)));
            lyr.style.setProperty('--lysz', lyrSize + 'px');
            lyrSizeLbl.textContent = lyrSize + ' px';
            try { localStorage.setItem('yt_lyr_sz', String(lyrSize)); } catch (e) {}
            // ukuran berubah -> posisi baris berubah; pusatkan lagi baris yang sedang menyala
            setTimeout(function () { if (lyrIdx >= 0 && lyrEls[lyrIdx]) animateTo(lyrEls[lyrIdx]); }, 40);
          }
          setSize(lyrSize);
          bSmaller.addEventListener('click', function () { setSize(lyrSize - 2); });
          bBigger.addEventListener('click', function () { setSize(lyrSize + 2); });
          bMinus.addEventListener('click', function () { setOff(lyrOff - 0.25); });
          bPlus.addEventListener('click', function () { setOff(lyrOff + 0.25); });
          bMore.addEventListener('click', function () {
            if (lyrMenu.classList.contains('show')) lyrMenu.classList.remove('show'); else lyrMenu.classList.add('show');
          });
          bClose.addEventListener('click', function () { dismissLyr(); });
          bPP.addEventListener('click', function () {
            var v = document.querySelector('video');
            if (!v) return;
            if (v.paused) { try { v.play(); } catch (e) {} } else { try { v.pause(); } catch (e) {} }
          });
          bShare.addEventListener('click', function () {
            var t = currentTrack();
            if (!t) return;
            var txt = t.title + (t.artist ? ' - ' + t.artist : '') + '\nhttps://music.youtube.com/watch?v=' + t.id;
            try { AndroidBridge.share(txt); } catch (e) {}
          });
          // geser / ketuk bilah progres untuk berpindah posisi
          function seekFrom(ev) {
            var pt = (ev.touches && ev.touches[0]) || (ev.changedTouches && ev.changedTouches[0]) || ev;
            var r = lyrSk.getBoundingClientRect();
            var ratio = Math.min(1, Math.max(0, (pt.clientX - r.left) / (r.width || 1)));
            var v = document.querySelector('video');
            if (v && v.duration && isFinite(v.duration)) v.currentTime = ratio * v.duration;
          }
          lyrSk.addEventListener('touchstart', function (e) { lyrSeeking = true; seekFrom(e); }, { passive: true });
          lyrSk.addEventListener('touchmove', function (e) { if (lyrSeeking) { seekFrom(e); if (e.cancelable) e.preventDefault(); } }, { passive: false });
          lyrSk.addEventListener('touchend', function () { lyrSeeking = false; }, { passive: true });
          lyrSk.addEventListener('click', seekFrom);

          // jari menggulir sendiri -> jangan ditarik balik oleh gulir otomatis selama 4 detik
          function userScrolling() {
            lyrUserUntil = Date.now() + 4000;
            if (lyrScrollAnim) { cancelAnimationFrame(lyrScrollAnim); lyrScrollAnim = 0; }
            lyrMenu.classList.remove('show');
          }
          lyrList.addEventListener('touchstart', userScrolling, { passive: true });
          lyrList.addEventListener('wheel', userScrolling, { passive: true });

          function keyOf(t) { return t.id + '|' + t.title; }

          // ---- unduh (diminta lebih awal supaya sudah siap saat tab dibuka) ----
          function requestLyrics(t) {
            var key = keyOf(t);
            lyrAsked[key] = 1;
            var v = document.querySelector('video');
            var dur = (v && isFinite(v.duration)) ? Math.round(v.duration) : 0;
            var reqId = 'r' + (++lyrSeq);
            lyrPending[reqId] = key;
            try { AndroidBridge.fetchLyrics(reqId, t.title, t.artist, dur); }
            catch (e) { delete lyrPending[reqId]; lyrCache[key] = null; }
          }
          // judul di mini player kadang terlambat berganti dibanding alamat -> minta hanya setelah judul stabil
          function prefetchLyrics() {
            if (location.pathname !== '/watch') return;
            var t = currentTrack();
            if (!t) return;
            var key = keyOf(t);
            if (lyrCache[key] !== undefined || lyrAsked[key]) return;
            if (lyrSeen.key !== key) { lyrSeen.key = key; lyrSeen.n = 1; return; }
            if (++lyrSeen.n >= 2) requestLyrics(t);
          }
          // dipanggil oleh aplikasi setelah lirik selesai diunduh ("" = tidak ada)
          window.__ytLyrDone = function (reqId, lrc) {
            var key = lyrPending[reqId];
            if (key === undefined) return;
            delete lyrPending[reqId];
            var lines = parseLrc(lrc);
            lyrCache[key] = lines.length ? lines : null;
          };

          // ---- tab "Lirik" bawaan situs ----
          function isTabEl(n) {
            return n && n.tagName && (n.tagName === 'TP-YT-PAPER-TAB' || (n.getAttribute && n.getAttribute('role') === 'tab'));
          }
          function isLyrText(n) { return /^\s*(Lirik|Lyrics)\s*$/i.test(n.textContent || ''); }
          function findLyrTab() {
            var tabs = document.querySelectorAll('tp-yt-paper-tab, [role="tab"]');
            for (var i = 0; i < tabs.length; i++) {
              if (!isLyrText(tabs[i])) continue;
              var r = tabs[i].getBoundingClientRect();
              if (r.width > 4) return tabs[i];
            }
            return null;
          }
          function isSel(t) {
            return t.getAttribute('aria-selected') === 'true' || (t.classList && t.classList.contains('iron-selected')) ||
                   (t.hasAttribute && t.hasAttribute('selected'));
          }
          function tabIsSelected(tab) {
            var strip = tab.closest ? tab.closest('tp-yt-paper-tabs') : null;
            var tabs = (strip || document).querySelectorAll('tp-yt-paper-tab, [role="tab"]');
            var any = false;
            for (var i = 0; i < tabs.length; i++) { if (isSel(tabs[i])) any = true; }
            if (any) return isSel(tab);       // atribut terpilih tersedia -> andalkan itu
            return lyrClickSel;               // cadangan: ingat tab yang terakhir diketuk
          }
          document.addEventListener('click', function (ev) {
            var path = ev.composedPath ? ev.composedPath() : [ev.target];
            for (var i = 0; i < path.length; i++) {
              var n = path[i];
              if (!n || !n.tagName) continue;
              if (n.tagName === 'YTMUSIC-PLAYER-PAGE' || n.tagName === 'BODY') break;
              if (isTabEl(n)) { lyrClickSel = isLyrText(n); break; }
            }
          }, true);

          // ---- tampilan ----
          function renderLines(lines) {
            lyrList.textContent = '';
            lyrEls = [];
            lyrIdx = -1;
            lines.forEach(function (l) {
              var d = document.createElement('div');
              d.className = 'ly-line';
              d.textContent = l.text;
              d.addEventListener('click', function () {
                var v = document.querySelector('video');
                if (!v) return;
                v.currentTime = Math.max(0, l.t - lyrOff + 0.05);   // ketuk baris -> lompat ke bagian itu
                lyrUserUntil = 0;
                if (v.paused) { try { v.play(); } catch (e) {} }
              });
              lyrList.appendChild(d);
              lyrEls.push(d);
            });
            lyrList.scrollTop = 0;
          }
          // gulir sendiri 260 md (gulir halus bawaan peramban lambat dan membuat baris terasa tertinggal)
          function animateTo(el) {
            var target = Math.max(0, el.offsetTop - (lyrList.clientHeight / 2) + (el.offsetHeight / 2));
            var from = lyrList.scrollTop, start = Date.now();
            if (lyrScrollAnim) cancelAnimationFrame(lyrScrollAnim);
            function step() {
              var p = Math.min(1, (Date.now() - start) / 260);
              lyrList.scrollTop = from + (target - from) * (1 - Math.pow(1 - p, 3));
              lyrScrollAnim = p < 1 ? requestAnimationFrame(step) : 0;
            }
            step();
          }
          function syncLyrics() {
            if (!lyrLines || !lyrLines.length) return;
            var v = document.querySelector('video');
            if (!v) return;
            var ct = v.currentTime + lyrOff;
            var idx = -1;
            var i = (lyrIdx >= 0 && lyrLines[lyrIdx].t <= ct) ? lyrIdx : 0;
            while (i < lyrLines.length && lyrLines[i].t <= ct) { idx = i; i++; }
            if (idx === lyrIdx) return;
            if (lyrIdx >= 0 && lyrEls[lyrIdx]) lyrEls[lyrIdx].classList.remove('on');
            lyrIdx = idx;
            if (idx >= 0 && lyrEls[idx]) {
              lyrEls[idx].classList.add('on');
              if (Date.now() > lyrUserUntil) animateTo(lyrEls[idx]);
            }
          }
          function lyrFmt(t) {
            t = Math.max(0, Math.floor(t || 0));
            var m = Math.floor(t / 60), sc = t % 60;
            return m + ':' + (sc < 10 ? '0' : '') + sc;
          }
          function updateBar() {
            var v = document.querySelector('video');
            if (!v) return;
            var dur = (v.duration && isFinite(v.duration)) ? v.duration : 0;
            var ct = v.currentTime || 0;
            var pr = dur > 0 ? Math.min(100, Math.max(0, (ct / dur) * 100)) : 0;
            lyrFill.style.width = pr + '%';
            lyrDot.style.left = pr + '%';
            var a1 = lyrFmt(ct), a2 = lyrFmt(dur);
            if (lyrCur.textContent !== a1) lyrCur.textContent = a1;
            if (lyrTot.textContent !== a2) lyrTot.textContent = a2;
            bPP.__path.setAttribute('d', v.paused ? P_PLAY : P_PAUSE);
          }
          function hideLyr() {
            if (!lyrShown) return;
            lyrShown = false;
            lyr.classList.remove('open');
            lyrMenu.classList.remove('show');
          }
          function lyrFrame() {
            lyrRaf = 0;
            if (!lyrShown) return;
            syncLyrics();
            updateBar();
            lyrRaf = requestAnimationFrame(lyrFrame);
          }
          function showLyr(t) {
            if (lyrTitle.textContent !== t.title) lyrTitle.textContent = t.title;
            if (lyrArtist.textContent !== t.artist) lyrArtist.textContent = t.artist;
            if (!lyrShown) {
              lyrShown = true;
              lyr.classList.add('open');
            }
            if (!lyrRaf) lyrRaf = requestAnimationFrame(lyrFrame);
          }
          // tombol panah turun / Kembali: tutup mode lirik dan kembali ke tab pertama supaya tab Lirik tidak terus terpilih
          function dismissLyr() {
            var t = currentTrack();
            lyrDismissed = t ? keyOf(t) : lyrKey;
            hideLyr();
            var strip = (lyrTabEl && lyrTabEl.closest) ? lyrTabEl.closest('tp-yt-paper-tabs') : null;
            var all = (strip || document).querySelectorAll('tp-yt-paper-tab, [role="tab"]');
            for (var i = 0; i < all.length; i++) {
              if (!isLyrText(all[i])) {
                lyrClickSel = false;
                try { all[i].click(); } catch (e) {}
                break;
              }
            }
          }
          // penentu tampil / tidak (ringan; 4x per detik)
          function lyrTick() {
            if (!active() || location.pathname !== '/watch') { hideLyr(); return; }
            var tab = findLyrTab();
            var t = currentTrack();
            if (!tab || !t) { hideLyr(); return; }
            lyrTabEl = tab;
            if (!tabIsSelected(tab)) { lyrDismissed = ''; hideLyr(); return; }
            var key = keyOf(t);
            if (lyrDismissed === key) { hideLyr(); return; }   // baru saja ditutup pengguna
            if (key !== lyrKey) { lyrKey = key; lyrLines = null; lyrEls = []; lyrIdx = -1; }
            if (lyrCache[key] === undefined && !lyrAsked[key]) requestLyrics(t);   // belum sempat diunduh
            var lines = lyrCache[key];
            if (!lines) { hideLyr(); return; }      // belum ada / tidak ada -> lirik biasa milik situs tetap tampil
            if (lyrLines !== lines) { lyrLines = lines; renderLines(lines); }
            showLyr(t);
          }
          setInterval(lyrTick, 250);
          window.__ytLyrIsOpen = function () { return lyrShown; };

          // --- menu kiri: sembunyikan "Buka Aplikasi", ubah "Koleksi" jadi lokal ---
          function isKoleksi(tx) { return /^(Koleksi|Library)( Lokal)?/i.test(tx) && tx.length < 16; }
          function hideByText(selector, re) {
            var els = document.querySelectorAll(selector);
            for (var i = 0; i < els.length; i++) {
              var tx = (els[i].textContent || '').trim();
              if (tx.length < 40 && re.test(tx)) {
                var target = (els[i].closest && els[i].closest('.sign-in-link, yt-button-renderer')) || els[i];
                if (re.source.indexOf('Login') < 0) target = els[i];
                target.style.display = 'none';
              }
            }
          }

          // Popup bawaan situs: "Buka di aplikasi YouTube Music" -> tekan "Lain kali"
          var lastDismiss = 0;
          function visible(el) {
            if (!el || !el.getBoundingClientRect) return false;
            var r = el.getBoundingClientRect();
            if (r.width < 20 || r.height < 10) return false;
            var cs = window.getComputedStyle(el);
            return cs.display !== 'none' && cs.visibility !== 'hidden';
          }
          function dismissAppPrompt() {
            if (Date.now() - lastDismiss < 4000) return;
            var pops = document.querySelectorAll('ytmusic-popup-container, tp-yt-paper-dialog, ytmusic-dialog');
            for (var i = 0; i < pops.length; i++) {
              var p = pops[i];
              if (!/Buka di aplikasi|Open in the YouTube Music app|Open in app/i.test(p.textContent || '')) continue;
              var lists = [p.querySelectorAll('button'), p.querySelectorAll('yt-button-renderer, tp-yt-paper-button, a')];
              for (var j = 0; j < lists.length; j++) {
                for (var k = 0; k < lists[j].length; k++) {
                  var btn = lists[j][k];
                  if (/^(Lain kali|Not now|Maybe later|Tidak sekarang)/i.test((btn.textContent || '').trim()) && visible(btn)) {
                    lastDismiss = Date.now();
                    btn.click();
                    return;
                  }
                }
              }
            }
          }

          // Titik tiga di bilah atas tidak terpakai -> disembunyikan. Selain selector yang diketahui, dicari juga
          // tombol paling kanan yang bukan pencarian/suara/hapus (nama elemen situs tidak bisa dipastikan).
          function hideNavMenu() {
            var bar = document.querySelector('ytmusic-nav-bar');
            if (!bar) return;
            var known = bar.querySelectorAll('ytmusic-settings-button');
            for (var i = 0; i < known.length; i++) known[i].style.display = 'none';
            if ((location.pathname || '').indexOf('/search') === 0) return;
            var a = document.activeElement;
            if (a && a.tagName === 'INPUT') return;
            var W = window.innerWidth;
            var cands = bar.querySelectorAll('button, yt-icon-button, tp-yt-paper-icon-button');
            var best = null, bx = -1;
            var skip = /Telusuri|Cari|Search|Suara|Voice|Mikrofon|Microphone|Ucap|Speak|Hapus|Clear|Tutup|Close|Kembali|Back|Navigasi|Guide/i;
            for (var j = 0; j < cands.length; j++) {
              var c = cands[j];
              if (c.closest && (c.closest('ytmusic-search-box') || c.closest('[id*="search" i], [class*="search" i]'))) continue;
              if (skip.test((c.getAttribute('aria-label') || '') + ' ' + (c.id || ''))) continue;
              var r = c.getBoundingClientRect();
              if (r.width < 4 || r.height < 4) continue;
              var cx = r.left + r.width / 2;
              if (cx > W * 0.8 && cx > bx) { best = c; bx = cx; }
            }
            if (!best) return;
            var t = best, guard = 0;
            while (t.parentElement && t.parentElement !== bar && guard++ < 4 &&
                   t.parentElement.getBoundingClientRect().width < 80) t = t.parentElement;
            t.style.display = 'none';
          }

          // Kolom cari berbentuk pil (tinggi 48px, gelap #212121, tanpa garis tepi) dengan petunjuk "Cari lagu, artis, album, lirik...".
          // Struktur elemen situs tidak diketahui, jadi "baris pil" ditentukan dari UKURAN: pembungkus terkecil di atas
          // kolom teks yang lebarnya hampir sama dengan seluruh kotak cari. Pembungkus lain dibuat transparan tanpa garis.
          var SEARCH_HINT = 'Cari lagu, artis, album, lirik...';
          function noBorder(el) {
            el.style.setProperty('border', '0', 'important');
            el.style.setProperty('box-shadow', 'none', 'important');
          }
          function hasBorder(el) {
            var cs = window.getComputedStyle(el);
            return ((parseFloat(cs.borderTopWidth) || 0) + (parseFloat(cs.borderBottomWidth) || 0) +
                    (parseFloat(cs.borderLeftWidth) || 0)) > 0;
          }
          function styleSearchBox() {
            var inp = document.querySelector('ytmusic-search-box input') || document.querySelector('ytmusic-nav-bar input');
            if (!inp) return;
            if (inp.placeholder !== SEARCH_HINT) inp.placeholder = SEARCH_HINT;
            inp.style.setProperty('background', 'transparent', 'important');
            var chain = [], el = inp, n = 0, host = null;
            while (el && n++ < 8) {
              if (el.nodeType === 1) {
                if (el.tagName === 'YTMUSIC-NAV-BAR') break;
                chain.push(el);
                if (el.tagName === 'YTMUSIC-SEARCH-BOX') { host = el; break; }
              }
              el = el.parentElement || (el.getRootNode && el.getRootNode().host) || null;
            }
            if (!chain.length) return;
            var top = host || chain[chain.length - 1];
            var hostW = top.getBoundingClientRect().width;
            // Baris pil harus selebar seluruh kotak cari (>= 97%) supaya ikon kiri/kanan ada DI DALAM pil dan
            // menutupi ikon menu bilah atas di belakangnya. (Dengan batas 80% yang dulu, yang terpilih hanya
            // pembungkus kolom teks sehingga pil tidak penuh dan ikon menu tampak menumpuk.)
            var row = null;
            for (var i = 0; i < chain.length; i++) {
              var r = chain[i].getBoundingClientRect();
              if (r.width >= hostW * 0.97 && r.height >= 36) { row = chain[i]; break; }
            }
            if (!row) row = top;
            for (var j = 0; j < chain.length; j++) {
              var c = chain[j];
              if (c === row) continue;
              c.style.setProperty('background', 'transparent', 'important');
              if (hasBorder(c)) noBorder(c);
            }
            // saudara dari rantai: pembatas bergaris dihapus; area saran yang KOSONG (pendek, mis. 24px) tetap berlatar
            // hitam dan menimpa dasar pil -> dibuat transparan. Daftar saran yang berisi (tinggi >= 40px) tetap berlatar.
            for (var k = 0; k < chain.length; k++) {
              var par = chain[k].parentElement;
              if (!par) continue;
              for (var m = 0; m < par.children.length; m++) {
                var sib = par.children[m];
                if (sib === chain[k] || chain.indexOf(sib) >= 0) continue;
                if (hasBorder(sib)) noBorder(sib);
                if (sib.getBoundingClientRect().height < 40) sib.style.setProperty('background', 'transparent', 'important');
              }
            }
            row.style.setProperty('background-color', '#212121', 'important');
            row.style.setProperty('border-radius', '999px', 'important');
            row.style.setProperty('min-height', '48px', 'important');
            noBorder(row);
            // baris yang ikut memuat area saran kosong terlalu tinggi untuk pil -> batasi; saran yang muncul tetap terlihat di bawahnya
            var rr = row.getBoundingClientRect();
            if (row.__ytlMH || rr.height > 64) {
              row.__ytlMH = true;
              row.style.setProperty('max-height', '56px', 'important');
              row.style.setProperty('overflow', 'visible', 'important');
            }
          }

          // Chip filter hasil pencarian (kecil) dibuat pil; chip besar (kartu suasana hati/genre) dibiarkan apa adanya
          function styleChips() {
            var cs = document.querySelectorAll('ytmusic-chip-cloud-chip-renderer');
            for (var i = 0; i < cs.length; i++) {
              var c = cs[i];
              var r = c.getBoundingClientRect();
              if (r.height <= 0) continue;
              var small = r.height <= 56;
              if (small) c.classList.add('ytl-chip'); else c.classList.remove('ytl-chip');
              var sel = small && (c.hasAttribute('is-selected') || c.hasAttribute('selected') || c.classList.contains('selected'));
              if (sel) c.classList.add('ytl-chip-on'); else c.classList.remove('ytl-chip-on');
            }
          }

          // Info struktur halaman untuk perbaikan tampilan: tahan lama tab "Telusuri" di bilah bawah, lalu kirim tangkapan layarnya
          function descr(e) {
            var r = e.getBoundingClientRect();
            var cs = window.getComputedStyle(e);
            var cls = (typeof e.className === 'string') ? e.className.trim().split(/\s+/).slice(0, 3).join('.') : '';
            return e.tagName.toLowerCase() + (e.id ? '#' + e.id : '') + (cls ? '.' + cls : '') +
              ' ' + Math.round(r.width) + 'x' + Math.round(r.height) +
              ' bg=' + (cs.backgroundColor || '') +
              ' bd=' + [cs.borderTopWidth, cs.borderBottomWidth, cs.borderLeftWidth].join('/') +
              ' rad=' + (cs.borderRadius || '');
          }
          window.__ytVer = '1.9.1';
          window.__ytDebugSearch = function () {
            var out = ['SKRIP v' + window.__ytVer + ' | pencarian=' + (typeof window.__ytSearchOpen) + ' lirik=' + (typeof window.__ytLyrIsOpen) +
                       ' koleksi=' + (typeof window.__ytlOpen) + ' putar-diam=' + (typeof window.__ytQuiet), ''];
            var inp = document.querySelector('ytmusic-search-box input') || document.querySelector('ytmusic-nav-bar input');
            if (inp) {
              out.push('RANTAI DARI INPUT KE ATAS:');
              var el = inp, n = 0;
              while (el && n++ < 10) {
                if (el.nodeType === 1) {
                  out.push((n < 10 ? ' ' : '') + n + ' ' + descr(el));
                  var par = el.parentElement;
                  if (par) {
                    for (var m = 0; m < par.children.length && m < 8; m++) {
                      var sb = par.children[m];
                      if (sb !== el) out.push('     saudara: ' + descr(sb));
                    }
                  }
                  if (el.tagName === 'YTMUSIC-NAV-BAR') break;
                }
                el = el.parentElement || (el.getRootNode && el.getRootNode().host) || null;
              }
            } else {
              out.push('Kolom cari tidak ditemukan (buka halaman pencarian dulu, lalu tahan lagi).');
            }
            var pbs = allPlayerBars();
            out.push('BILAH: var=' + barPx() + 'px kelas=' + (document.documentElement.className || '-') + ' translate=' + canTranslate +
                     ' warna=' + (document.documentElement.style.getPropertyValue('--ytl-mini') || '-') +
                     ' tinggi-layar=' + window.innerHeight);
            out.push('MINI: ' + pbs.length + ' elemen');
            for (var q = 0; q < pbs.length && q < 4; q++) {
              var rq = pbs[q].getBoundingClientRect();
              out.push('  #' + q + ' ' + descr(pbs[q]) + ' atas=' + Math.round(rq.top) + ' bawah=' + Math.round(rq.bottom) +
                       ' geser=' + Math.round(pbs[q].__ytlTy || 0) + 'px posisi=' + window.getComputedStyle(pbs[q]).position);
            }
            var under = document.elementsFromPoint(window.innerWidth / 2, window.innerHeight - Math.max(20, barPx() / 2));
            out.push('DI BALIK BILAH:');
            for (var u = 0; u < under.length && u < 10; u++) out.push(' ' + descr(under[u]));
            var chips = document.querySelectorAll('ytmusic-chip-cloud-chip-renderer');
            out.push('CHIP: ' + chips.length);
            for (var i = 0; i < chips.length && i < 4; i++) out.push(' ' + descr(chips[i]) + ' attr=' + (chips[i].getAttributeNames ? chips[i].getAttributeNames().join(',') : ''));
            var box = document.getElementById('ytl-dbg');
            if (!box) {
              box = document.createElement('pre');
              box.id = 'ytl-dbg';
              box.style.cssText = 'position:fixed;left:0;right:0;top:0;bottom:0;z-index:2147483647;margin:0;padding:12px;' +
                'background:rgba(0,0,0,.94);color:#7CFC00;font:10px/1.35 monospace;overflow:auto;white-space:pre-wrap;word-break:break-all';
              box.addEventListener('click', function () { box.style.display = 'none'; });
              document.documentElement.appendChild(box);
            }
            box.textContent = out.join('\n') + '\n\n(ketuk layar untuk menutup)';
            box.style.display = 'block';
          };

          function cleanDrawer() {
            var es = document.querySelectorAll('ytmusic-guide-entry-renderer');
            for (var i = 0; i < es.length; i++) {
              var e = es[i];
              var tx = (e.textContent || '').trim();
              if (/^(Buka Aplikasi|Open app)/i.test(tx)) { e.style.display = 'none'; continue; }
              if (isKoleksi(tx) && !/Lokal/.test(tx)) {
                var t = e.querySelector('.title');
                if (t && t.textContent.trim() !== 'Koleksi Lokal') t.textContent = 'Koleksi Lokal';
              }
            }
            // tombol Login di bilah atas (berdasarkan tulisannya, bukan nama elemen)
            hideByText('ytmusic-nav-bar a, ytmusic-nav-bar button, ytmusic-nav-bar yt-button-renderer, ytmusic-nav-bar tp-yt-paper-button',
                       /^(Login|Sign in|Masuk)/i);
            // menu titik tiga: Buka Aplikasi & Dapatkan Music Premium
            hideByText('ytmusic-menu-popup-renderer ytmusic-menu-navigation-item-renderer, ' +
                       'ytmusic-menu-popup-renderer ytmusic-menu-service-item-renderer, ' +
                       'ytmusic-menu-popup-renderer tp-yt-paper-item',
                       /^(Buka Aplikasi|Open app|Dapatkan Music Premium|Get Music Premium)/i);
            dismissAppPrompt();
            hideNavMenu();
            styleSearchBox();
            styleChips();
          }

          function inKoleksi(ev) {
            var e = ev.target && ev.target.closest ? ev.target.closest('ytmusic-guide-entry-renderer') : null;
            return e && isKoleksi((e.textContent || '').trim());
          }
          document.addEventListener('touchend', function (ev) {
            if (inKoleksi(ev)) ev.stopPropagation();
          }, true);
          document.addEventListener('click', function (ev) {
            if (inKoleksi(ev)) {
              ev.preventDefault();
              ev.stopPropagation();
              ev.stopImmediatePropagation();
              openPage();
            }
          }, true);

          // ===== Penanda "sedang diputar": batang equalizer bergerak di sampul lagu yang sedang berbunyi =====
          // Terpasang pada baris/kartu lagu di halaman situs, hasil pencarian, dan Koleksi. Saat jeda batang diam.
          var eqRows = [];
          function thumbHost(row) {
            if (row.querySelector) {
              var own = row.querySelector('.thw');
              if (own) return own;
              var img = row.querySelector('img');
              if (!img) return null;
              var h = (img.closest && img.closest('ytmusic-thumbnail-renderer')) || img.parentElement;
              if (h && !h.__ytlRel) {
                h.__ytlRel = true;
                try { if (window.getComputedStyle(h).position === 'static') h.style.position = 'relative'; } catch (e) {}
              }
              return h;
            }
            return null;
          }
          function markPlaying() {
            var cur = window.__ytVideoId || '';
            var v = document.querySelector('video');
            var paused = !v || v.paused;
            var show = [];
            if (cur) {
              var rows = document.querySelectorAll('ytmusic-responsive-list-item-renderer, ytmusic-two-row-item-renderer, #ytl-sr .row, #ytl-page .ytl-item');
              for (var i = 0; i < rows.length && i < 400; i++) {
                var row = rows[i];
                var id = row.__vid || rowVideoId(row);
                if (id !== cur) continue;
                var host = thumbHost(row);
                if (host) show.push({ row: row, host: host });
              }
            }
            for (var j = 0; j < eqRows.length; j++) {
              var keep = false;
              for (var k = 0; k < show.length; k++) { if (show[k].row === eqRows[j]) keep = true; }
              var old = eqRows[j].__ytlEq;
              if (!keep && old) { if (old.parentNode) old.parentNode.removeChild(old); eqRows[j].__ytlEq = null; }
            }
            eqRows = [];
            for (var m = 0; m < show.length; m++) {
              var rw = show[m].row, eq = rw.__ytlEq;
              if (!eq || eq.parentNode !== show[m].host) {
                eq = document.createElement('span');
                eq.className = 'ytl-eq';
                for (var b = 0; b < 3; b++) eq.appendChild(document.createElement('i'));
                show[m].host.appendChild(eq);
                rw.__ytlEq = eq;
              }
              if (paused) eq.classList.add('paused'); else eq.classList.remove('paused');
              eqRows.push(rw);
            }
          }
          ['play', 'playing', 'pause', 'ended'].forEach(function (n) { document.addEventListener(n, schedule, true); });

          function maintain() {
            pending = false;
            if (!active()) { added = []; return; }          // aplikasi di latar belakang: tidak perlu merapikan tampilan
            if (isTyping()) { fab.style.display = 'none'; added = []; return; }
            cleanDrawer();
            refresh();
            markPlaying();
            updateMiniColor();
            checkOverlay();
            prefetchLyrics();
            scanErrors();
          }
          // jaring pengaman (hal yang tidak memicu perubahan DOM, mis. pindah lagu lewat alamat)
          setInterval(schedule, 1500);
          schedule();
        })();
    """.trimIndent()

    // Dukungan bilah navigasi bawah (native) dan tarik-untuk-segarkan
    private val navScript = """
        (function () {
          if (window.__ytNavInit) return;
          window.__ytNavInit = true;
          if (window.__ytActive === undefined) window.__ytActive = true;

          function deepActive() {
            var a = document.activeElement;
            while (a && a.shadowRoot && a.shadowRoot.activeElement) a = a.shadowRoot.activeElement;
            return a;
          }

          // --- posisi gulir -> tarik-untuk-segarkan native hanya aktif saat halaman di paling atas ---
          var lastTopReported = null;
          function report(v) {
            v = !!v;
            if (v === lastTopReported) return;
            lastTopReported = v;
            try { AndroidBridge.setAtTop(v); } catch (e) {}
          }
          var innerTop = true;
          var lastUrl = location.href;
          function computeTop() {
            if (location.href !== lastUrl) { lastUrl = location.href; innerTop = true; }
            if (location.pathname === '/watch') return false;
            if (window.__ytlIsOpen && window.__ytlIsOpen()) return false;
            if (window.__ytSearchIsOpen && window.__ytSearchIsOpen()) return false;
            var a = deepActive();
            if (a && (a.tagName === 'INPUT' || a.tagName === 'TEXTAREA')) return false;
            var se = document.scrollingElement || document.documentElement;
            if ((se.scrollTop || 0) > 2) return false;
            return innerTop;
          }
          // Dilaporkan LANGSUNG saat menggulir / menyentuh (bukan hanya tiap 400 md) supaya
          // tarik-untuk-segarkan tidak salah aktif ketika jari menarik ke bawah di tengah daftar.
          var raf = 0;
          function scheduleTop() {
            if (raf) return;
            raf = requestAnimationFrame(function () { raf = 0; report(computeTop()); });
          }
          window.addEventListener('scroll', function (e) {
            var t = e.target;
            var el = (t === document || t === window) ? (document.scrollingElement || document.documentElement) : t;
            if (el && el.scrollHeight && (el.scrollHeight - el.clientHeight) >= 50) innerTop = (el.scrollTop || 0) <= 2;
            scheduleTop();
          }, true);
          window.addEventListener('touchstart', function () { report(computeTop()); }, { capture: true, passive: true });

          // --- tab aktif di bilah bawah: DIKIRIM ke native saat berubah (tidak lagi ditanya tiap 700 md) ---
          function rawState() {
            if (window.__ytlIsOpen && window.__ytlIsOpen()) return 'library';
            if (window.__ytSearchIsOpen && window.__ytSearchIsOpen()) return 'search';
            var a = deepActive();
            if (a && a.tagName === 'INPUT') return 'search';
            var p = location.pathname || '';
            if (p.indexOf('/search') === 0) return 'search';
            if (p.indexOf('/library') === 0) return 'library';
            return 'home';
          }
          // Layar pemutar (/watch) terbuka dari pencarian -> tab Telusuri tetap menyala, bukan Beranda
          var lastTab = 'home';
          function navState() {
            var s = rawState();
            if (location.pathname === '/watch') return s === 'home' ? lastTab : s;
            if (s !== 'library') lastTab = s;
            return s;
          }
          var lastNav = '';
          var lastPlayer = null;
          // Layar pemutar penuh (/watch): bilah bawah tidak boleh menimpa (tab Berikutnya/Lirik ada di dasar layar)
          function pushPlayer() {
            var p = location.pathname === '/watch' && !window.__ytQuiet;
            if (p === lastPlayer) return;
            lastPlayer = p;
            try { AndroidBridge.setPlayer(p); } catch (e) {}
          }
          function pushNav() {
            pushPlayer();
            var s = navState();
            if (s === lastNav) return;
            lastNav = s;
            try { AndroidBridge.setNav(s); } catch (e) {}
          }
          window.__navState = navState;
          window.__ytPushNav = pushNav;
          window.__ytResync = function () {
            lastNav = '';
            lastPlayer = null;
            lastTopReported = null;
            pushNav();
            report(computeTop());
          };
          function kick() { setTimeout(function () { pushNav(); report(computeTop()); }, 30); }
          ['focusin', 'focusout', 'popstate', 'yt-navigate-finish'].forEach(function (n) {
            document.addEventListener(n, kick, true);
            window.addEventListener(n, kick, true);
          });
          ['pushState', 'replaceState'].forEach(function (m) {
            var orig = history[m];
            if (!orig) return;
            history[m] = function () {
              var r = orig.apply(this, arguments);
              kick();
              return r;
            };
          });

          // --- transisi halus: halaman baru memudar masuk (tanpa transform, supaya elemen fixed aman) ---
          var lastFade = 0;
          function fadeIn() {
            var now = Date.now();
            if (now - lastFade < 400) return;
            if (location.pathname === '/watch') return;
            lastFade = now;
            var el = document.querySelector('ytmusic-pages') || document.querySelector('ytmusic-page-manager');
            if (!el || !el.animate) return;
            try { el.animate([{ opacity: 0.4 }, { opacity: 1 }], { duration: 220, easing: 'ease-out' }); } catch (e) {}
          }
          document.addEventListener('yt-navigate-finish', fadeIn, true);
          window.addEventListener('yt-navigate-finish', fadeIn, true);

          // jaring pengaman ringan (hanya saat aplikasi terlihat)
          var lastHref = location.href;
          setInterval(function () {
            if (window.__ytActive === false) return;
            if (location.href !== lastHref) { lastHref = location.href; fadeIn(); }
            report(computeTop());
            pushNav();
          }, 800);

          // --- posisi tombol di bilah atas (untuk "ketukan nyata" dari bilah bawah) ---
          window.__rectOf = function (kind) {
            var el = null;
            if (kind === 'search') {
              var c = document.querySelectorAll('ytmusic-nav-bar [aria-label], ytmusic-search-box [aria-label], ytmusic-nav-bar button, ytmusic-nav-bar tp-yt-paper-icon-button, ytmusic-nav-bar yt-icon-button');
              for (var i = 0; i < c.length; i++) {
                var lbl = (c[i].getAttribute('aria-label') || '').trim();
                if (/^(Telusuri|Cari|Search)/i.test(lbl)) { el = c[i]; break; }
              }
              if (!el) el = document.querySelector('ytmusic-search-box');
            } else if (kind === 'home') {
              el = document.querySelector('ytmusic-nav-bar a[href="/"]') ||
                   document.querySelector('ytmusic-nav-bar a[href="https://music.youtube.com/"]');
              if (!el) {
                var lg = document.querySelector('ytmusic-nav-bar ytmusic-logo, ytmusic-nav-bar .ytmusic-logo, ytmusic-nav-bar #logo');
                el = lg ? (lg.closest('a') || lg) : null;
              }
            }
            if (!el) return '';
            var r = el.getBoundingClientRect();
            if (r.width < 4 || r.height < 4) return '';
            return Math.round(r.left) + ',' + Math.round(r.top) + ',' + Math.round(r.width) + ',' + Math.round(r.height);
          };

          // Ke Beranda lewat navigasi situs sendiri. Dulu hanya URL-nya yang dipalsukan ke "/" sehingga
          // judul berubah tapi isinya tetap hasil pencarian. Kalau gagal dan tidak ada musik: muat ulang.
          window.__ytGoHome = function () {
            try {
              var app = document.querySelector('ytmusic-app');
              if (app) {
                app.dispatchEvent(new CustomEvent('yt-navigate', {
                  bubbles: true, composed: true,
                  detail: { endpoint: {
                    commandMetadata: { webCommandMetadata: { url: '/', webPageType: 'WEB_PAGE_TYPE_BROWSE' } },
                    browseEndpoint: { browseId: 'FEmusic_home' }
                  } }
                }));
              }
            } catch (e) {}
            setTimeout(function () {
              if (location.pathname !== '/') {
                var v = document.querySelector('video');
                if (!(v && !v.paused)) location.href = '/';
              }
            }, 1500);
          };

          // Cadangan kalau tombolnya tidak ditemukan
          window.__ytFallback = function (kind) {
            if (kind === 'home') {
              window.__ytGoHome();
            } else if (kind === 'search') {
              var s = document.querySelector('ytmusic-search-box');
              if (s) s.click();
            }
          };

          // Fokuskan kolom cari; mengembalikan 1 kalau sudah benar-benar terfokus (native lalu menampilkan keyboard)
          window.__ytFocusSearch = function () {
            if (window.__ytSearchFocus) { var own = window.__ytSearchFocus(); if (own !== null) return own; }
            var a = deepActive();
            if (a && a.tagName === 'INPUT') return 1;
            var inp = document.querySelector('ytmusic-search-box input') || document.querySelector('ytmusic-nav-bar input');
            if (inp) { try { inp.focus(); } catch (e) {} }
            a = deepActive();
            return (a && a.tagName === 'INPUT') ? 1 : 0;
          };

          // Ketuk tab Beranda saat sudah di Beranda -> gulir halus ke paling atas (seperti aplikasi resmi)
          window.__ytScrollTop = function () {
            if (location.pathname === '/watch') return 0;
            var done = 0;
            var se = document.scrollingElement || document.documentElement;
            if (se && (se.scrollTop || 0) > 2) {
              try { se.scrollTo({ top: 0, behavior: 'smooth' }); } catch (e) { se.scrollTop = 0; }
              done = 1;
            }
            var el = document.elementFromPoint(Math.floor(window.innerWidth / 2), Math.floor(window.innerHeight / 3));
            var guard = 0;
            while (el && el !== document.body && el !== document.documentElement && guard++ < 60) {
              if ((el.scrollHeight - el.clientHeight) > 50 && (el.scrollTop || 0) > 2) {
                try { el.scrollTo({ top: 0, behavior: 'smooth' }); } catch (e) { el.scrollTop = 0; }
                done = 1;
                break;
              }
              el = el.parentElement || (el.getRootNode && el.getRootNode().host) || null;
            }
            return done;
          };

          // Tombol Kembali: tutup Koleksi Lokal atau menu kiri dulu sebelum mundur halaman. 1 = sudah ditangani.
          window.__ytBack = function () {
            if (window.__ytlClose && window.__ytlClose()) return 1;
            try {
              var d = document.querySelector('tp-yt-app-drawer');
              if (d && d.opened) { if (d.close) d.close(); else d.opened = false; return 1; }
            } catch (e) {}
            return 0;
          };

          // Segarkan: kalau musik sedang main jangan muat ulang (supaya tidak terputus)
          window.__ytRefresh = function () {
            var v = document.querySelector('video');
            var playing = v && !v.paused;
            try {
              history.replaceState({}, '', location.pathname + location.search);
              window.dispatchEvent(new PopStateEvent('popstate', { state: {} }));
            } catch (e) {}
            if (!playing) { location.reload(); return 'reload'; }
            return 'soft';
          };
        })();
    """.trimIndent()

    private val pageScript =
        "window.__AUDIO_ONLY = $AUDIO_ONLY;\n" + adScript + "\n" + bgScript + "\n" + localScript + "\n" + navScript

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

    /** @param restart true = WebView mati tak terduga (Activity yang terlihat membuat ulang); false = dihentikan pengguna. */
    fun destroy(restart: Boolean = false) {
        webView?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            it.destroy()
        }
        webView = null
        wrapper = null
        main.post { onLost?.invoke(restart) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configure(wv: WebView) {
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(wv, true)
        }

        // Latar gelap sejak awal: tidak ada kilatan putih saat memuat / berpindah halaman
        wv.setBackgroundColor(0xFF0F0F0F.toInt())
        // Hilangkan efek tarik-regang bawaan WebView supaya tidak bentrok dengan tarik-untuk-segarkan
        wv.overScrollMode = View.OVER_SCROLL_NEVER
        wv.isVerticalScrollBarEnabled = false
        wv.isHorizontalScrollBarEnabled = false

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            userAgentString = userAgentString.replace("; wv", "")
        }

        docStartInjected = false
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(wv, pageScript, setOf(START_URL))
            docStartInjected = true
        }

        wv.addJavascriptInterface(ScrollBridge(), "AndroidBridge")
        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                onProgress?.invoke(newProgress)
            }
        }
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

            private fun isDomain(host: String, domain: String) =
                host == domain || host.endsWith(".$domain")

            override fun shouldOverrideUrlLoading(
                view: WebView, request: WebResourceRequest
            ): Boolean {
                val scheme = request.url.scheme ?: ""
                // intent://, market://, vnd.youtube:// dst. tidak ada penanganannya -> dulu bisa membuat aplikasi crash
                if (scheme != "http" && scheme != "https") return true
                val host = (request.url.host ?: "").lowercase()
                if (host == "accounts.google.com") return true // blokir halaman login
                // Cocokkan domain dengan benar ("evilyoutube.com" tidak lagi dianggap youtube.com)
                val internal = isDomain(host, "youtube.com") || isDomain(host, "google.com") ||
                    isDomain(host, "gstatic.com")
                if (internal) return false
                try {
                    view.context.startActivity(
                        Intent(Intent.ACTION_VIEW, request.url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } catch (_: Exception) {
                }
                return true
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                if (pendingFullLoad) {
                    pendingFullLoad = false
                    view.post { docBaseIndex = view.copyBackForwardList().currentIndex }
                }
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                pendingFullLoad = true
                // Dengan DOCUMENT_START_SCRIPT script sudah disuntik sebelum halaman jalan;
                // menyuntik ulang ~30 KB script di tiap halaman hanya membebani thread utama.
                if (!docStartInjected) view.evaluateJavascript(pageScript, null)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                onPageDone?.invoke()
                if (!docStartInjected) {
                    view.evaluateJavascript(pageScript, null)
                } else {
                    // jaring pengaman: suntik hanya kalau ternyata belum terpasang
                    view.evaluateJavascript("window.__ytNavInit ? 1 : 0") {
                        if (it != "1") view.evaluateJavascript(pageScript, null)
                    }
                }
            }

            // Proses render WebView bisa dimatikan sistem (kehabisan memori). Tanpa ini seluruh aplikasi ikut crash
            // dan musik berhenti. Sekarang WebView dibuat ulang.
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                WebHolder.destroy(restart = true)
                return true
            }
        }
    }
}
