package com.sky.shiyin.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.sky.shiyin.MainActivity
import com.sky.shiyin.R
import com.sky.shiyin.core.Logs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 播放保活 + 锁屏播放控制前台服务（mediaPlayback 类型）。
 *
 * 1. MediaSession + MediaStyle 通知：锁屏显示独立播放界面（标题/歌手/封面/进度 + 播放/暂停/上一首/下一首）
 * 2. 部分唤醒锁 + 前台服务：切到其他 App 时系统不冻结进程
 * 3. 健康检查 + 指数退避重试：解决与下载服务/系统回收/音频焦点冲突导致的断播
 */
class PlaybackService : Service() {

    companion object {
        private const val CHANNEL = "shiyin_playback"
        private const val NOTIFICATION_ID = 2001
        private const val ACTION_START = "com.sky.shiyin.PLAYBACK_START"
        private const val ACTION_STOP = "com.sky.shiyin.PLAYBACK_STOP"
        private const val ACTION_PREV = "com.sky.shiyin.MEDIA_PREV"
        private const val ACTION_TOGGLE = "com.sky.shiyin.MEDIA_TOGGLE"
        private const val ACTION_NEXT = "com.sky.shiyin.MEDIA_NEXT"

        private const val HEALTH_INTERVAL_MS = 4000L
        private const val MAX_RETRY = 4

        @Volatile
        private var running = false
        @Volatile
        private var serviceInstance: PlaybackService? = null
        private val mainHandler = Handler(Looper.getMainLooper())
        private var startIntent: Intent? = null
        private var retryCount = 0

        /** 播放中每 4 秒自检一次：服务被系统回收/状态冲突时自动拉起，播放结束则释放 */
        private val healthCheck = object : Runnable {
            override fun run() {
                if (!running) return
                MainActivity.queryAudioPlaying { playing ->
                    if (!running) return@queryAudioPlaying
                    if (playing) {
                        ensureForeground()
                    } else {
                        Logs.i("自检发现已停止播放，释放播放保活")
                        stopSafely()
                    }
                }
                if (running) mainHandler.postDelayed(this, HEALTH_INTERVAL_MS)
            }
        }

        @Synchronized
        fun start(context: Context) {
            retryCount = 0
            val intent = Intent(context, PlaybackService::class.java).setAction(ACTION_START)
            startIntent = intent
            ensureForeground()
        }

        @Synchronized
        fun stop(context: Context) {
            mainHandler.removeCallbacksAndMessages(null)
            retryCount = 0
            startIntent = null
            runCatching {
                context.startService(Intent(context, PlaybackService::class.java).setAction(ACTION_STOP))
            }.onFailure { Logs.w("停止播放保活服务失败：${it.message}") }
        }

        /** 指数退避重试启动，避免 Android 12+ 前台服务启动限制或厂商冻结导致一次失败就断播 */
        @Synchronized
        private fun ensureForeground() {
            val context = MainActivity.instance ?: return
            val intent = startIntent ?: Intent(context, PlaybackService::class.java).setAction(ACTION_START).also {
                startIntent = it
            }
            if (running) return
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                mainHandler.removeCallbacksAndMessages(null)
                mainHandler.postDelayed(healthCheck, HEALTH_INTERVAL_MS)
            }.onFailure { e ->
                if (retryCount < MAX_RETRY) {
                    val delay = 300L shl retryCount
                    retryCount++
                    Logs.w("播放保活启动失败，${delay}ms 后第 $retryCount 次重试：${e.message}")
                    mainHandler.postDelayed({ ensureForeground() }, delay)
                } else {
                    Logs.e("播放保活重试耗尽：${e.message}")
                }
            }
        }

        /** 转发锁屏/通知栏/媒体按键的控制指令给 WebView 播放器 */
        fun updateMetadata(title: String, artist: String, durationSec: Long, playing: Boolean, coverUrl: String?) {
            serviceInstance?.updateMetadata(title, artist, durationSec, playing, coverUrl)
        }

