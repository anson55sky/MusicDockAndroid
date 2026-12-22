package com.ruic.musicdock.sources

import com.ruic.musicdock.core.AudioTarget
import com.ruic.musicdock.core.Http
import com.ruic.musicdock.core.LyricResult
import com.ruic.musicdock.core.Quality
import com.ruic.musicdock.core.Track
import com.ruic.musicdock.core.asInt
import com.ruic.musicdock.core.asLong
import com.ruic.musicdock.core.asStr
import com.ruic.musicdock.core.forEachObject
import com.ruic.musicdock.core.stringOr
import org.json.JSONArray

/**
 * 网易云音乐：官方公开搜索/歌词接口 + 无损镜像增强。
 *
 * 下载优先级：
 * 1. 公开聚合镜像的 FLAC（无需登录）
 * 2. 官方播放地址接口的 320K MP3
 * 3. 官方外链播放地址的 128K MP3
 *
 * 对应上游：musicdock/sources/netease.py
 */
class NeteaseSource : MusicSource() {

    override val key = "netease"
    override val name = "网易云音乐"
    override val short = "网易云"
    override val accent = "#e05252"
    override val defaultEnabled = true
    override val supportsLossless = true
    override val note = "支持无损 FLAC（公开镜像）与 320K；歌词、歌单齐全"
    override val homepage = "https://music.163.com"

    private companion object {
        const val SEARCH_API = "https://music.163.com/api/cloudsearch/pc"
        const val PLAYER_API = "https://music.163.com/api/song/enhance/player/url/v1"
        const val LYRIC_API = "https://music.163.com/api/song/lyric"
        const val OUTER = "https://music.163.com/song/media/outer/url?id="
        val HEADERS = mapOf("Referer" to "https://music.163.com/")
    }

    override suspend fun search(keyword: String, limit: Int): List<Track> {
        val text = Http.fetch(
            method = "POST",
            url = SEARCH_API,
            headers = HEADERS,
            form = mapOf(
                "s" to keyword,
                "type" to "1",
                "limit" to limit.toString(),
                "offset" to "0",
            ),
        ).use { response ->
            if (response.code >= 400) {
                throw SourceError("网易云搜索失败（HTTP ${response.code}）")
            }
            response.body?.string() ?: ""
        }

        val payload = try {
            Http.parseJson(text)
        } catch (e: Http.FetchError) {
            throw SourceError("网易云返回了无法解析的数据：${e.message}", e)
        }

        val songs = Http.dig(payload, "result", "songs") as? JSONArray ?: return emptyList()
        val tracks = mutableListOf<Track>()

        songs.forEachObject { song ->
            val rawId = song.opt("id")
            val songId = rawId.asStr()
            if (songId.isEmpty() || songId == "0") return@forEachObject

            val artists = mutableListOf<String>()
            (song.opt("ar") as? JSONArray)?.forEachObject { artist ->
                val artistName = artist.stringOr("name")
                if (artistName.isNotEmpty()) artists.add(artistName)
            }

            val album = song.optJSONObject("al")
            var cover = album?.stringOr("picUrl") ?: ""
            if (cover.isNotEmpty() && "?" !in cover) cover += "?param=240y240"

            val maxbr = Http.dig(song, "privilege", "maxbr").asInt()
            val qualities = when {
                maxbr >= 999_000 -> listOf("flac", "320k", "128k")
                maxbr >= 320_000 -> listOf("320k", "128k")
                else -> listOf("128k")
            }

            val duration = ((song.opt("dt").asLong()) / 1000L).toInt()

            tracks.add(
                Track(
                    source = key,
                    sourceId = songId,
                    title = song.stringOr("name", "未知曲目"),
                    artists = artists,
                    album = album?.stringOr("name") ?: "",
                    duration = duration,
                    coverUrl = cover,
                    qualities = qualities,
                    extra = mapOf("fee" to song.opt("fee"), "maxbr" to maxbr),
                )
            )
        }
        return tracks
    }

    override suspend fun resolve(track: Track, preferLossless: Boolean): AudioTarget {
        if (preferLossless && Mirrors.available()) {
            Mirrors.resolveNeteaseLossless(track.sourceId)?.let { return it }
        }

        // 官方播放地址：未登录一般给到 320K
        try {
            val payload = Http.fetchJson(
                method = "POST",
                url = PLAYER_API,
                params = mapOf(
                    "ids" to "[${track.sourceId}]",
                    "level" to "exhigh",
                    "encodeType" to "mp3",
                ),
                headers = HEADERS,
                form = mapOf(
                    "ids" to "[${track.sourceId}]",
                    "level" to "exhigh",
                    "encodeType" to "mp3",
                ),
            )
            val item = Http.dig(payload, "data", 0)
            val url = Http.dig(item, "url").asStr()
            if (url.startsWith("http")) {
                val bitrateKbps = Http.dig(item, "br").asInt() / 1000
                return AudioTarget(
                    url = url,
                    ext = "mp3",
                    bitrate = bitrateKbps,
                    quality = Quality.normalize(bitrateKbps),
                    size = Http.dig(item, "size").asLong(),
                    provider = "网易云 · 官方播放地址",
                )
            }
        } catch (e: Http.FetchError) {
            // 落到外链兜底
        }

        // 最后兜底：官方外链播放地址（128K，公开可访问）
        val outer = "$OUTER${track.sourceId}.mp3"
        try {
            val info = Http.probeAudio(outer, headers = HEADERS)
            if (info["ok"] == true) {
                return AudioTarget(
                    url = outer,
                    ext = "mp3",
                    bitrate = 128,
                    quality = "128k",
                    size = (info["size"] as? Number)?.toLong() ?: 0L,
                    provider = "网易云 · 外链播放地址",
                )
            }
        } catch (e: Exception) {
            // 忽略，走统一报错
        }

        throw SourceError("这首在网易云暂时没有可公开访问的音频（可能需要会员）")
    }

    override suspend fun lyrics(track: Track): LyricResult? {
        val payload = try {
            Http.fetchJson(
                method = "GET",
                url = LYRIC_API,
                params = mapOf(
                    "id" to track.sourceId,
                    "lv" to "1",
                    "kv" to "1",
                    "tv" to "-1",
                ),
                headers = HEADERS,
            )
        } catch (e: Http.FetchError) {
            return null
        }

        val lrc = Http.dig(payload, "lrc", "lyric").asStr().replace("\r", "")
        val translated = Http.dig(payload, "tlyric", "lyric").asStr().replace("\r", "")
        if (lrc.isEmpty()) return null
        return LyricResult(lrc = lrc, translated = translated, source = "网易云音乐")
    }
}
