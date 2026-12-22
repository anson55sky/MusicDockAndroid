package com.ruic.musicdock.sources

import com.ruic.musicdock.core.AudioTarget
import com.ruic.musicdock.core.Http
import com.ruic.musicdock.core.Quality
import com.ruic.musicdock.core.TextUtils
import com.ruic.musicdock.core.Track
import com.ruic.musicdock.core.asLong
import com.ruic.musicdock.core.asStr
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil

/**
 * 互联网档案馆（Internet Archive）：公共版权、独立厂牌与现场录音。
 *
 * archive.org 的检索是「条目级」的：一个条目可能是一首单曲，也可能是一整场
 * 演唱会。这里在搜索阶段并发取回条目的文件清单，再按音质挑出可下载的音频文件，
 * 把条目展开成曲目，保证前端拿到的仍然是「一首歌一条结果」。
 *
 * 全部是公开文件，不需要账号；国内网络通常要能连上 archive.org 才能用。
 * 这个音源默认关闭，失败时只影响它自己。
 *
 * 对应上游：musicdock/sources/internetarchive.py
 */
class InternetArchiveSource : MusicSource() {

    override val key = "internetarchive"
    override val name = "互联网档案馆"
    override val short = "Archive.org"
    override val accent = "#ff7a5c"

    /** 上游默认关闭：需能访问 archive.org */
    override val defaultEnabled = false
    override val supportsLossless = true
    override val note = "公共版权 / 独立厂牌 / 现场录音，常有 FLAC；需能访问 archive.org"
    override val homepage = "https://archive.org"

    private companion object {
        const val SEARCH = "https://archive.org/advancedsearch.php"
        const val METADATA = "https://archive.org/metadata/"
        const val DOWNLOAD = "https://archive.org/download/"
        const val COVER = "https://archive.org/services/img/"
        const val COLLECTIONS = "netlabels OR audio_music OR 78rpm OR etree OR opensource_audio"

        /** 条目里的音频格式 → 排序权重（越小越优先），同一首只保留最高的一档 */
        val FORMAT_RANK = mapOf(
            "flac" to 0,
            "vbr mp3" to 1,
            "mp3" to 2,
            "128kbps mp3" to 3,
            "ogg vorbis" to 4,
            "aiff" to 5,
            "64kbps mp3" to 9,
        )

        val SKIP_HINTS = listOf("spectrogram", "__ia_thumb")
        val SKIP_SUFFIXES = listOf("_sample", "-sample", "_preview", ".sample")

        const val CACHE_TTL_MS = 900_000L

        val cache = ConcurrentHashMap<String, Pair<Long, JSONObject>>()

        /** 用户输入会拼进 Lucene 查询，按 Lucene 的规矩转义特殊字符 */
        val LUCENE_SPECIAL = Regex("([+\\-&|!(){}\\[\\]^\"~*?:\\\\/])")
    }

