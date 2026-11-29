package com.example.ytmusic

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

/** Service foreground: menjaga proses (dan WebView) tetap hidup + tombol kontrol di notifikasi. */
class KeepAliveService : Service() {

    private val channelId = "ytmusic_playback"

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "STOP" -> {
                WebHolder.destroy()
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            "PLAY_PAUSE" -> WebHolder.run(
                "var b=document.querySelector('#play-pause-button'); if(b) b.click();"
            )
            "NEXT" -> WebHolder.run(
                "var n=document.querySelector('.next-button'); if(n) n.click();"
            )
        }

        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channelId, "Pemutaran musik", NotificationManager.IMPORTANCE_LOW)
            )
        }

        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        val notif: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("YT Music")
            .setContentText("Berjalan di latar belakang")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(action("PLAY_PAUSE", "Play/Pause", android.R.drawable.ic_media_pause, 1))
            .addAction(action("NEXT", "Next", android.R.drawable.ic_media_next, 2))
            .addAction(action("STOP", "Stop", android.R.drawable.ic_menu_close_clear_cancel, 3))
            .build()

        ServiceCompat.startForeground(
            this, 1, notif,
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
        )
        return START_NOT_STICKY
    }

    private fun action(name: String, label: String, icon: Int, req: Int) =
        NotificationCompat.Action(
            icon, label,
            PendingIntent.getService(
                this, req,
                Intent(this, KeepAliveService::class.java).setAction(name),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        )

    override fun onBind(intent: Intent?): IBinder? = null
}
