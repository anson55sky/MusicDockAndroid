package com.sky.shiyin.web

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.ContextCompat
import com.sky.shiyin.MusicDockApp
import com.sky.shiyin.core.AudioTarget
import com.sky.shiyin.core.Config
import com.sky.shiyin.service.CoverService
import com.sky.shiyin.core.Http
import com.sky.shiyin.core.Logs
import com.sky.shiyin.core.TextUtils
import com.sky.shiyin.core.Track
import com.sky.shiyin.core.asStr
import com.sky.shiyin.service.DownloadService
import com.sky.shiyin.service.LocalSongs
import com.sky.shiyin.service.MediaStoreHelper
import com.sky.shiyin.service.PlaylistService
import com.sky.shiyin.service.Tagging
import com.sky.shiyin.sources.Mirrors
import com.sky.shiyin.sources.SourceError
import com.sky.shiyin.sources.Sources
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 本地 HTTP 服务。
 *
 * 对应上游：musicdock/api.py（FastAPI + 25 个路由）
 *
 * 为什么不用 Ktor/NanoHTTPD：
 * 这个 API 面很窄（GET/POST/PUT/DELETE + JSON + SSE + Range），
 * 基于 ServerSocket 自实现零第三方依赖，构建失败的风险最低。
 *
 * 前端（web/ 目录）代码**一行未改**，仍然用相对路径请求 /api/ 下的接口，
 * 所以这里必须严格复刻上游的路径、参数与响应结构。
 */
object LocalApiServer {

    private var serverSocket: ServerSocket? = null

    /**
     * 实际监听的端口。
     *
     * 首选 [Config.LOCAL_PORT]（8765，方便用浏览器直接验证），
     * 但 8765 可能被占用——最常见的是同项目的 debug 包
     * （包名 com.sky.shiyin.debug）还在后台跑着。
     * 这种情况下退到系统分配的空闲端口，前端用相对路径，不受影响。
     */
    @Volatile
    var actualPort: Int = Config.LOCAL_PORT
        private set

    /**
     * 回环地址，供前端拼 URL。
     *
     * 正常是 127.0.0.1；只有 IPv4 完全绑不上、退到 IPv6 时才会是 ::1
     * （此时 URL 里要写成 [::1]）。
     */
    @Volatile
    var bindHost: String = "127.0.0.1"
        private set
    private var acceptThread: Thread? = null
    private var startedAt: Long = 0L

    private lateinit var app: MusicDockApp

    @Synchronized
    fun start(application: MusicDockApp) {
        if (serverSocket != null) return
        app = application
        startedAt = System.currentTimeMillis()

        // 这里**不**显式绑定 127.0.0.1。
        // 部分定制 ROM / SELinux 策略下 ServerSocket 绑回环地址会抛 SocketException，
        // 而绑所有接口是普遍可行的。安全性由 handleConnection 里的回环校验保证。
        val socket = bindSocket()
        actualPort = socket.localPort
        serverSocket = socket

        acceptThread = thread(name = "musicdock-http", isDaemon = true) {
            Logs.i("HTTP 服务监听 0.0.0.0:${socket.localPort}")
            while (!socket.isClosed) {
                try {
                    val client = socket.accept()
                    thread(isDaemon = true) { handleConnection(client) }
                } catch (e: Exception) {
                    if (!socket.isClosed) Logs.w("accept 异常：${e::class.simpleName}: ${e.message}")
                }
            }
        }
    }

    /**
     * 绑定监听端口。
     *
     * **必须显式绑 IPv4 的 0.0.0.0**：在 Android 17 上 `ServerSocket(port)`
     * 默认绑到 IPv6 的 `::`，而 WebView 加载的是 `http://127.0.0.1`（IPv4 回环），
     * 两者协议不匹配，表现就是「服务在监听，但浏览器和 WebView 都连不上」。
     *
     * 顺序：IPv4 固定端口 → IPv4 动态端口 → 系统默认（可能 IPv6）。
     */
    private fun bindSocket(): ServerSocket {
        val ipv4 = runCatching { InetAddress.getByName("0.0.0.0") }.getOrNull()
        if (ipv4 != null) {
            runCatching {
                val socket = ServerSocket(Config.LOCAL_PORT, 50, ipv4)
                bindHost = "127.0.0.1"
                Logs.i("绑定 IPv4 0.0.0.0:${Config.LOCAL_PORT}")
                return socket
            }.onFailure {
                Logs.w("IPv4 ${Config.LOCAL_PORT} 绑定失败：${it::class.simpleName}: ${it.message}")
            }

            runCatching {
                val socket = ServerSocket(0, 50, ipv4)
                bindHost = "127.0.0.1"
                Logs.i("绑定 IPv4 0.0.0.0:${socket.localPort}（动态端口）")
                return socket
            }.onFailure {
                Logs.w("IPv4 动态端口绑定失败：${it::class.simpleName}: ${it.message}")
            }
        }

        // 最后退到系统默认绑定（可能是 IPv6），前端跟着换回环地址
        val socket = ServerSocket(0, 50)
        bindHost = if (socket.inetAddress is Inet6Address) "::1" else "127.0.0.1"
        Logs.w("退到系统默认绑定：${socket.localSocketAddress}，回环地址用 $bindHost")
        return socket
    }

    /** 服务是否真的在监听（诊断面板会用） */
    val isRunning: Boolean
        get() = serverSocket?.let { !it.isClosed } ?: false

    /** 实际绑定的地址，绑定失败时为 null */
    val boundAddress: String?
        get() = runCatching { serverSocket?.localSocketAddress?.toString() }.getOrNull()

