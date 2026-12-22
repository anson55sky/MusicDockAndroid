package com.ruic.musicdock.service

import com.ruic.musicdock.core.Config
import com.ruic.musicdock.core.Http
import com.ruic.musicdock.core.Logs
import com.ruic.musicdock.core.Track
import com.ruic.musicdock.core.asStr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/**
 * 专辑封面：取图、补齐。
 *
 * 下载一首歌时封面有三个来源，按顺序尝试：
 * 1. 音源自己给的 coverUrl（网易云、酷我、Jamendo、互联网档案馆等）；
 * 2. 音源没有封面时（FMA、ccMixter 等），按「歌手 + 歌名」去 iTunes 搜一张；
 * 3. 都拿不到就跳过，不影响音频下载。
 *
 * 对应上游：musicdock/cover.py
 *
 * 差异：上游的 save_cover 把图片写到音频旁边，Android 上音频在 MediaStore 里，
 * 由 DownloadManager 在落盘时一并处理，这里只负责拿到字节。
 */
object CoverService {

    private const val ITUNES_SEARCH = "https://itunes.apple.com/search"

    /** 按文件头认图片格式，认不出返回空串。 */
    fun coverExtension(data: ByteArray): String {
        if (data.size >= 3 &&
            data[0] == 0xFF.toByte() && data[1] == 0xD8.toByte() && data[2] == 0xFF.toByte()
        ) {
            return "jpg"
        }
        if (data.size >= 8 &&
            data[0] == 0x89.toByte() && data[1] == 'P'.code.toByte() &&
            data[2] == 'N'.code.toByte() && data[3] == 'G'.code.toByte()
        ) {
            return "png"
        }
        if (data.size >= 12 &&
            String(data, 0, 4, Charsets.ISO_8859_1) == "RIFF" &&
            String(data, 8, 4, Charsets.ISO_8859_1) == "WEBP"
        ) {
            return "webp"
        }
        return ""
    }

    fun coverMime(ext: String): String = when (ext.trimStart('.').lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        else -> "image/jpeg"
    }

    /** 下载一张图片，超过体积上限或不是图片就放弃。referer 非空时带上（网易云 900x900 大图需要）。 */
    suspend fun fetchImage(url: String, timeoutMs: Long = 10_000L, referer: String? = null): ByteArray =
        withContext(Dispatchers.IO) {
            if (url.isEmpty() || !url.startsWith("http")) return@withContext ByteArray(0)

            try {
                val request = Request.Builder()
                    .url(url)
                    .apply {
                        Http.DEFAULT_HEADERS.forEach { (k, v) -> header(k, v) }
                        if (!referer.isNullOrEmpty()) header("Referer", referer)
                    }
                    .get()
                    .build()

                val client = Http.client.newBuilder()
                    .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .build()

                client.newCall(request).execute().use { response ->
                    if (response.code >= 400) return@use ByteArray(0)
                    val body = response.body ?: return@use ByteArray(0)
                    if (body.contentLength() > Config.MAX_COVER_BYTES) return@use ByteArray(0)

                    val buffer = ByteArrayOutputStream()
                    var total = 0L
                    var overflow = false
                    body.byteStream().use { input ->
                        val chunk = ByteArray(32 * 1024)
                        while (true) {
                            val read = input.read(chunk)
                            if (read <= 0) break
                            total += read
                            if (total > Config.MAX_COVER_BYTES) {
                                overflow = true
                                break
                            }
                            buffer.write(chunk, 0, read)
                        }
                    }
                    if (overflow) return@use ByteArray(0)

                    val data = buffer.toByteArray()
                    if (coverExtension(data).isEmpty()) ByteArray(0) else data
                }
            } catch (e: Exception) {
                Logs.w("封面下载失败：$url（${e.message}）")
                ByteArray(0)
            }
        }

    /** 按歌手 + 歌名去 iTunes 找封面，取 600x600 那张。 */
    suspend fun lookupItunesCover(artists: List<String>, title: String): ByteArray {
        val query = (artists + title).filter { it.isNotBlank() }.joinToString(" ").trim()
        if (query.isEmpty()) return ByteArray(0)

        val payload = try {
            Http.fetchJson(
                method = "GET",
                url = ITUNES_SEARCH,
                params = mapOf(
                    "term" to query,
                    "media" to "music",
                    "entity" to "song",
                    "limit" to "1",
                ),
            )
        } catch (e: Http.FetchError) {
            return ByteArray(0)
        }

        val artwork = Http.dig(payload, "results", 0, "artworkUrl100").asStr()
        if (!artwork.startsWith("http")) return ByteArray(0)
        val large = artwork.replace("100x100bb", "600x600bb").replace("100x100", "600x600")
        return fetchImage(large)
    }

    /** 返回 (图片字节, 扩展名)；没有可用封面时返回 (空数组, 空串)。 */
    suspend fun resolveCover(track: Track): Pair<ByteArray, String> {
        var data = fetchImage(track.coverUrl)
        if (data.isEmpty()) data = lookupItunesCover(track.artists, track.title)
        val ext = coverExtension(data)
        return if (data.isNotEmpty() && ext.isNotEmpty()) data to ext else ByteArray(0) to ""
    }
}
