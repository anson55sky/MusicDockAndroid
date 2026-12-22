package com.ruic.musicdock.sources

import com.ruic.musicdock.core.AudioTarget
import com.ruic.musicdock.core.Http
import com.ruic.musicdock.core.Track
import com.ruic.musicdock.core.asInt
import com.ruic.musicdock.core.asStr
import com.ruic.musicdock.core.forEachObject
import org.json.JSONArray

/**
 * Audius：去中心化免费音乐平台，公开 API，无需登录。
 *
 * 对应上游：musicdock/sources/audius.py
 */
class AudiusSource : MusicSource() {

    override val key = "audius"
    override val name = "Audius"
    override val short = "Audius"
    override val accent = "#7f5af0"
    override val defaultEnabled = true
    override val supportsLossless = false
    override val note = "免费独立音乐，公开 API；下载为平台提供的 MP3 流"
    override val homepage = "https://audius.co"

    private companion object {
        const val API = "https://api.audius.co/v1"
        const val APP = "MusicDock"
    }

    override suspend fun search(keyword: String, limit: Int): List<Track> {
        val payload = try {
            Http.fetchJson(
                method = "GET",
                url = "$API/tracks/search",
                params = mapOf(
                    "query" to keyword,
                    "limit" to limit.toString(),
                    "app_name" to APP,
                ),
            )
        } catch (e: Http.FetchError) {
            throw SourceError("Audius 搜索失败：${e.message}", e)
        }

        val rows = Http.dig(payload, "data") as? JSONArray ?: return emptyList()
        val tracks = mutableListOf<Track>()

        rows.forEachObject { item ->
            val id = item.opt("id").asStr()
            if (id.isEmpty()) return@forEachObject
            if (item.opt("is_streamable") == false) return@forEachObject

            val artwork = item.optJSONObject("artwork")
            val cover = artwork?.opt("480x480").asStr()
                .ifEmpty { artwork?.opt("1000x1000").asStr() }
                .ifEmpty { artwork?.opt("150x150").asStr() }

            tracks.add(
                Track(
                    source = key,
                    sourceId = id,
                    title = item.opt("title").asStr().ifEmpty { "未知曲目" },
                    artists = listOf(
                        Http.dig(item, "user", "name").asStr().ifEmpty { "Audius 音乐人" }
                    ),
                    album = item.opt("genre").asStr().ifEmpty { "Audius" },
                    duration = item.opt("duration").asInt(),
                    coverUrl = cover,
                    qualities = listOf("320k", "128k"),
                    extra = mapOf("permalink" to item.opt("permalink")),
                )
            )
        }
        return tracks
    }

    override suspend fun resolve(track: Track, preferLossless: Boolean): AudioTarget =
        AudioTarget(
            url = "$API/tracks/${track.sourceId}/stream?app_name=$APP",
            ext = "mp3",
            bitrate = 320,
            quality = "320k",
            provider = "Audius · 公开流",
        )
}
