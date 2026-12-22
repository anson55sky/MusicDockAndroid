package com.ruic.musicdock.service

import com.ruic.musicdock.core.Logs
import com.ruic.musicdock.core.LyricResult
import com.ruic.musicdock.core.TextUtils
import com.ruic.musicdock.core.Track
import com.ruic.musicdock.sources.NeteaseSource
import com.ruic.musicdock.sources.Sources
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * 歌词：优先用歌曲所在音源，缺失时用网易云按标题+时长兜底匹配。
 *
 * 对应上游：musicdock/lyrics.py
 */
class LyricsService {

    private val cache = ConcurrentHashMap<String, Pair<Long, Map<String, Any?>>>()

    /** 6 小时 */
    private val ttlMs = 6 * 3_600_000L

    private val netease = NeteaseSource()

    suspend fun get(track: Track): Map<String, Any?> {
        cache[track.uid]?.let { (created, payload) ->
            if (System.currentTimeMillis() - created < ttlMs) return payload
        }

        var result: LyricResult? = try {
            Sources.get(track.source).lyrics(track)
        } catch (e: Exception) {
            Logs.w("音源 ${track.source} 取歌词失败：${e.message}")
            null
        }

        var matched = false
        if ((result == null || !result.hasContent) && track.source != "netease") {
            val fallback = matchNetease(track)
            if (fallback != null && fallback.hasContent) {
                result = fallback
                matched = true
            }
        }

        val payload = linkedMapOf<String, Any?>(
            "lrc" to (result?.lrc ?: ""),
            "translated" to (result?.translated ?: ""),
            "source" to (result?.source ?: ""),
            "matched" to matched,
        )
        cache[track.uid] = System.currentTimeMillis() to payload
        return payload
    }

    /** 跨音源找歌词：标题必须对得上，时长最多差 8 秒。 */
    private suspend fun matchNetease(track: Track): LyricResult? {
        val keyword = "${track.title} ${track.artists.firstOrNull() ?: ""}".trim()
        val candidates = try {
            netease.search(keyword, 4)
        } catch (e: Exception) {
            return null
        }

        val target = TextUtils.normalizeForMatch(track.title)
        for (candidate in candidates) {
            if (TextUtils.normalizeForMatch(candidate.title) != target) continue
            if (track.duration > 0 && candidate.duration > 0 &&
                abs(track.duration - candidate.duration) > 8
            ) {
                continue
            }
            try {
                return netease.lyrics(candidate)
            } catch (e: Exception) {
                continue
            }
        }
        return null
    }
}