    private fun cleanKeyword(keyword: String): String {
        val escaped = LUCENE_SPECIAL.replace(keyword.trim()) { m ->
            "\\" + m.groupValues[1]
        }
        return escaped.ifEmpty { "music" }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    /** 把条目文件清单压成「每首歌一条最高音质文件」。 */
    private fun normalizeFiles(files: JSONArray): List<Map<String, Any?>> {
        val best = LinkedHashMap<String, Map<String, Any?>>()

        for (i in 0 until files.length()) {
            val raw = files.optJSONObject(i) ?: continue
            val name = raw.opt("name").asStr()
            val fmt = raw.opt("format").asStr().trim().lowercase()

            if (name.isEmpty() || fmt !in FORMAT_RANK || fmt == "64kbps mp3") continue

            val lowered = name.lowercase()
            if (SKIP_HINTS.any { it in lowered }) continue

            val stemLower = lowered.substringBeforeLast('.', lowered)
            if (SKIP_SUFFIXES.any { stemLower.endsWith(it) }) continue

            val ext = if ('.' in name) {
                Quality.normalizeExt(name.substringAfterLast('.'))
            } else {
                "mp3"
            }
            if (ext !in Quality.LOSSLESS_EXTS && ext !in setOf("mp3", "ogg")) continue

            val stem = name.substringBeforeLast('.', name)
            val size = raw.opt("size").asLong()
            val duration = Http.parseDuration(raw.opt("length"))
            // archive.org 不报码率，用文件大小和时长算一个，比按格式猜准
            val bitrate = if (size > 0 && duration > 0) {
                (size * 8 / duration / 1000).toInt()
            } else {
                0
            }

            val rank = FORMAT_RANK[fmt] ?: 99
            val item = linkedMapOf<String, Any?>(
                "name" to name,
                "stem" to stem,
                "ext" to ext,
                "format" to fmt,
                "rank" to rank,
                "size" to size,
                "duration" to duration,
                "bitrate" to bitrate,
                "title" to TextUtils.clean(raw.opt("title").asStr(), ""),
            )

            val current = best[stem]
            if (current == null || rank < (current["rank"] as Int)) best[stem] = item
        }

        // 按文件名排序：条目里的序号就是专辑曲序，别让音质档位把顺序打散
        return best.values.sortedBy { it["name"] as String }
    }

    private fun buildTracks(
        identifier: String,
        title: String,
        creator: String,
        files: List<Map<String, Any?>>,
        limit: Int,
    ): List<Track> {
        val tracks = mutableListOf<Track>()
        val single = files.size == 1

        for (item in files.take(maxOf(1, limit))) {
            val stem = item["stem"] as String
            val ext = item["ext"] as String
            val fileTitle = (item["title"] as String).ifEmpty { stem.replace('_', ' ') }
            val trackTitle = when {
                single -> title
                title.isNotEmpty() -> "$title · $fileTitle"
                else -> fileTitle
            }

            val lossless = ext in Quality.LOSSLESS_EXTS
            val itemBitrate = item["bitrate"] as Int
            val quality = if (lossless) {
                "flac"
            } else {
                Quality.from(ext, if (itemBitrate > 0) itemBitrate else 192)
            }
            val bitrate = if (lossless) 900 else if (itemBitrate > 0) itemBitrate else 192

            tracks.add(
                Track(
                    source = key,
                    sourceId = "$identifier/${item["name"]}",
                    title = TextUtils.clean(trackTitle, "未知曲目"),
                    artists = listOf(creator.ifEmpty { "Internet Archive" }),
                    album = TextUtils.clean(title, ""),
                    duration = item["duration"] as Int,
                    coverUrl = "$COVER$identifier",
                    qualities = listOf(quality),
                    extra = mapOf(
                        "identifier" to identifier,
                        "file" to item["name"],
                        "size" to item["size"],
                        "quality" to quality,
                        "bitrate" to bitrate,
                        "page" to "https://archive.org/details/$identifier",
                    ),
                )
            )
        }
        return tracks
    }

    private fun creatorText(value: Any?): String {
        if (value is JSONArray) {
            val names = (0 until value.length()).map { TextUtils.clean(value.opt(it).asStr(), "") }
            return names.filter { it.isNotEmpty() }.joinToString(" / ")
        }
        return TextUtils.clean(value.asStr(), "")
    }

    override suspend fun search(keyword: String, limit: Int): List<Track> {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) return emptyList()

        val query = "title:(${cleanKeyword(trimmed)}) AND mediatype:(audio) " +
            "AND collection:($COLLECTIONS)"
        val rows = maxOf(6, minOf(limit, 8)).toString()

        // 这里需要重复的 fl[] / sort[] 参数，Http 的 Map 表达不了，直接拼 URL
        val url = buildString {
            append(SEARCH)
            append("?q=").append(encode(query))
            append("&fl[]=identifier")
            append("&fl[]=title")
            append("&fl[]=creator")
            append("&rows=").append(rows)
            append("&page=1")
            append("&output=json")
            append("&sort[]=").append(encode("downloads desc"))
        }

        val payload = try {
            Http.fetchJson(method = "GET", url = url)
        } catch (e: Http.FetchError) {
            throw SourceError("互联网档案馆搜索失败：${e.message}", e)
        }

        val docsRaw = Http.dig(payload, "response", "docs") as? JSONArray ?: return emptyList()
        val docs = mutableListOf<JSONObject>()
        for (i in 0 until docsRaw.length()) {
            val doc = docsRaw.optJSONObject(i) ?: continue
            if (doc.opt("identifier").asStr().isEmpty()) continue
            docs.add(doc)
            if (docs.size >= 8) break
        }
        if (docs.isEmpty()) return emptyList()

        // 并发拉取条目元数据，最多 6 个同时在飞
        val gate = Semaphore(6)
        val metadataList = coroutineScope {
            docs.map { doc ->
                async {
                    runCatching {
                        gate.withPermit { fetchMetadata(doc.opt("identifier").asStr()) }
                    }.getOrNull()
                }
            }.awaitAll()
        }

        val perItem = maxOf(1, ceil(limit.toDouble() / maxOf(1, docs.size)).toInt())
        val tracks = mutableListOf<Track>()

        for ((index, doc) in docs.withIndex()) {
            if (tracks.size >= limit) break
            val meta = metadataList.getOrNull(index) ?: continue

            val filesArray = meta.opt("files") as? JSONArray ?: continue
            val files = normalizeFiles(filesArray)
            if (files.isEmpty()) continue

            val info = meta.optJSONObject("metadata") ?: JSONObject()
            val title = TextUtils.clean(
                info.opt("title").asStr().ifEmpty { doc.opt("title").asStr() },
                "未知曲目",
            )
            val creator = creatorText(
                if (info.has("creator")) info.opt("creator") else doc.opt("creator")
            )

            tracks.addAll(
                buildTracks(
                    identifier = doc.opt("identifier").asStr(),
                    title = title,
                    creator = creator,
                    files = files,
                    limit = minOf(perItem, limit - tracks.size),
                )
            )
        }
        return tracks
    }

