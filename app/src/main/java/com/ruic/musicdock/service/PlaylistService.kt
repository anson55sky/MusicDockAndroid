package com.ruic.musicdock.service

import android.net.Uri
import com.ruic.musicdock.core.Http
import com.ruic.musicdock.core.Track
import com.ruic.musicdock.core.asInt
import com.ruic.musicdock.core.asLong
import com.ruic.musicdock.core.asStr
import com.ruic.musicdock.core.forEachObject
import com.ruic.musicdock.sources.SourceError
import org.json.JSONArray
import org.json.JSONObject

/**
 * 歌单解析：网易云 / 酷我 / QQ 音乐的公开歌单链接。
 *
 * 对应上游：musicdock/playlist.py
 */
object PlaylistService {

    data class Result(val payload: Map<String, Any?>, val tracks: List<Track>)

    /** 返回 (音源, 歌单 id)，识别不了返回 null。 */
    fun detect(url: String): Pair<String, String>? {
        val uri = try {
            Uri.parse(url.trim())
        } catch (e: Exception) {
            return null
        }
        val host = (uri.host ?: "").lowercase()

        if ("music.163.com" in host) {
            var playlistId = uri.getQueryParameter("id") ?: ""
            val fragment = uri.fragment ?: ""

            if (playlistId.isEmpty() && fragment.isNotEmpty()) {
                if ('?' in fragment) {
                    playlistId = try {
                        Uri.parse("http://x/?${fragment.substringAfter("?")}")
                            .getQueryParameter("id") ?: ""
                    } catch (e: Exception) {
                        ""
                    }
                }
                if (playlistId.isEmpty()) {
                    playlistId = Regex("/playlist/(\\d+)")
                        .find(fragment)?.groupValues?.get(1) ?: ""
                }
            }
            if (playlistId.isEmpty()) {
                playlistId = Regex("/playlist/(\\d+)")
                    .find(uri.path ?: "")?.groupValues?.get(1) ?: ""
            }
            if (playlistId.isNotEmpty() && playlistId.all { it.isDigit() }) {
                return "netease" to playlistId
            }
        }

        if ("kuwo.cn" in host) {
            val fromPath = Regex("/playlist_detail/(\\d+)")
                .find(uri.path ?: "")?.groupValues?.get(1)
            val playlistId = fromPath ?: (uri.getQueryParameter("pid") ?: "")
            if (playlistId.isNotEmpty() && playlistId.all { it.isDigit() }) {
                return "kuwo" to playlistId
            }
        }

        if ("y.qq.com" in host) {
            val fromPath = Regex("/playlist/(\\d+)")
                .find(uri.path ?: "")?.groupValues?.get(1)
            val playlistId = fromPath ?: (uri.getQueryParameter("disstid") ?: "")
            if (playlistId.isNotEmpty() && playlistId.all { it.isDigit() }) {
                return "qq" to playlistId
            }
        }

        return null
    }

    suspend fun fetch(url: String): Result {
        val detected = detect(url)
            ?: throw SourceError("只支持网易云、酷我、QQ 音乐的公开歌单链接")
        val (source, playlistId) = detected
        return when (source) {
            "netease" -> netease(playlistId)
            "kuwo" -> kuwo(playlistId)
            else -> qq(playlistId)
        }
    }

