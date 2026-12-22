package com.ruic.musicdock.sources

import com.ruic.musicdock.core.AudioTarget
import com.ruic.musicdock.core.Http
import com.ruic.musicdock.core.Track
import com.ruic.musicdock.core.asInt
import com.ruic.musicdock.core.asLong
import com.ruic.musicdock.core.asStr
import com.ruic.musicdock.core.forEachObject
import org.json.JSONArray

/**
 * 酷狗音乐：公开搜索接口 + 移动端播放地址。
 *
 * 酷狗对未登录用户的限制比网易云/酷我严格，很多曲目直接提示需要付费。
 * 这里只返回真正拿得到的地址，拿不到就明确告诉用户，不做无效重试。
 *
 * 对应上游：musicdock/sources/kugou.py
 */
class KugouSource : MusicSource() {

    override val key = "kugou"
    override val name = "酷狗音乐"
    override val short = "酷狗"
    override val accent = "#4a90e2"

    /** 上游默认关闭：直链受限，开了会让用户以为「搜到就能下」 */
    override val defaultEnabled = false
    override val supportsLossless = true
    override val note = "搜索可用；未登录大多只能拿到免费曲目，付费曲会明确提示"
    override val homepage = "https://www.kugou.com"

    private companion object {
        const val SEARCH = "https://songsearch.kugou.com/song_search_v2"
        const val PLAY = "http://m.kugou.com/app/i/getSongInfo.php"
    }

    override suspend fun search(keyword: String, limit: Int): List<Track> {
        val text = Http.fetch(
            method = "GET",
            url = SEARCH,
            params = mapOf(
                "keyword" to keyword,
                "page" to "1",
                "pagesize" to limit.toString(),
                "platform" to "WebFilter",
                "userid" to "-1",
                "clientver" to "2000",
                "iscorrection" to "1",
                "privilege_filter" to "0",
                "filter" to "10",
                "token" to "",
                "appid" to "1014",
                "signature" to "",
            ),
        ).use { response ->
            if (response.code >= 400) {
                throw SourceError("酷狗搜索失败（HTTP ${response.code}）")
            }
            response.body?.string() ?: ""
        }

        val payload = try {
            Http.parseJson(text)
        } catch (e: Http.FetchError) {
            throw SourceError("酷狗返回了无法解析的数据：${e.message}", e)
        }

        val items = Http.dig(payload, "data", "lists") as? JSONArray ?: return emptyList()
        val tracks = mutableListOf<Track>()

        items.forEachObject { item ->
            val fileHash = item.opt("FileHash").asStr()
                .ifEmpty { item.opt("EMixSongID").asStr() }
            if (fileHash.isEmpty()) return@forEachObject

            val hasSq = item.opt("SQFileHash").asStr().isNotEmpty() ||
                item.opt("SQPrivilege").asInt() >= 5
            val hasHq = item.opt("HQFileHash").asStr().isNotEmpty() ||
                item.opt("HQPrivilege").asInt() >= 5

            val qualities = when {
                hasSq -> listOf("flac", "320k", "128k")
                hasHq -> listOf("320k", "128k")
                else -> listOf("128k")
            }

            var image = item.opt("Image").asStr()
            if (image.startsWith("//")) image = "https:$image"

            tracks.add(
                Track(
                    source = key,
                    sourceId = fileHash,
                    title = item.opt("SongName").asStr().ifEmpty { "未知曲目" },
                    artists = listOf(item.opt("SingerName").asStr().ifEmpty { "未知艺术家" }),
                    album = item.opt("AlbumName").asStr(),
                    duration = item.opt("Duration").asInt(),
                    coverUrl = image,
                    qualities = qualities,
                    extra = mapOf(
                        "hash" to fileHash,
                        "album_id" to item.opt("AlbumID"),
                        "sq_hash" to item.opt("SQFileHash"),
                        "hq_hash" to item.opt("HQFileHash"),
                    ),
                )
            )
        }
        return tracks
    }

    override suspend fun resolve(track: Track, preferLossless: Boolean): AudioTarget {
        val payload = try {
            val text = Http.fetch(
                method = "GET",
                url = PLAY,
                params = mapOf("cmd" to "playInfo", "hash" to track.sourceId),
                headers = mapOf("Referer" to "https://m.kugou.com/"),
            ).use { it.body?.string() ?: "" }
            Http.parseJson(text)
        } catch (e: Http.FetchError) {
            throw SourceError("酷狗解析失败：${e.message}", e)
        }

        val url = Http.dig(payload, "url").asStr()
        if (!url.startsWith("http")) {
            val reason = Http.dig(payload, "error").asStr()
                .ifEmpty { "该曲目没有公开播放地址（可能需要会员）" }
            throw SourceError("酷狗音乐：$reason")
        }

        val ext = Http.dig(payload, "extName").asStr().ifEmpty { "mp3" }.lowercase()
        val bitrate = Http.dig(payload, "bitRate").asInt()

        return AudioTarget(
            url = url,
            ext = ext,
            bitrate = bitrate,
            quality = if (bitrate <= 128) "128k" else "320k",
            size = Http.dig(payload, "fileSize").asLong(),
            provider = "酷狗 · 移动端公开接口",
        )
    }
}
