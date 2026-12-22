package com.ruic.musicdock.sources

import android.net.Uri
import com.ruic.musicdock.core.AudioTarget
import com.ruic.musicdock.core.Http
import com.ruic.musicdock.core.Quality
import com.ruic.musicdock.core.TextUtils
import com.ruic.musicdock.core.Track
import com.ruic.musicdock.core.asStr
import org.json.JSONObject

/**
 * Free Music Archive：以 CC 授权为主的免费音乐库。
 *
 * 上游解析的是站内搜索结果里的 `data-track-info` JSON，这里沿用同样的思路：
 * - 搜索页每一行都带一个单引号包裹的 JSON，够拿到 id / 标题 / 作者 / 播放地址；
 * - 真正的音频直链（fileUrl）在曲目页，所以留到下载时再解析，和项目里
 *   「下载时才取真实地址」的约定一致。
 *
 * 注意：FMA 上不同曲目的许可并不相同，有的禁止商用或改编，最终以曲目页的许可声明为准。
 *
 * 对应上游：musicdock/sources/fma.py
 */
class FreeMusicArchiveSource : MusicSource() {

    override val key = "fma"
    override val name = "自由音乐档案"
    override val short = "FMA"
    override val accent = "#2f6f4f"
    override val defaultEnabled = true
    override val supportsLossless = true
    override val note = "CC 授权免费音乐，多为 320K，部分曲目有无损；许可逐首不同，下载前请核对"
    override val homepage = HOMEPAGE

    private companion object {
        const val SEARCH = "https://freemusicarchive.org/search"
        const val HOMEPAGE = "https://freemusicarchive.org"
        const val REFERER = "$HOMEPAGE/"

        /** 站点会把 /image/ 接口的图转成 WebP，原图放在 files 子域，按 file= 参数拼回去 */
        const val ORIGINAL_BASE =
            "https://files.freemusicarchive.org/storage-freemusicarchive-org/"

        /** 行内 JSON 用单引号包起来，值里可能出现转义字符 */
        val INFO_RE = Regex("data-track-info='((?:[^'\\\\]|\\\\.)*)'")
        val CLOCK_RE = Regex("\\b(\\d{1,2}):([0-5]\\d)\\b")
        val IMAGE_RE = Regex("src=\"(https://freemusicarchive\\.org/image/\\?[^\"]+)\"")
    }

    /** 把搜索结果页拆成 Track；行尾的 mm:ss 就是曲目时长。 */
    private fun parseSearchPage(markup: String, limit: Int): List<Track> {
        val matches = INFO_RE.findAll(markup).toList()
        val tracks = mutableListOf<Track>()

        for ((index, match) in matches.withIndex()) {
            if (tracks.size >= limit) break

            val item = try {
                Http.parseJson(TextUtils.unescapeHtml(match.groupValues[1])) as? JSONObject
            } catch (e: Exception) {
                null
            } ?: continue

            val id = item.opt("id").asStr()
            val pageUrl = item.opt("url").asStr()
            if (id.isEmpty() || pageUrl.isEmpty()) continue

            // 时长藏在当前行到下一行之间的 mm:ss 里
            val start = match.range.last + 1
            val endRaw = if (index + 1 < matches.size) {
                matches[index + 1].range.first
            } else {
                start + 800
            }
            val end = minOf(endRaw, markup.length)
            val tail = if (start < end) markup.substring(start, end) else ""
            val clock = CLOCK_RE.find(tail)
            val duration = if (clock != null) {
                (clock.groupValues[1].toIntOrNull() ?: 0) * 60 +
                    (clock.groupValues[2].toIntOrNull() ?: 0)
            } else {
                0
            }

            tracks.add(
                Track(
                    source = key,
                    sourceId = id,
                    title = TextUtils.clean(item.opt("title").asStr(), "未知曲目"),
                    artists = listOf(
                        TextUtils.clean(
                            item.opt("artistName").asStr(),
                            "Free Music Archive",
                        )
                    ),
                    album = "",
                    duration = duration,
                    coverUrl = "",
                    qualities = listOf("320k", "128k"),
                    extra = mapOf(
                        "page" to pageUrl,
                        "playback" to item.opt("playbackUrl").asStr(),
                    ),
                )
            )
        }
        return tracks
    }

