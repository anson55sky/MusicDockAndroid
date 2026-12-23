package com.sky.shiyin

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.sky.shiyin.core.Config
import com.sky.shiyin.core.Http
import com.sky.shiyin.core.Logs
import com.sky.shiyin.service.LocalSongs
import com.sky.shiyin.service.PlaybackService
import com.sky.shiyin.web.LocalApiServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * 唯一界面：WebView 加载本地服务。
 *
 * 启动流程（全部自动，不需要用户点按钮）：
 * 1. 同步启动本地 HTTP 服务
 * 2. **在界面线程之外跑一遍完整 HTTP 自检**：/api/health、/、/static/styles.css、/static/app.js
 * 3. 自检通过 → 自动切到 WebView；自检失败 → 把每一项的状态直接显示在屏幕上
 *
 * 为什么要这么设计：
 * 之前几轮排查的最大障碍是「黑屏」没有任何信息量——服务没起来、WebView 连不上、
 * 静态资源 404，三种情况在视觉上完全一样。现在自检报告会把 HTTP 层的每一项都列出来，
 * 一眼就能看出是服务问题还是 WebView 问题。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var reportText: TextView
    private lateinit var reportPanel: LinearLayout
    private lateinit var loadingBar: TextView
    private lateinit var rootContainer: FrameLayout

    /** 站内登录页浮层（点平台登录按钮时盖在主 WebView 上） */
    private var loginOverlay: FrameLayout? = null
    private var loginWebView: WebView? = null

    /** SAF 目录选择：持久授权后交给 LocalSongs 扫描 */
    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            LocalSongs.addFolder(this, uri)
            Logs.i("已添加本地音乐目录：$uri")
        }
        runCatching {
            webView.evaluateJavascript("window.onShiyinFolderPicked && window.onShiyinFolderPicked()", null)
        }
    }

    /** IPv6 字面量在 URL 里必须加方括号 */
    private val baseUrl: String
        get() {
            val host = LocalApiServer.bindHost
            val hostPart = if (':' in host) "[$host]" else host
            return "http://$hostPart:${LocalApiServer.actualPort}/"
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        instance = this

        webView = WebView(this).apply {
            setBackgroundColor(0xFF0E0E10.toInt())
            visibility = View.INVISIBLE
        }

        loadingBar = TextView(this).apply {
            setBackgroundColor(0xF014141A.toInt())
            setTextColor(0xFFEDEDF0.toInt())
            textSize = 12f
            setPadding(40, 32, 40, 32)
            typeface = Typeface.MONOSPACE
            visibility = View.GONE
        }

        reportText = TextView(this).apply {
            setTextColor(0xFFEDEDF0.toInt())
            textSize = 12f
            setPadding(48, 130, 48, 32)
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }

        val retryButton = Button(this).apply {
            text = "重新自检"
            setOnClickListener { runSelfTestAndMaybeEnter() }
        }

        val enterButton = Button(this).apply {
            text = "强制进入"
            setOnClickListener { enterWebView() }
        }

        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(
                retryButton,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = 32 },
            )
            addView(
                enterButton,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        val scroll = ScrollView(this).apply { addView(reportText) }

        reportPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF14141A.toInt())
            visibility = View.VISIBLE
            addView(
                scroll,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    0,
                    1f,
                ),
            )
            addView(
                buttonRow,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = 80 },
            )
        }

        val container = FrameLayout(this).apply {
            addView(
                webView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            addView(
                reportPanel,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            // 加载提示只占顶部一条，绝不遮挡 WebView
            addView(
                loadingBar,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { gravity = Gravity.TOP },
            )
        }
        rootContainer = container
        setContentView(container)

        configureWebView()
        requestNotificationPermission()
        requestAudioPermission()
        registerBackHandler()

        ensureServerStarted()
        runSelfTestAndMaybeEnter()
    }

    // ---------------------------------------------------------------- 自检

    /** 短超时的探测客户端：本地回环不该等太久，否则重试会拖到几分钟。 */
    private fun probeClient(): OkHttpClient = Http.client.newBuilder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    private fun runSelfTestAndMaybeEnter() {
        reportText.text = "正在自检…\n\n（约需 3~5 秒）"
        reportPanel.visibility = View.VISIBLE

        lifecycleScope.launch {
            val report = runSelfTest()
            reportText.text = report
            Logs.i("自检完成：\n$report")

            if (report.contains("结论：通过")) {
                // 自检全绿，自动进入界面
                delay(400L)
                enterWebView()
            }
        }
    }

    private suspend fun runSelfTest(): String = withContext(Dispatchers.IO) {
        val sb = StringBuilder()
        sb.appendLine("MusicDock 自检")
        sb.appendLine("==================")
        sb.appendLine("包名：$packageName")
        sb.appendLine("Android：${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        sb.appendLine("设备：${Build.MANUFACTURER} ${Build.MODEL}")
        sb.appendLine()
        sb.appendLine("--- 服务 ---")
        sb.appendLine("端口：${LocalApiServer.actualPort}")
        sb.appendLine("监听中：${if (LocalApiServer.isRunning) "是" else "否"}")
        sb.appendLine("绑定地址：${LocalApiServer.boundAddress ?: "（未绑定）"}")
        sb.appendLine("回环地址：${LocalApiServer.bindHost}")
        sb.appendLine("加载地址：$baseUrl")
        sb.appendLine()
        sb.appendLine("--- HTTP 自检 ---")

        val client = probeClient()
        var allOk = true

        // 1) 健康检查
        val health = probe(client, "${baseUrl}api/health")
        sb.appendLine("/api/health → $health")
        if (!health.startsWith("200")) allOk = false

        // 2) 首页 HTML
        val index = probe(client, baseUrl, takeBody = 90)
        sb.appendLine("/ → $index")
        if (!index.startsWith("200")) allOk = false

        // 3) 样式表（缺了会全黑，这是之前踩过的坑）
        val css = probe(client, "${baseUrl}static/styles.css")
        sb.appendLine("/static/styles.css → $css")
        if (!css.startsWith("200")) allOk = false

        // 4) 脚本（2.0 前端拆成多个文件，顺手抽查液态玻璃样式表）
        val js = probe(client, "${baseUrl}static/app.js")
        sb.appendLine("/static/app.js → $js")
        if (!js.startsWith("200")) allOk = false
        val glass = probe(client, "${baseUrl}static/glass.css")
        sb.appendLine("/static/glass.css → $glass")
        if (!glass.startsWith("200")) allOk = false

        sb.appendLine()
        sb.appendLine("--- 其它 ---")
        sb.appendLine("assets/web：${assetStatus()}")
        sb.appendLine("WebView：${webViewVersion()}")
        sb.appendLine()
        sb.appendLine("结论：${if (allOk) "通过" else "失败"}")

        if (!allOk) {
            sb.appendLine()
            sb.appendLine("HTTP 层没通，问题在本地服务，与 WebView 无关。")
            sb.appendLine("把这一屏截图发我即可。")
        }
        sb.toString()
    }

    /** 发一个 GET，返回「状态码 + 可选正文片段」或异常描述。 */
    private fun probe(client: OkHttpClient, url: String, takeBody: Int = 60): String {
        return try {
            val request = Request.Builder().url(url).build()
            client.newCall(request).execute().use { response ->
                val body = response.body?.string() ?: ""
                val snippet = body.take(takeBody).replace("\n", " ").replace("\r", "")
                if (snippet.isEmpty()) {
                    "${response.code}（正文为空）"
                } else {
                    "${response.code}，${body.length} 字节：$snippet"
                }
            }
        } catch (e: Exception) {
            "失败（${e::class.simpleName}: ${e.message}）"
        }
    }

    private fun assetStatus(): String = try {
        val names = assets.list("web")?.toList() ?: emptyList()
        if (names.isEmpty()) "缺失" else names.joinToString(", ")
    } catch (e: Exception) {
        "读取失败：${e.message}"
    }

    private fun webViewVersion(): String = try {
        val pkg = WebView.getCurrentWebViewPackage()
        if (pkg == null) "未知（系统可能未安装 WebView）" else "${pkg.packageName} ${pkg.versionName}"
    } catch (e: Exception) {
        "读取失败：${e.message}"
    }

    // ---------------------------------------------------------------- WebView

    private fun enterWebView() {
        reportPanel.visibility = View.GONE
        webView.visibility = View.VISIBLE
        loadingBar.visibility = View.VISIBLE
        loadingBar.text = "正在加载…\n$baseUrl"
        webView.loadUrl(baseUrl)
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun configureWebView() {
        webView.addJavascriptInterface(ShiyinBridge(), "ShiYinNative")
        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.setSupportZoom(false)
        settings.builtInZoomControls = false
        // 2.0 前端的「登录」按钮用 window.open 打开平台官网，需要多窗口回调才能接住
        settings.setSupportMultipleWindows(true)
        // 本地服务是明文 HTTP，放行混合内容，避免部分 WebView 直接拒绝
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                if (loadingBar.visibility == View.VISIBLE) {
                    loadingBar.text = "正在加载… $newProgress%\n$baseUrl"
                }
            }

            // 前端 accounts.js 在无 bridge 时 window.open(url, "_blank")：
            // 不交给系统浏览器，而是打开站内登录浮层（官方登录页支持微信 / 手机验证码登录）。
            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message,
            ): Boolean {
                val probe = WebView(this@MainActivity)
                probe.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                        val url = request.url?.toString() ?: return true
                        openLoginWindow(url)
                        return true
                    }
                }
                val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                transport.webView = probe
                resultMsg.sendToTarget()
                return true
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                Logs.i("WebView 加载完成：$url")
                view.evaluateJavascript(
                    "(function(){" +
                        "var b=document.body;" +
                        "if(!b) return 'NO_BODY';" +
                        "return [document.title||'(no-title)'," +
                        "b.innerText.length," +
                        "window.innerWidth," +
                        "window.innerHeight," +
                        "b.scrollHeight].join('|');" +
                        "})()"
                ) { raw ->
                    val text = raw?.trim('"') ?: ""
                    Logs.i("页面状态：$text")
                    val parts = text.split("|")
                    val innerLen = parts.getOrNull(1)?.toIntOrNull() ?: 0
                    val width = parts.getOrNull(2)?.toIntOrNull() ?: 0
                    val height = parts.getOrNull(3)?.toIntOrNull() ?: 0

                    if (text == "NO_BODY" || innerLen == 0 || width == 0 || height == 0) {
                        showFatal(
                            buildString {
                                appendLine("页面加载了，但渲染为空")
                                appendLine()
                                appendLine("页面状态：$text")
                                appendLine("（标题|文字长度|宽|高|内容高度）")
                                appendLine()
                                appendLine("WebView：${webViewVersion()}")
                                appendLine()
                                appendLine("HTTP 层已通过自检，问题在 WebView 渲染。")
                            }
                        )
                    } else {
                        loadingBar.visibility = View.GONE
                    }
                }
            }

            override fun onReceivedHttpError(
                view: WebView,
                request: WebResourceRequest,
                errorResponse: android.webkit.WebResourceResponse,
            ) {
                Logs.w("资源 ${request.url} → HTTP ${errorResponse.statusCode}")
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError,
            ) {
                if (!request.isForMainFrame) {
                    Logs.w("子资源失败：${request.url} code=${error.errorCode}")
                    return
                }
                Logs.e("主文档加载失败：code=${error.errorCode} desc=${error.description}")
                showFatal(
                    buildString {
                        appendLine("WebView 加载失败")
                        appendLine()
                        appendLine("URL：${request.url}")
                        appendLine("错误码：${error.errorCode}")
                        appendLine("描述：${error.description}")
                        appendLine()
                        appendLine("服务监听中：${if (LocalApiServer.isRunning) "是" else "否"}")
                        appendLine("绑定地址：${LocalApiServer.boundAddress ?: "（未绑定）"}")
                    }
                )
            }
        }
    }

    private fun showFatal(message: String) {
        reportText.text = message
        reportPanel.visibility = View.VISIBLE
        loadingBar.visibility = View.GONE
        webView.visibility = View.INVISIBLE
    }

    // ---------------------------------------------------------------- 基础设施

    private fun ensureServerStarted(): Boolean {
        val app = application as? MusicDockApp
        if (app == null) {
            Logs.e("Application 不是 MusicDockApp")
            return false
        }
        if (!app.isReady) {
            Logs.e("Application 初始化未完成：${app.startupError}")
            return false
        }
        return try {
            LocalApiServer.start(app)
            Logs.i("本地服务已确认启动，端口 ${LocalApiServer.actualPort}")
            true
        } catch (e: Throwable) {
            Logs.e("本地服务启动失败：${e.message}", e)
            app.recordStartupError("${e::class.simpleName}: ${e.message}")
            false
        }
    }

    // ---------------------------------------------------------------- 站内登录浮层

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /**
     * 在 App 内打开平台官网登录页。
     *
     * 为什么不在系统浏览器打开：手机上没有第二台设备扫码，而官网登录弹窗里
     * 自带「手机验证码登录」「微信登录」入口，同一个 WebView 里就能完成。
     * 用桌面 UA 是为了让官网展示完整登录弹窗（含微信 / 手机号入口），可双指缩放。
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun openLoginWindow(url: String) {
        runOnUiThread {
            closeLoginWindow()

            val overlay = FrameLayout(this).apply { setBackgroundColor(0xFF0E0E10.toInt()) }

            fun barButton(text: String, action: () -> Unit): TextView = TextView(this).apply {
                this.text = text
                setTextColor(0xFFFFD6A4.toInt())
                textSize = 14f
                setPadding(dp(18), dp(12), dp(18), dp(12))
                setOnClickListener { action() }
            }

            val title = TextView(this).apply {
                text = "平台官网登录 · 微信 / 手机验证码"
                setTextColor(0xFFEDEDF0.toInt())
                textSize = 14f
                setPadding(dp(16), dp(12), dp(16), dp(12))
                setSingleLine(true)
            }
            val topBar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setBackgroundColor(0xFF14141A.toInt())
                addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(barButton("关闭") { closeLoginWindow() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }

            val loginWeb = WebView(this).apply { setBackgroundColor(0xFF0E0E10.toInt()) }
            val s = loginWeb.settings
            s.javaScriptEnabled = true
            s.domStorageEnabled = true
            s.useWideViewPort = true
            s.loadWithOverviewMode = true
            s.setSupportZoom(true)
            s.builtInZoomControls = true
            s.displayZoomControls = false
            s.allowFileAccess = false
            s.allowContentAccess = false
            s.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            // 桌面 UA：官网桌面版登录弹窗同时有 微信登录 / 手机验证码 / 扫码
            s.userAgentString = s.userAgentString
                .replace(Regex("\\(Linux; Android[^)]*\\)"), "(X11; Linux x86_64)")
                .replace(" Mobile ", " ")

            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(loginWeb, true)

            loginWeb.webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(
                    v: WebView,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message,
                ): Boolean {
                    // 登录页里 target=_blank 的链接：在同一个窗口打开
                    val probe = WebView(this@MainActivity)
                    probe.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(pv: WebView, request: WebResourceRequest): Boolean {
                            request.url?.toString()?.let { loginWeb.loadUrl(it) }
                            return true
                        }
                    }
                    val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                    transport.webView = probe
                    resultMsg.sendToTarget()
                    return true
                }
            }

            loginWeb.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                    val uri = request.url ?: return true
                    val scheme = uri.scheme?.lowercase() ?: ""
                    if (scheme == "http" || scheme == "https") return false
                    // weixin://、mqqapi://、qqmusic:// 等：交给系统里对应的 App
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                        .onFailure { Logs.w("登录页无法打开外部协议：$uri") }
                    return true
                }
            }

            val bottomBar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(0xFF14141A.toInt())
                addView(barButton("返回") { if (loginWeb.canGoBack()) loginWeb.goBack() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(barButton("刷新") { loginWeb.reload() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(barButton("完成") { closeLoginWindow() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }

            overlay.addView(
                loginWeb,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
                    topMargin = dp(46)
                    bottomMargin = dp(44)
                },
            )
            overlay.addView(
                topBar,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply { gravity = Gravity.TOP },
            )
            overlay.addView(
                bottomBar,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply { gravity = Gravity.BOTTOM },
            )

            rootContainer.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            loginOverlay = overlay
            loginWebView = loginWeb

            Logs.i("打开站内登录页：$url")
            loginWeb.loadUrl(url)
        }
    }

    private fun closeLoginWindow() {
        val overlay = loginOverlay ?: return
        loginOverlay = null
        runCatching { rootContainer.removeView(overlay) }
        runCatching {
            loginWebView?.loadUrl("about:blank")
            loginWebView?.destroy()
        }
        loginWebView = null
    }

    private fun registerBackHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (loginOverlay != null) {
                    val w = loginWebView
                    if (w != null && w.canGoBack()) w.goBack() else closeLoginWindow()
                    return
                }
                if (reportPanel.visibility == View.VISIBLE) {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    return
                }
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    /** 供前端调用的原生能力：选目录、后台播放保活、锁屏播放控制 */
    private inner class ShiyinBridge {
        @JavascriptInterface
        fun pickFolder() {
            runOnUiThread { runCatching { folderPicker.launch(null) } }
        }

        @JavascriptInterface
        fun setPlaying(playing: Boolean) {
            runOnUiThread {
                if (playing) PlaybackService.start(this@MainActivity)
                else PlaybackService.stop(this@MainActivity)
            }
        }

        /** 同步锁屏/通知栏里的曲目信息 */
        @JavascriptInterface
        fun updateNowPlaying(title: String, artist: String, durationSec: Long, playing: Boolean, coverUrl: String?) {
            runOnUiThread {
                if (playing) PlaybackService.start(this@MainActivity)
                PlaybackService.updateMetadata(title, artist, durationSec, playing, coverUrl)
            }
        }

        @JavascriptInterface
        fun requestAudioPermission() {
            runOnUiThread { requestAudioPermission() }
        }
    }

    private fun audioPermissionGranted(): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestAudioPermission() {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (ContextCompat.checkSelfPermission(this, permission) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(permission), REQUEST_AUDIO)
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATION)
        }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        closeLoginWindow()
        runCatching {
            webView.loadUrl("about:blank")
            webView.destroy()
        }
        super.onDestroy()
    }

    companion object {
        const val REQUEST_NOTIFICATION = 1001
        const val REQUEST_AUDIO = 1002

        @Volatile
        var instance: MainActivity? = null

        /** 供 PlaybackService 自检：查询 WebView 里 <audio> 是否真的在播 */
        fun queryAudioPlaying(callback: (Boolean) -> Unit) {
            val activity = instance ?: return callback(false)
            activity.runOnUiThread {
                runCatching {
                    activity.webView.evaluateJavascript(
                        "Boolean(document.getElementById('audio') && !document.getElementById('audio').paused)",
                    ) { raw -> callback(raw == "true") }
                }.onFailure { callback(false) }
            }
        }

        /** 锁屏 / 通知栏 / 媒体按键的统一控制入口 */
        fun dispatchMediaAction(action: String) {
            val activity = instance ?: return
            activity.runOnUiThread {
                runCatching {
                    activity.webView.evaluateJavascript(
                        "window.ShiYinMediaControl && window.ShiYinMediaControl.handle('$action')",
                        null,
                    )
                }
            }
        }
    }
}
