package com.ruic.musicdock.sources

import com.ruic.musicdock.core.AudioTarget
import com.ruic.musicdock.core.Http
import com.ruic.musicdock.core.Logs
import com.ruic.musicdock.core.Quality
import com.ruic.musicdock.core.asInt
import com.ruic.musicdock.core.asLong
import com.ruic.musicdock.core.asStr
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * 第三方公开聚合镜像。
 *
 * 这里只做一件事：把「某个平台的歌曲 ID」换成一条公开可访问的音频直链。
 * 不登录、不携带任何账号 Cookie，也不解密受保护音频。
 *
 * 对应上游：musicdock/sources/mirrors.py
 */
object Mirrors {

    private const val GD_API = "https://music-api.gdstudio.xyz/api.php"

    private val GD_HEADERS = mapOf(
        "Referer" to "https://music.gdstudio.xyz/",
        "Origin" to "https://music.gdstudio.xyz",
        "Accept" to "application/json, text/plain, */*",
    )

    /** 直链有有效期，缓存几分钟即可，避免重复解析触发镜像限流。 */
    private const val CACHE_TTL_MS = 360_000L

    private val cache = ConcurrentHashMap<String, Pair<Long, AudioTarget>>()

    /** 镜像对并发很敏感，串行化并保留退避。 */
    private val lock = Mutex()

    /** 外部直接赋值即可（`Mirrors.enabled = false`）；不要再写 setEnabled，
     *  那会和 var 自动生成的 setter 撞 JVM 签名。 */
    @Volatile
    var enabled: Boolean = true

    fun available(): Boolean = enabled

    private fun cached(songId: String): AudioTarget? {
        val item = cache[songId] ?: return null
        val (created, target) = item
        if (System.currentTimeMillis() - created > CACHE_TTL_MS) {
            cache.remove(songId)
            return null
        }
        return target
    }

    /** 从 GD 音乐台取网易云 FLAC。失败返回 null，由调用方回落。 */
    suspend fun resolveNeteaseLossless(songId: String): AudioTarget? {
        if (!enabled) return null
        cached(songId)?.let { return it }

        return lock.withLock {
            cached(songId)?.let { return@withLock it }

            for (attempt in 0 until 2) {
                try {
                    val response = Http.fetch(
                        method = "GET",
                        url = GD_API,
                        params = mapOf(
                            "types" to "url",
                            "source" to "netease",
                            "id" to songId,
                            "br" to "999",
                        ),
                        headers = GD_HEADERS,
                        attempts = 2,
                    )

                    if (response.code == 429 || response.code == 503) {
                        response.close()
                        delay(2_000L * (attempt + 1))
                        continue
                    }
                    if (response.code >= 400) {
                        response.close()
                        continue
                    }

                    val text = response.use { it.body?.string() ?: "" }
                    val payload = try {
                        Http.parseJson(text)
                    } catch (e: Http.FetchError) {
                        Logs.w("GD 镜像返回无法解析：${e.message}")
                        continue
                    }

                    val url = Http.dig(payload, "url").asStr()
                    if (!url.startsWith("http")) continue

                    val bitrate = Http.dig(payload, "br").asInt()
                    val size = Http.dig(payload, "size").asLong()
                    val ext = if ("flac" in url.lowercase() || bitrate >= 900) {
                        "flac"
                    } else {
                        Quality.normalizeExt(url.substringAfterLast('.', url))
                    }

                    val target = AudioTarget(
                        url = url,
                        ext = ext,
                        bitrate = bitrate,
                        quality = if (ext == "flac") "flac" else "320k",
                        size = size,
                        provider = "GD 音乐台 · 公开镜像",
                    )

                    if (ext == "flac") {
                        cache[songId] = System.currentTimeMillis() to target
                        return@withLock target
                    }
                } catch (e: Http.FetchError) {
                    Logs.w("GD 镜像解析失败（第 ${attempt + 1} 次）：${e.message}")
                    if (attempt == 0) delay(1_500L)
                    continue
                }
            }
            null
        }
    }

    /** 下载前确认真的是音频，且体积不像被截断的试听片段。 */
    suspend fun verifyLossless(target: AudioTarget): Boolean {
        val info = try {
            Http.probeAudio(target.url, headers = target.headers)
        } catch (e: Exception) {
            Logs.w("镜像直链探测失败：${e.message}")
            return false
        }
        if (info["ok"] != true) return false
        val probedSize = (info["size"] as? Number)?.toLong() ?: 0L
        if (target.size > 0 && probedSize > 0 && probedSize < target.size * 0.8) return false
        val ext = info["ext"]?.toString() ?: ""
        return ext in setOf("flac", "mp3", "m4a", "ogg", "wav", "aiff")
    }
}