    private suspend fun fetchMetadata(identifier: String): JSONObject? {
        cache[identifier]?.let { (created, payload) ->
            if (System.currentTimeMillis() - created < CACHE_TTL_MS) return payload
        }

        val payload = try {
            Http.fetchJson(method = "GET", url = "$METADATA$identifier")
        } catch (e: Http.FetchError) {
            return null
        }

        val obj = payload as? JSONObject ?: return null
        if ((obj.opt("files") as? JSONArray)?.length() ?: 0 == 0) return null

        cache[identifier] = System.currentTimeMillis() to obj
        if (cache.size > 400) {
            val cutoff = System.currentTimeMillis() - CACHE_TTL_MS
            cache.entries.removeIf { it.value.first < cutoff }
        }
        return obj
    }

    override suspend fun resolve(track: Track, preferLossless: Boolean): AudioTarget {
        val identifier = track.extra["identifier"]?.toString() ?: ""
        val name = track.extra["file"]?.toString() ?: ""
        if (identifier.isEmpty() || name.isEmpty()) {
            throw SourceError("互联网档案馆缺少文件信息")
        }

        val ext = if ('.' in name) {
            Quality.normalizeExt(name.substringAfterLast('.'))
        } else {
            "mp3"
        }
        val lossless = ext in Quality.LOSSLESS_EXTS
        val quality = track.extra["quality"]?.toString()
            ?: if (lossless) "flac" else "192k"

        // 路径段要保留 "/"，文件名里的其它字符要编码
        val encodedId = URLEncoder.encode(identifier, "UTF-8").replace("+", "%20")
        val encodedName = name.split("/").joinToString("/") {
            URLEncoder.encode(it, "UTF-8").replace("+", "%20")
        }

        return AudioTarget(
            url = "$DOWNLOAD$encodedId/$encodedName",
            ext = ext,
            bitrate = (track.extra["bitrate"] as? Number)?.toInt()
                ?: if (lossless) 900 else 192,
            quality = quality,
            size = (track.extra["size"] as? Number)?.toLong() ?: 0L,
            provider = "Internet Archive · 公开文件",
        )
    }
}