    private suspend fun netease(playlistId: String): Result {
        val payload = try {
            Http.fetchJson(
                method = "GET",
                url = "https://music.163.com/api/v6/playlist/detail",
                params = mapOf("id" to playlistId, "n" to "1000", "s" to "0"),
                headers = mapOf("Referer" to "https://music.163.com/"),
            )
        } catch (e: Http.FetchError) {
            throw SourceError("网易云歌单解析失败：${e.message}", e)
        }

        val playlist = Http.dig(payload, "playlist") as? JSONObject ?: JSONObject()

        val trackIds = mutableListOf<String>()
        (playlist.opt("trackIds") as? JSONArray)?.forEachObject { item ->
            val id = item.opt("id").asStr()
            if (id.isNotEmpty()) trackIds.add(id)
        }
        val limitedIds = trackIds.take(300)

        var songs: JSONArray? = null
        if (limitedIds.isNotEmpty()) {
            songs = try {
                val detail = Http.fetchJson(
                    method = "POST",
                    url = "https://music.163.com/api/song/detail",
                    headers = mapOf("Referer" to "https://music.163.com/"),
                    form = mapOf("ids" to "[${limitedIds.joinToString(",")}]"),
                )
                Http.dig(detail, "songs") as? JSONArray
            } catch (e: Http.FetchError) {
                null
            }
        }
        if (songs == null) songs = playlist.opt("tracks") as? JSONArray

        val byId = LinkedHashMap<String, JSONObject>()
        songs?.forEachObject { song ->
            val id = song.opt("id").asStr()
            if (id.isNotEmpty()) byId[id] = song
        }

        val order = if (limitedIds.isNotEmpty()) limitedIds else byId.keys.toList()
        val tracks = mutableListOf<Track>()

        for (songId in order) {
            val song = byId[songId] ?: continue
            // /api/song/detail 用 artists/album/duration，新接口用 ar/al/dt
            val album = song.optJSONObject("al") ?: song.optJSONObject("album") ?: JSONObject()
            val artistsRaw = (song.opt("ar") as? JSONArray)
                ?: (song.opt("artists") as? JSONArray)

            val maxbr = Http.dig(song, "privilege", "maxbr").asInt()
            val hasSq = song.opt("sqMusic") != null && song.opt("sqMusic") != JSONObject.NULL
            val hasHq = song.opt("hMusic") != null && song.opt("hMusic") != JSONObject.NULL
            val qualities = when {
                maxbr >= 999_000 || hasSq -> listOf("flac", "320k", "128k")
                maxbr >= 320_000 || hasHq -> listOf("320k", "128k")
                else -> listOf("128k")
            }

            var cover = album.opt("picUrl").asStr()
            if (cover.isNotEmpty() && '?' !in cover) cover += "?param=240y240"

            val artists = mutableListOf<String>()
            artistsRaw?.forEachObject { artist ->
                val artistName = artist.opt("name").asStr()
                if (artistName.isNotEmpty()) artists.add(artistName)
            }

            val durationMs = song.opt("dt").asLong().let {
                if (it > 0) it else song.opt("duration").asLong()
            }

            tracks.add(
                Track(
                    source = "netease",
                    sourceId = songId,
                    title = song.opt("name").asStr().ifEmpty { "未知曲目" },
                    artists = artists,
                    album = album.opt("name").asStr(),
                    duration = (durationMs / 1000L).toInt(),
                    coverUrl = cover,
                    qualities = qualities,
                    extra = mapOf("fee" to song.opt("fee")),
                )
            )
        }

        return Result(
            payload = linkedMapOf(
                "source" to "netease",
                "id" to playlistId,
                "title" to playlist.opt("name").asStr().ifEmpty { "网易云歌单" },
                "cover" to playlist.opt("coverImgUrl").asStr(),
                "count" to tracks.size,
                "tracks" to tracks.map { it.toMap() },
            ),
            tracks = tracks,
        )
    }

