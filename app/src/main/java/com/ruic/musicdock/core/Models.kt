package com.ruic.musicdock.core

/**
 * 领域模型：搜索结果、音频直链、下载任务。
 *
 * 对应上游：musicdock/models.py
 *
 * 与原版的差异：Python 用 `__post_init__` 做规范化，Kotlin 用 `init` 块做同样的事，
 * 因此 title / artists / album / qualities 是 var——但只在构造期被改写一次。
 */
data class Track(
    val source: String,
    val sourceId: String,
    var title: String,
    var artists: List<String> = emptyList(),
    var album: String = "",
    val duration: Int = 0,
    /** 可变：FMA 这类源在解析直链时才会补上封面（对应上游 `track.cover_url = cover`） */
    var coverUrl: String = "",
    var qualities: List<String> = emptyList(),
    /** 各站内部参数，只留在服务端，不发给前端 */
    val extra: Map<String, Any?> = emptyMap(),
) {
    init {
        title = title.trim().ifEmpty { "未知曲目" }
        artists = artists.map { it.trim() }.filter { it.isNotEmpty() }
            .ifEmpty { listOf("未知艺术家") }
        album = album.trim()
        qualities = qualities.filter { it.isNotEmpty() }
            .map { Quality.normalize(it) }
            .distinct()
            .sortedByDescending { Quality.rank(it) }
        if (qualities.isEmpty()) qualities = listOf("unknown")
    }

    /** 在进程内唯一标识一首歌 */
    val uid: String get() = "$source:$sourceId"

    val artistText: String get() = artists.joinToString(" / ")

    val lossless: Boolean get() = "flac" in qualities

    val maxQuality: String get() = qualities.first()

    val maxQualityLabel: String get() = Quality.label(maxQuality)

    /** 给前端的公开字段。extra 留在服务端，不把各站内部参数发出去。 */
    fun toMap(): Map<String, Any?> = linkedMapOf(
        "uid" to uid,
        "source" to source,
        "source_id" to sourceId,
        "title" to title,
        "artists" to artists,
        "artist_text" to artistText,
        "album" to album,
        "duration" to duration,
        "cover_url" to coverUrl,
        "qualities" to qualities,
        "max_quality" to maxQuality,
        "max_quality_label" to maxQualityLabel,
        "lossless" to lossless,
    )

    companion object {
        fun fromMap(payload: Map<String, Any?>): Track = Track(
            source = payload["source"]?.toString() ?: "",
            sourceId = payload["source_id"]?.toString() ?: "",
            title = payload["title"]?.toString() ?: "",
            artists = (payload["artists"] as? List<*>)?.map { it?.toString() ?: "" } ?: emptyList(),
            album = payload["album"]?.toString() ?: "",
            duration = (payload["duration"] as? Number)?.toInt() ?: 0,
            coverUrl = payload["cover_url"]?.toString() ?: "",
            qualities = (payload["qualities"] as? List<*>)?.map { it?.toString() ?: "" } ?: emptyList(),
            extra = (payload["extra"] as? Map<*, *>)?.entries
                ?.associate { it.key.toString() to it.value } ?: emptyMap(),
        )
    }
}

/** 解析出来的一条可下载音频。 */
data class AudioTarget(
    val url: String,
    val ext: String = "mp3",
    val bitrate: Int = 0,
    val quality: String = "unknown",
    val size: Long = 0L,
    val provider: String = "",
    val headers: Map<String, String> = emptyMap(),
) {
    val isLossless: Boolean
        get() = quality == "flac" || ext in setOf("flac", "wav", "aiff", "ape")

    fun toMap(): Map<String, Any?> = linkedMapOf(
        "url" to url,
        "ext" to ext,
        "bitrate" to bitrate,
        "quality" to quality,
        "quality_label" to Quality.label(quality),
        "size" to size,
        "provider" to provider,
        "lossless" to isLossless,
    )
}

data class LyricResult(
    val lrc: String = "",
    val translated: String = "",
    val source: String = "",
) {
    val hasContent: Boolean get() = lrc.isNotBlank()
}
