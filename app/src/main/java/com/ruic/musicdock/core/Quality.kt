package com.ruic.musicdock.core

/**
 * 音质归一化。
 *
 * 不同音源报出来的格式五花八门（flac / FLAC / 无损 / 320kmp3 / 320000 / MP3H），
 * 这里统一成五档：flac、320k、192k、128k、unknown。显示与排序都只认这几档。
 *
 * 对应上游：musicdock/quality.py（逐函数等价翻译）
 */
object Quality {

    val LOSSLESS_EXTS: Set<String> =
        setOf("flac", "wav", "aiff", "aif", "ape", "alac", "dsf", "dff")

    val MP3_EXTS: Set<String> =
        setOf("mp3", "m4a", "aac", "ogg", "oga", "opus", "wma")

    private val RANK = mapOf(
        "flac" to 4,
        "320k" to 3,
        "192k" to 2,
        "128k" to 1,
        "unknown" to 0,
    )

    private val LABEL = mapOf(
        "flac" to "无损",
        "320k" to "320K",
        "192k" to "192K",
        "128k" to "128K",
        "unknown" to "未知",
    )

    /** 320 / 192 / 128 的显式匹配，按从高到低排列 */
    private val EXPLICIT = listOf(320 to "320k", 192 to "192k", 128 to "128k")

    fun rank(quality: String): Int = RANK[normalize(quality)] ?: 0

    fun label(quality: String): String = LABEL[normalize(quality)] ?: "未知"

    /** 把各种写法的音质压成统一档位。 */
    fun normalize(value: Any?): String {
        if (value == null) return "unknown"
        val text = value.toString().trim().lowercase()
        if (text.isEmpty()) return "unknown"

        if (text in LOSSLESS_EXTS || "flac" in text || "lossless" in text || "无损" in text) {
            return "flac"
        }
        if (text in RANK) return text

        // 先看明确写出的 320 / 192 / 128
        for ((kbps, name) in EXPLICIT) {
            if (Regex("(?<!\\d)$kbps(?!\\d)").containsMatchIn(text)) return name
        }

        // 纯比特率数字，例如 320000、999000
        if (text.all { it.isDigit() }) {
            val rate = text.toLongOrNull() ?: return "unknown"
            if (rate >= 900_000L) return "flac" // 999k 这一档是各站的无损标记
            if (rate >= 256_000L) return "320k"
            if (rate >= 160_000L) return "192k"
            if (rate > 0L) return "128k"
        }
        return "unknown"
    }

    fun normalizeExt(ext: String?): String {
        val text = (ext ?: "").trim().lowercase().trimStart('.')
        if (text in setOf("jpeg", "jpg", "png", "webp", "gif")) return text
        if (text == "oga") return "ogg"
        return text.ifEmpty { "mp3" }
    }

    fun extFromMime(mime: String?, fallback: String = "mp3"): String {
        val text = (mime ?: "").lowercase()
        if ("flac" in text) return "flac"
        if ("wav" in text || "wave" in text) return "wav"
        if ("aiff" in text) return "aiff"
        if ("ogg" in text || "opus" in text) return "ogg"
        if ("mp4" in text || "m4a" in text) return "m4a"
        if ("mpeg" in text || "mp3" in text) return "mp3"
        return fallback
    }

    fun from(ext: String?, bitrateKbps: Number? = null): String {
        val normalized = normalizeExt(ext)
        if (normalized in LOSSLESS_EXTS) return "flac"
        val rate = bitrateKbps?.toDouble() ?: 0.0
        if (rate > 0.0) {
            if (rate >= 256.0) return "320k"
            if (rate >= 160.0) return "192k"
            return "128k"
        }
        return "unknown"
    }

    fun isAudioExt(ext: String?): Boolean =
        normalizeExt(ext) in (LOSSLESS_EXTS + MP3_EXTS)
}
