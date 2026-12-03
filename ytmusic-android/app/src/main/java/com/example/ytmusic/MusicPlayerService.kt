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
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.io.File

/** Status pemutar yang dibaca layar Musik Offline. */
object PlayerState {
    @Volatile var queue: List<String> = emptyList()
    @Volatile var index: Int = -1
    @Volatile var playing: Boolean = false

    fun currentTitle(): String {
        val p = queue.getOrNull(index) ?: return ""
        return File(p).nameWithoutExtension
    }
}

/** Pemutar musik lokal: berjalan di latar belakang dengan notifikasi dan kontrol layar kunci. */
class MusicPlayerService : Service() {

    companion object {
        const val ACTION_PLAY_LIST = "OFFLINE_PLAY_LIST"
        const val ACTION_TOGGLE = "OFFLINE_TOGGLE"
        const val ACTION_NEXT = "OFFLINE_NEXT"
        const val ACTION_PREV = "OFFLINE_PREV"
        const val ACTION_STOP = "OFFLINE_STOP"
        const val EXTRA_PATHS = "paths"
        const val EXTRA_INDEX = "index"
        private const val CHANNEL_ID = "offline_playback"
        private const val NOTIF_ID = 2

        fun playList(ctx: Context, paths: List<String>, index: Int) {
            val i = Intent(ctx, MusicPlayerService::class.java)
                .setAction(ACTION_PLAY_LIST)
                .putExtra(EXTRA_PATHS, paths.toTypedArray())
                .putExtra(EXTRA_INDEX, index)
            ContextCompat.startForegroundService(ctx, i)
        }

        fun send(ctx: Context, action: String) {
            ContextCompat.startForegroundService(
                ctx, Intent(ctx, MusicPlayerService::class.java).setAction(action)
            )
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var session: MediaSession? = null
    private var focusRequest: AudioFocusRequest? = null
    private var resumeOnGain = false
    private var errorStreak = 0

    private val audioManager: AudioManager by lazy { getSystemService(AudioManager::class.java) }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                resumeOnGain = false
                pauseInternal()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                resumeOnGain = PlayerState.playing
                pauseInternal()
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (resumeOnGain) {
                    resumeOnGain = false
                    resumeInternal()
                }
            }
            else -> { }
        }
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            pauseInternal()
        }
    }

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Musik offline", NotificationManager.IMPORTANCE_LOW)
        )
        session = MediaSession(this, "OfflineMusicSession").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { resumeInternal() }
                override fun onPause() { pauseInternal() }
                override fun onSkipToNext() { playIndex(PlayerState.index + 1) }
                override fun onSkipToPrevious() { playIndex(PlayerState.index - 1) }
                override fun onSeekTo(pos: Long) {
                    try { player?.seekTo(pos.toInt()) } catch (_: Exception) { }
                    publish()
                }
            })
            isActive = true
        }
        ContextCompat.registerReceiver(
            this, noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Wajib segera tampil sebagai foreground service
        ServiceCompat.startForeground(
            this, NOTIF_ID, buildNotification(),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
        )

        when (intent?.action) {
            ACTION_PLAY_LIST -> {
                val paths = intent?.getStringArrayExtra(EXTRA_PATHS)?.toList() ?: emptyList()
                val idx = intent?.getIntExtra(EXTRA_INDEX, 0) ?: 0
                if (paths.isNotEmpty()) {
                    PlayerState.queue = paths
                    errorStreak = 0
                    pauseWebPlayer()
                    playIndex(idx)
                }
            }
            ACTION_TOGGLE -> toggle()
            ACTION_NEXT -> playIndex(PlayerState.index + 1)
            ACTION_PREV -> playIndex(PlayerState.index - 1)
            ACTION_STOP -> {
                stopAll()
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    // Jeda pemutar web YouTube Music supaya tidak bertabrakan dengan musik lokal
    private fun pauseWebPlayer() {
        WebHolder.run("var v=document.querySelector('video'); if(v) v.pause();")
    }

    private fun requestFocus() {
        if (focusRequest == null) {
            focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setOnAudioFocusChangeListener(focusListener)
                .build()
        }
        audioManager.requestAudioFocus(focusRequest!!)
    }

    private fun playIndex(i: Int) {
        val q = PlayerState.queue
        if (q.isEmpty()) return
        val idx = ((i % q.size) + q.size) % q.size
        PlayerState.index = idx
        releasePlayer()
        requestFocus()

        val mp = MediaPlayer()
        player = mp
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            mp.setWakeMode(applicationContext, PowerManager.PARTIAL_WAKE_LOCK)
            mp.setDataSource(q[idx])
            mp.setOnPreparedListener { p ->
                errorStreak = 0
                p.start()
                PlayerState.playing = true
                publish()
            }
            mp.setOnCompletionListener { handler.post { playIndex(idx + 1) } }
            mp.setOnErrorListener { _, _, _ ->
                handler.post { onPlayError(idx) }
                true
            }
            mp.prepareAsync()
        } catch (e: Exception) {
            handler.post { onPlayError(idx) }
        }
        PlayerState.playing = false
        publish()
    }

    private fun onPlayError(idx: Int) {
        errorStreak++
        if (errorStreak >= PlayerState.queue.size) {
            PlayerState.playing = false
            releasePlayer()
            publish()
            return
        }
        playIndex(idx + 1)
    }

    private fun toggle() {
        if (PlayerState.playing) pauseInternal() else resumeInternal()
    }

    private fun pauseInternal() {
        val p = player ?: return
        try { if (p.isPlaying) p.pause() } catch (_: Exception) { }
        PlayerState.playing = false
        publish()
    }

    private fun resumeInternal() {
        val p = player ?: return
        requestFocus()
        try { p.start(); PlayerState.playing = true } catch (_: Exception) { }
        publish()
    }

    private fun releasePlayer() {
        try { player?.release() } catch (_: Exception) { }
        player = null
    }

    private fun publish() {
        val dur = try { player?.duration ?: 0 } catch (_: Exception) { 0 }
        val pos = try { player?.currentPosition ?: 0 } catch (_: Exception) { 0 }
        session?.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, PlayerState.currentTitle())
                .putLong(MediaMetadata.METADATA_KEY_DURATION, if (dur > 0) dur.toLong() else 0L)
                .build()
        )
        session?.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                        PlaybackState.ACTION_SEEK_TO
                )
                .setState(
                    if (PlayerState.playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                    pos.toLong(), if (PlayerState.playing) 1f else 0f
                )
                .build()
        )
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, OfflineActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val title = PlayerState.currentTitle().ifBlank { "Musik Offline" }
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText("Musik Offline")
            .setContentIntent(open)
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(action(ACTION_PREV, "Prev", android.R.drawable.ic_media_previous, 21))
            .addAction(
                action(
                    ACTION_TOGGLE,
                    if (PlayerState.playing) "Pause" else "Play",
                    if (PlayerState.playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                    22
                )
            )
            .addAction(action(ACTION_NEXT, "Next", android.R.drawable.ic_media_next, 23))
            .addAction(action(ACTION_STOP, "Stop", android.R.drawable.ic_menu_close_clear_cancel, 24))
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
            Intent(this, MusicPlayerService::class.java).setAction(name),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Action.Builder(Icon.createWithResource(this, icon), label, pi).build()
    }

    private fun stopAll() {
        releasePlayer()
        PlayerState.playing = false
        try { focusRequest?.let { audioManager.abandonAudioFocusRequest(it) } } catch (_: Exception) { }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        releasePlayer()
        try { unregisterReceiver(noisyReceiver) } catch (_: Exception) { }
        session?.release()
        session = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
