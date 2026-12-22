package com.ruic.musicdock.sources

import com.ruic.musicdock.core.AudioTarget
import com.ruic.musicdock.core.Http
import com.ruic.musicdock.core.Track
import com.ruic.musicdock.core.asInt
import com.ruic.musicdock.core.asStr
import org.json.JSONArray

/**
 * ccMixter：以 CC 授权为主的混音/采样社区，提供 MP3 与 FLAC 直链。
 *
 * 注意：站内素材多为「署名-非商业」授权，下载后请遵守对应许可。
 *
 * 对应上游：musicdock/sources/ccmixter.py
 */
class CCMixterSource : MusicSource() {

    override val key = "ccmixter"
    override val name = "ccMixter"
    override val short = "ccMixter"
    override val accent = "#2aa889"
    override val defaultEnabled = true
    override val supportsLossless = true
    override val note = "CC 授权音乐，含 FLAC 直链；注意每首曲目的许可条款"
    override val homepage = "https://ccmixter.org"

    private companion object {
        const val API = "https://ccmixter.org/api/query"
        val ALLOWED_EXTS = setOf("mp3", "flac", "ogg", "wav", "m4a")
    }

    override suspend fun search(keyword: String, limit: Int): List<Track> {
        val payload = try {
            Http.fetchJson(
                method = "GET",
                url = API,
                params = mapOf("f" to "json", "search" to keyword, "limit" to limit.toString()),
            )
        } catch (e: Http.FetchError) {
            throw SourceError("ccMixter 搜索失败：${e.message}", e)
        }

        val rows = payload as? JSONArray ?: return emptyList()
        val tracks = mutableListOf<Track>()

        for (i in 0 until rows.length()) {
            val item = rows.optJSONObject(i) ?: continue
            val files = pickFiles(item.opt("files") as? JSONArray ?: JSONArray())
            if (files.isEmpty()) continue

            val hasFlac = files.any { it["ext"] == "flac" }
            val first = files.first()

            tracks.add(
                Track(
                    source = key,
                    sourceId = item.opt("upload_id").asStr(),
                    title = item.opt("upload_name").asStr().ifEmpty { "未知曲目" },
                    artists = listOf(item.opt("user_name").asStr().ifEmpty { "ccMixter" }),
                    album = "ccMixter",
                    duration = first["duration"] as? Int ?: 0,
                    coverUrl = "",
                    qualities = if (hasFlac) listOf("flac", "320k") else listOf("320k"),
                    extra = mapOf(
                        "files" to files,
                        "license" to item.opt("license_name").asStr(),
                        "page" to item.opt("file_page_url").asStr(),
                    ),
                )
            )
        }
        return tracks
    }

    override suspend fun resolve(track: Track, preferLossless: Boolean): AudioTarget {
        @Suppress("UNCHECKED_CAST")
        val files = track.extra["files"] as? List<Map<String, Any?>> ?: emptyList()

        var chosen: Map<String, Any?>? = null
        if (preferLossless) {
            chosen = files.firstOrNull { it["ext"] == "flac" }
        }
        if (chosen == null) {
            chosen = files.firstOrNull { it["ext"] == "mp3" }
        }
        if (chosen == null) chosen = files.firstOrNull()
        if (chosen == null) throw SourceError("ccMixter 这首没有可下载文件")

        val ext = chosen["ext"]?.toString() ?: "mp3"
        val url = chosen["url"]?.toString() ?: ""

        return AudioTarget(
            url = url,
            ext = ext,
            bitrate = if (ext == "flac") 900 else 320,
            quality = if (ext == "flac") "flac" else "320k",
            size = (chosen["size"] as? Number)?.toLong() ?: 0L,
            provider = "ccMixter · 直链",
            headers = mapOf("Referer" to "https://ccmixter.org/"),
        )
    }

    private fun pickFiles(rawFiles: JSONArray): List<Map<String, Any?>> {
        val files = mutableListOf<Map<String, Any?>>()
        for (i in 0 until rawFiles.length()) {
            val item = rawFiles.optJSONObject(i) ?: continue
            val url = item.opt("download_url").asStr()

            var ext = item.optJSONObject("file_format_info")?.opt("default-ext").asStr().lowercase()
            if (ext.isEmpty()) {
                ext = item.opt("file_name").asStr().substringAfterLast('.', "").lowercase()
            }
            if (!url.startsWith("http") || ext !in ALLOWED_EXTS) continue

            files.add(
                linkedMapOf(
                    "url" to url,
                    "ext" to ext,
                    "name" to item.opt("file_name").asStr(),
                    "size" to item.opt("file_rawsize").asInt(),
                    "duration" to Http.parseDuration(
                        item.optJSONObject("file_format_info")?.opt("ps")
                    ),
                )
            )
        }
        // flac 排前面，方便 resolve 时直接取
        files.sortBy { if (it["ext"] == "flac") 0 else 1 }
        return files
    }
}
