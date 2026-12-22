package com.ruic.musicdock.sources

import com.ruic.musicdock.core.AudioTarget
import com.ruic.musicdock.core.Http
import com.ruic.musicdock.core.TextUtils
import com.ruic.musicdock.core.Track
import com.ruic.musicdock.core.asStr
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import kotlin.random.Random

/**
 * Jamendo：以 CC 授权为主的独立音乐平台。
 *
 * 上游走的是 Jamendo 站点自己的公开接口：搜索 `/api/search`、取流 `/api/tracks`，
 * 两者只要带一个按路径现算的 `x-jam-call` 签名就能用，不需要注册开发者账号。
 *
 * 平台对外提供的是 128–160kbps 的 VBR 流，不是无损；下载完成前仍会走
 * 下载管理器的完整文件校验，不会把试听片段收进曲库。
 *
 * 对应上游：musicdock/sources/jamendo.py
 */
class JamendoSource : MusicSource() {

    override val key = "jamendo"
    override val name = "Jamendo"
    override val short = "Jamendo"
    override val accent = "#f5a524"
    override val defaultEnabled = true
    override val supportsLossless = false
    override val note = "CC 授权独立音乐，无需 client_id；免费流约 128–160kbps，可下载整首"
    override val homepage = HOMEPAGE

    private companion object {
        const val API = "https://www.jamendo.com/api"
        const val HOMEPAGE = "https://www.jamendo.com"

        val HEADERS = mapOf(
            "referer" to "https://www.jamendo.com/search",
            "x-jam-version" to "4rkl5f",
            "x-requested-with" to "XMLHttpRequest",
            "accept" to "application/json, text/plain, */*",
        )

        /** 站点按音流格式给的档位：mp32 是平台最常用的免费流，其余为回落项。 */
        val STREAM_ORDER = listOf(
            "download" to "mp3",
            "stream" to "mp32",
            "stream" to "mp3",
            "download" to "ogg",
            "stream" to "ogg",
        )

        val COVER_SIZES = listOf("size600", "size400", "size300", "size200", "size175", "size150")
    }

    /** 站点接口要求的 x-jam-call：sha1(路径 + 随机数)*随机数~。 */
    private fun callToken(path: String): String {
        val nonce = Random.nextDouble().toString()
        val digest = MessageDigest.getInstance("SHA-1")
            .digest((path + nonce).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return "\$$digest*$nonce~"
    }

    private fun headersFor(path: String): Map<String, String> =
        LinkedHashMap(HEADERS).apply { put("x-jam-call", callToken(path)) }

    /** 封面按 big → small 的顺序取最大可用尺寸。 */
    private fun coverUrl(item: JSONObject): String {
        val cover = item.optJSONObject("cover") ?: return ""
        for (group in listOf("big", "small")) {
            val sizes = cover.optJSONObject(group) ?: continue
            for (size in COVER_SIZES) {
                val url = sizes.opt(size).asStr()
                if (url.isNotEmpty()) return url
            }
        }
        return ""
    }

    /** 从 /api/tracks 的返回里挑一条可下载音流。 */
    private fun pickStream(payload: Any?): Map<String, Any?>? {
        val item = when {
            payload is JSONArray && payload.length() > 0 -> payload.optJSONObject(0)
            payload is JSONObject -> payload
            else -> null
        } ?: return null

        for ((kind, key) in STREAM_ORDER) {
            val block = item.optJSONObject(kind) ?: continue
            val url = block.opt(key).asStr()
            if (!url.startsWith("http")) continue

            val ext = if (key == "ogg") "ogg" else "mp3"
            return linkedMapOf(
                "url" to url,
                "ext" to ext,
                // 平台的免费 MP3 流实测约 150kbps VBR，按现有四档归到 128K。
                "quality" to "128k",
                "bitrate" to if (ext == "mp3") 160 else 96,
                "is_download" to (kind == "download"),
            )
        }
        return null
    }

    override suspend fun search(keyword: String, limit: Int): List<Track> {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) return emptyList()

        val payload = try {
            Http.fetchJson(
                method = "GET",
                url = "$API/search",
                params = mapOf(
                    "query" to trimmed,
                    "type" to "track",
                    "limit" to limit.toString(),
                    "identities" to "www",
                    "offset" to "0",
                ),
                headers = headersFor("/api/search"),
            )
        } catch (e: Http.FetchError) {
            throw SourceError("Jamendo 搜索失败：${e.message}", e)
        }

        val rows = payload as? JSONArray ?: return emptyList()
        val tracks = mutableListOf<Track>()

        for (i in 0 until minOf(rows.length(), limit)) {
            val item = rows.optJSONObject(i) ?: continue
            val id = item.opt("id").asStr()
            if (id.isEmpty()) continue

            tracks.add(
                Track(
                    source = key,
                    sourceId = id,
                    title = TextUtils.clean(item.opt("name").asStr(), "未知曲目"),
                    artists = listOf(
                        TextUtils.clean(
                            item.optJSONObject("artist")?.opt("name").asStr(),
                            "Jamendo 音乐人",
                        )
                    ),
                    album = TextUtils.clean(
                        item.optJSONObject("album")?.opt("name").asStr(), ""
                    ),
                    duration = Http.parseDuration(item.opt("duration")),
                    coverUrl = coverUrl(item),
                    qualities = listOf("128k"),
                    extra = mapOf(
                        "license" to item.opt("licenseCC").asStr(),
                        "page" to "$HOMEPAGE/track/$id",
                    ),
                )
            )
        }
        return tracks
    }

    override suspend fun resolve(track: Track, preferLossless: Boolean): AudioTarget {
        val payload = try {
            Http.fetchJson(
                method = "GET",
                url = "$API/tracks",
                params = mapOf("id[]" to track.sourceId),
                headers = headersFor("/api/tracks"),
            )
        } catch (e: Http.FetchError) {
            throw SourceError("Jamendo 取流失败：${e.message}", e)
        }

        val stream = pickStream(payload)
            ?: throw SourceError("Jamendo 这首没有公开可下载的音流")

        return AudioTarget(
            url = stream["url"]?.toString() ?: "",
            ext = stream["ext"]?.toString() ?: "mp3",
            bitrate = (stream["bitrate"] as? Number)?.toInt() ?: 160,
            quality = stream["quality"]?.toString() ?: "128k",
            provider = "Jamendo · 公开下载流",
            headers = mapOf("Referer" to "$HOMEPAGE/"),
        )
    }
}
