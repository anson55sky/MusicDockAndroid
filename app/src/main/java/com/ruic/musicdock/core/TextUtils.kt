package com.ruic.musicdock.core

import java.text.Normalizer
import java.util.Locale

/**
 * 文本清洗与文件名处理。
 *
 * 对应上游：musicdock/textutils.py
 *
 * 与 Python 版的差异只有一处：Python 用 `html.unescape`，Android 上没有等价函数
 * （`Html.fromHtml` 会顺带吃掉标签，语义不同），这里自己实现实体替换。
 */
object TextUtils {

    private val TAG_RE = Regex("<[^>]+>")
    private val WS_RE = Regex("\\s+")
    private val UNSAFE_RE = Regex("[\\\\/:*?\"<>|\\x00-\\x1f]")

    /** Windows 不允许把这些名字当文件名（大小写不敏感，带扩展名也不行） */
    private val WINDOWS_RESERVED: Set<String> = buildSet {
        addAll(listOf("con", "prn", "aux", "nul"))
        for (i in 1..9) {
            add("com$i")
            add("lpt$i")
        }
    }

    /**
     * 表情与装饰符号。必须用码点写法 \x{...}：
     * Java 正则对代理对（surrogate pair）的字符区间匹配是错位的，
     * 写成 \uD83C\uDF00-\uD83E\uAFFF 会匹配到意料之外的字符。
     */
    private val EMOJI_RE = Regex(
        "[\\x{1F000}-\\x{1FAFF}" +   // 表情、麻将、扑克、交通等符号
            "\\x{2600}-\\x{27BF}" +    // 杂项符号、装饰符号
            "\\x{1F1E6}-\\x{1F1FF}" +  // 区域指示符（国旗）
            "\\x{FE0F}]"               // 变体选择符
    )

    /** 只替换 HTML 实体，不解析标签。 */
    fun unescapeHtml(text: String): String {
        if ('&' !in text) return text
        val named = mapOf(
            "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"",
            "apos" to "'", "nbsp" to "\u00A0", "ndash" to "–", "mdash" to "—",
            "hellip" to "…", "middot" to "·", "lsquo" to "\u2018", "rsquo" to "\u2019",
            "ldquo" to "\u201C", "rdquo" to "\u201D",
        )
        return Regex("&(#x?[0-9a-fA-F]+|[a-zA-Z]+);").replace(text) { m ->
            val body = m.groupValues[1]
            when {
                body.startsWith("#x") || body.startsWith("#X") ->
                    body.drop(2).toIntOrNull(16)?.let { String(Character.toChars(it)) } ?: m.value
                body.startsWith("#") ->
                    body.drop(1).toIntOrNull()?.let { String(Character.toChars(it)) } ?: m.value
                else -> named[body.lowercase(Locale.ROOT)] ?: m.value
            }
        }
    }

    fun stripTags(text: String?): String = unescapeHtml(TAG_RE.replace(text ?: "", ""))

    fun clean(text: String?, fallback: String = ""): String {
        var value = stripTags(text?.toString() ?: "")
        value = Normalizer.normalize(value, Normalizer.Form.NFKC)
        value = WS_RE.replace(value, " ").trim()
        return value.ifEmpty { fallback }
    }

    fun normalizeForMatch(text: String): String {
        val value = clean(text).lowercase(Locale.ROOT)
        return Regex("[\\s\\-_·.,，。!！?？()（）\\[\\]【】'\"]+").replace(value, "")
    }

    /** 生成跨平台安全的文件名，并按 UTF-8 字节数截断。 */
    fun sanitizeFilename(name: String, maxBytes: Int = Config.MAX_FILENAME_BYTES): String {
        var value = Normalizer.normalize(name, Normalizer.Form.NFKC)
        // 先把路径非法字符换成空格，避免 "<G>" 被误当成 HTML 标签整段删掉
        value = UNSAFE_RE.replace(value, " ")
        value = TAG_RE.replace(value, "")
        value = EMOJI_RE.replace(value, "")
        value = WS_RE.replace(value, " ").trim(' ', '.')
        if (value.isEmpty()) value = "未命名"

        if (value.toByteArray(Charsets.UTF_8).size > maxBytes) {
            value = truncateUtf8(value, maxBytes).trimEnd(' ', '.')
            if (value.isEmpty()) value = "未命名"
        }

        val head = value.substringBefore('.').trim().lowercase(Locale.ROOT)
        if (head in WINDOWS_RESERVED) value = "_$value"
        return value
    }

    /** 按字节截断且不切碎多字节字符（等价于 Python 的 encode/切片/decode(errors="ignore")）。 */
    fun truncateUtf8(text: String, maxBytes: Int): String {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes) return text
        var end = maxBytes
        // 回退到字符边界：UTF-8 的后续字节形如 10xxxxxx
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) {
            end--
        }
        return String(bytes, 0, end, Charsets.UTF_8)
    }

    fun trackFilename(artists: List<String>, title: String, ext: String): String {
        val artistText = artists.filter { it.isNotEmpty() }.joinToString("、").ifEmpty { "未知艺术家" }
        val stem = sanitizeFilename("$artistText - $title")
        return "$stem.${ext.trimStart('.')}"
    }

    /**
     * 同名文件不覆盖，追加 (1)、(2)…
     *
     * Android 上落盘走 MediaStore，真实查重要靠 LibraryDb 里的 displayName，
     * 这里保留原语义供临时目录使用。
     */
    fun uniqueFile(directory: java.io.File, filename: String): java.io.File {
        val candidate = java.io.File(directory, filename)
        if (!candidate.exists()) return candidate
        val dot = filename.lastIndexOf('.')
        val stem = if (dot > 0) filename.substring(0, dot) else filename
        val suffix = if (dot > 0) filename.substring(dot) else ""
        for (index in 1 until 1000) {
            val alt = java.io.File(directory, "$stem ($index)$suffix")
            if (!alt.exists()) return alt
        }
        throw java.io.IOException("无法为 $filename 找到可用文件名")
    }

    fun formatDuration(seconds: Int): String {
        val total = seconds.coerceAtLeast(0)
        val minutesAll = total / 60
        val sec = total % 60
        val hours = minutesAll / 60
        val minutes = minutesAll % 60
        return if (hours > 0) {
            "%d:%02d:%02d".format(hours, minutes, sec)
        } else {
            "%d:%02d".format(minutes, sec)
        }
    }
}
