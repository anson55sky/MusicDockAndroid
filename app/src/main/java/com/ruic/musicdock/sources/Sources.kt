package com.ruic.musicdock.sources

/**
 * 音源注册表。
 *
 * 对应上游：musicdock/sources/__init__.py
 *
 * 顺序与上游保持一致——它同时决定了前端「音源」列表的展示顺序，
 * 以及默认搜索时的并发顺序。
 */
object Sources {

    val ALL: List<MusicSource> = listOf(
        NeteaseSource(),
        KuwoSource(),
        FiveSingSource(),
        AudiusSource(),
        CCMixterSource(),
        WikimediaSource(),
        JamendoSource(),
        FreeMusicArchiveSource(),
        QQSource(),
        KugouSource(),
        InternetArchiveSource(),
    )

    val BY_KEY: Map<String, MusicSource> = ALL.associateBy { it.key }

    val DEFAULT_KEYS: List<String> = ALL.filter { it.defaultEnabled }.map { it.key }

    fun get(key: String): MusicSource =
        BY_KEY[key] ?: throw SourceError("未知音源：$key")

    fun infos(): List<Map<String, Any?>> = ALL.map { it.info() }
}
