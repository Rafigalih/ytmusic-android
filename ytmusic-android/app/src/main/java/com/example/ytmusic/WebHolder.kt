package com.example.ytmusic

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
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

    // true = halaman ada di paling atas (tarik-untuk-segarkan boleh aktif); diisi script halaman
    @Volatile var atTop: Boolean = true

    class ScrollBridge {
        @JavascriptInterface
        fun setAtTop(v: Boolean) {
            WebHolder.atTop = v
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
                      var vd = j && j.videoDetails;
                      var sd = j && j.streamingData;
                      if (vd && vd.videoId) window.__ytVideoId = vd.videoId;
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

    // Menu kiri bersih, "Koleksi" jadi koleksi lokal, dan perbaikan otomatis kalau klip gagal diputar
    private val localScript = """
        (function () {
          if (window.__ytLocal) return;
          window.__ytLocal = true;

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
          if (document.documentElement) {
            new MutationObserver(function (muts) {
              if (!window.__ytFiltered) return;
              for (var i = 0; i < muts.length; i++) {
                var nodes = muts[i].addedNodes;
                for (var k = 0; k < nodes.length; k++) {
                  var n = nodes[k];
                  if (n.nodeType === 1 && n.textContent && n.textContent.length < 400 &&
                      /tidak didukung|Terjadi error|not supported|error occurred/i.test(n.textContent)) {
                    heal(); return;
                  }
                }
              }
            }).observe(document.documentElement, { childList: true, subtree: true });
          }

          // --- gaya ---
          var css = document.createElement('style');
          css.textContent =
            'ytmusic-guide-signin-promo-renderer{display:none!important}' +
            '#ytl-fab{position:fixed;z-index:2147483000;width:40px;height:40px;border-radius:50%;border:0;touch-action:none;' +
              'background:rgba(40,40,40,.88);color:#fff;font-size:21px;display:none;align-items:center;justify-content:center;padding:0}' +
            '#ytl-toast{position:fixed;left:50%;bottom:140px;transform:translateX(-50%);z-index:2147483002;' +
              'background:#eee;color:#111;padding:10px 16px;border-radius:8px;font:14px Roboto,Arial,sans-serif;display:none}' +
            '#ytl-page{position:fixed;left:0;top:0;right:0;bottom:0;z-index:2147483001;background:#0b0b0b;color:#fff;' +
              'display:none;overflow-y:auto;font-family:Roboto,Arial,sans-serif}' +
            '#ytl-head{position:sticky;top:0;background:#0b0b0b;padding:14px 12px;display:flex;align-items:center;gap:8px;' +
              'font-size:19px;font-weight:600;border-bottom:1px solid #222}' +
            '#ytl-head button{background:none;border:0;color:#fff;font-size:22px;padding:4px 8px}' +
            '#ytl-head .sp{flex:1}' +
            '#ytl-head .play{font-size:14px;background:#fff;color:#000;border-radius:18px;padding:8px 14px}' +
            '.ytl-item{display:flex;align-items:center;gap:12px;padding:10px 16px}' +
            '.ytl-item img{width:50px;height:50px;border-radius:4px;object-fit:cover;background:#222}' +
            '.ytl-item .t{flex:1;min-width:0}' +
            '.ytl-item .t b{display:block;font-weight:500;font-size:15px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}' +
            '.ytl-item .t span{color:#aaa;font-size:13px}' +
            '.ytl-del{background:none;border:0;color:#888;font-size:20px;padding:6px 10px}' +
            '.ytl-empty{padding:40px 24px;color:#aaa;text-align:center;line-height:1.5}';
          (document.head || document.documentElement).appendChild(css);

          var toastEl = document.createElement('div');
          toastEl.id = 'ytl-toast';
          document.documentElement.appendChild(toastEl);
          var toastTimer = null;
          function toast(msg) {
            toastEl.textContent = msg;
            toastEl.style.display = 'block';
            clearTimeout(toastTimer);
            toastTimer = setTimeout(function () { toastEl.style.display = 'none'; }, 1800);
          }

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
            refresh();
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
            var t = currentTrack();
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

          function play(id) { location.href = 'https://music.youtube.com/watch?v=' + id; }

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
              pa.addEventListener('click', function () { play(l[0].id); });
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
            l.forEach(function (it) {
              var row = document.createElement('div');
              row.className = 'ytl-item';
              var im = document.createElement('img');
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
                render();
              });
              row.addEventListener('click', function () { play(it.id); });
              row.appendChild(im); row.appendChild(tx); row.appendChild(del);
              page.appendChild(row);
            });
          }

          function openPage() {
            try {
              var d = document.querySelector('tp-yt-app-drawer');
              if (d && d.opened) { if (d.close) d.close(); else d.opened = false; }
            } catch (e) {}
            render();
            page.style.display = 'block';
            fab.style.display = 'none';
          }
          function closePage() { page.style.display = 'none'; refresh(); }
          window.__ytlOpen = openPage;
          window.__ytlIsOpen = function () { return page.style.display === 'block'; };
          window.__ytlClose = function () {
            if (page.style.display === 'block') { closePage(); return true; }
            return false;
          };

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

          setInterval(function () {
            if (isTyping()) { fab.style.display = 'none'; return; }
            cleanDrawer();
            refresh();
          }, 700);
        })();
    """.trimIndent()

    // Dukungan bilah navigasi bawah (native) dan tarik-untuk-segarkan
    private val navScript = """
        (function () {
          if (window.__ytNavInit) return;
          window.__ytNavInit = true;

          // --- posisi gulir -> tarik-untuk-segarkan native hanya aktif saat halaman di paling atas ---
          function report(v) { try { AndroidBridge.setAtTop(!!v); } catch (e) {} }
          var innerTop = true;
          var lastUrl = location.href;
          window.addEventListener('scroll', function (e) {
            var t = e.target;
            var el = (t === document || t === window) ? (document.scrollingElement || document.documentElement) : t;
            if (!el || !el.scrollHeight || (el.scrollHeight - el.clientHeight) < 50) return;
            innerTop = (el.scrollTop || 0) <= 2;
          }, true);
          function computeTop() {
            if (location.href !== lastUrl) { lastUrl = location.href; innerTop = true; }
            if (location.pathname === '/watch') return false;
            if (window.__ytlIsOpen && window.__ytlIsOpen()) return false;
            var a = document.activeElement;
            if (a && (a.tagName === 'INPUT' || a.tagName === 'TEXTAREA')) return false;
            var se = document.scrollingElement || document.documentElement;
            if ((se.scrollTop || 0) > 2) return false;
            return innerTop;
          }
          setInterval(function () { report(computeTop()); }, 400);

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

          // Cadangan kalau tombolnya tidak ditemukan
          window.__ytFallback = function (kind) {
            if (kind === 'home') {
              var v = document.querySelector('video');
              try { history.pushState({}, '', '/'); window.dispatchEvent(new PopStateEvent('popstate', { state: {} })); } catch (e) {}
              if (!(v && !v.paused)) {
                setTimeout(function () { if (location.pathname !== '/') location.href = '/'; }, 400);
              }
            } else if (kind === 'search') {
              var s = document.querySelector('ytmusic-search-box');
              if (s) s.click();
            }
          };

          // Tab mana yang aktif di bilah bawah
          window.__navState = function () {
            if (window.__ytlIsOpen && window.__ytlIsOpen()) return 'library';
            var a = document.activeElement;
            if (a && a.tagName === 'INPUT') return 'search';
            return 'home';
          };

          // Segarkan: kalau musik sedang main jangan muat ulang (supaya tidak terputus)
          window.__ytRefresh = function () {
            var v = document.querySelector('video');
            var playing = v && !v.paused;
            try {
              history.replaceState({}, '', location.pathname + location.search);
              window.dispatchEvent(new PopStateEvent('popstate', { state: {} }));
            } catch (e) {}
            if (!playing) location.reload();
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

        wv.addJavascriptInterface(ScrollBridge(), "AndroidBridge")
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
