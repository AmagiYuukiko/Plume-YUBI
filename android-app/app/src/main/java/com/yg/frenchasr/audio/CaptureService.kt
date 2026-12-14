package com.yg.frenchasr.audio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.yg.frenchasr.MainActivity
import com.yg.frenchasr.R

/**
 * 前台服务：采集期间保活，避免熄屏被杀。
 * 真正的采集循环在 Activity 持有的 MicCapture / PlaybackCapture 里跑。
 */
class CaptureService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: "正在实时转写…"
        val isMediaProjection = intent?.getBooleanExtra(EXTRA_MEDIA_PROJECTION, false) == true
        startForegroundCompat(text, isMediaProjection)
        return START_NOT_STICKY
    }

    private fun startForegroundCompat(text: String, isMediaProjection: Boolean) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "转写采集", NotificationManager.IMPORTANCE_LOW)
            ch.description = "麦克风 / 系统内录转写时显示"
            nm.createNotificationChannel(ch)
        }
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notif = builder
            .setContentTitle("法语转写工作台")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_plume)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val fgsType = if (isMediaProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            startForeground(NOTIF_ID, notif, fgsType)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    companion object {
        private const val CHANNEL_ID = "capture"
        private const val NOTIF_ID = 4201
        const val EXTRA_TEXT = "text"
        const val EXTRA_MEDIA_PROJECTION = "media_projection"

        fun start(ctx: Context, text: String, isMediaProjection: Boolean = false) {
            val i = Intent(ctx, CaptureService::class.java)
                .putExtra(EXTRA_TEXT, text)
                .putExtra(EXTRA_MEDIA_PROJECTION, isMediaProjection)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, CaptureService::class.java)) }
        }
    }
}
