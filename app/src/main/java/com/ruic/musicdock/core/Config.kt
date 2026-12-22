package com.ruic.musicdock.core

import android.content.Context
import java.io.File

/**
 * 运行期配置。
 *
 * 对应上游：musicdock/config.py
 *
 * Android 与桌面的关键差异：
 * - 上游把状态放 `~/.musicdock`、下载放 `~/Music/MusicDock`；
 *   这里状态放应用私有目录（filesDir），下载目标改走 MediaStore（见 Config.MEDIA_RELATIVE_PATH）。
 * - 上游用环境变量覆盖路径；这里改用「设置项 + 私有目录」，因为 Android 进程没有 shell 环境。
 */
object Config {

    const val APP_NAME = "MusicDock"
    const val APP_CN = "音乐坞"
    const val VERSION = "2.1.1"

    /** 本地服务端口。与上游一致，前端写死的相对路径才能直接工作。 */
    const val LOCAL_PORT = 8765

    // ---- 搜索 / 下载参数（与上游同值，不要随意改） ----
    const val SEARCH_LIMIT = 12
    const val SEARCH_TIMEOUT_MS = 12_000L
    const val HTTP_TIMEOUT_MS = 20_000L
    const val DOWNLOAD_CHUNK = 256 * 1024
    const val MAX_COVER_BYTES = 6 * 1024 * 1024
    const val MAX_FILENAME_BYTES = 180

    /** 下载并发数（上游默认 2，上限 4） */
    const val DEFAULT_CONCURRENCY = 2

    /** MediaStore 里的落盘位置，等价于上游的 ~/Music/MusicDock */
    const val MEDIA_RELATIVE_PATH = "Music/MusicDock"

    /** 封面图落盘位置（上游把封面写在音频旁边，Android 上音频与图片分属不同集合） */
    const val COVER_RELATIVE_PATH = "Pictures/MusicDock"

    /** 由 MusicDockApp.onCreate 注入，注入前访问会抛异常 */
    private lateinit var appContext: Context

    fun init(context: Context) {
        appContext = context.applicationContext
        ensureDirs()
    }

    private fun ctx(): Context {
        check(this::appContext.isInitialized) { "Config.init(context) 尚未调用" }
        return appContext
    }

    /** 状态目录：曲库数据库、缓存。等价于上游的 ~/.musicdock */
    val homeDir: File get() = ctx().filesDir

    val dbFile: File get() = File(homeDir, "library.db")

    val cacheDir: File get() = File(ctx().cacheDir, "musicdock")

    /** 下载中的 .part 临时文件落在这里，打完标签再写进 MediaStore */
    val tempDownloadDir: File get() = File(cacheDir, "downloads")

    /** 封面等中间文件 */
    val coverCacheDir: File get() = File(cacheDir, "covers")

    fun ensureDirs() {
        listOf(homeDir, cacheDir, tempDownloadDir, coverCacheDir).forEach { dir ->
            if (!dir.exists()) dir.mkdirs()
        }
    }

    fun clearTempDownloads() {
        tempDownloadDir.listFiles()?.forEach { runCatching { it.delete() } }
    }
}
