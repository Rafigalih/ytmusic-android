package com.example.ytmusic

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.PowerManager
import android.util.LruCache
import java.net.HttpURLConnection
import java.net.URL
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Service foreground: menjaga proses & WebView tetap hidup, menahan CPU saat musik jalan,
 * dan mendaftarkan MediaSession supaya panel kontrol/layar kunci HP bisa mengontrol lagu.
 */
class KeepAliveService : Service() {

    companion object {
        const val ACTION_STOP = "STOP"
        const val ACTION_PLAY_PAUSE = "PLAY_PAUSE"
        const val ACTION_NEXT = "NEXT"
        const val ACTION_PREV = "PREV"
        const val ACTION_CONTINUE = "CONTINUE"
        const val ACTION_DISMISS_ASK = "DISMISS_ASK"

        // Diisi MainActivity: true selama aplikasi terlihat di layar (dianggap sedang dipakai)
        @Volatile var appVisible = false

        private const val ASK_NOTIF_ID = 3
        private const val ASK_CHANNEL_ID = "ytmusic_ask_continue"
        private const val PLAY_JS = "var v=document.querySelector('video'); if(v) v.play();"
        private const val PAUSE_JS = "var v=document.querySelector('video'); if(v) v.pause();"

        private const val TOGGLE_JS =
            "var b=document.querySelector('#play-pause-button'); if(b) b.click();"
        private const val NEXT_JS =
            "var n=document.querySelector('.next-button'); if(n) n.click();"
        private const val PREV_JS =
            "var p=document.querySelector('.previous-button'); if(p) p.click();"

        // Baca info lagu: coba MediaSession halaman dulu, kalau kosong ambil dari tampilan pemutar
        private const val STATE_JS = """
            (function () {
              var m = navigator.mediaSession && navigator.mediaSession.metadata;
              var t = (m && m.title) ? m.title : '';
              var a = (m && m.artist) ? m.artist : '';
              if (!t) {
                var te = document.querySelector('ytmusic-player-bar .title');
                t = te ? te.textContent.trim() : '';
              }
              if (!a) {
                var be = document.querySelector('ytmusic-player-bar .byline');
                var bt = be ? be.textContent.trim() : '';
                a = bt.split('\u2022')[0].trim();
              }
              // sampul lagu: artwork MediaSession (terbesar) -> gambar di mini player -> sampul dari respons player
              var c = '';
              try {
                var art = m && m.artwork;
                if (art && art.length) c = art[art.length - 1].src || '';
              } catch (e) {}
              if (!c) {
                var im = document.querySelector('ytmusic-player-bar img.image');
                if (im && im.src) c = im.src;
              }
              if (!c && window.__ytCover) c = window.__ytCover;
              if (c.indexOf('//') === 0) c = 'https:' + c;
              c = c.replace(/=w\d+-h\d+[^&?]*/, '=w544-h544-l90-rj');
              var v = document.querySelector('video');
              return JSON.stringify({
                t: t,
                a: a,
                c: c,
                p: v ? !v.paused : false,
                pos: v ? Math.floor(v.currentTime * 1000) : 0,
                dur: (v && isFinite(v.duration)) ? Math.floor(v.duration * 1000) : 0
              });
            })()
        """
    }

    private val channelId = "ytmusic_playback"
    private val handler = Handler(Looper.getMainLooper())
    private var session: MediaSession? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var polling = false

    private var title = "YT Music"
    private var artist = ""
    private var playing = false
    private var pos = 0L
    private var dur = 0L
    private var lastSig = ""

    // Sampul lagu untuk layar kunci / panel kontrol / notifikasi
    private var coverUrl = ""
    private var cover: Bitmap? = null
    private val coverCache = LruCache<String, Bitmap>(4)

    // Pengingat "Lanjutkan pemutaran?"
    private var playedMs = 0L
    private var lastTick = 0L
    private var pausedSince = 0L

    private val poll = object : Runnable {
        override fun run() {
            WebHolder.evaluate(STATE_JS) { raw -> parse(raw) }
            // Sedang main / aplikasi terlihat: rapat. Jeda di latar belakang: jarang (hemat baterai).
            handler.postDelayed(this, if (playing || appVisible) 1500L else 4000L)
        }
    }

    // Setelah tombol notifikasi/layar kunci ditekan, segarkan status segera (bukan menunggu giliran berikutnya)
    private fun pollSoon() {
        if (!polling) return
        handler.removeCallbacks(poll)
        handler.postDelayed(poll, 350)
    }

