package com.example.ytmusic

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.ServiceCompat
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
              var v = document.querySelector('video');
              return JSON.stringify({
                t: t,
                a: a,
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

    private val poll = object : Runnable {
        override fun run() {
            WebHolder.evaluate(STATE_JS) { raw -> parse(raw) }
            handler.postDelayed(this, 1500)
        }
    }

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channelId, "Pemutaran musik", NotificationManager.IMPORTANCE_LOW)
        )

        session = MediaSession(this, "YTMusicSession").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { if (!playing) WebHolder.run(TOGGLE_JS) }
                override fun onPause() { if (playing) WebHolder.run(TOGGLE_JS) }
                override fun onSkipToNext() { WebHolder.run(NEXT_JS) }
                override fun onSkipToPrevious() { WebHolder.run(PREV_JS) }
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
            ACTION_PLAY_PAUSE -> WebHolder.run(TOGGLE_JS)
            ACTION_NEXT -> WebHolder.run(NEXT_JS)
            ACTION_PREV -> WebHolder.run(PREV_JS)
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
            publish()
        } catch (_: Exception) {
        }
    }

    private fun publish() {
        session?.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS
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
            session?.setMetadata(
                MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, dur)
                    .build()
            )
            getSystemService(NotificationManager::class.java).notify(1, buildNotification())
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
        WebHolder.destroy()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(poll)
        if (wakeLock?.isHeld == true) wakeLock?.release()
        session?.release()
        session = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
