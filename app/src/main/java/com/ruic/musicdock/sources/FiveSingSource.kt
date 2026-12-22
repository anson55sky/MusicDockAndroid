package com.ruic.musicdock.sources

import com.ruic.musicdock.core.AudioTarget
import com.ruic.musicdock.core.Http
import com.ruic.musicdock.core.LyricResult
import com.ruic.musicdock.core.Quality
import com.ruic.musicdock.core.TextUtils
import com.ruic.musicdock.core.Track
import com.ruic.musicdock.core.asInt
import com.ruic.musicdock.core.asStr
import org.json.JSONArray
import org.json.JSONObject

/**
 * 5sing（中国原创音乐基地）：原创、翻唱与伴奏。
 *
 * 搜索结果的 `typeEname` 决定取地址时用哪个类型（yc 原创 / fc 翻唱 / bz 伴奏），
 * 下载地址接口会同时给出 sq/hq/lq 三档，取最高的一档。
 *
 * 对应上游：musicdock/sources/fivesing.py
 */
class FiveSingSource : MusicSource() {

    override val key = "5sing"
    override val name = "5sing 原创音乐"
    override val short = "5sing"
    override val accent = "#8d6bd8"
    override val defaultEnabled = true
    override val supportsLossless = false
    override val note = "原创/翻唱/伴奏，无需登录；音质以 UP 主上传为准"
    override val homepage = "https://5sing.kugou.com"

    private companion object {
        const val SEARCH = "http://search.5sing.kugou.com/home/json"
        const val URL_API = "http://mobileapi.5sing.kugou.com/song/getSongUrl"
        const val INFO = "http://mobileapi.5sing.kugou.com/song/newget"

        /** 按优先级排列；key 去掉末三位就是 ext/size 字段前缀（squrl → sqext/sqsize） */
        val URL_KEYS = listOf("squrl", "hqurl", "lqurl")
    }

    override suspend fun search(keyword: String, limit: Int): List<Track> {
        val text = Http.fetch(
            method = "GET",
            url = SEARCH,
            params = mapOf(
                "keyword" to keyword,
                "sort" to "1",
                "page" to "1",
                "filter" to "0",
                "type" to "0",
            ),
            headers = mapOf("Referer" to "http://5sing.kugou.com/"),
        ).use { response ->
            if (response.code >= 400) {
                throw SourceError("5sing 搜索失败（HTTP ${response.code}）")
            }
            response.body?.string() ?: ""
        }

        val payload = try {
            Http.parseJson(text)
        } catch (e: Http.FetchError) {
            throw SourceError("5sing 返回了无法解析的数据：${e.message}", e)
        }

        val items = Http.dig(payload, "list") as? JSONArray ?: return emptyList()
        val tracks = mutableListOf<Track>()

        for (i in 0 until minOf(items.length(), limit)) {
            val item = items.optJSONObject(i) ?: continue
            val songId = item.opt("songId").asStr()
            if (songId.isEmpty()) continue

            val songType = item.opt("typeEname").asStr().ifEmpty { "yc" }
            val ext = item.opt("ext").asStr().ifEmpty { "mp3" }.lowercase()
            val qualities = if (ext in setOf("mp3", "flac", "wav")) {
                listOf("320k", "128k")
            } else {
                listOf("128k")
            }

            tracks.add(
                Track(
                    source = key,
                    sourceId = "$songId:$songType",
                    title = TextUtils.clean(item.opt("songName").asStr()),
                    artists = listOf(
                        TextUtils.clean(item.opt("singer").asStr(), "未知歌手")
                    ),
                    album = TextUtils.clean(item.opt("typeName").asStr(), ""),
                    duration = 0,
                    coverUrl = "",
                    qualities = qualities,
                    extra = mapOf(
                        "song_id" to songId,
                        "song_type" to songType,
                        "type_name" to item.opt("typeName"),
                    ),
                )
            )
        }
        return tracks
    }

    override suspend fun resolve(track: Track, preferLossless: Boolean): AudioTarget {
        val songId = track.extra["song_id"]?.toString()
            ?: track.sourceId.substringBefore(':')
        val songType = track.extra["song_type"]?.toString() ?: "yc"

        val payload = try {
            val text = Http.fetch(
                method = "GET",
                url = URL_API,
                params = mapOf("songid" to songId, "songtype" to songType),
            ).use { it.body?.string() ?: "" }
            Http.parseJson(text)
        } catch (e: Http.FetchError) {
            throw SourceError("5sing 解析失败：${e.message}", e)
        }

        val data = Http.dig(payload, "data") as? JSONObject
            ?: throw SourceError("5sing 没有返回可用的下载地址")

        for (key in URL_KEYS) {
            val url = data.opt(key).asStr().ifEmpty { data.opt("${key}_backup").asStr() }
            if (!url.startsWith("http")) continue

            val prefix = key.dropLast(3) // "squrl" → "sq"
            val ext = data.opt("${prefix}ext").asStr()
                .ifEmpty { url.substringAfterLast('.', "mp3") }
                .lowercase()
            val bitrate = if (key == "lqurl") 128 else 320

            return AudioTarget(
                url = url,
                ext = ext,
                bitrate = bitrate,
                quality = Quality.from(ext, bitrate),
                size = data.opt("${prefix}size").asInt().toLong(),
                provider = "5sing · 公开接口",
            )
        }
        throw SourceError("5sing 这首没有公开下载地址")
    }

    override suspend fun lyrics(track: Track): LyricResult? {
        val songId = track.extra["song_id"]?.toString()
            ?: track.sourceId.substringBefore(':')
        val songType = track.extra["song_type"]?.toString() ?: "yc"

        val lrc = try {
            val text = Http.fetch(
                method = "GET",
                url = INFO,
                params = mapOf(
                    "songid" to songId,
                    "songtype" to songType,
                    "songfields" to "",
                    "userfields" to "",
                ),
            ).use { it.body?.string() ?: "" }
            Http.dig(Http.parseJson(text), "data", "dynamicWords").asStr()
                .replace("\r", "")
        } catch (e: Http.FetchError) {
            return null
        }

        return if (lrc.isBlank()) null else LyricResult(lrc = lrc, source = "5sing")
    }
}
