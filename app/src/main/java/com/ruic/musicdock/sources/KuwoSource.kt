package com.ruic.musicdock.sources

import com.ruic.musicdock.core.AudioTarget
import com.ruic.musicdock.core.Http
import com.ruic.musicdock.core.LyricResult
import com.ruic.musicdock.core.Quality
import com.ruic.musicdock.core.TextUtils
import com.ruic.musicdock.core.Track
import com.ruic.musicdock.core.asInt
import com.ruic.musicdock.core.asStr
import com.ruic.musicdock.core.forEachObject
import org.json.JSONArray

/**
 * 酷我音乐：公开搜索与移动端播放地址。
 *
 * 酷我网页的搜索接口返回的是带单引号的伪 JSON，这里用宽松解析处理。
 * 播放地址由 mobi 接口给出，不需要登录；320K 通常可用，FLAC 视曲库而定。
 *
 * 对应上游：musicdock/sources/kuwo.py
 */
class KuwoSource : MusicSource() {

    override val key = "kuwo"
    override val name = "酷我音乐"
    override val short = "酷我"
    override val accent = "#f0a03c"
    override val defaultEnabled = true
    override val supportsLossless = false
    override val note = "320K 直连稳定，FLAC 视曲库；带歌词与歌单"
    override val homepage = "https://www.kuwo.cn"

    private companion object {
        const val SEARCH = "http://search.kuwo.cn/r.s"
        const val CONVERT = "http://mobi.kuwo.cn/mobi.s"
        const val LYRIC = "https://m.kuwo.cn/newh5/singles/songinfoandlrc"

        /** 酷我移动端要求的固定 source 参数 */
        const val SOURCE_APP = "kwplayer_ar_5.1.0.0_B_jiakong_vh.apk"

        private val U_ESCAPE = Regex("\\\\u([0-9a-fA-F]{4})")
    }

    /** 酷我接口偶尔返回字面量 \u0026 和 HTML 实体。 */
    private fun kuwoText(value: Any?): String {
        var text = value.asStr()
        text = U_ESCAPE.replace(text) { match ->
            val code = match.groupValues[1].toIntOrNull(16)
            if (code == null) match.value else String(Character.toChars(code))
        }
        text = text.replace("\\&", "&").replace("\\/", "/")
        return TextUtils.clean(text)
    }

    override suspend fun search(keyword: String, limit: Int): List<Track> {
        val text = Http.fetch(
            method = "GET",
            url = SEARCH,
            params = mapOf(
                "all" to keyword,
                "ft" to "music",
                "itemset" to "web_2013",
                "client" to "kt",
                "pn" to "0",
                "rn" to limit.toString(),
                "rformat" to "json",
                "encoding" to "utf8",
            ),
            headers = mapOf("Referer" to "http://www.kuwo.cn/"),
        ).use { response ->
            if (response.code >= 400) {
                throw SourceError("酷我搜索失败（HTTP ${response.code}）")
            }
            response.body?.string() ?: ""
        }

        val payload = try {
            Http.parseJson(text)
        } catch (e: Http.FetchError) {
            throw SourceError("酷我返回了无法解析的数据：${e.message}", e)
        }

        val items = (Http.dig(payload, "abslist") as? JSONArray)
            ?: (Http.dig(payload, "musiclist") as? JSONArray)
            ?: return emptyList()

        val tracks = mutableListOf<Track>()
        items.forEachObject { item ->
            val songId = (item.opt("DC_TARGETID").asStr().ifEmpty { item.opt("MUSICRID").asStr() })
                .replace("MUSIC_", "")
            if (songId.isEmpty()) return@forEachObject

            val formats = item.opt("FORMATS").asStr()
            val qualities = when {
                "FLAC" in formats.uppercase() -> listOf("flac", "320k", "128k")
                "MUS3" in formats || "MP3H" in formats || "MP3320" in formats ->
                    listOf("320k", "128k")
                else -> listOf("128k")
            }

            var pic = item.opt("web_albumpic_short").asStr()
                .ifEmpty { item.opt("PICPATH").asStr() }
            if (pic.isNotEmpty() && !pic.startsWith("http")) {
                pic = "https://img1.kuwo.cn/star/albumcover/" + pic.trimStart('/')
            }

            val title = kuwoText(item.opt("SONGNAME").asStr().ifEmpty { item.opt("NAME") })
                .ifEmpty { "未知曲目" }

            tracks.add(
                Track(
                    source = key,
                    sourceId = songId,
                    title = title,
                    artists = listOf(kuwoText(item.opt("ARTIST")).ifEmpty { "未知艺术家" }),
                    album = kuwoText(item.opt("ALBUM")),
                    duration = item.opt("DURATION").asInt(),
                    coverUrl = pic,
                    qualities = qualities,
                    extra = mapOf("formats" to formats, "rid" to songId),
                )
            )
        }
        return tracks
    }

