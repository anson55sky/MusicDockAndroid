package com.sky.shiyin.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.sky.shiyin.MainActivity
import com.sky.shiyin.R
import com.sky.shiyin.core.Logs

/**
 * 播放保活前台服务（mediaPlayback 类型）。
 *
 * 为什么需要它：WebView 里 <audio> 播放时，切到其他 App 几十秒后系统会冻结
 * 后台进程，声音被掐断，必须切回来才恢复。Android 8+ 允许后台媒体播放，但前提是
 * 应用有 mediaPlayback 类型的前台服务（通知栏可见）+ 部分唤醒锁，
 * 系统才不会冻结进程和 CPU。
 *
 * 与 DownloadService（dataSync）分开：下载和播放是两种独立的前台服务类型。
 */
class PlaybackService : Service() {

    companion object {
        private const val CHANNEL = "shiyin_playback"
        private const val NOTIFICATION_ID = 2001
        private const val ACTION_START = "com.sky.shiyin.PLAYBACK_START"
        private const val ACTION_STOP = "com.sky.shiyin.PLAYBACK_STOP"

        @Volatile
        private var running = false

        fun start(context: Context) {
            if (running) return
            val intent = Intent(context, PlaybackService::class.java).setAction(ACTION_START)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure { Logs.w("启动播放保活服务失败：${it.message}") }
        }

        fun stop(context: Context) {
            if (!running) return
            runCatching {
                context.startService(Intent(context, PlaybackService::class.java).setAction(ACTION_STOP))
            }.onFailure { Logs.w("停止播放保活服务失败：${it.message}") }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                release()
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                if (running) return START_STICKY
                try {
                    ensureChannel()
                    startForeground(NOTIFICATION_ID, buildNotification())
                    val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ShiYin:Playback").apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                    running = true
                    Logs.i("播放保活已启动（前台服务 + 唤醒锁）")
                } catch (e: Exception) {
                    Logs.w("播放保活启动异常：${e.message}")
                    release()
                    stopSelf()
                }
                return START_STICKY
            }
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL, "播放保活", NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "切到后台时保持音乐继续播放"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("拾音")
            .setContentText("正在播放 · 切到后台也会继续")
            .setContentIntent(pi)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun release() {
        running = false
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    override fun onDestroy() {
        release()
        super.onDestroy()
    }
}
