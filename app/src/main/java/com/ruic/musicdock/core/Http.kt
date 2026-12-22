package com.ruic.musicdock.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * HTTP 基础设施：统一 UA、重试、宽容 JSON 解析、音频探测。
 *
 * 对应上游：musicdock/http.py（httpx → OkHttp）
 */
object Http {

    /**
     * 上游用的是 macOS Chrome UA。这里**刻意不改**成 Android UA：
     * 部分站点会按 UA 返回不同结构的响应，改了就不是等价移植了。
     */
    const val UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) " +
        "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    val DEFAULT_HEADERS: Map<String, String> = mapOf(
        "User-Agent" to UA,
        "Accept-Language" to "zh-CN,zh;q=0.9,en;q=0.8",
    )

    /** 429/5xx 才重试，4xx 不重试，避免把鉴权失败放大成请求风暴 */
    private val RETRY_STATUS = setOf(429, 500, 502, 503, 504)

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(Config.HTTP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(Config.HTTP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    class FetchError(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

    /**
     * 带退避的请求。调用方负责 `response.use { }` 关闭。
     *
     * @param form 以 application/x-www-form-urlencoded 提交
     * @param json 以 application/json 提交
     */
    suspend fun fetch(
        method: String,
        url: String,
        params: Map<String, String> = emptyMap(),
        headers: Map<String, String> = emptyMap(),
        form: Map<String, String>? = null,
        json: String? = null,
        attempts: Int = 3,
    ): Response = withContext(Dispatchers.IO) {
        val merged = LinkedHashMap(DEFAULT_HEADERS).apply { putAll(headers) }
        val fullUrl = buildUrl(url, params)

        val body: RequestBody? = when {
            json != null -> json.toRequestBody(JSON_MEDIA)
            form != null -> FormBody.Builder().apply {
                form.forEach { (k, v) -> add(k, v) }
            }.build()
            method.equals("POST", true) || method.equals("PUT", true) ->
                ByteArray(0).toRequestBody(null)
            else -> null
        }

        val request = Request.Builder()
            .url(fullUrl)
            .apply { merged.forEach { (k, v) -> header(k, v) } }
            .method(method.uppercase(), body)
            .build()

        var lastError: Exception? = null
        for (attempt in 0 until attempts) {
            try {
                val response = client.newCall(request).execute()
                if (response.code in RETRY_STATUS && attempt < attempts - 1) {
                    response.close()
                    delay(800L * (1 shl attempt))
                    continue
                }
                return@withContext response
            } catch (e: IOException) {
                lastError = e
                if (attempt < attempts - 1) delay(800L * (1 shl attempt))
            }
        }
        throw FetchError("请求失败：$url（${lastError?.message ?: "多次重试仍失败"}）", lastError)
    }

    /**
     * 把 params 拼到 URL 上。
     *
     * 优先用 OkHttp 的编码器（与 httpx 的 params 行为最接近）；
     * URL 里含非法字符导致解析失败时退化为手工拼接，保证参数不丢。
     */
    private fun buildUrl(url: String, params: Map<String, String>): String {
        if (params.isEmpty()) return url
        val base = url.toHttpUrlOrNull()
        if (base != null) {
            val builder = base.newBuilder()
            params.forEach { (k, v) -> builder.addQueryParameter(k, v) }
            return builder.build().toString()
        }
        val sep = if ('?' in url) "&" else "?"
        val query = params.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        return "$url$sep$query"
    }

    /** 发请求并读成字符串。 */
    suspend fun fetchText(
        method: String,
        url: String,
        params: Map<String, String> = emptyMap(),
        headers: Map<String, String> = emptyMap(),
        form: Map<String, String>? = null,
        json: String? = null,
        attempts: Int = 3,
    ): String = withContext(Dispatchers.IO) {
        fetch(
            method = method,
            url = url,
            params = params,
            headers = headers,
            form = form,
            json = json,
            attempts = attempts,
        ).use { response ->
            if (response.code >= 400) throw FetchError("HTTP ${response.code}: $url")
            response.body?.string() ?: ""
        }
    }

    suspend fun fetchJson(
        method: String,
        url: String,
        params: Map<String, String> = emptyMap(),
        headers: Map<String, String> = emptyMap(),
        form: Map<String, String>? = null,
        json: String? = null,
        attempts: Int = 3,
    ): Any? = parseJson(
        fetchText(
            method = method,
            url = url,
            params = params,
            headers = headers,
            form = form,
            json = json,
            attempts = attempts,
        )
    )

    /**
     * 解析 JSON / JSONP / 单引号伪 JSON / 前后夹带杂质的 JSON。
     *
     * 与上游的差异：Python 用 `ast.literal_eval` 能吃下任意 Python 字面量，
     * Android 上做不到完全等价。这里降级为「单引号转双引号」的有限修复，
     * 覆盖各音源实际会返回的伪 JSON 形态。
     */
    fun parseJson(text: String?): Any? {
        val raw = (text ?: "").trim()
        if (raw.isEmpty()) throw FetchError("响应为空")

        tryParse(raw)?.let { return it }

        // JSONP: callback({...}); / jQuery123({...})
        val jsonp = Regex("^[^(]*\\((.+)\\)\\s*;?\\s*$", RegexOption.DOT_MATCHES_ALL)
            .find(raw)?.groupValues?.get(1)?.trim()
        if (!jsonp.isNullOrEmpty()) {
            tryParse(jsonp)?.let { return it }
        }

        // 前后夹带杂质的 JSON：截取第一个 { 或 [ 到最后一个 } 或 ]
        val starts = listOf(raw.indexOf('{'), raw.indexOf('[')).filter { it >= 0 }
        if (starts.isNotEmpty()) {
            val start = starts.min()
            val end = maxOf(raw.lastIndexOf('}'), raw.lastIndexOf(']'))
            if (end > start) {
                val snippet = raw.substring(start, end + 1)
                tryParse(snippet)?.let { return it }
                tryParse(relaxQuotes(snippet))?.let { return it }
            }
        }

        tryParse(relaxQuotes(raw))?.let { return it }

        throw FetchError("无法解析响应：${raw.take(120)}")
    }

    private fun tryParse(text: String): Any? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        return try {
            when {
                trimmed.startsWith("{") -> JSONObject(trimmed)
                trimmed.startsWith("[") -> JSONArray(trimmed)
                else -> null
            }
        } catch (e: Exception) {
            null
        }
    }

    /** 把 Python 风格的 {'a': 1, 'b': 'x'} 修成合法 JSON。仅处理引号，不处理其他语法。 */
    private fun relaxQuotes(text: String): String {
        val sb = StringBuilder(text.length + 16)
        var inDouble = false
        var inSingle = false
        var escaped = false
        for (ch in text) {
            when {
                escaped -> { sb.append(ch); escaped = false }
                ch == '\\' -> { sb.append(ch); escaped = true }
                ch == '"' && !inSingle -> { inDouble = !inDouble; sb.append(ch) }
                ch == '\'' && !inDouble -> { inSingle = !inSingle; sb.append('"') }
                inSingle && ch == '"' -> sb.append("\\\"")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    /**
     * 安全地按路径取值，路径里可以用 Int 取列表下标。
     *
     * 支持 JSONObject / JSONArray / Map / List，取不到或中途遇到 null 都返回 null。
     */
    fun dig(data: Any?, vararg path: Any): Any? {
        var current: Any? = data
        for (key in path) {
            current = when (val node = current) {
                null -> return null
                is JSONObject -> {
                    val name = key.toString()
                    if (!node.has(name)) return null
                    node.opt(name)
                }
                is JSONArray -> {
                    val index = (key as? Number)?.toInt() ?: return null
                    if (index < -node.length() || index >= node.length()) return null
                    val real = if (index < 0) node.length() + index else index
                    node.opt(real)
                }
                is Map<*, *> -> {
                    when {
                        node.containsKey(key) -> node[key]
                        node.containsKey(key.toString()) -> node[key.toString()]
                        else -> return null
                    }
                }
                is List<*> -> {
                    val index = (key as? Number)?.toInt() ?: return null
                    if (index < -node.size || index >= node.size) return null
                    val real = if (index < 0) node.size + index else index
                    node[real]
                }
                else -> return null
            }
            if (current == null || current == JSONObject.NULL) return null
        }
        return current
    }

    fun firstText(item: JSONObject, vararg keys: String): String {
        for (key in keys) {
            val value = item.opt(key)
            if (value != null && value != JSONObject.NULL && value.toString().isNotEmpty()) {
                return value.toString()
            }
        }
        return ""
    }

    /** 支持 251、"251"、"04:11"、"1:02:03"、毫秒。 */
    fun parseDuration(value: Any?): Int {
        if (value == null || value == JSONObject.NULL) return 0
        if (value is Number) {
            var number = value.toDouble()
            if (number > 100_000) number /= 1000.0 // 毫秒
            return number.toInt()
        }
        val text = value.toString().trim()
        if (text.isEmpty()) return 0
        if (":" in text) {
            val parts = Regex("\\d+").findAll(text).map { it.value.toIntOrNull() ?: 0 }.toList()
            var total = 0
            for (part in parts) total = total * 60 + part
            return total
        }
        val digits = Regex("[^\\d.]").replace(text, "")
        if (digits.isEmpty()) return 0
        var number = digits.toDoubleOrNull() ?: return 0
        if (number > 100_000) number /= 1000.0
        return number.toInt()
    }

    fun absoluteUrl(base: String, url: String): String {
        if (url.isEmpty()) return ""
        if (url.startsWith("//")) return "https:$url"
        if (url.startsWith("http://") || url.startsWith("https://")) return url
        if (base.endsWith("/") && url.startsWith("/")) return base + url.substring(1)
        if (!base.endsWith("/") && !url.startsWith("/")) return "$base/$url"
        return base + url
    }

    /** 文件头魔数 → 扩展名。URL 后缀不可信，一律以真实字节为准。 */
    fun sniffExt(head: ByteArray): String {
        if (head.size >= 4) {
            if (head.size >= 8 && String(head, 4, 4, Charsets.ISO_8859_1) == "ftyp") return "m4a"
            val magic = String(head, 0, 4, Charsets.ISO_8859_1)
            when (magic) {
                "fLaC" -> return "flac"
                "OggS" -> return "ogg"
                "RIFF" -> return "wav"
                "FORM" -> return "aiff"
            }
            if (head[0] == 'I'.code.toByte() && head[1] == 'D'.code.toByte() &&
                head[2] == '3'.code.toByte()
            ) {
                return "mp3"
            }
        }
        if (head.size >= 2) {
            val b0 = head[0].toInt() and 0xFF
            val b1 = head[1].toInt() and 0xFF
            if (b0 == 0xFF && (b1 and 0xE0) == 0xE0) return "mp3"
        }
        return ""
    }

    /**
     * 只取前 2KB 验证是不是真的音频，返回大小/格式/类型。
     *
     * 返回键：ok / status / content_type / size / ext / head
     */
    suspend fun probeAudio(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = 12_000L,
    ): Map<String, Any?> = withContext(Dispatchers.IO) {
        val lookups = LinkedHashMap<String, String>().apply {
            put("Referer", "https://music.163.com/")
            putAll(headers)
        }
        val request = Request.Builder()
            .url(url)
            .apply {
                DEFAULT_HEADERS.forEach { (k, v) -> header(k, v) }
                lookups.forEach { (k, v) -> header(k, v) }
                header("Range", "bytes=0-2047")
            }
            .get()
            .build()

        val probeClient = client.newBuilder()
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()

        probeClient.newCall(request).execute().use { response ->
            val raw = response.body?.bytes() ?: ByteArray(0)
            val head = if (raw.size > 2048) raw.copyOf(2048) else raw
            val contentType = response.header("Content-Type") ?: ""
            val contentRange = response.header("Content-Range") ?: ""
            val total: Long = Regex("/(\\d+)$").find(contentRange)?.groupValues?.get(1)?.toLongOrNull()
                ?: response.header("Content-Length")?.toLongOrNull()
                ?: 0L
            val ext = sniffExt(head).ifEmpty { Quality.extFromMime(contentType) }
            linkedMapOf(
                "ok" to (response.code < 400 &&
                    !contentType.lowercase().startsWith("text/html") &&
                    head.isNotEmpty()),
                "status" to response.code,
                "content_type" to contentType,
                "size" to total,
                "ext" to ext,
                "head" to head.copyOf(minOf(16, head.size)),
            )
        }
    }
}
