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
import org.json.JSONObject

/**
 * QQ 音乐：公开搜索接口 + vkey 播放地址。
 *
 * 没有登录态时，vkey 只对部分免费曲目返回地址；付费/会员曲目会明确报错，
 * 不会伪装成「下载失败」。搜索与歌词始终可用。
 *
 * 对应上游：musicdock/sources/qq.py
 */
class QQSource : MusicSource() {

    override val key = "qq"
    override val name = "QQ 音乐"
    override val short = "QQ"
    override val accent = "#3ba55d"

    /** 上游默认关闭：直链受限 */
    override val defaultEnabled = false
    override val supportsLossless = true
    override val note = "搜索/歌词可用；未登录仅部分免费曲目能取到直链"
    override val homepage = "https://y.qq.com"

    private companion object {
        const val SEARCH = "https://c.y.qq.com/soso/fcgi-bin/client_search_cp"
        const val VKEY = "https://u.y.qq.com/cgi-bin/musicu.fcg"
        const val LYRIC = "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg"
        val HEADERS = mapOf("Referer" to "https://y.qq.com/")
    }

    override suspend fun search(keyword: String, limit: Int): List<Track> {
        val text = Http.fetch(
            method = "GET",
            url = SEARCH,
            params = mapOf(
                "p" to "1",
                "n" to limit.toString(),
                "w" to keyword,
                "format" to "json",
                "cr" to "1",
            ),
            headers = HEADERS,
        ).use { response ->
            if (response.code >= 400) {
                throw SourceError("QQ 音乐搜索失败（HTTP ${response.code}）")
            }
            response.body?.string() ?: ""
        }

        val payload = try {
            Http.parseJson(text)
        } catch (e: Http.FetchError) {
            throw SourceError("QQ 音乐返回了无法解析的数据：${e.message}", e)
        }

        val songs = Http.dig(payload, "data", "song", "list") as? JSONArray
            ?: return emptyList()
        val tracks = mutableListOf<Track>()

        songs.forEachObject { song ->
            val mid = song.opt("songmid").asStr()
            if (mid.isEmpty()) return@forEachObject

            val singers = mutableListOf<String>()
            (song.opt("singer") as? JSONArray)?.forEachObject { singer ->
                val singerName = singer.opt("name").asStr()
                if (singerName.isNotEmpty()) singers.add(singerName)
            }

            val albumMid = song.opt("albummid").asStr()
            val size320 = song.opt("size320").asInt()
            val sizeLossless = song.opt("sizeflac").asInt() + song.opt("sizehires").asInt()

            val qualities = when {
                sizeLossless > 0 -> listOf("flac", "320k", "128k")
                size320 > 0 -> listOf("320k", "128k")
                else -> listOf("128k")
            }

            tracks.add(
                Track(
                    source = key,
                    sourceId = mid,
                    title = song.opt("songname").asStr()
                        .ifEmpty { song.opt("title").asStr() }
                        .ifEmpty { "未知曲目" },
                    artists = singers,
                    album = song.opt("albumname").asStr(),
                    duration = song.opt("interval").asInt(),
                    coverUrl = if (albumMid.isNotEmpty()) {
                        "https://y.gtimg.cn/music/photo_new/T002R300x300M000$albumMid.jpg"
                    } else {
                        ""
                    },
                    qualities = qualities,
                    extra = mapOf("mid" to mid, "album_mid" to albumMid),
                )
            )
        }
        return tracks
    }

    override suspend fun resolve(track: Track, preferLossless: Boolean): AudioTarget {
        val mid = track.extra["mid"]?.toString() ?: track.sourceId

        // (文件名, 扩展名, 码率)
        val candidates = mutableListOf<Triple<String, String, Int>>()
        if (preferLossless) {
            candidates.add(Triple("F000$mid$mid.flac", "flac", 900))
        }
        candidates.add(Triple("M800$mid$mid.mp3", "mp3", 320))
        candidates.add(Triple("M500$mid$mid.mp3", "mp3", 128))

        for ((filename, ext, bitrate) in candidates) {
            val target = vkey(mid, filename, ext, bitrate)
            if (target != null) return target
        }
        throw SourceError("QQ 音乐：需要会员或该曲目未开放公开播放")
    }

    private suspend fun vkey(
        mid: String,
        filename: String,
        ext: String,
        bitrate: Int,
    ): AudioTarget? {
        val payload = JSONObject().apply {
            put(
                "req_0", JSONObject().apply {
                    put("module", "vkey.GetVkeyServer")
                    put("method", "CgiGetVkey")
                    put(
                        "param", JSONObject().apply {
                            put("guid", "10000")
                            put("songmid", JSONArray().put(mid))
                            put("songtype", JSONArray().put(0))
                            put("uin", "0")
                            put("loginflag", 1)
                            put("platform", "20")
                            put("filename", JSONArray().put(filename))
                        }
                    )
                }
            )
        }

        val data = try {
            val text = Http.fetch(
                method = "GET",
                url = VKEY,
                params = mapOf("format" to "json", "data" to payload.toString()),
                headers = HEADERS,
            ).use { it.body?.string() ?: "" }
            Http.parseJson(text)
        } catch (e: Http.FetchError) {
            return null
        }

        var purl = Http.dig(data, "req_0", "data", "midurlinfo", 0, "purl").asStr()
        if (purl.isNotEmpty() && !purl.startsWith("http://") && !purl.startsWith("https://")) {
            val sip = Http.dig(data, "req_0", "data", "sip", 0).asStr()
            purl = sip.trimEnd('/') + "/" + purl.trimStart('/')
        }
        if (!purl.startsWith("http")) return null

        return AudioTarget(
            url = purl,
            ext = ext,
            bitrate = bitrate,
            quality = Quality.from(ext, bitrate),
            provider = "QQ 音乐 · vkey 公开接口",
        )
    }

    override suspend fun lyrics(track: Track): LyricResult? {
        val (lrcRaw, transRaw) = try {
            val text = Http.fetch(
                method = "GET",
                url = LYRIC,
                params = mapOf(
                    "songmid" to track.sourceId,
                    "format" to "json",
                    "nobase64" to "1",
                    "g_tk" to "5381",
                ),
                headers = HEADERS,
            ).use { it.body?.string() ?: "" }
            val payload = Http.parseJson(text)
            (Http.dig(payload, "lyric").asStr() to Http.dig(payload, "trans").asStr())
        } catch (e: Http.FetchError) {
            return null
        }

        val lrc = TextUtils.unescapeHtml(lrcRaw).replace("\r", "")
        val trans = TextUtils.unescapeHtml(transRaw).replace("\r", "")
        if (lrc.isEmpty()) return null
        return LyricResult(lrc = lrc, translated = trans, source = "QQ 音乐")
    }
}
