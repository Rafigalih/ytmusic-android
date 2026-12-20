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
            '#ytl-toast{position:fixed;left:50%;bottom:140px;transform:translateX(-50%);z-index:2147483002;' +
              'background:#eee;color:#111;padding:10px 16px;border-radius:8px;font:14px Roboto,Arial,sans-serif;' +
              'opacity:0;visibility:hidden;pointer-events:none;transition:opacity .2s,visibility 0s linear .2s}' +
            '#ytl-toast.show{opacity:1;visibility:visible;transition:opacity .2s,visibility 0s}' +
            '#ytl-page{position:fixed;left:0;top:0;right:0;bottom:0;z-index:2147483001;background:#0b0b0b;color:#fff;' +
              'overflow-y:auto;font-family:Roboto,Arial,sans-serif;overscroll-behavior:contain;' +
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
            '#ytl-lyr{position:fixed;left:0;top:0;right:0;bottom:0;z-index:2147483001;background:#0b0b0b;color:#fff;overflow:hidden;' +
              'font-family:Roboto,Arial,sans-serif;visibility:hidden;opacity:0;transform:translateY(40px);' +
              'transition:transform .32s cubic-bezier(.2,.8,.2,1),opacity .24s ease,visibility 0s linear .32s}' +
            '#ytl-lyr.open{visibility:visible;opacity:1;transform:none;' +
              'transition:transform .32s cubic-bezier(.2,.8,.2,1),opacity .24s ease,visibility 0s}' +
            '#ytl-lyr .bg{position:absolute;left:-40px;top:-40px;right:-40px;bottom:-40px;background-size:cover;' +
              'background-position:center;filter:blur(30px) brightness(.4)}' +
            '#ytl-lyr .wrap{position:absolute;left:0;top:0;right:0;bottom:0;display:flex;flex-direction:column;' +
              'padding-top:env(safe-area-inset-top,0px)}' +
            '#ytl-lyr .head{display:flex;align-items:center;gap:6px;padding:10px 10px 6px}' +
            '#ytl-lyr .head button{background:none;border:0;color:#fff;font-size:24px;padding:6px 10px}' +
            '#ytl-lyr .head button:active{opacity:.55}' +
            '#ytl-lyr .tt{flex:1;min-width:0}' +
            '#ytl-lyr .tt b{display:block;font-size:16px;font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}' +
            '#ytl-lyr .tt span{display:block;font-size:13px;color:rgba(255,255,255,.7);white-space:nowrap;overflow:hidden;text-overflow:ellipsis}' +
            '#ytl-lyr .list{position:relative;flex:1;overflow-y:auto;padding:28vh 22px 30vh;overscroll-behavior:contain}' +
            '#ytl-lyr .ly-line{font-size:26px;line-height:1.3;font-weight:700;color:rgba(255,255,255,.4);padding:10px 0;' +
              'transform-origin:left center;transition:color .3s,transform .3s}' +
            '#ytl-lyr .ly-line:active{color:rgba(255,255,255,.7)}' +
            '#ytl-lyr .ly-line.on{color:#fff;transform:scale(1.04)}' +
            '#ytl-lyr .ly-msg{padding-top:10vh;text-align:center;color:rgba(255,255,255,.7);font-size:16px}' +
            '#ytl-lyr .bar{height:3px;margin:0 18px;background:rgba(255,255,255,.2);border-radius:2px;overflow:hidden}' +
            '#ytl-lyr .bar i{display:block;height:100%;width:0;background:#fff}' +
            '#ytl-lyr .ctl{display:flex;align-items:center;justify-content:center;gap:30px;padding:10px 0 16px}' +
            '#ytl-lyr .ctl button{background:none;border:0;padding:8px;border-radius:50%;line-height:0}' +
            '#ytl-lyr .ctl button:active{background:rgba(255,255,255,.18)}' +
            '#ytl-lyr .ctl .pp{background:#fff;padding:12px}' +
            '#ytl-lyr .ctl .pp path{fill:#000!important}' +
            '#ytl-lyr-btn{position:fixed;top:calc(env(safe-area-inset-top,0px) + 58px);right:12px;z-index:2147483000;' +
              'display:none;align-items:center;padding:7px 14px;border-radius:18px;border:0;' +
              'background:rgba(40,40,40,.88);color:#fff;font:600 13px Roboto,Arial,sans-serif}' +
            '#ytl-lyr-btn:active{background:rgba(75,75,75,.95)}' +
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
            var y = pos ? pos.y : H - 136;
            x = Math.min(Math.max(0, x), W - 40);
            y = Math.min(Math.max(0, y), H - 40);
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

          function refresh() {
            var t = (isOpen || lyrOpen) ? null : currentTrack();
            lyrBtn.style.display = (t && location.pathname === '/watch') ? 'flex' : 'none';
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

          // Putar tanpa memuat ulang seluruh situs (lebih cepat & musik tidak putus total).
          // Kalau cara halus gagal (alamat tidak berpindah), pakai cara lama: muat ulang halaman.
          function play(id) {
            closePage();
            var curId = new URLSearchParams(location.search).get('v');
            if (curId === id && location.pathname === '/watch') {
              var v0 = document.querySelector('video');
              if (v0 && v0.paused) { try { v0.play(); } catch (e) {} }
              return;
            }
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
              if (new URLSearchParams(location.search).get('v') !== id) {
                location.href = 'https://music.youtube.com/watch?v=' + id;
              }
            }, 1500);
          }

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
              row.appendChild(im); row.appendChild(tx); row.appendChild(del);
              page.appendChild(row);
            });
          }

          function openPage() {
            if (isOpen) return;   // sudah terbuka: jangan render ulang (animasi masuk tidak berulang)
            if (lyrOpen) closeLyrics();
            try {
              var d = document.querySelector('tp-yt-app-drawer');
              if (d && d.opened) { if (d.close) d.close(); else d.opened = false; }
            } catch (e) {}
            render();
            page.scrollTop = 0;
            isOpen = true;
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
            if (lyrOpen) { closeLyrics(); r = true; }
            if (isOpen) { closePage(); r = true; }
            return r;
          };

          // ===== Lirik tersinkron (sumber: LRCLIB, diunduh oleh aplikasi) =====
          var lyrOpen = false, lyrFor = '', lyrReq = '', lyrLines = null, lyrEls = [], lyrIdx = -1;
          var lyrCache = {}, lyrTab = null, lyrUserUntil = 0, lyrTimer = null, bypassLyr = false;
          var P_PLAY = 'M8 5v14l11-7z';
          var P_PAUSE = 'M6 19h4V5H6v14zm8-14v14h4V5h-4z';

          function svgIcon(d) {
            var ns = 'http://www.w3.org/2000/svg';
            var s = document.createElementNS(ns, 'svg');
            s.setAttribute('viewBox', '0 0 24 24');
            s.setAttribute('width', '28');
            s.setAttribute('height', '28');
            var p = document.createElementNS(ns, 'path');
            p.setAttribute('d', d);
            p.setAttribute('fill', '#fff');
            s.appendChild(p);
            return { svg: s, path: p };
          }
          function mkBtn(cls, d) {
            var b = document.createElement('button');
            if (cls) b.className = cls;
            var ic = svgIcon(d);
            b.appendChild(ic.svg);
            b.__path = ic.path;
            return b;
          }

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

          var lyr = document.createElement('div');
          lyr.id = 'ytl-lyr';
          var lyrBg = document.createElement('div');
          lyrBg.className = 'bg';
          var lyrWrap = document.createElement('div');
          lyrWrap.className = 'wrap';
          var lyrHead = document.createElement('div');
          lyrHead.className = 'head';
          var lyrCloseBtn = document.createElement('button');
          lyrCloseBtn.textContent = '\u2190';
          lyrCloseBtn.addEventListener('click', function () { closeLyrics(); });
          var lyrTt = document.createElement('div');
          lyrTt.className = 'tt';
          var lyrTitle = document.createElement('b');
          var lyrArtist = document.createElement('span');
          lyrTt.appendChild(lyrTitle);
          lyrTt.appendChild(lyrArtist);
          lyrHead.appendChild(lyrCloseBtn);
          lyrHead.appendChild(lyrTt);
          var lyrList = document.createElement('div');
          lyrList.className = 'list';
          var lyrBarWrap = document.createElement('div');
          lyrBarWrap.className = 'bar';
          var lyrBar = document.createElement('i');
          lyrBarWrap.appendChild(lyrBar);
          var lyrCtl = document.createElement('div');
          lyrCtl.className = 'ctl';
          var bPrev = mkBtn('', 'M6 6h2v12H6zm3.5 6l8.5 6V6z');
          var bPlay = mkBtn('pp', P_PAUSE);
          var bNext = mkBtn('', 'M6 18l8.5-6L6 6v12zM16 6v12h2V6h-2z');
          bPrev.addEventListener('click', function () {
            var b = document.querySelector('.previous-button'); if (b) b.click();
          });
          bNext.addEventListener('click', function () {
            var b = document.querySelector('.next-button'); if (b) b.click();
          });
          bPlay.addEventListener('click', function () {
            var v = document.querySelector('video');
            if (!v) return;
            if (v.paused) { try { v.play(); } catch (e) {} } else { try { v.pause(); } catch (e) {} }
          });
          lyrCtl.appendChild(bPrev);
          lyrCtl.appendChild(bPlay);
          lyrCtl.appendChild(bNext);
          lyrWrap.appendChild(lyrHead);
          lyrWrap.appendChild(lyrList);
          lyrWrap.appendChild(lyrBarWrap);
          lyrWrap.appendChild(lyrCtl);
          lyr.appendChild(lyrBg);
          lyr.appendChild(lyrWrap);
          document.documentElement.appendChild(lyr);
          // jari menggulir sendiri -> jangan ditarik balik oleh gulir otomatis selama 4 detik
          lyrList.addEventListener('touchstart', function () { lyrUserUntil = Date.now() + 4000; }, { passive: true });
          lyrList.addEventListener('wheel', function () { lyrUserUntil = Date.now() + 4000; }, { passive: true });

          var lyrBtn = document.createElement('button');
          lyrBtn.id = 'ytl-lyr-btn';
          lyrBtn.textContent = 'Lirik';
          lyrBtn.addEventListener('click', function () { tick(); openLyrics(null); });
          document.documentElement.appendChild(lyrBtn);

          function showMsg(msg) {
            lyrList.textContent = '';
            lyrEls = [];
            lyrLines = null;
            var d = document.createElement('div');
            d.className = 'ly-msg';
            d.textContent = msg;
            lyrList.appendChild(d);
          }
          function renderLines(lines) {
            lyrList.textContent = '';
            lyrEls = [];
            lines.forEach(function (l) {
              var d = document.createElement('div');
              d.className = 'ly-line';
              d.textContent = l.text;
              d.addEventListener('click', function () {
                var v = document.querySelector('video');
                if (!v) return;
                v.currentTime = l.t;               // ketuk baris -> lompat ke bagian itu
                lyrUserUntil = 0;
                if (v.paused) { try { v.play(); } catch (e) {} }
              });
              lyrList.appendChild(d);
              lyrEls.push(d);
            });
          }
          function centerOn(el) {
            var target = el.offsetTop - (lyrList.clientHeight / 2) + (el.offsetHeight / 2);
            try { lyrList.scrollTo({ top: target, behavior: 'smooth' }); } catch (e) { lyrList.scrollTop = target; }
          }
          function syncLyrics() {
            if (!lyrOpen || !active()) return;
            var v = document.querySelector('video');
            if (!v) return;
            var t = currentTrack();
            if (t && t.id !== lyrFor) { loadLyrics(t); return; }   // lagu berganti saat lirik terbuka
            var dur = v.duration || 0;
            if (dur > 0) lyrBar.style.width = Math.min(100, (v.currentTime / dur) * 100) + '%';
            bPlay.__path.setAttribute('d', v.paused ? P_PLAY : P_PAUSE);
            if (!lyrLines || !lyrLines.length) return;
            var ct = v.currentTime + 0.25;
            var idx = -1;
            var i = (lyrIdx >= 0 && lyrLines[lyrIdx].t <= ct) ? lyrIdx : 0;
            while (i < lyrLines.length && lyrLines[i].t <= ct) { idx = i; i++; }
            if (idx === lyrIdx) return;
            if (lyrIdx >= 0 && lyrEls[lyrIdx]) lyrEls[lyrIdx].classList.remove('on');
            lyrIdx = idx;
            if (idx >= 0 && lyrEls[idx]) {
              lyrEls[idx].classList.add('on');
              if (Date.now() > lyrUserUntil) centerOn(lyrEls[idx]);
            }
          }
          function applyLyrics(lines) {
            if (!lines) {
              var tab = lyrTab;
              if (tab) {
                // dibuka lewat tab "Lirik" bawaan situs: tidak ada lirik tersinkron -> tampilkan lirik biasa milik situs
                closeLyrics();
                toast('Lirik tersinkron tidak tersedia');
                bypassLyr = true;
                try { tab.click(); } catch (e) {}
                bypassLyr = false;
              } else {
                showMsg('Lirik tersinkron tidak tersedia untuk lagu ini');
              }
              return;
            }
            lyrLines = lines;
            lyrIdx = -1;
            renderLines(lines);
            lyrList.scrollTop = 0;
            syncLyrics();
          }
          function loadLyrics(t) {
            lyrFor = t.id;
            lyrIdx = -1;
            lyrLines = null;
            lyrTitle.textContent = t.title;
            lyrArtist.textContent = t.artist;
            var img = document.querySelector('ytmusic-player-bar img.image');
            var cov = (img && img.src) ? img.src.replace(/=w\d+-h\d+[^&?]*/, '=w544-h544-l90-rj') : (window.__ytCover || t.thumb);
            if (cov) lyrBg.style.backgroundImage = 'url("' + cov + '")';
            if (lyrCache[t.id] !== undefined) { applyLyrics(lyrCache[t.id]); return; }
            showMsg('Memuat lirik\u2026');
            var v = document.querySelector('video');
            var dur = (v && isFinite(v.duration)) ? Math.round(v.duration) : 0;
            lyrReq = t.id + ':' + Date.now();
            try { AndroidBridge.fetchLyrics(lyrReq, t.title, t.artist, dur); } catch (e) { applyLyrics(null); }
          }
          // dipanggil oleh aplikasi setelah lirik selesai diunduh ("" = tidak ada)
          window.__ytLyrDone = function (reqId, lrc) {
            if (reqId !== lyrReq) return;                 // jawaban untuk lagu yang sudah berganti
            var id = reqId.split(':')[0];
            var lines = parseLrc(lrc);
            var res = lines.length ? lines : null;
            lyrCache[id] = res;
            if (lyrOpen && lyrFor === id) applyLyrics(res);
          };
          function openLyrics(tabEl) {
            if (lyrOpen) return;
            lyrTab = tabEl || null;
            lyrOpen = true;
            lyrFor = '';
            lyrIdx = -1;
            fab.style.display = 'none';
            lyrBtn.style.display = 'none';
            void lyr.offsetWidth;
            lyr.classList.add('open');
            var t = currentTrack();
            if (t) loadLyrics(t); else applyLyrics(null);
            if (!lyrTimer) lyrTimer = setInterval(syncLyrics, 200);
          }
          function closeLyrics() {
            lyrOpen = false;
            lyr.classList.remove('open');
            if (lyrTimer) { clearInterval(lyrTimer); lyrTimer = null; }
            lyrTab = null;
            refresh();
          }
          window.__ytLyrIsOpen = function () { return lyrOpen; };
          window.__ytLyrOpen = function () { openLyrics(null); };

          // Ketuk tab "Lirik" bawaan situs di layar pemutar -> buka lirik tersinkron
          document.addEventListener('click', function (ev) {
            if (bypassLyr) return;
            var path = ev.composedPath ? ev.composedPath() : [ev.target];
            for (var i = 0; i < path.length; i++) {
              var n = path[i];
              if (!n || !n.tagName) continue;
              if (n.tagName === 'YTMUSIC-PLAYER-PAGE' || n.tagName === 'BODY') break;
              var isTab = n.tagName === 'TP-YT-PAPER-TAB' || (n.getAttribute && n.getAttribute('role') === 'tab');
              if (isTab && /^\s*(Lirik|Lyrics)\s*$/i.test(n.textContent || '')) {
                ev.preventDefault();
                ev.stopPropagation();
                ev.stopImmediatePropagation();
                openLyrics(n);
                return;
              }
            }
          }, true);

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

          // Kolom cari ala aplikasi YouTube Music: pil gelap tanpa garis tepi (bukan kotak berbingkai ala web).
          // Elemen yang punya garis tepi dicari lewat gaya yang sebenarnya terpakai, jadi tidak bergantung nama kelas.
          function styleSearchBox() {
            var inp = document.querySelector('ytmusic-search-box input') || document.querySelector('ytmusic-nav-bar input');
            if (!inp) return;
            var el = inp, box = null, n = 0;
            while (el && n++ < 8) {
              if (el.nodeType === 1) {
                if (el.tagName === 'YTMUSIC-NAV-BAR') break;
                var cs = window.getComputedStyle(el);
                var bw = (parseFloat(cs.borderTopWidth) || 0) + (parseFloat(cs.borderBottomWidth) || 0) +
                         (parseFloat(cs.borderLeftWidth) || 0);
                if (bw > 0) {
                  el.style.setProperty('border', '0', 'important');
                  el.style.setProperty('box-shadow', 'none', 'important');
                  box = el;
                }
                if (el.tagName === 'YTMUSIC-SEARCH-BOX') break;
              }
              el = el.parentElement || (el.getRootNode && el.getRootNode().host) || null;
            }
            if (box) {
              box.style.setProperty('background-color', '#212121', 'important');
              box.style.setProperty('border-radius', '24px', 'important');
            }
            inp.style.setProperty('background', 'transparent', 'important');
          }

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

          function maintain() {
            pending = false;
            if (!active()) { added = []; return; }          // aplikasi di latar belakang: tidak perlu merapikan tampilan
            if (isTyping()) { fab.style.display = 'none'; lyrBtn.style.display = 'none'; added = []; return; }
            cleanDrawer();
            refresh();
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
          function pushNav() {
            var s = navState();
            if (s === lastNav) return;
            lastNav = s;
            try { AndroidBridge.setNav(s); } catch (e) {}
          }
          window.__navState = navState;
          window.__ytPushNav = pushNav;
          window.__ytResync = function () {
            lastNav = '';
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
