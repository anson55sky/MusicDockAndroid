package com.ruic.musicdock.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.ruic.musicdock.MainActivity
import com.ruic.musicdock.MusicDockApp
import com.ruic.musicdock.R
import com.ruic.musicdock.core.Logs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * 下载保活用的前台服务。
 *
 * 为什么必须有它：Android 的 Doze 与后台限制会在息屏后杀掉普通后台任务，
 * 批量下载动辄十几分钟，没有前台服务 + 常驻通知基本跑不完。
 * 上游（桌面端）不存在这个问题，这是 Android 侧新增的组件。
 *
 * 职责很窄：只负责「把进程标成前台」和「把下载进度显示在通知里」，
 * 真正的下载逻辑在 [DownloadManager]。
 */
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watcher: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIFICATION_ID, buildNotification("准备下载…", "正在准备", 0, 0))
        watchProgress()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 用户从通知点「取消」时停掉整个服务
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        watcher?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.download_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.download_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun watchProgress() {
        val manager = (application as? MusicDockApp)?.downloads ?: run {
            stopSelf()
            return
        }

        watcher = scope.launch {
            manager.events.collect { event ->
                val type = event["type"]?.toString() ?: return@collect
                if (type != "job") return@collect

                @Suppress("UNCHECKED_CAST")
                val job = event["job"] as? Map<String, Any?> ?: return@collect
                val status = job["status"]?.toString() ?: ""
                val title = (job["track"] as? Map<*, *>)?.get("title")?.toString() ?: "下载中"
                val percent = (job["percent"] as? Number)?.toInt() ?: 0
                val done = (job["bytes_done"] as? Number)?.toLong() ?: 0L
                val total = (job["bytes_total"] as? Number)?.toLong() ?: 0L

                when (status) {
                    "done", "failed", "canceled" -> {
                        // 还有别的活跃任务就继续显示，否则收工
                        val snapshot = manager.snapshot()
                        @Suppress("UNCHECKED_CAST")
                        val active = snapshot["active"] as? List<*>
                        if (active.isNullOrEmpty()) {
                            Logs.d("下载队列空闲，停止前台服务")
                            stopSelf()
                        }
                    }
                    else -> {
                        val text = when (status) {
                            "queued" -> "排队中"
                            "resolving" -> "解析地址"
                            "downloading" -> formatProgress(done, total)
                            "tagging" -> "写入标签"
                            else -> status
                        }
                        updateNotification(title, text, percent)
                    }
                }
            }
        }
    }

    private fun formatProgress(done: Long, total: Long): String {
        val doneMb = done / 1024.0 / 1024.0
        return if (total > 0) {
            val totalMb = total / 1024.0 / 1024.0
            "%.1f / %.1f MB".format(doneMb, totalMb)
        } else {
            "%.1f MB".format(doneMb)
        }
    }

    private fun updateNotification(title: String, text: String, percent: Int) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        try {
            manager.notify(NOTIFICATION_ID, buildNotification(title, text, percent, 100))
        } catch (e: Exception) {
            Logs.w("更新通知失败：${e.message}")
        }
    }

    private fun buildNotification(
        title: String,
        text: String,
        progress: Int,
        max: Int,
    ): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, DownloadService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .addAction(0, "停止", stopIntent)

        if (max > 0) {
            builder.setProgress(max, progress.coerceIn(0, max), false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    companion object {
        private const val CHANNEL_ID = "musicdock_download"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_STOP = "com.ruic.musicdock.STOP_DOWNLOAD"

        fun start(context: Context) {
            val intent = Intent(context, DownloadService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