    // Headset dicabut / Bluetooth terputus: sistem mengirim "audio akan jadi bising" (suara pindah ke speaker).
    // Musik dijeda, dan TIDAK lanjut sendiri sampai pengguna menekan play.
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                WebHolder.run(PAUSE_JS)
                pollSoon()
            }
        }
    }
    private var noisyRegistered = false

    override fun onCreate() {
        super.onCreate()
        ContextCompat.registerReceiver(
            this, noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        noisyRegistered = true
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channelId, "Pemutaran musik", NotificationManager.IMPORTANCE_LOW)
        )

        session = MediaSession(this, "YTMusicSession").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { if (!playing) WebHolder.run(TOGGLE_JS); pollSoon() }
                override fun onPause() { if (playing) WebHolder.run(TOGGLE_JS); pollSoon() }
                override fun onSkipToNext() { WebHolder.run(NEXT_JS); pollSoon() }
                override fun onSkipToPrevious() { WebHolder.run(PREV_JS); pollSoon() }
                override fun onSeekTo(position: Long) { seekTo(position) }
                override fun onFastForward() { seekTo(pos + 10_000L) }
                override fun onRewind() { seekTo(pos - 10_000L) }
            })
            isActive = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopAll()
                return START_NOT_STICKY
            }
            ACTION_PLAY_PAUSE -> { WebHolder.run(TOGGLE_JS); pollSoon() }
            ACTION_NEXT -> { WebHolder.run(NEXT_JS); pollSoon() }
            ACTION_PREV -> { WebHolder.run(PREV_JS); pollSoon() }
            ACTION_CONTINUE -> {
                WebHolder.run(PLAY_JS)
                playedMs = 0L
                pausedSince = 0L
                cancelAsk()
            }
            ACTION_DISMISS_ASK -> cancelAsk()
        }

        ServiceCompat.startForeground(
            this, 1, buildNotification(),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
        )

        if (!polling) {
            polling = true
            handler.post(poll)
        }
        return START_NOT_STICKY
    }

    private fun parse(raw: String?) {
        if (raw == null || raw == "null") return
        try {
            val s = JSONTokener(raw).nextValue() as? String ?: return
            val o = JSONObject(s)
            title = o.optString("t").ifBlank { "YT Music" }
            artist = o.optString("a")
            playing = o.optBoolean("p")
            pos = o.optLong("pos")
            dur = o.optLong("dur")
            updateCover(o.optString("c"))
            publish()
            checkAsk()
        } catch (_: Exception) {
        }
    }

    // Kalau musik terus diputar selama N menit (dan aplikasi tidak sedang dibuka): jeda + tanya "Lanjutkan pemutaran?"
    private fun checkAsk() {
        val minutes = getSharedPreferences("ytm_settings", MODE_PRIVATE).getInt("ask_minutes", 0)
        val now = SystemClock.elapsedRealtime()
        val dt = if (lastTick == 0L) 0L else minOf(now - lastTick, 5000L)
        lastTick = now

        // Timer mati, atau aplikasi sedang dipakai -> hitungan dimulai dari nol
        if (minutes <= 0 || appVisible) {
            playedMs = 0L
            pausedSince = 0L
            return
        }
        if (playing) {
            // Mulai main lagi setelah jeda lama = pengguna kembali, hitungan dari nol
            if (pausedSince != 0L && now - pausedSince > 60_000L) playedMs = 0L
            pausedSince = 0L
            playedMs += dt
            if (playedMs >= minutes * 60_000L) {
                playedMs = 0L
                WebHolder.run(PAUSE_JS)
                showAsk(minutes)
            }
        } else if (pausedSince == 0L) {
            pausedSince = now
        }
    }

    private fun showAsk(minutes: Int) {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(ASK_CHANNEL_ID, "Lanjutkan pemutaran?", NotificationManager.IMPORTANCE_HIGH)
        ch.setSound(null, null)
        ch.enableVibration(false)
        nm.createNotificationChannel(ch)

        val open = PendingIntent.getActivity(
            this, 30,
            Intent(this, MainActivity::class.java)
                .putExtra("ask_continue", true)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Notification.Builder(this, ASK_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_pause)
            .setContentTitle("Lanjutkan pemutaran?")
            .setContentText("Dijeda otomatis setelah $minutes menit. Ketuk Lanjutkan untuk memutar lagi.")
            .setContentIntent(open)
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(action(ACTION_CONTINUE, "Lanjutkan", android.R.drawable.ic_media_play, 31))
            .addAction(action(ACTION_DISMISS_ASK, "Tutup", android.R.drawable.ic_menu_close_clear_cancel, 32))
            .build()
        nm.notify(ASK_NOTIF_ID, n)
    }

    private fun cancelAsk() {
        getSystemService(NotificationManager::class.java).cancel(ASK_NOTIF_ID)
    }

    // Geser posisi lagu (dari bilah progres di notifikasi / layar kunci / panel kontrol)
    private fun seekTo(positionMs: Long) {
        val max = if (dur > 0L) dur else Long.MAX_VALUE
        val target = positionMs.coerceIn(0L, max)
        WebHolder.run("var v=document.querySelector('video'); if(v) v.currentTime=" + (target / 1000.0) + ";")
        pos = target
        publish()
    }

    private fun publish() {
        session?.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                        PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_REWIND or
                        PlaybackState.ACTION_FAST_FORWARD
                )
                .setState(
                    if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                    pos, if (playing) 1f else 0f
                )
                .build()
        )

        updateWakeLock()

        val sig = "$title|$artist|$playing|$dur"
        if (sig != lastSig) {
            lastSig = sig
            pushMetadata()
            getSystemService(NotificationManager::class.java).notify(1, buildNotification())
        }
    }

    private fun pushMetadata() {
        val b = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, dur)
        val c = cover
        if (c != null) {
            b.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, c)
            b.putBitmap(MediaMetadata.METADATA_KEY_ART, c)
        }
        session?.setMetadata(b.build())
    }

    // Sampul berubah (selesai diunduh): perbarui layar kunci, panel kontrol, dan notifikasi
    private fun refreshArt() {
        pushMetadata()
        getSystemService(NotificationManager::class.java).notify(1, buildNotification())
    }

    private fun updateCover(url: String) {
        if (url == coverUrl) return
        coverUrl = url
        cover = if (url.isBlank()) null else coverCache.get(url)
        if (cover != null || !url.startsWith("http")) {
            refreshArt()   // dari cache / sampul kosong: perbarui sekarang (judul bisa saja belum berubah)
            return
        }
        Thread {
            val bmp = downloadCover(url)
            if (bmp != null) {
                handler.post {
                    coverCache.put(url, bmp)
                    if (url == coverUrl) {          // abaikan kalau lagunya sudah berganti lagi
                        cover = bmp
                        refreshArt()
                    }
                }
            }
        }.start()
    }

    private fun downloadCover(url: String): Bitmap? {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.instanceFollowRedirects = true
            val src = conn.inputStream.use { BitmapFactory.decodeStream(it) } ?: return null
            // potong jadi persegi di tengah (thumbnail video 16:9 -> persegi), maksimum 640 px
            val side = minOf(src.width, src.height)
            var out = Bitmap.createBitmap(src, (src.width - side) / 2, (src.height - side) / 2, side, side)
            if (side > 640) out = Bitmap.createScaledBitmap(out, 640, 640, true)
            out
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    // Tahan CPU hanya saat musik benar-benar diputar
    private fun updateWakeLock() {
        if (playing) {
            if (wakeLock == null) {
                wakeLock = getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ytmusic:playback")
                    .apply { setReferenceCounted(false) }
            }
            if (wakeLock?.isHeld == false) wakeLock?.acquire(4 * 60 * 60 * 1000L)
        } else {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText(artist.ifBlank { "Berjalan di latar belakang" })
            .setContentIntent(open)
            .setLargeIcon(cover)
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(action(ACTION_PREV, "Prev", android.R.drawable.ic_media_previous, 1))
            .addAction(
                action(
                    ACTION_PLAY_PAUSE,
                    if (playing) "Pause" else "Play",
                    if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                    2
                )
            )
            .addAction(action(ACTION_NEXT, "Next", android.R.drawable.ic_media_next, 3))
            .addAction(action(ACTION_STOP, "Stop", android.R.drawable.ic_menu_close_clear_cancel, 4))
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(session?.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .build()
    }

    private fun action(name: String, label: String, icon: Int, req: Int): Notification.Action {
        val pi = PendingIntent.getService(
            this, req,
            Intent(this, KeepAliveService::class.java).setAction(name),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Action.Builder(Icon.createWithResource(this, icon), label, pi).build()
    }

    private fun stopAll() {
        handler.removeCallbacks(poll)
        polling = false
        cancelAsk()
        WebHolder.destroy()   // kalau aplikasi sedang terbuka, Activity ikut ditutup (lewat WebHolder.onLost)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(poll)
        if (noisyRegistered) {
            try { unregisterReceiver(noisyReceiver) } catch (_: IllegalArgumentException) {}
            noisyRegistered = false
        }
        if (wakeLock?.isHeld == true) wakeLock?.release()
        session?.release()
        session = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