    override suspend fun resolve(track: Track, preferLossless: Boolean): AudioTarget {
        val attempts = if (preferLossless) {
            listOf("2000kflac", "320kmp3")
        } else {
            listOf("320kmp3", "128kmp3")
        }

        var lastError = ""
        for (br in attempts) {
            try {
                val target = convert(track.sourceId, br)
                if (target != null) {
                    // 要无损却拿到非无损，继续试下一档
                    if (br == "2000kflac" && target.quality != "flac") continue
                    return target
                }
            } catch (e: Http.FetchError) {
                lastError = e.message ?: ""
                continue
            } catch (e: SourceError) {
                lastError = e.message ?: ""
                continue
            }
        }

        if (preferLossless) {
            // 有些曲目没有无损，退一步给 320K，而不是直接失败
            try {
                convert(track.sourceId, "320kmp3")?.let { return it }
            } catch (e: Http.FetchError) {
                lastError = e.message ?: ""
            } catch (e: SourceError) {
                lastError = e.message ?: ""
            }
        }

        throw SourceError(lastError.ifEmpty { "酷我暂时没有取到可播放的地址" })
    }

    private suspend fun convert(songId: String, br: String): AudioTarget? {
        val text = Http.fetch(
            method = "GET",
            url = CONVERT,
            params = mapOf(
                "f" to "web",
                "source" to SOURCE_APP,
                "type" to "convert_url_with_sign",
                "br" to br,
                "rid" to songId,
            ),
            headers = mapOf("User-Agent" to "okhttp/3.10.0"),
        ).use { response ->
            if (response.code >= 400) {
                throw SourceError("酷我解析失败（HTTP ${response.code}）")
            }
            response.body?.string() ?: ""
        }

        val payload = Http.parseJson(text)
        val data = Http.dig(payload, "data").asJsonObjectOrEmpty()
        val url = data.opt("url").asStr()
        if (!url.startsWith("http")) return null

        var fmt = data.opt("format").asStr().ifEmpty { "mp3" }.lowercase()
        var bitrate = data.opt("bitrate").asInt()

        // 酷我偶尔返回 mgg 这类容器标记，实际内容仍是 mp3；统一成可播放扩展名
        if (fmt !in setOf("mp3", "flac", "m4a", "aac", "ogg", "wav", "wma")) {
            fmt = if ("flac" in url.lowercase()) "flac" else "mp3"
        }
        if (bitrate > 1000) {
            bitrate = if (fmt == "mp3") 320 else 0
        }

        return AudioTarget(
            url = url,
            ext = fmt,
            bitrate = bitrate,
            quality = Quality.from(fmt, bitrate),
            provider = "酷我 · 移动端公开接口",
        )
    }

    override suspend fun lyrics(track: Track): LyricResult? {
        val data = try {
            val payload = Http.fetchJson(
                method = "GET",
                url = LYRIC,
                params = mapOf("musicId" to track.sourceId),
                headers = mapOf("Referer" to "https://m.kuwo.cn/yinyue/${track.sourceId}"),
            )
            Http.dig(payload, "data").asJsonObjectOrEmpty()
        } catch (e: Http.FetchError) {
            return null
        } catch (e: SourceError) {
            return null
        }

        val lines = data.opt("lrclist") as? JSONArray ?: return null
        if (lines.length() == 0) return null

        val rendered = mutableListOf<String>()
        for (i in 0 until lines.length()) {
            val line = lines.optJSONObject(i) ?: continue
            val seconds = line.opt("time").asStr().toDoubleOrNull() ?: 0.0
            val text = line.opt("line").asStr().trim()
            val minutes = (seconds / 60).toInt()
            val sec = seconds - minutes * 60
            rendered.add("[%02d:%05.2f]%s".format(minutes, sec, text))
        }

        val lrc = rendered.joinToString("\n")
        return if (lrc.isBlank()) null else LyricResult(lrc = lrc, source = "酷我音乐")
    }

    private fun Any?.asJsonObjectOrEmpty(): org.json.JSONObject =
        this as? org.json.JSONObject ?: org.json.JSONObject()
}