        @Synchronized
        private fun stopSafely() {
            val context = MainActivity.instance
            running = false
            mainHandler.removeCallbacksAndMessages(null)
            if (context == null) return
            runCatching {
                context.startService(Intent(context, PlaybackService::class.java).setAction(ACTION_STOP))
            }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var session: MediaSession? = null
    private var audioManager: AudioManager? = null
    private var focusListener: AudioManager.OnAudioFocusChangeListener? = null
    private var receiver: BroadcastReceiver? = null
    private var coverBitmap: Bitmap? = null
    private var coverSeq = 0
    private var focusRequest: android.media.AudioFocusRequest? = null

    private var title = "拾音"
    private var artist = "正在播放"
    private var durationSec = 0L
    private var positionSec = 0L
    private var isPlaying = true

    override fun onCreate() {
        super.onCreate()
        serviceInstance = this
        session = MediaSession(this, "ShiYinPlayback").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = dispatch("play")
                override fun onPause() = dispatch("pause")
                override fun onSkipToNext() = dispatch("next")
                override fun onSkipToPrevious() = dispatch("prev")
                override fun onStop() = dispatch("pause")
            })
            setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
        }
        val filter = IntentFilter().apply {
            addAction(ACTION_PREV)
            addAction(ACTION_TOGGLE)
            addAction(ACTION_NEXT)
        }
        receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    ACTION_PREV -> dispatch("prev")
                    ACTION_TOGGLE -> dispatch("toggle")
                    ACTION_NEXT -> dispatch("next")
                }
            }
        }
        runCatching { registerReceiver(receiver, filter) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                release()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PREV, ACTION_TOGGLE, ACTION_NEXT -> {
                if (!running) {
                    ensureChannel()
                    startForeground(NOTIFICATION_ID, buildNotification())
                    acquireWakeLock()
                    running = true
                    mainHandler.postDelayed(healthCheck, HEALTH_INTERVAL_MS)
                }
                when (intent.action) {
                    ACTION_PREV -> dispatch("prev")
                    ACTION_TOGGLE -> dispatch("toggle")
                    ACTION_NEXT -> dispatch("next")
                }
            }
            else -> {
                if (running) {
                    // 服务已在运行，只同步元数据/状态
                    intent?.getStringExtra("title")?.let { title = it }
                    intent?.getStringExtra("artist")?.let { artist = it }
                    durationSec = intent?.getLongExtra("duration", durationSec) ?: durationSec
                    isPlaying = intent?.getBooleanExtra("playing", isPlaying) ?: isPlaying
                    syncSession()
                    return START_STICKY
                }
                try {
                    intent?.getStringExtra("title")?.let { title = it }
                    intent?.getStringExtra("artist")?.let { artist = it }
                    durationSec = intent?.getLongExtra("duration", durationSec) ?: durationSec
                    isPlaying = intent?.getBooleanExtra("playing", isPlaying) ?: isPlaying
                    ensureChannel()
                    session?.isActive = true
                    startForeground(NOTIFICATION_ID, buildNotification())
                    syncSession()
                    acquireWakeLock()
                    requestAudioFocus()
                    running = true
                    mainHandler.removeCallbacksAndMessages(null)
                    mainHandler.postDelayed(healthCheck, HEALTH_INTERVAL_MS)
                    Logs.i("播放保活已启动（MediaSession + 前台服务 + 唤醒锁）")
                } catch (e: Exception) {
                    Logs.w("播放保活启动异常：${e.message}")
                    release()
                    stopSelf()
                }
                return START_STICKY
            }
        }
        return START_STICKY
    }

    /** 更新锁屏/通知里的曲目信息（由前端 JS 桥接调用） */
    fun updateMetadata(newTitle: String, newArtist: String, newDuration: Long, newPlaying: Boolean, coverUrl: String?) {
        title = newTitle.ifBlank { "拾音" }
        artist = newArtist.ifBlank { "正在播放" }
        durationSec = newDuration.coerceAtLeast(0)
        isPlaying = newPlaying
        syncSession()
        runCatching { startForeground(NOTIFICATION_ID, buildNotification()) }
        val seq = ++coverSeq
        coverBitmap = null
        if (!coverUrl.isNullOrEmpty() && coverUrl.startsWith("http")) {
            CoroutineScope(Dispatchers.IO).launch {
                val bytes = CoverService.fetchImage(coverUrl, 4000L)
                val bitmap = if (bytes.isNotEmpty()) {
                    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                } else null
                if (bitmap != null && running && seq == coverSeq) {
                    withContext(Dispatchers.Main) {
                        if (seq != coverSeq || !running) return@withContext
                        coverBitmap = bitmap
                        syncSession()
                        runCatching { startForeground(NOTIFICATION_ID, buildNotification()) }
                    }
                }
            }
        }
    }

    private fun dispatch(action: String) {
        MainActivity.dispatchMediaAction(action)
    }

    private fun syncSession() {
        val s = session ?: return
        val metadata = MediaMetadata.Builder().apply {
            putString(MediaMetadata.METADATA_KEY_TITLE, title)
            putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
            putString(MediaMetadata.METADATA_KEY_ALBUM, "拾音")
            putLong(MediaMetadata.METADATA_KEY_DURATION, durationSec * 1000)
            coverBitmap?.let { putBitmap(MediaMetadata.METADATA_KEY_ART, it) }
        }.build()
        s.setMetadata(metadata)
        val state = PlaybackState.Builder().apply {
            setState(
                if (isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                positionSec * 1000,
                1.0f,
            )
            setActions(
                PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                    PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_PLAY_PAUSE,
            )
        }.build()
        s.setPlaybackState(state)
        s.isActive = true
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL, "播放控制", NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "锁屏与通知栏播放控制"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun actionIcon(resId: Int): android.graphics.drawable.Icon =
        android.graphics.drawable.Icon.createWithResource(this, resId)

    private fun mediaAction(text: String, action: String, requestCode: Int): Notification.Action {
        val intent = Intent(this, PlaybackService::class.java).setAction(action)
        val pi = PendingIntent.getService(
            this, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Action.Builder(actionIcon(R.drawable.ic_stat_download), text, pi).build()
    }

    private fun buildNotification(): Notification {
        val open = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val largeIcon = coverBitmap ?: runCatching {
            (ContextCompat.getDrawable(this, R.mipmap.ic_launcher_foreground) as? BitmapDrawable)?.bitmap
        }.getOrNull()
        largeIcon?.let { builder.setLargeIcon(it) }
        return builder
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setContentText(artist)
            .setContentIntent(pi)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(mediaAction("上一首", ACTION_PREV, 1))
            .addAction(mediaAction(if (isPlaying) "暂停" else "播放", ACTION_TOGGLE, 2))
            .addAction(mediaAction("下一首", ACTION_NEXT, 3))
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(session?.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2),
            )
            .build()
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ShiYin:Playback").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun requestAudioFocus() {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        audioManager = am
        focusListener = AudioManager.OnAudioFocusChangeListener { change ->
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    // 其他 App 抢焦点时暂停，避免两边同时出声
                    dispatch("pause")
                }
                else -> {}
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val attrs = android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            focusRequest = android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener(focusListener!!)
                .build()
            am.requestAudioFocus(focusRequest ?: return)
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        }
    }

    private fun release() {
        running = false
        serviceInstance = null
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { audioManager?.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION") focusListener?.let { audioManager?.abandonAudioFocus(it) }
            }
        }
        focusRequest = null
        focusListener = null
        runCatching { session?.isActive = false; session?.release() }
        session = null
        runCatching { receiver?.let { unregisterReceiver(it) } }
        receiver = null
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    override fun onDestroy() {
        release()
        super.onDestroy()
    }
}
