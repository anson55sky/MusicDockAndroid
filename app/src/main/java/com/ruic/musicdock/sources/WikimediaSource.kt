package com.ruic.musicdock.sources

import com.ruic.musicdock.core.AudioTarget
import com.ruic.musicdock.core.Http
import com.ruic.musicdock.core.Quality
import com.ruic.musicdock.core.TextUtils
import com.ruic.musicdock.core.Track
import com.ruic.musicdock.core.asStr
import org.json.JSONObject

/**
 * 维基共享资源：公有领域 / CC 授权的音频，全部直链，无需登录。
 *
 * 对应上游：musicdock/sources/wikimedia.py
 */
class WikimediaSource : MusicSource() {

    override val key = "wikimedia"
    override val name = "维基共享资源"
    override val short = "Wikimedia"
    override val accent = "#6b7d8f"
    override val defaultEnabled = true
    override val supportsLossless = true
    override val note = "公有领域与 CC 授权音频，含 FLAC/OGG 原文件"
    override val homepage = "https://commons.wikimedia.org"

    private companion object {
        const val API = "https://commons.wikimedia.org/w/api.php"
        val AUDIO_EXTS = setOf("flac", "wav", "ogg", "mp3", "m4a", "aiff")
    }

    override suspend fun search(keyword: String, limit: Int): List<Track> {
        val payload = try {
            Http.fetchJson(
                method = "GET",
                url = API,
                params = mapOf(
                    "action" to "query",
                    "format" to "json",
                    "generator" to "search",
                    "gsrsearch" to "filetype:audio $keyword",
                    "gsrnamespace" to "6",
                    "gsrlimit" to limit.toString(),
                    "prop" to "imageinfo",
                    "iiprop" to "url|size|mime|extmetadata|dimensions",
                    "iiextmetadatafilter" to "Artist|LicenseShortName|ImageDescription",
                ),
            )
        } catch (e: Http.FetchError) {
            throw SourceError("维基共享资源搜索失败：${e.message}", e)
        }

        // 上游这里拿的是 dict，按 index 排序；Android 的 JSONObject 没有顺序保证，必须显式排
        val pagesObject = Http.dig(payload, "query", "pages") as? JSONObject ?: return emptyList()
        val pages = mutableListOf<JSONObject>()
        pagesObject.keys().forEach { pageKey ->
            pagesObject.optJSONObject(pageKey)?.let { pages.add(it) }
        }
        pages.sortBy { it.optInt("index", 999) }

        val tracks = mutableListOf<Track>()
        for (page in pages) {
            val info = (page.opt("imageinfo") as? org.json.JSONArray)?.optJSONObject(0) ?: continue
            val url = info.opt("url").asStr()
            val mime = info.opt("mime").asStr()
            if (!url.startsWith("http")) continue
            // 维基的 OGG 有时标成 application/ogg
            if (!(mime.startsWith("audio/") || mime == "application/ogg")) continue

            val urlPath = url.substringBefore('?')
            var ext = if ('.' in urlPath) {
                Quality.normalizeExt(urlPath.substringAfterLast('.'))
            } else {
                Quality.extFromMime(mime)
            }
            if (ext !in AUDIO_EXTS) ext = Quality.extFromMime(mime)

            var title = page.opt("title").asStr().ifEmpty { "未知音频" }
            title = title.removePrefix("File:")
            title = title.substringBeforeLast('.', title).replace('_', ' ')

            val meta = info.optJSONObject("extmetadata") ?: JSONObject()
            val artist = TextUtils.clean(
                Http.dig(meta, "Artist", "value").asStr(),
                "Wikimedia Commons",
            )
            val qualities = when {
                ext in setOf("flac", "wav", "aiff") -> listOf("flac", "320k")
                ext == "mp3" -> listOf("320k", "128k")
                else -> listOf("128k")
            }

            tracks.add(
                Track(
                    source = key,
                    sourceId = page.opt("pageid").asStr(),
                    title = TextUtils.clean(title, "未知音频"),
                    artists = listOf(artist),
                    album = "Wikimedia Commons",
                    duration = info.opt("duration").asStr().toDoubleOrNull()?.toInt() ?: 0,
                    coverUrl = "",
                    qualities = qualities,
                    extra = mapOf(
                        "url" to url,
                        "mime" to mime,
                        "license" to Http.dig(meta, "LicenseShortName", "value").asStr(),
                        "page" to "https://commons.wikimedia.org/?curid=${page.opt("pageid").asStr()}",
                    ),
                )
            )
        }
        return tracks
    }

    override suspend fun resolve(track: Track, preferLossless: Boolean): AudioTarget {
        val url = track.extra["url"]?.asStr() ?: ""
        if (!url.startsWith("http")) throw SourceError("维基共享资源没有可用直链")

        val urlPath = url.substringBefore('?')
        val ext = if ('.' in urlPath) {
            Quality.normalizeExt(urlPath.substringAfterLast('.'))
        } else {
            "ogg"
        }
        val quality = when {
            ext in setOf("flac", "wav", "aiff") -> "flac"
            ext == "mp3" -> "320k"
            else -> "128k"
        }
        val bitrate = when (quality) {
            "flac" -> 900
            "320k" -> 320
            else -> 128
        }

        return AudioTarget(
            url = url,
            ext = ext,
            bitrate = bitrate,
            quality = quality,
            provider = "维基共享资源 · 直链",
        )
    }
}
