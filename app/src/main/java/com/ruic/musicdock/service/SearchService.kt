package com.ruic.musicdock.service

import com.ruic.musicdock.core.Config
import com.ruic.musicdock.core.Logs
import com.ruic.musicdock.core.TextUtils
import com.ruic.musicdock.core.Track
import com.ruic.musicdock.sources.MusicSource
import com.ruic.musicdock.sources.SourceError
import com.ruic.musicdock.sources.Sources
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 聚合搜索：多音源并发、逐源流式返回、结果缓存。
 *
 * 对应上游：musicdock/search.py
 *
 * 进程内保存最近的搜索结果：下载接口只需要 uid，客户端不必把各站内部参数
 * （hash、vkey 之类）回传，服务端自己从缓存里取完整 Track。
 */
class SearchService {

    private val tracks = ConcurrentHashMap<String, Pair<Long, Track>>()

    /** 缓存 1 小时 */
    private val ttlMs = 3_600_000L

    fun remember(list: List<Track>) {
        val now = System.currentTimeMillis()
        list.forEach { tracks[it.uid] = now to it }
        if (tracks.size > 6000) {
            val cutoff = now - ttlMs
            tracks.entries.removeIf { it.value.first < cutoff }
        }
    }

    fun get(uid: String): Track? {
        val item = tracks[uid] ?: return null
        if (System.currentTimeMillis() - item.first > ttlMs) {
            tracks.remove(uid)
            return null
        }
        return item.second
    }

    private data class Outcome(
        val key: String,
        val tracks: List<Track>,
        val elapsedMs: Long,
        val error: String?,
    )

    private suspend fun runOne(
        source: MusicSource,
        keyword: String,
        limit: Int,
    ): Outcome {
        val started = System.nanoTime()
        return try {
            val result = withTimeoutOrNull(Config.SEARCH_TIMEOUT_MS) {
                source.search(keyword, limit)
            }
            if (result == null) {
                Outcome(source.key, emptyList(), Config.SEARCH_TIMEOUT_MS, "搜索超时")
            } else {
                val elapsed = (System.nanoTime() - started) / 1_000_000
                val seen = HashSet<String>()
                val unique = result.filter { seen.add(it.uid) }
                val ranked = rerank(unique, keyword).take(limit)
                remember(ranked)
                Outcome(source.key, ranked, elapsed, null)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SourceError) {
            Outcome(source.key, emptyList(), 0, e.message ?: "音源错误")
        } catch (e: Exception) {
            // 单个源挂掉不影响整体
            Logs.w("音源 ${source.key} 搜索异常：${e.message}", e)
            Outcome(source.key, emptyList(), 0, "音源异常：${e::class.simpleName}")
        }
    }

    suspend fun searchAll(
        keyword: String,
        sourceKeys: List<String>? = null,
        limit: Int = Config.SEARCH_LIMIT,
    ): Map<String, Any?> = coroutineScope {
        val keys = cleanKeys(sourceKeys)
        val realLimit = limit.coerceIn(1, 30)
        val outcomes = keys.map { key ->
            async { runOne(Sources.BY_KEY.getValue(key), keyword, realLimit) }
        }.awaitAll()

        val results = LinkedHashMap<String, Any?>()
        var total = 0
        for (outcome in outcomes) {
            total += outcome.tracks.size
            results[outcome.key] = linkedMapOf(
                "source" to outcome.key,
                "tracks" to outcome.tracks.map { it.toMap() },
                "count" to outcome.tracks.size,
                "ms" to outcome.elapsedMs,
                "error" to outcome.error,
            )
        }
        linkedMapOf("keyword" to keyword, "results" to results, "total" to total)
    }

    /** 逐个音源推送结果，前端可以先看到快的源。 */
    fun stream(
        keyword: String,
        sourceKeys: List<String>? = null,
        limit: Int = Config.SEARCH_LIMIT,
    ): Flow<Map<String, Any?>> = channelFlow {
        val keys = cleanKeys(sourceKeys)
        val realLimit = limit.coerceIn(1, 30)

        send(
            linkedMapOf(
                "type" to "start",
                "keyword" to keyword,
                "sources" to keys.map { Sources.BY_KEY.getValue(it).info() },
            )
        )

        // 多个音源并发返回，累加必须用原子量，普通 var 会丢计数
        val total = AtomicInteger(0)
        coroutineScope {
            keys.forEach { key ->
                launch {
                    val outcome = runOne(Sources.BY_KEY.getValue(key), keyword, realLimit)
                    total.addAndGet(outcome.tracks.size)
                    this@channelFlow.sendResult(outcome)
                }
            }
        }
        this@channelFlow.send(linkedMapOf("type" to "done", "total" to total.get()))
    }

    private suspend fun ProducerScope<Map<String, Any?>>.sendResult(outcome: Outcome) {
        send(
            linkedMapOf(
                "type" to "result",
                "source" to outcome.key,
                "tracks" to outcome.tracks.map { it.toMap() },
                "count" to outcome.tracks.size,
                "ms" to outcome.elapsedMs,
                "error" to outcome.error,
            )
        )
    }

    private fun cleanKeys(sourceKeys: List<String>?): List<String> {
        if (sourceKeys.isNullOrEmpty()) return Sources.DEFAULT_KEYS
        val keys = sourceKeys.filter { it in Sources.BY_KEY }
        return keys.ifEmpty { Sources.DEFAULT_KEYS }
    }

    /**
     * 同一首歌的伴奏/翻唱版本排在正式版后面。
     * sorted 是稳定的，分数相同的曲目保持音源原本的相关性顺序。
     */
    private fun rerank(list: List<Track>, keyword: String): List<Track> {
        val target = TextUtils.normalizeForMatch(keyword)
        val tokens = keyword.split(Regex("\\s+"))
            .map { TextUtils.normalizeForMatch(it) }
            .filter { it.isNotEmpty() }

        fun score(track: Track): IntArray {
            val title = TextUtils.normalizeForMatch(track.title)
            val artists = TextUtils.normalizeForMatch(track.artistText)
            val haystack = title + artists
            val matched = tokens.count { it in haystack }
            val titleHits = tokens.count { it in title }
            val exact = if (title == target) 1 else 0
            val allTokens = if (tokens.isNotEmpty() && matched == tokens.size) 1 else 0
            val penalty = if (LOW_PRIORITY_WORDS.any { it in title }) 1 else 0
            return intArrayOf(
                exact,
                -penalty,
                allTokens,
                titleHits,
                matched,
                if (track.lossless) 1 else 0,
            )
        }

        return list.sortedWith { a, b ->
            val sa = score(a)
            val sb = score(b)
            var result = 0
            for (i in sa.indices) {
                val cmp = sa[i].compareTo(sb[i])
                if (cmp != 0) {
                    result = -cmp // reverse=True
                    break
                }
            }
            result
        }
    }

    private companion object {
        val LOW_PRIORITY_WORDS = listOf("伴奏", "翻唱", "原唱", "cover", "karaoke", "ktv", "纯音乐")
    }
}
