package com.ruic.musicdock.sources

import com.ruic.musicdock.core.AudioTarget
import com.ruic.musicdock.core.LyricResult
import com.ruic.musicdock.core.Track

/** 音源级错误，消息会直接展示给用户。 */
class SourceError(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * 音源适配器的公共接口。
 *
 * 对应上游：musicdock/sources/base.py
 *
 * 与 Python 版的差异：上游每个方法都接收 `httpx.AsyncClient`，这里不接收——
 * OkHttp 的客户端是全局单例（见 [com.ruic.musicdock.core.Http.client]），
 * 每个源自己持有连接池没有意义，反而浪费内存。
 */
abstract class MusicSource {

    abstract val key: String
    abstract val name: String
    abstract val short: String

    open val accent: String = "#c9a227"
    open val defaultEnabled: Boolean = true
    open val supportsLossless: Boolean = false
    open val note: String = ""
    open val homepage: String = ""

    abstract suspend fun search(keyword: String, limit: Int): List<Track>

    abstract suspend fun resolve(track: Track, preferLossless: Boolean = true): AudioTarget

    open suspend fun lyrics(track: Track): LyricResult? = null

    fun info(): Map<String, Any?> = linkedMapOf(
        "key" to key,
        "name" to name,
        "short" to short,
        "accent" to accent,
        "default_enabled" to defaultEnabled,
        "supports_lossless" to supportsLossless,
        "note" to note,
        "homepage" to homepage,
    )
}