    /** 从曲目页取回带 fileUrl 的那条 JSON。 */
    private fun extractTrackInfo(markup: String, trackId: String): JSONObject? {
        var fallback: JSONObject? = null
        for (match in INFO_RE.findAll(markup)) {
            val item = try {
                Http.parseJson(TextUtils.unescapeHtml(match.groupValues[1])) as? JSONObject
            } catch (e: Exception) {
                null
            } ?: continue

            if (item.opt("id").asStr() == trackId) return item
            if (fallback == null && item.opt("fileUrl").asStr().isNotEmpty()) fallback = item
        }
        return fallback
    }

    /** 从曲目页取封面：优先原始文件，拿不到再用 /image/ 接口。 */
    private fun extractCoverUrl(markup: String): String {
        val match = IMAGE_RE.find(markup) ?: return ""
        val url = TextUtils.unescapeHtml(match.groupValues[1])
        val file = try {
            Uri.parse(url).getQueryParameter("file")
        } catch (e: Exception) {
            null
        }
        if (!file.isNullOrEmpty() && file.startsWith("images/")) {
            return ORIGINAL_BASE + file
        }
        return url
    }

    private fun buildTarget(info: JSONObject?): AudioTarget {
        val url = info?.opt("fileUrl").asStr()
        if (!url.startsWith("http")) {
            throw SourceError("Free Music Archive 这首没有公开下载文件")
        }

        val path = url.substringBefore('?')
        val ext = if ('.' in path) Quality.normalizeExt(path.substringAfterLast('.')) else "mp3"
        val quality: String
        val bitrate: Int
        when {
            ext in Quality.LOSSLESS_EXTS -> {
                quality = "flac"; bitrate = 900
            }
            ext == "mp3" -> {
                quality = "320k"; bitrate = 320
            }
            else -> {
                quality = "192k"; bitrate = 192
            }
        }

        return AudioTarget(
            url = url,
            ext = ext,
            bitrate = bitrate,
            quality = quality,
            provider = "Free Music Archive · 直链",
            headers = mapOf("Referer" to REFERER),
        )
    }

    override suspend fun search(keyword: String, limit: Int): List<Track> {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) return emptyList()

        val text = try {
            Http.fetch(
                method = "GET",
                url = SEARCH,
                params = mapOf(
                    "quicksearch" to trimmed,
                    "pageSize" to maxOf(limit, 6).toString(),
                    "page" to "1",
                ),
                headers = mapOf("Referer" to REFERER),
            ).use { response ->
                if (response.code >= 400) {
                    throw SourceError("Free Music Archive 返回 HTTP ${response.code}")
                }
                response.body?.string() ?: ""
            }
        } catch (e: Http.FetchError) {
            throw SourceError("Free Music Archive 搜索失败：${e.message}", e)
        }

        return parseSearchPage(text, limit)
    }

    override suspend fun resolve(track: Track, preferLossless: Boolean): AudioTarget {
        val page = track.extra["page"]?.toString() ?: ""
        if (!page.startsWith("http")) {
            throw SourceError("Free Music Archive 缺少曲目页地址")
        }

        val text = try {
            Http.fetch(
                method = "GET",
                url = page,
                headers = mapOf("Referer" to REFERER),
            ).use { response ->
                if (response.code >= 400) {
                    throw SourceError("Free Music Archive 曲目页返回 HTTP ${response.code}")
                }
                response.body?.string() ?: ""
            }
        } catch (e: Http.FetchError) {
            throw SourceError("Free Music Archive 解析失败：${e.message}", e)
        }

        if (track.coverUrl.isEmpty()) {
            // 曲目页才带封面；解析直链时顺手补上，下载流程随后会一起存下来
            val cover = extractCoverUrl(text)
            if (cover.isNotEmpty()) track.coverUrl = cover
        }

        return buildTarget(extractTrackInfo(text, track.sourceId))
    }
}
