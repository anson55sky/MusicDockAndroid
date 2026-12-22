package com.ruic.musicdock

import android.app.Application
import com.ruic.musicdock.core.Config
import com.ruic.musicdock.core.Logs
import com.ruic.musicdock.data.LibraryDb
import com.ruic.musicdock.service.DownloadManager
import com.ruic.musicdock.service.LyricsService
import com.ruic.musicdock.sources.Mirrors
import com.ruic.musicdock.service.SearchService
import com.ruic.musicdock.web.LocalApiServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 应用入口：初始化配置、曲库、搜索、下载队列与本地 HTTP 服务。
 *
 * 上游的等价物是 `musicdock/cli.py` 里的 `serve` 命令——它做的事就是
 * 「装配所有服务 + 起 uvicorn」。这里换成 Android 的 Application 生命周期。
 */
class MusicDockApp : Application() {

    /** 应用级作用域：下载队列与本地服务都挂在它上面，进程活着就一直在 */
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var library: LibraryDb
        private set

    lateinit var search: SearchService
        private set

    lateinit var lyrics: LyricsService
        private set

    lateinit var downloads: DownloadManager
        private set

    /**
     * 启动期的致命错误。
     *
     * 为什么需要它：本地服务是在协程里启动的，抛出的异常只会进 logcat，
     * 界面上表现为一片空白，用户完全无从判断。这里存下来供 MainActivity 直接展示。
     */
    @Volatile
    var startupError: String? = null
        private set

    /**
     * onCreate 是否跑完。
     *
     * 如果 onCreate 中途抛异常，Application 对象仍然存在，但 library 等
     * lateinit 字段是未初始化的，外部访问会抛 UninitializedPropertyAccessException。
     * 界面靠这个标志判断要不要继续加载 WebView。
     */
    val isReady: Boolean
        get() = this::library.isInitialized && this::downloads.isInitialized

    /** 让界面层把捕获到的启动异常也记进来，自检页才能显示。 */
    fun recordStartupError(message: String) {
        if (startupError == null) startupError = message
    }

    override fun onCreate() {
        super.onCreate()
        instance = this

        Config.init(this)
        // 清掉上次运行残留的 .part / probe_* 临时文件
        runCatching { Config.clearTempDownloads() }
        library = LibraryDb(this)
        search = SearchService()
        lyrics = LyricsService()
        downloads = DownloadManager(this, library, lyrics)

        val settings = library.settings()
        val concurrency = settings["concurrency"]?.toIntOrNull() ?: Config.DEFAULT_CONCURRENCY
        downloads.start(appScope, concurrency)

        // 按用户设置恢复镜像开关（默认开）
        Mirrors.enabled = settings["mirror_enabled"] != "0"
        Logs.i("镜像开关：${Mirrors.enabled}，下载并发：$concurrency")

        // 本地服务必须在 WebView 加载前起来，这里放到后台线程启动，不阻塞冷启动
        appScope.launch {
            try {
                LocalApiServer.start(this@MusicDockApp)
                Logs.i("本地服务已启动：http://127.0.0.1:${Config.LOCAL_PORT}")
            } catch (e: Exception) {
                startupError = "${e::class.simpleName}: ${e.message}"
                Logs.e("本地服务启动失败：${e.message}", e)
            }
        }
    }

    companion object {
        lateinit var instance: MusicDockApp
            private set
    }
}