    @Synchronized
    fun stop() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread = null
    }

    // ---------------------------------------------------------------- 请求解析

    private class Request(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val body: ByteArray,
    ) {
        fun header(name: String): String? = headers[name.lowercase()]
        fun param(name: String): String? = query[name]
        fun paramOr(name: String, fallback: String): String = query[name] ?: fallback
    }

    private fun handleConnection(socket: Socket) {
        try {
            // 只服务本机回环，防止同局域网的其他设备访问（服务本身没有鉴权）。
            // 注意：不能只靠 isLoopbackAddress —— 某些系统把 127.0.0.1 表示成
            // IPv4-mapped 的 ::ffff:127.0.0.1，那种 Inet6Address 的 isLoopbackAddress 是 false，
            // 会把合法请求挡掉。所以再按字符串兜一层。
            val remote = socket.inetAddress
            val host = remote?.hostAddress ?: ""
            val isLoopback = remote == null ||
                remote.isLoopbackAddress ||
                host == "127.0.0.1" ||
                host == "::1" ||
                host.startsWith("127.") ||
                host.endsWith(":127.0.0.1")
            if (!isLoopback) {
                Logs.w("拒绝非回环连接：$host")
                runCatching { socket.close() }
                return
            }

            socket.soTimeout = 30_000
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())

            val request = readRequest(input) ?: return
            route(request, output)
            output.flush()
        } catch (e: Exception) {
            Logs.w("请求处理异常：${e::class.simpleName}: ${e.message}", e)
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun readRequest(input: InputStream): Request? {
        val head = readHeaderBlock(input) ?: return null
        val lines = head.split("\r\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null

        val requestLine = lines.first().split(" ")
        if (requestLine.size < 2) return null
        val method = requestLine[0].uppercase()
        val rawTarget = requestLine[1]

        val headers = LinkedHashMap<String, String>()
        for (line in lines.drop(1)) {
            val index = line.indexOf(':')
            if (index <= 0) continue
            headers[line.substring(0, index).trim().lowercase()] = line.substring(index + 1).trim()
        }

        val pathPart = rawTarget.substringBefore('?')
        val queryPart = rawTarget.substringAfter('?', "")
        val path = urlDecodePath(pathPart)
        val query = parseQuery(queryPart)

        val length = headers["content-length"]?.toIntOrNull() ?: 0
        val body = if (length > 0) {
            val buffer = ByteArray(length)
            var read = 0
            while (read < length) {
                val n = input.read(buffer, read, length - read)
                if (n <= 0) break
                read += n
            }
            buffer
        } else {
            ByteArray(0)
        }

        return Request(method, path, query, headers, body)
    }

    /**
     * 逐字节读到 \r\n\r\n，避免 BufferedReader 预读把 body 吃掉。
     *
     * 用一个 32 位滑动窗口匹配结尾（0x0D0A0D0A），而不是逐字符状态机。
     * 之前的实现里状态转移写错了（`matched == 2` 被前一个分支吃掉），
     * 导致 \r\n\r\n 永远匹配不上——每个请求都要等满 socket 超时，
     * 表现就是「服务在监听，但所有 HTTP 请求都 timeout」。
     */
    private fun readHeaderBlock(input: InputStream): String? {
        val buffer = ByteArrayOutputStream()
        var window = 0
        while (true) {
            val b = input.read()
            if (b < 0) {
                return if (buffer.size() == 0) null
                else String(buffer.toByteArray(), Charsets.ISO_8859_1)
            }
            buffer.write(b)
            window = (window shl 8) or (b and 0xFF)
            if (window == 0x0D0A0D0A) {
                val text = String(buffer.toByteArray(), Charsets.ISO_8859_1)
                return text.substring(0, text.length - 4)
            }
            if (buffer.size() > 64 * 1024) return null
        }
    }

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (pair in raw.split("&")) {
            if (pair.isEmpty()) continue
            val key = urlDecode(pair.substringBefore('='))
            val value = urlDecode(pair.substringAfter('=', ""))
            result[key] = value
        }
        return result
    }

    private fun urlDecode(text: String): String = try {
        URLDecoder.decode(text, "UTF-8")
    } catch (e: Exception) {
        text
    }

    /** path 里的 '+' 是字面加号，不能按 form 规则转成空格。 */
    private fun urlDecodePath(text: String): String =
        urlDecode(text.replace("+", "%2B"))

    // ---------------------------------------------------------------- 路由

    private fun route(req: Request, out: OutputStream) {
        val path = req.path

        when {
            // ---- 静态资源 ----
            // 上游用 FastAPI 的 app.mount("/static", StaticFiles(...))，
            // 所以 index.html 里引用的是 /static/app.js、/static/styles.css。
            // 这里必须支持同样的前缀，否则 HTML 能加载但 CSS/JS 全 404，
            // 页面没有样式，表现就是一片纯黑。
            path == "/" || path == "/index.html" -> serveAsset(out, "index.html")
            path.startsWith("/static/") -> {
                val name = path.removePrefix("/static/")
                // 只允许单层文件名，挡住 ../ 之类的路径穿越
                if (name.isEmpty() || name.contains('/') || name.contains("..")) {
                    sendJson(out, 400, linkedMapOf("detail" to "非法资源路径"))
                } else {
                    serveAsset(out, name)
                }
            }
            // 兼容不带前缀的直接访问（调试时方便）
            path == "/app.js" -> serveAsset(out, "app.js")
            path == "/styles.css" -> serveAsset(out, "styles.css")
            path == "/favicon.svg" -> serveAsset(out, "favicon.svg")

            // ---- 健康检查 ----
            path == "/api/health" -> handleHealth(out)

            // ---- 音源 ----
            path == "/api/sources" -> sendJson(out, 200, linkedMapOf("sources" to Sources.infos()))

            // ---- 搜索 ----
            path == "/api/search/stream" -> handleSearchStream(req, out)
            path == "/api/search" -> handleSearch(req, out)

            // ---- 单曲 ----
            path.startsWith("/api/track/") -> handleTrack(out, path.removePrefix("/api/track/"))
            path.startsWith("/api/lyrics/") -> handleLyrics(out, path.removePrefix("/api/lyrics/"))
            path.startsWith("/api/preview/") -> handlePreview(req, out, path.removePrefix("/api/preview/"))
            path.startsWith("/api/artwork/") -> handleArtwork(out, path.removePrefix("/api/artwork/"))

            // ---- 下载 ----
            path == "/api/downloads" && req.method == "POST" -> handleEnqueue(req, out)
            path == "/api/downloads" && req.method == "GET" ->
                sendJson(out, 200, app.downloads.snapshot())
            path.startsWith("/api/downloads/") && req.method == "DELETE" ->
                handleCancelDownload(out, path.removePrefix("/api/downloads/"))

            // ---- 事件流 ----
            path == "/api/events" -> handleEvents(out)

            // ---- 曲库 ----
            path == "/api/library" -> handleLibraryList(req, out)
            path.matches(Regex("/api/library/\\d+")) && req.method == "DELETE" ->
                handleLibraryDelete(req, out, path.removePrefix("/api/library/").toLongOrNull())
            path.matches(Regex("/api/library/\\d+/stream")) ->
                handleLibraryStream(req, out, path.split("/")[3].toLongOrNull())
            path.matches(Regex("/api/library/\\d+/lyrics")) ->
                handleLibraryLyrics(out, path.split("/")[3].toLongOrNull())
            path.matches(Regex("/api/library/\\d+/cover")) ->
                handleLibraryCover(out, path.split("/")[3].toLongOrNull())
            path.matches(Regex("/api/library/\\d+/reveal")) ->
                handleReveal(out, path.split("/")[3].toLongOrNull())

            // ---- 本地歌曲（设备扫描 + 自选目录） ----
            path == "/api/local" -> handleLocalSongs(req, out)
            path == "/api/local/progress" -> handleLocalProgress(out)
            path == "/api/local/stream" -> handleLocalStream(req, out)
            path == "/api/local/folders" && req.method == "DELETE" -> {
                LocalSongs.clearFolders(app)
                sendJson(out, 200, linkedMapOf("ok" to true))
            }

            // ---- 更新检查 ----
            path == "/api/update" -> handleUpdateCheck(req, out)
            path == "/api/preview-check" && req.method == "POST" -> handlePreviewCheck(req, out)

            // ---- 其它 ----
            path == "/api/open-folder" -> handleOpenFolder(out)
            path == "/api/playlist" -> handlePlaylist(req, out)
            path == "/api/settings" && req.method == "GET" ->
                sendJson(out, 200, settingsPayload())
            path == "/api/settings" && req.method == "PUT" -> handleSaveSettings(req, out)

            else -> sendJson(out, 404, linkedMapOf("detail" to "未找到：$path"))
        }
    }

    // ---------------------------------------------------------------- 各端点

    private fun handleHealth(out: OutputStream) {
        val stats = app.library.stats()
        @Suppress("UNCHECKED_CAST")
        val active = app.downloads.snapshot()["active"] as? List<*> ?: emptyList<Any>()
        sendJson(
            out, 200, linkedMapOf(
                "app" to Config.APP_NAME,
                "app_cn" to Config.APP_CN,
                "version" to Config.VERSION,
                "uptime" to (System.currentTimeMillis() - startedAt) / 1000,
                "sources" to Sources.ALL.size,
                "active_jobs" to active.size,
                "library" to stats,
                "music_dir" to Config.MEDIA_RELATIVE_PATH,
                "mirror_enabled" to Mirrors.enabled,
            )
        )
    }

    private fun handleSearch(req: Request, out: OutputStream) {
        val keyword = req.param("q")?.trim() ?: ""
        if (keyword.isEmpty()) {
            sendJson(out, 400, linkedMapOf("detail" to "缺少查询词"))
            return
        }
        val keys = req.param("sources")
            ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?.takeIf { it.isNotEmpty() }
        val limit = req.param("limit")?.toIntOrNull() ?: Config.SEARCH_LIMIT

        val payload = runBlocking { app.search.searchAll(keyword, keys, limit) }
        sendJson(out, 200, payload)
    }

    private fun handleSearchStream(req: Request, out: OutputStream) {
        val keyword = req.param("q")?.trim() ?: ""
        if (keyword.isEmpty()) {
            sendJson(out, 400, linkedMapOf("detail" to "缺少查询词"))
            return
        }
        val keys = req.param("sources")
            ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?.takeIf { it.isNotEmpty() }
        val limit = req.param("limit")?.toIntOrNull() ?: Config.SEARCH_LIMIT

        writeSseHeaders(out)
        val writeLock = Mutex()
        try {
            runBlocking {
                app.search.stream(keyword, keys, limit).collect { event ->
                    writeLock.withLock { writeChunk(out, sseLine(event)) }
                }
            }
        } catch (e: Exception) {
            Logs.w("搜索流中断：${e.message}")
            // catch 块不在协程上下文里，withLock 是 suspend，必须再包一层 runBlocking
            runCatching {
                runBlocking {
                    writeLock.withLock {
                        writeChunk(
                            out,
                            sseLine(
                                mapOf(
                                    "type" to "error",
                                    "message" to "搜索中断：${e.message}",
                                )
                            ),
                        )
                    }
                }
            }
        } finally {
            runCatching { writeChunk(out, "") }
        }
    }

    private fun handleTrack(out: OutputStream, encodedUid: String) {
        val uid = urlDecodePath(encodedUid)
        val track = app.search.get(uid)
        if (track == null) {
            sendJson(out, 404, linkedMapOf("detail" to "搜索结果已过期，请重新搜索"))
            return
        }
        sendJson(out, 200, linkedMapOf("track" to track.toMap()))
    }

    private fun handleLyrics(out: OutputStream, encodedUid: String) {
        val uid = urlDecodePath(encodedUid)
        val track = app.search.get(uid)
        if (track == null) {
            sendJson(out, 404, linkedMapOf("detail" to "搜索结果已过期，请重新搜索"))
            return
        }
        val payload = runBlocking { app.lyrics.get(track) }
        sendJson(out, 200, linkedMapOf("track" to track.toMap(), "lyrics" to payload))
    }

    /**
     * 试听代理：替浏览器补上 Referer/Range，避免第三方直链防盗链。
     *
     * 两个关键点（都是踩过的坑）：
     * 1. **先试 preferLossless=true**。移动网络下各站官方 320K/128K 接口经常被拒，
     *    而聚合镜像通常可用。和下载走同一条路径，才能做到「下载能成，试听也能成」。
     * 2. **响应头一旦发出就不能再写错误 JSON**，否则 JSON 会被追加到音频流末尾，
     *    `<audio>` 解码失败，前端只会显示「这个音源暂时没有可播放地址」。
     */
    private fun handlePreview(req: Request, out: OutputStream, encodedUid: String) {
        val uid = urlDecodePath(encodedUid)
        val track = app.search.get(uid)
        if (track == null) {
            sendJson(out, 404, linkedMapOf("detail" to "搜索结果已过期，请重新搜索"))
            return
        }

        val source = try {
            Sources.get(track.source)
        } catch (e: Exception) {
            sendJson(out, 400, linkedMapOf("detail" to (e.message ?: "未知音源")))
            return
        }

        var lastError: String? = null

        suspend fun tryResolve(preferLossless: Boolean): AudioTarget? = try {
            withTimeoutOrNull(15_000L) { source.resolve(track, preferLossless) }
        } catch (e: Exception) {
            lastError = "${e::class.simpleName}: ${e.message}"
            Logs.w("试听解析失败（preferLossless=$preferLossless）：$lastError")
            null
        }

        // 候选顺序：先镜像/无损（移动网络下官方接口常被拒），再标准音质。
        // 两个都留着 —— 第一个候选的直链可能被 CDN 拒或返回错误页，要能接着试下一个。
        val candidates = runBlocking {
            val list = ArrayList<AudioTarget>()
            tryResolve(true)?.let { list.add(it) }
            tryResolve(false)?.let { t ->
                if (list.none { it.url == t.url }) list.add(t)
            }
            list
        }

        if (candidates.isEmpty()) {
            sendJson(
                out, 502,
                linkedMapOf("detail" to "试听地址解析失败：${lastError ?: "超时"}")
            )
            return
        }

        val rangeHeader = req.header("range")

        for (target in candidates) {
            Logs.i("试听候选：ext=${target.ext} quality=${target.quality} provider=${target.provider}")
            var headersWritten = false
            try {
                val builder = okhttp3.Request.Builder()
                    .url(target.url)
                    .apply {
                        Http.DEFAULT_HEADERS.forEach { (k, v) -> header(k, v) }
                        target.headers.forEach { (k, v) -> header(k, v) }
                    }
                rangeHeader?.let { builder.header("Range", it) }

                val client = Http.client.newBuilder()
                    .readTimeout(60, TimeUnit.SECONDS)
                    .callTimeout(0, TimeUnit.MILLISECONDS)
                    .build()

                client.newCall(builder.get().build()).execute().use { response ->
                    val code = response.code
                    val ctype = response.header("content-type")?.lowercase() ?: ""
                    // 有些 CDN 用 200 返回一个 HTML/JSON 错误页，光看状态码不够
                    val notAudio = ctype.contains("text/html") ||
                        ctype.contains("application/json") ||
                        ctype.contains("text/plain")
                    if (code >= 400 || notAudio) {
                        lastError = "试听源返回 HTTP $code${if (ctype.isNotEmpty()) "（$ctype）" else ""}"
                        Logs.w("试听候选失败：${target.provider} → $lastError")
                        return@use
                    }

                    val passthrough = LinkedHashMap<String, String>()
                    listOf(
                        "content-type", "content-length", "content-range",
                        "accept-ranges", "cache-control",
                    ).forEach { key -> response.header(key)?.let { passthrough[key] = it } }

                    writeStatus(out, code, passthrough)
                    headersWritten = true

                    response.body?.byteStream()?.use { input ->
                        input.copyTo(out, 64 * 1024)
                    }
                    out.flush()
                }
            } catch (e: Exception) {
                lastError = "${e::class.simpleName}: ${e.message}"
                Logs.w("试听代理失败（${target.provider}）：$lastError")
            }
            // 响应头已经发给客户端了，就不能再换候选或写 JSON（会污染音频流）
            if (headersWritten) return
        }

        runCatching {
            sendJson(out, 502, linkedMapOf("detail" to "试听失败：${lastError ?: "没有可用的直链"}"))
        }
    }

    /**
     * GET /api/artwork/{uid}
     *
     * 同源封面代理（上游 v2.1.1 新增）：2.0 液态玻璃封面球用 WebGL 把封面当纹理，
     * 跨域图片会污染 canvas，所以走本地服务转发成同源。
     * 网易云搜索结果是 240y240 缩略图，这里先尝试换 900y900 大图（要 Referer），
     * 失败再退回原始 URL（https 化）。
     */
    private fun handleArtwork(out: OutputStream, encodedUid: String) {
        val uid = urlDecodePath(encodedUid)
        val track = app.search.get(uid)
        if (track == null) {
            sendJson(out, 404, linkedMapOf("detail" to "搜索结果已过期，请重新搜索"))
            return
        }
        var url = track.coverUrl
        if (url.isEmpty()) {
            sendJson(out, 404, linkedMapOf("detail" to "暂无封面"))
            return
        }

        val data = runBlocking {
            var bytes = ByteArray(0)
            if (track.source == "netease" && url.contains("param=240y240")) {
                val large = url.replace("param=240y240", "param=900y900")
                    .replaceFirst("http://", "https://")
                bytes = CoverService.fetchImage(large, 4_000L, "https://music.163.com/")
                url = url.replaceFirst("http://", "https://")
            }
            if (bytes.isEmpty()) bytes = CoverService.fetchImage(url, 6_000L)
            bytes
        }

        if (data.isEmpty()) {
            sendJson(out, 404, linkedMapOf("detail" to "暂无封面"))
            return
        }

        val ext = CoverService.coverExtension(data)
        writeStatus(
            out, 200, linkedMapOf(
                "Content-Type" to CoverService.coverMime(ext),
                "Content-Length" to data.size.toString(),
                "Cache-Control" to "private, max-age=3600",
                "X-Content-Type-Options" to "nosniff",
            )
        )
        out.write(data)
        out.flush()
    }

    private fun handleEnqueue(req: Request, out: OutputStream) {
        val payload = try {
            JSONObject(String(req.body, Charsets.UTF_8))
        } catch (e: Exception) {
            sendJson(out, 400, linkedMapOf("detail" to "请求体不是合法 JSON"))
            return
        }

        val items = payload.optJSONArray("items")
        if (items == null || items.length() == 0) {
            sendJson(out, 400, linkedMapOf("detail" to "没有选择歌曲"))
            return
        }
        if (items.length() > 100) {
            sendJson(out, 400, linkedMapOf("detail" to "一次最多 100 首"))
            return
        }

        val quality = payload.optString("quality", "lossless")
        val tracks = mutableListOf<Track>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val uid = item.optString("uid", "")
            app.search.get(uid)?.let { tracks.add(it) }
        }

        if (tracks.isEmpty()) {
            sendJson(out, 404, linkedMapOf("detail" to "搜索结果已过期，请重新搜索"))
            return
        }

        val jobs = app.downloads.enqueue(tracks, quality)

        // 有任务进队列就把前台服务拉起来，否则息屏后会被系统杀掉
        runCatching { DownloadService.start(app) }

        sendJson(out, 200, linkedMapOf("jobs" to jobs, "count" to jobs.size))
    }

    private fun handleCancelDownload(out: OutputStream, jobId: String) {
        if (!app.downloads.cancel(jobId)) {
            sendJson(out, 404, linkedMapOf("detail" to "任务不存在或已结束"))
            return
        }
        sendJson(out, 200, linkedMapOf("canceled" to jobId))
    }

    private fun handleEvents(out: OutputStream) {
        writeSseHeaders(out)
        val writeLock = Mutex()

        runBlocking {
            val pingJob = launch {
                while (isActive) {
                    delay(15_000L)
                    runCatching { writeLock.withLock { writeChunk(out, ": ping\n\n") } }
                        .onFailure { return@launch }
                }
            }
            try {
                writeLock.withLock {
                    writeChunk(out, sseLine(linkedMapOf("type" to "snapshot", "data" to app.downloads.snapshot())))
                }
                app.downloads.events.collect { event ->
                    writeLock.withLock { writeChunk(out, sseLine(event)) }
                }
            } catch (e: Exception) {
                Logs.d("事件流断开：${e.message}")
            } finally {
                pingJob.cancel()
                runCatching { writeChunk(out, "") }
            }
        }
    }

    private fun handleLibraryList(req: Request, out: OutputStream) {
        val query = req.param("q")?.trim() ?: ""
        val limit = req.param("limit")?.toIntOrNull() ?: 200

        val items = app.library.list(limit, query).map { item ->
            val coverUrl = item["cover_url"]?.toString() ?: ""
            // 前端 coverNode 只认 http(s) 开头的地址，为空就只画占位图标。
            // 这里补一个指向本地封面接口的绝对地址，让内嵌封面也能显示出来。
            if (coverUrl.startsWith("http")) {
                item
            } else {
                val id = item["id"]
                item + ("cover_url" to
                    "http://127.0.0.1:${LocalApiServer.actualPort}/api/library/$id/cover")
            }
        }

        sendJson(
            out, 200, linkedMapOf(
                "items" to items,
                "stats" to app.library.stats(),
            )
        )
    }

    private fun handleLibraryDelete(req: Request, out: OutputStream, itemId: Long?) {
        if (itemId == null) {
            sendJson(out, 400, linkedMapOf("detail" to "id 不合法"))
            return
        }
        val item = app.library.get(itemId)
        if (item == null) {
            sendJson(out, 404, linkedMapOf("detail" to "记录不存在"))
            return
        }

        val deleteFile = req.paramOr("delete_file", "true") != "false"
        if (deleteFile) {
            val uriString = item["content_uri"]?.toString() ?: ""
            if (uriString.isNotEmpty()) {
                val uri = Uri.parse(uriString)
                if (!MediaStoreHelper.delete(app, uri)) {
                    sendJson(
                        out, 409,
                        linkedMapOf("detail" to "文件正被其它程序占用（可能还在播放），请先停止播放再删除。")
                    )
                    return
                }
            }
        }

        app.library.delete(itemId)
        sendJson(out, 200, linkedMapOf("deleted" to itemId))
    }

    private fun handleLibraryStream(req: Request, out: OutputStream, itemId: Long?) {
        if (itemId == null) {
            sendJson(out, 400, linkedMapOf("detail" to "id 不合法"))
            return
        }
        val item = app.library.get(itemId)
        if (item == null) {
            sendJson(out, 404, linkedMapOf("detail" to "记录不存在"))
            return
        }
        val uriString = item["content_uri"]?.toString() ?: ""
        if (uriString.isEmpty()) {
            sendJson(out, 404, linkedMapOf("detail" to "音频文件已被移动或删除"))
            return
        }

        val uri = Uri.parse(uriString)
        val total = contentLength(uri)
        if (total <= 0) {
            sendJson(out, 404, linkedMapOf("detail" to "音频文件已被移动或删除"))
            return
        }

        val range = parseRange(req.header("range"), total)
        try {
            if (range != null) {
                val (start, end) = range
                val length = end - start + 1
                writeStatus(
                    out, 206, linkedMapOf(
                        "Content-Type" to (mimeFor(item["ext"]?.toString() ?: "mp3")),
                        "Content-Length" to length.toString(),
                        "Content-Range" to "bytes $start-$end/$total",
                        "Accept-Ranges" to "bytes",
                        "Cache-Control" to "no-cache",
                    )
                )
                copyRange(uri, start, length, out)
            } else {
                writeStatus(
                    out, 200, linkedMapOf(
                        "Content-Type" to (mimeFor(item["ext"]?.toString() ?: "mp3")),
                        "Content-Length" to total.toString(),
                        "Accept-Ranges" to "bytes",
                        "Cache-Control" to "no-cache",
                    )
                )
                copyRange(uri, 0, total, out)
            }
            out.flush()
        } catch (e: Exception) {
            Logs.w("音频流中断：${e.message}")
        }
    }

    // ---------------------------------------------------------------- 本地歌曲

    private var localCacheAt = 0L
    @Volatile private var localCachePayload: Map<String, Any?> = emptyMap()
    @Volatile private var localScanning = false
    private val localScanLock = Any()

    private fun audioPermissionGranted(): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return ContextCompat.checkSelfPermission(app, permission) == PackageManager.PERMISSION_GRANTED
    }

    /** 立即返回当前缓存与扫描状态，绝不等待全盘扫描。 */
    private fun localPayload(): Map<String, Any?> {
        val p = LocalSongs.progress
        return LinkedHashMap<String, Any?>().apply {
            putAll(localCachePayload)
            put("permission", audioPermissionGranted())
            put("scanning", localScanning)
            put("progress", linkedMapOf(
                "running" to (localScanning || p.running),
                "stage" to p.stage,
                "scanned" to p.scanned,
                "total" to p.total,
            ))
        }
    }

    /** 后台线程执行扫描，完成后写缓存；前端通过 /api/local/progress 轮询进度。 */
    private fun startLocalScan() {
        synchronized(localScanLock) {
            if (localScanning) return
            localScanning = true
        }
        thread(isDaemon = true, name = "shiyin-local-scan") {
            try {
                val songs = LocalSongs.scan(app)
                val payload = linkedMapOf<String, Any?>(
                    "items" to songs.map { it.toMap() },
                    "folders" to LocalSongs.folders(app),
                    "count" to songs.size,
                    "permission" to audioPermissionGranted(),
                    "scanned_at" to System.currentTimeMillis(),
                )
                localCachePayload = payload
                localCacheAt = System.currentTimeMillis()
                Logs.i("本地歌曲后台扫描完成：${songs.size} 首")
            } catch (e: Exception) {
                Logs.w("本地歌曲后台扫描失败：${e::class.simpleName}: ${e.message}")
            } finally {
                localScanning = false
            }
        }
    }

    private fun handleLocalSongs(req: Request, out: OutputStream) {
        val refresh = req.param("refresh") == "1"
        val stale = System.currentTimeMillis() - localCacheAt >= 60_000L
        if (refresh || stale || localCachePayload.isEmpty()) startLocalScan()
        sendJson(out, 200, localPayload())
    }

    private fun handleLocalProgress(out: OutputStream) {
        val p = LocalSongs.progress
        sendJson(
            out, 200, linkedMapOf(
                "running" to (localScanning || p.running),
                "stage" to p.stage,
                "scanned" to p.scanned,
                "total" to p.total,
                "count" to (localCachePayload["count"] ?: 0),
                "has_cache" to localCachePayload.isNotEmpty(),
            ),
        )
    }

    /** 与曲库流一样支持 Range，本地 <audio> 才能拖动进度。 */
    private fun handleLocalStream(req: Request, out: OutputStream) {
        val id = req.param("id")?.trim().orEmpty()
        val uriString = LocalSongs.uriFor(app, id)
        if (id.isEmpty() || uriString.isNullOrEmpty()) {
            sendJson(out, 404, linkedMapOf("detail" to "本地歌曲不存在或已移动"))
            return
        }
        val uri = Uri.parse(uriString)
        val total = contentLength(uri)
        val ext = uriString.substringAfterLast('.', "mp3").substringBefore('?').lowercase()
        val mime = app.contentResolver.getType(uri)?.takeIf { it.startsWith("audio/") } ?: mimeFor(ext)
        if (total <= 0) {
            // 部分 SAF 文档提供器拿不到长度，但仍可读：用 Connection: close 流式返回整文件
            Logs.w("本地音频长度未知，改用整文件流：$id")
            try {
                writeStatus(out, 200, linkedMapOf("Content-Type" to mime, "Cache-Control" to "no-cache"))
                app.contentResolver.openInputStream(uri)?.use { it.copyTo(out, 64 * 1024) }
                out.flush()
            } catch (e: Exception) {
                Logs.w("本地音频流中断（未知长度）：${e.message}")
            }
            return
        }
        val range = parseRange(req.header("range"), total)
        // 部分 ROM 的 WebView 对「206 全量响应」兼容不好，全量直接回 200
        val fullRange = range != null && range.first == 0L && range.second == total - 1
        try {
            if (range != null && !fullRange) {
                val (start, end) = range
                val length = end - start + 1
                writeStatus(
                    out, 206, linkedMapOf(
                        "Content-Type" to mime,
                        "Content-Length" to length.toString(),
                        "Content-Range" to "bytes $start-$end/$total",
                        "Accept-Ranges" to "bytes",
                        "Cache-Control" to "no-cache",
                    ),
                )
                copyFileRange(uri, start, length, out)
            } else {
                writeStatus(
                    out, 200, linkedMapOf(
                        "Content-Type" to mime,
                        "Content-Length" to total.toString(),
                        "Accept-Ranges" to "bytes",
                        "Cache-Control" to "no-cache",
                    ),
                )
                copyFileRange(uri, 0, total, out)
            }
            out.flush()
        } catch (e: Exception) {
            Logs.w("本地音频流中断：$id ${e.message}")
        }
    }

    /**
     * 优先用 ParcelFileDescriptor + FileChannel.position 精确 seek；
     * SAF / 文档提供器不支持时回退到 InputStream 读掉丢弃。
     */
    private fun copyFileRange(uri: Uri, start: Long, length: Long, out: OutputStream) {
        val pfd = runCatching { app.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
        if (pfd != null) {
            pfd.use { descriptor ->
                java.io.FileInputStream(descriptor.fileDescriptor).use { input ->
                    input.channel.position(start)
                    var remaining = length
                    val buffer = ByteArray(64 * 1024)
                    while (remaining > 0) {
                        val want = minOf(buffer.size.toLong(), remaining).toInt()
                        val read = input.read(buffer, 0, want)
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                        remaining -= read
                    }
                }
            }
            return
        }
        copyRange(uri, start, length, out)
    }

    // ---------------------------------------------------------------- 试听预检（自动筛选不可播歌曲）

    private data class ProbeCache(val ok: Boolean, val at: Long)
    private val probeCache = java.util.concurrent.ConcurrentHashMap<String, ProbeCache>()
    private val probeGate = Mutex()

    /**
     * POST /api/preview-check {"uids": [...]}
     *
     * 后台并发探测每首歌能否解析出公开试听地址（只 resolve，不下载音频），
     * 前端据此把「没有公开试听」的歌曲从结果中自动隐藏。缓存 15 分钟，最多 20 首/次。
     */
    private fun handlePreviewCheck(req: Request, out: OutputStream) {
        val payload = try {
            JSONObject(String(req.body, Charsets.UTF_8))
        } catch (e: Exception) {
            sendJson(out, 400, linkedMapOf("detail" to "请求体不是合法 JSON"))
            return
        }
        val array = payload.optJSONArray("uids")
        val uids = mutableListOf<String>()
        if (array != null) {
            for (i in 0 until minOf(array.length(), 20)) {
                array.optString(i, "").takeIf { it.isNotEmpty() }?.let { uids.add(it) }
            }
        }

        val now = System.currentTimeMillis()
        val results = LinkedHashMap<String, Boolean>()
        val todo = mutableListOf<String>()
        for (uid in uids) {
            val hit = probeCache[uid]
            if (hit != null && now - hit.at < 15 * 60_000L) {
                results[uid] = hit.ok
            } else {
                todo.add(uid)
            }
        }

        if (todo.isNotEmpty()) {
            runBlocking {
                // 限制并发，避免把音源打爆触发限流
                probeGate.withLock {
                    todo.chunked(3).forEach { batch ->
                        batch.map { uid ->
                            async(Dispatchers.IO) {
                                val ok = try {
                                    val track = app.search.get(uid)
                                    val source = track?.let { runCatching { Sources.get(it.source) }.getOrNull() }
                                    if (track == null || source == null) {
                                        false
                                    } else {
                                        withTimeoutOrNull(6_000L) {
                                            try {
                                                source.resolve(track, false)
                                                true
                                            } catch (e: Exception) {
                                                false
                                            }
                                        } ?: false
                                    }
                                } catch (e: Exception) {
                                    false
                                }
                                probeCache[uid] = ProbeCache(ok, System.currentTimeMillis())
                                uid to ok
                            }
                        }.forEach { deferred ->
                            val (uid, ok) = deferred.await()
                            results[uid] = ok
                        }
                    }
                }
            }
        }
        sendJson(out, 200, linkedMapOf("results" to results, "checked" to results.size))
    }

    // ---------------------------------------------------------------- 更新检查

    private var updateCachedAt = 0L
    private var updateCache: Map<String, Any?> = emptyMap()

    /** 查询 GitHub 最新 Release，与当前 Config.VERSION 比较；6 小时缓存，失败静默。 */
    private fun handleUpdateCheck(req: Request, out: OutputStream) {
        val now = System.currentTimeMillis()
        if (req.param("refresh") == "1") updateCachedAt = 0L
        if (now - updateCachedAt < 6 * 3600_000L && updateCache.isNotEmpty()) {
            sendJson(out, 200, updateCache)
            return
        }
        val current = Config.VERSION
        val payload = linkedMapOf<String, Any?>(
            "current" to current, "latest" to current, "has_update" to false,
            "url" to "https://github.com/anson55sky/MusicDockAndroid/releases/latest",
            "notes" to "", "published_at" to "",
        )
        val result = runCatching {
            runBlocking {
                withTimeoutOrNull(8_000L) {
                    Http.fetchJson(
                        method = "GET",
                        url = "https://api.github.com/repos/anson55sky/MusicDockAndroid/releases/latest",
                        headers = mapOf("Accept" to "application/vnd.github+json"),
                    )
                }
            }
        }.getOrNull()
        if (result != null) {
            val tag = Http.dig(result, "tag_name").asStr().trimStart('v', 'V')
            val notes = Http.dig(result, "body").asStr()
            val published = Http.dig(result, "published_at").asStr()
            val htmlUrl = Http.dig(result, "html_url").asStr()
                .ifEmpty { "https://github.com/anson55sky/MusicDockAndroid/releases/latest" }
            payload["latest"] = tag.ifEmpty { current }
            payload["has_update"] = tag.isNotEmpty() && versionGreater(tag, current)
            payload["notes"] = notes
            payload["published_at"] = published
            payload["url"] = htmlUrl
        }
        updateCache = payload
        updateCachedAt = now
        sendJson(out, 200, payload)
    }

    /** 比较 x.y.z 形式版本号：x > y 返回 true */
    private fun versionGreater(latest: String, current: String): Boolean {
        fun parts(s: String) = Regex("\\d+").findAll(s).map { it.value.toIntOrNull() ?: 0 }.toList()
        val a = parts(latest)
        val b = parts(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrNull(i) ?: 0
            val y = b.getOrNull(i) ?: 0
            if (x != y) return x > y
        }
        return false
    }

    private fun handleLibraryLyrics(out: OutputStream, itemId: Long?) {
        if (itemId == null) {
            sendJson(out, 400, linkedMapOf("detail" to "id 不合法"))
            return
        }
        val item = app.library.get(itemId)
        if (item == null) {
            sendJson(out, 404, linkedMapOf("detail" to "记录不存在"))
            return
        }

        val uriString = item["content_uri"]?.toString() ?: ""
        var lrc = ""
        var source = ""

        // 1) 先看内嵌标签
        if (uriString.isNotEmpty()) {
            val temp = copyToTemp(Uri.parse(uriString), item["display_name"]?.toString() ?: "audio")
            if (temp != null) {
                try {
                    lrc = Tagging.readLyrics(temp)
                    if (lrc.isNotBlank()) source = "内嵌标签"
                } finally {
                    runCatching { temp.delete() }
                }
            }
        }

        // 2) 没有就按标题 + 歌手在线找一次
        if (lrc.isBlank()) {
            val track = Track(
                source = item["source"]?.toString() ?: "",
                sourceId = item["source_id"]?.toString() ?: "",
                title = item["title"]?.toString() ?: "",
                artists = (item["artists"] as? List<*>)?.map { it?.toString() ?: "" } ?: emptyList(),
                album = item["album"]?.toString() ?: "",
                duration = (item["duration"] as? Number)?.toInt() ?: 0,
                coverUrl = item["cover_url"]?.toString() ?: "",
            )
            val payload = try {
                runBlocking { withTimeoutOrNull(15_000L) { app.lyrics.get(track) } }
            } catch (e: Exception) {
                null
            }
            if (payload != null) {
                lrc = payload["lrc"]?.toString() ?: ""
                if (lrc.isNotBlank()) source = payload["source"]?.toString() ?: ""
            }
        }

        sendJson(out, 200, linkedMapOf("lrc" to lrc, "source" to source, "matched" to false))
    }

    private fun handleLibraryCover(out: OutputStream, itemId: Long?) {
        if (itemId == null) {
            sendJson(out, 400, linkedMapOf("detail" to "id 不合法"))
            return
        }
        val item = app.library.get(itemId)
        if (item == null) {
            sendJson(out, 404, linkedMapOf("detail" to "记录不存在"))
            return
        }

        // 缓存：读内嵌封面要把整个音频复制到临时目录，几十 MB 的文件每次都很慢。
        // 缓存命中后直接返回字节，曲库列表滚动才不卡。
        val cacheFile = java.io.File(Config.coverCacheDir, "cover_$itemId.img")
        var data = if (cacheFile.exists() && cacheFile.length() > 0) {
            runCatching { cacheFile.readBytes() }.getOrDefault(ByteArray(0))
        } else {
            ByteArray(0)
        }

        if (data.isEmpty()) {
            val uriString = item["content_uri"]?.toString() ?: ""
            if (uriString.isNotEmpty()) {
                val temp = copyToTemp(
                    Uri.parse(uriString),
                    item["display_name"]?.toString() ?: "audio",
                )
                if (temp != null) {
                    try {
                        data = Tagging.readCover(temp)
                    } finally {
                        runCatching { temp.delete() }
                    }
                }
            }
            if (data.isNotEmpty()) runCatching { cacheFile.writeBytes(data) }
        }

        if (data.isEmpty()) {
            val coverUrl = item["cover_url"]?.toString() ?: ""
            if (coverUrl.startsWith("http")) {
                data = runBlocking { CoverService.fetchImage(coverUrl) }
                if (data.isNotEmpty()) runCatching { cacheFile.writeBytes(data) }
            }
        }

        if (data.isEmpty()) {
            sendJson(out, 404, linkedMapOf("detail" to "这首没有可用封面"))
            return
        }

        val ext = CoverService.coverExtension(data).ifEmpty { "jpg" }
        val filename = TextUtils.sanitizeFilename(
            "${item["artist_text"]} - ${item["title"]}"
        ) + ".$ext"
        val quoted = URLEncoder.encode(filename, "UTF-8").replace("+", "%20")

        writeStatus(
            out, 200, linkedMapOf(
                "Content-Type" to CoverService.coverMime(ext),
                "Content-Length" to data.size.toString(),
                "Content-Disposition" to
                    "attachment; filename=\"cover.$ext\"; filename*=UTF-8''$quoted",
            )
        )
        out.write(data)
        out.flush()
    }

    /** Android 上没有「在文件管理器里选中文件」，改为用系统播放器打开。 */
    private fun handleReveal(out: OutputStream, itemId: Long?) {
        if (itemId == null) {
            sendJson(out, 400, linkedMapOf("detail" to "id 不合法"))
            return
        }
        val item = app.library.get(itemId)
        if (item == null) {
            sendJson(out, 404, linkedMapOf("detail" to "记录不存在"))
            return
        }
        val uriString = item["content_uri"]?.toString() ?: ""
        if (uriString.isEmpty()) {
            sendJson(out, 404, linkedMapOf("detail" to "文件不存在"))
            return
        }

        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(uriString), mimeFor(item["ext"]?.toString() ?: "mp3"))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            app.startActivity(intent)
            sendJson(out, 200, linkedMapOf("ok" to true))
        } catch (e: Exception) {
            sendJson(out, 500, linkedMapOf("detail" to "无法打开：${e.message}"))
        }
    }

    private fun handleOpenFolder(out: OutputStream) {
        try {
            // Android 没有「打开某个文件夹」的通用 Intent，退化为打开系统文件管理器
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse("content://media/external/audio/media"), "audio/*")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            app.startActivity(intent)
            sendJson(out, 200, linkedMapOf("ok" to true, "path" to Config.MEDIA_RELATIVE_PATH))
        } catch (e: Exception) {
            sendJson(out, 500, linkedMapOf("detail" to "无法打开文件夹：${e.message}"))
        }
    }

    private fun handlePlaylist(req: Request, out: OutputStream) {
        val payload = try {
            JSONObject(String(req.body, Charsets.UTF_8))
        } catch (e: Exception) {
            sendJson(out, 400, linkedMapOf("detail" to "请求体不是合法 JSON"))
            return
        }

        val url = payload.optString("url", "").trim()
        if (url.isEmpty()) {
            sendJson(out, 400, linkedMapOf("detail" to "缺少歌单链接"))
            return
        }

        try {
            val result = runBlocking { PlaylistService.fetch(url) }
            // 与上游一致：把歌单里的曲目塞进搜索缓存，前端才能按 uid 直接发起下载
            app.search.remember(result.tracks)
            sendJson(out, 200, result.payload)
        } catch (e: SourceError) {
            sendJson(out, 400, linkedMapOf("detail" to (e.message ?: "歌单解析失败")))
        } catch (e: Exception) {
            Logs.w("歌单解析异常：${e.message}", e)
            sendJson(out, 500, linkedMapOf("detail" to "歌单解析失败：${e.message}"))
        }
    }

    private fun settingsPayload(): Map<String, Any?> {
        val values = app.library.settings()
        return linkedMapOf(
            "save_dir" to (values["save_dir"] ?: Config.MEDIA_RELATIVE_PATH),
            "concurrency" to (values["concurrency"]?.toIntOrNull() ?: Config.DEFAULT_CONCURRENCY),
            "mirror_enabled" to (values["mirror_enabled"] != "0"),
            "quality_pref" to (values["quality_pref"] ?: "lossless"),
            "version" to Config.VERSION,
            "platform" to "android",
        )
    }

    private fun handleSaveSettings(req: Request, out: OutputStream) {
        val payload = try {
            JSONObject(String(req.body, Charsets.UTF_8))
        } catch (e: Exception) {
            sendJson(out, 400, linkedMapOf("detail" to "请求体不是合法 JSON"))
            return
        }

        val updates = LinkedHashMap<String, String>()
        if (payload.has("concurrency")) {
            updates["concurrency"] = payload.optInt("concurrency", Config.DEFAULT_CONCURRENCY).toString()
        }
        if (payload.has("mirror_enabled")) {
            val enabled = payload.optBoolean("mirror_enabled", true)
            updates["mirror_enabled"] = if (enabled) "1" else "0"
            // 同步到运行期开关。只写数据库的话，设置页的开关就是个摆设，
            // 而镜像正是移动网络下唯一稳定的解析路径。
            Mirrors.enabled = enabled
        }
        if (payload.has("quality_pref")) {
            updates["quality_pref"] = payload.optString("quality_pref", "lossless")
        }
        // save_dir 在 Android 上由 MediaStore 决定，不接受前端覆盖

        app.library.saveSettings(updates)
        sendJson(out, 200, settingsPayload())
    }

    // ---------------------------------------------------------------- 响应工具

    private fun writeSseHeaders(out: OutputStream) {
        val head = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: text/event-stream; charset=utf-8\r\n")
            append("Cache-Control: no-cache\r\n")
            append("Connection: keep-alive\r\n")
            append("X-Accel-Buffering: no\r\n")
            append("Transfer-Encoding: chunked\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("\r\n")
        }
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    private fun writeStatus(out: OutputStream, status: Int, headers: Map<String, String>) {
        val reason = when (status) {
            200 -> "OK"
            206 -> "Partial Content"
            400 -> "Bad Request"
            404 -> "Not Found"
            409 -> "Conflict"
            500 -> "Internal Server Error"
            501 -> "Not Implemented"
            502 -> "Bad Gateway"
            else -> "OK"
        }
        val head = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            headers.forEach { (k, v) -> append("$k: $v\r\n") }
            append("Connection: close\r\n")
            append("\r\n")
        }
        out.write(head.toByteArray(Charsets.ISO_8859_1))
    }

    private fun sendJson(out: OutputStream, status: Int, payload: Any?) {
        val body = toJsonText(payload).toByteArray(Charsets.UTF_8)
        writeStatus(
            out, status, linkedMapOf(
                "Content-Type" to "application/json; charset=utf-8",
                "Content-Length" to body.size.toString(),
                "Cache-Control" to "no-store",
            )
        )
        out.write(body)
        out.flush()
    }

    private fun serveAsset(out: OutputStream, name: String) {
        val bytes = try {
            app.assets.open("web/$name").use { it.readBytes() }
        } catch (e: Exception) {
            sendJson(out, 404, linkedMapOf("detail" to "前端文件缺失：$name"))
            return
        }
        val mime = when {
            name.endsWith(".html") -> "text/html; charset=utf-8"
            name.endsWith(".js") -> "application/javascript; charset=utf-8"
            name.endsWith(".css") -> "text/css; charset=utf-8"
            name.endsWith(".svg") -> "image/svg+xml"
            name.endsWith(".mp3") -> "audio/mpeg"
            name.endsWith(".lrc") -> "text/plain; charset=utf-8"
            else -> "application/octet-stream"
        }
        writeStatus(
            out, 200, linkedMapOf(
                "Content-Type" to mime,
                "Content-Length" to bytes.size.toString(),
                "Cache-Control" to "no-cache",
            )
        )
        out.write(bytes)
        out.flush()
    }

    /**
     * 递归把 Map/List 序列化成 JSON 文本。
     *
     * 用 JSONObject.wrap 而不是 JSONObject(Map) 构造：后者在 Kotlin 里
     * 对 Map<*, *> 的平台类型推断容易出岔子，wrap 会自己递归处理嵌套结构。
     */
    private fun toJsonText(value: Any?): String = when (value) {
        null -> "null"
        is String -> JSONObject.quote(value)
        is Number, is Boolean -> value.toString()
        else -> JSONObject.wrap(value)?.toString() ?: "null"
    }

    private fun sseLine(event: Map<String, Any?>): String =
        "data: ${toJsonText(event)}\n\n"

    /** 写一个 HTTP chunk；传空串表示结束。 */
    private fun writeChunk(out: OutputStream, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty()) {
            out.write("0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            out.flush()
            return
        }
        out.write("${Integer.toHexString(bytes.size)}\r\n".toByteArray(Charsets.ISO_8859_1))
        out.write(bytes)
        out.write("\r\n".toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    // ---------------------------------------------------------------- 音频辅助

    /**
     * 取音频文件大小。
     *
     * 不能只信 openFileDescriptor().statSize —— 部分 MediaStore 条目（尤其是
     * 刚写入、或由某些厂商 ROM 托管的文件）会返回 UNKNOWN_LENGTH(-1)，
     * 那时后续 Range 解析会失败、直接返回 404，`<audio>` 就完全播不了。
     * 所以再回退到 query MediaStore 的 SIZE 列。
     */
    private fun contentLength(uri: Uri): Long {
        try {
            app.contentResolver.openFileDescriptor(uri, "r")?.use { fd ->
                if (fd.statSize > 0) return fd.statSize
            }
        } catch (e: Exception) {
            Logs.w("读取文件大小失败（fd）：${e.message}")
        }

        return try {
            app.contentResolver.query(
                uri,
                arrayOf(android.provider.MediaStore.MediaColumns.SIZE),
                null, null, null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0) else 0L
            } ?: 0L
        } catch (e: Exception) {
            Logs.w("读取文件大小失败（query）：${e.message}")
            0L
        }
    }

    private fun parseRange(header: String?, total: Long): Pair<Long, Long>? {
        if (header == null || !header.startsWith("bytes=")) return null
        val spec = header.removePrefix("bytes=").substringBefore(',')
        val startText = spec.substringBefore('-')
        val endText = spec.substringAfter('-', "")
        return try {
            val start: Long
            val end: Long
            if (startText.isEmpty()) {
                // bytes=-500 表示最后 500 字节
                val suffix = endText.toLongOrNull() ?: return null
                start = (total - suffix).coerceAtLeast(0)
                end = total - 1
            } else {
                start = startText.toLongOrNull() ?: return null
                end = endText.toLongOrNull()?.coerceAtMost(total - 1) ?: (total - 1)
            }
            if (start < 0 || start > end || start >= total) null else start to end
        } catch (e: Exception) {
            null
        }
    }

    private fun copyRange(uri: Uri, start: Long, length: Long, out: OutputStream) {
        app.contentResolver.openInputStream(uri)?.use { input ->
            var skipped = 0L
            val buffer = ByteArray(64 * 1024)
            while (skipped < start) {
                val n = input.skip(start - skipped)
                if (n > 0) {
                    skipped += n
                    continue
                }
                // SAF / 某些文档提供器的流不支持 skip（返回 0），必须老老实实读掉
                val read = input.read(buffer, 0, minOf(buffer.size.toLong(), start - skipped).toInt())
                if (read <= 0) return@use
                skipped += read
            }
            var remaining = length
            while (remaining > 0) {
                val want = minOf(buffer.size.toLong(), remaining).toInt()
                val read = input.read(buffer, 0, want)
                if (read <= 0) break
                out.write(buffer, 0, read)
                remaining -= read
            }
        }
    }

    /** 把 MediaStore 里的文件复制到临时目录，供 jaudiotagger 读取标签。 */
    private fun copyToTemp(uri: Uri, displayName: String): java.io.File? = try {
        Config.ensureDirs()
        val safeName = TextUtils.sanitizeFilename(displayName)
        // 放进 tempDownloadDir，这样启动时的 clearTempDownloads() 能统一收走
        val temp = java.io.File(Config.tempDownloadDir, "probe_${System.nanoTime()}_$safeName")
        app.contentResolver.openInputStream(uri)?.use { input ->
            temp.outputStream().use { output -> input.copyTo(output, 256 * 1024) }
        }
        if (temp.exists() && temp.length() > 0) temp else null
    } catch (e: Exception) {
        Logs.w("复制音频到临时目录失败：${e.message}")
        null
    }

    private fun mimeFor(ext: String): String = when (ext.lowercase()) {
        "flac" -> "audio/flac"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "aac" -> "audio/aac"
        "ogg" -> "audio/ogg"
        "wav" -> "audio/wav"
        "wma" -> "audio/x-ms-wma"
        "aiff", "aif" -> "audio/aiff"
        "opus" -> "audio/ogg"
        "mp4" -> "audio/mp4"
        else -> "audio/mpeg"
    }
}