    private suspend fun kuwo(playlistId: String): Result {
        val payload = try {
            val text = Http.fetch(
                method = "GET",
                url = "https://m.kuwo.cn/newh5app/wapi/api/www/playlist/playListInfo",
                params = mapOf("pid" to playlistId, "pn" to "1", "rn" to "300"),
            ).use { it.body?.string() ?: "" }
            Http.parseJson(text)
        } catch (e: Http.FetchError) {
            throw SourceError("酷我歌单解析失败：${e.message}", e)
        }

        val data = Http.dig(payload, "data") as? JSONObject ?: JSONObject()
        val items = (data.opt("musicList") as? JSONArray)
            ?: (data.opt("list") as? JSONArray)
            ?: JSONArray()

        val tracks = mutableListOf<Track>()
        items.forEachObject { item ->
            val rid = item.opt("rid").asStr()
                .ifEmpty { item.opt("musicrid").asStr() }
                .replace("MUSIC_", "")
            if (rid.isEmpty()) return@forEachObject

            var pic = item.opt("pic").asStr().ifEmpty { item.opt("albumpic").asStr() }
            if (pic.isNotEmpty() && !pic.startsWith("http")) {
                pic = "https://img1.kuwo.cn/star/albumcover/" + pic.trimStart('/')
            }

            tracks.add(
                Track(
                    source = "kuwo",
                    sourceId = rid,
                    title = item.opt("name").asStr().ifEmpty { "未知曲目" },
                    artists = listOf(item.opt("artist").asStr().ifEmpty { "未知艺术家" }),
                    album = item.opt("album").asStr(),
                    duration = item.opt("duration").asInt(),
                    coverUrl = pic,
                    qualities = listOf("320k", "128k"),
                    extra = mapOf("rid" to rid),
                )
            )
        }

        return Result(
            payload = linkedMapOf(
                "source" to "kuwo",
                "id" to playlistId,
                "title" to data.opt("title").asStr()
                    .ifEmpty { data.opt("name").asStr() }
                    .ifEmpty { "酷我歌单" },
                "cover" to data.opt("img").asStr()
                    .ifEmpty { data.opt("img700").asStr() },
                "count" to tracks.size,
                "tracks" to tracks.map { it.toMap() },
            ),
            tracks = tracks,
        )
    }

    private suspend fun qq(playlistId: String): Result {
        val payload = try {
            Http.fetchJson(
                method = "GET",
                url = "https://c.y.qq.com/qzone/fcg-bin/fcg_ucc_getcdinfo_byids_cp.fcg",
                params = mapOf(
                    "type" to "1",
                    "json" to "1",
                    "utf8" to "1",
                    "onlysong" to "0",
                    "disstid" to playlistId,
                    "format" to "json",
                ),
                headers = mapOf("Referer" to "https://y.qq.com/"),
            )
        } catch (e: Http.FetchError) {
            throw SourceError("QQ 音乐歌单解析失败：${e.message}", e)
        }

        val cdlist = Http.dig(payload, "cdlist") as? JSONArray
        val playlist = if (cdlist != null && cdlist.length() > 0) {
            cdlist.optJSONObject(0) ?: JSONObject()
        } else {
            JSONObject()
        }

        val tracks = mutableListOf<Track>()
        (playlist.opt("songlist") as? JSONArray)?.forEachObject { song ->
            val mid = song.opt("songmid").asStr()
            if (mid.isEmpty()) return@forEachObject

            val albumMid = song.opt("albummid").asStr()
            val singers = mutableListOf<String>()
            (song.opt("singer") as? JSONArray)?.forEachObject { singer ->
                val singerName = singer.opt("name").asStr()
                if (singerName.isNotEmpty()) singers.add(singerName)
            }

            tracks.add(
                Track(
                    source = "qq",
                    sourceId = mid,
                    title = song.opt("songname").asStr()
                        .ifEmpty { song.opt("name").asStr() }
                        .ifEmpty { "未知曲目" },
                    artists = singers,
                    album = song.opt("albumname").asStr(),
                    duration = song.opt("interval").asInt(),
                    coverUrl = if (albumMid.isNotEmpty()) {
                        "https://y.gtimg.cn/music/photo_new/T002R300x300M000$albumMid.jpg"
                    } else {
                        ""
                    },
                    qualities = listOf("320k", "128k"),
                    extra = mapOf("mid" to mid),
                )
            )
        }

        return Result(
            payload = linkedMapOf(
                "source" to "qq",
                "id" to playlistId,
                "title" to playlist.opt("dissname").asStr().ifEmpty { "QQ 音乐歌单" },
                "cover" to playlist.opt("logo").asStr(),
                "count" to tracks.size,
                "tracks" to tracks.map { it.toMap() },
            ),
            tracks = tracks,
        )
    }
}
