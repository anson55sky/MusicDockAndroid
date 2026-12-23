package com.sky.shiyin.service

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.sky.shiyin.core.Logs
import java.nio.charset.Charset
import java.util.concurrent.ConcurrentHashMap

/**
 * 本地歌曲扫描（设备存储 + 用户自选目录）。
 *
 * 两个来源：
 * 1. MediaStore.Audio.Media —— 系统已索引的全部音频（无需任何权限，Android 10+ 走 Scoped Storage）；
 * 2. SAF 用户自选目录 —— 通过 ACTION_OPEN_DOCUMENT_TREE 持久授权后，递归枚举目录里的音频。
 *
 * 扫描结果只保存 id → content:// URI 的映射，前端只能通过 /api/local/stream?id=... 播放，
 * 不会把设备文件路径直接暴露给 WebView。
 *
 * 对应 iOS 侧：Library 里的本地音频导入 + 目录选择。
 */
object LocalSongs {

    private const val PREFS_NAME = "shiyin_local_folders"
    private const val KEY_TREES = "tree_uris"
    private const val MAX_FILES = 3000

    data class Song(
        val id: String,
        val title: String,
        val artist: String,
        val album: String,
        val duration: Int,
        val size: Long,
        val uri: String,
        val ext: String,
        val origin: String,
    ) {
        fun toMap(): Map<String, Any?> = linkedMapOf(
            "id" to id,
            "title" to title,
            "artist_text" to artist,
            "album" to album,
            "duration" to duration,
            "size" to size,
            "ext" to ext,
            "origin" to origin,
        )
    }

    private val uriById = ConcurrentHashMap<String, String>()

    data class ScanProgress(
        val running: Boolean = false,
        val stage: String = "",
        val scanned: Int = 0,
        val total: Int = 0,
    )

    @Volatile
    var progress: ScanProgress = ScanProgress()
        private set

    /** 允许的容器 MIME；MediaStore 有该列时直接过滤，避免逐首打开文件。 */
    private val AUDIO_MIME = setOf(
        "audio/mpeg", "audio/flac", "audio/mp4", "audio/aac", "audio/ogg",
        "audio/opus", "audio/x-wav", "audio/wav", "audio/x-m4a", "audio/mp4a-latm",
    )

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun folders(context: Context): List<String> {
        val raw = prefs(context).getString(KEY_TREES, "") ?: ""
        return raw.split('\n').filter { it.startsWith("content://") }
    }

    fun addFolder(context: Context, treeUri: Uri) {
        val set = folders(context).toMutableSet()
        set.add(treeUri.toString())
        prefs(context).edit().putString(KEY_TREES, set.joinToString("\n")).apply()
    }

    fun clearFolders(context: Context) {
        prefs(context).edit().remove(KEY_TREES).apply()
    }

    /** 全量扫描；返回最多 MAX_FILES 首，按标题排序。不逐首打开文件，避免慢速/损坏文件卡死。 */
    fun scan(context: Context, report: (stage: String, scanned: Int, total: Int) -> Unit = { _, _, _ -> }): List<Song> {
        val result = ArrayList<Song>()
        val newUriMap = ConcurrentHashMap<String, String>()
        val seen = HashSet<String>()
        val started = System.currentTimeMillis()
        progress = ScanProgress(true, "正在读取设备存储", 0, 0)
        try {

        // 1) MediaStore 全盘音频
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.MIME_TYPE,
        )
        try {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.Audio.Media.IS_MUSIC} != 0",
                null,
                "${MediaStore.Audio.Media.TITLE} ASC",
            )?.use { cursor ->
                val idxId = cursor.getColumnIndex(MediaStore.Audio.Media._ID)
                val idxTitle = cursor.getColumnIndex(MediaStore.Audio.Media.TITLE)
                val idxArtist = cursor.getColumnIndex(MediaStore.Audio.Media.ARTIST)
                val idxAlbum = cursor.getColumnIndex(MediaStore.Audio.Media.ALBUM)
                val idxDur = cursor.getColumnIndex(MediaStore.Audio.Media.DURATION)
                val idxSize = cursor.getColumnIndex(MediaStore.Audio.Media.SIZE)
                val idxName = cursor.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME)
                val idxMime = cursor.getColumnIndex(MediaStore.Audio.Media.MIME_TYPE)
                val total = cursor.count
                var scanned = 0
                while (cursor.moveToNext() && result.size < MAX_FILES) {
                    scanned++
                    if (scanned % 100 == 0) report("正在读取设备存储", result.size, total)
                    if (idxId < 0) continue
                    val mediaId = cursor.getLong(idxId)
                    val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, mediaId)
                    val name = repair(if (idxName >= 0) cursor.getString(idxName) ?: "" else "")
                    val ext = name.substringAfterLast('.', "").lowercase()
                    if (ext.isNotEmpty() && !AUDIO_EXT.contains(ext)) continue
                    val mime = if (idxMime >= 0) cursor.getString(idxMime) ?: "" else ""
                    if (mime.isNotEmpty() && !AUDIO_MIME.contains(mime.lowercase()) && !mime.startsWith("audio/")) continue
                    val id = "m:$mediaId"
                    if (!seen.add(id)) continue
                    newUriMap[id] = uri.toString()
                    val rawTitle = repair(if (idxTitle >= 0) cursor.getString(idxTitle) ?: "" else "")
                    val fallbackTitle = name.substringBeforeLast('.')
                    // TITLE 若仍含替换字符，优先用文件名（文件名字节通常更完整）
                    val title = if (rawTitle.isBlank() || rawTitle.contains('\uFFFD')) fallbackTitle else rawTitle
                    result.add(
                        Song(
                            id = id,
                            title = title,
                            artist = repair(if (idxArtist >= 0) cursor.getString(idxArtist) ?: "" else ""),
                            album = repair(if (idxAlbum >= 0) cursor.getString(idxAlbum) ?: "" else ""),
                            duration = if (idxDur >= 0) (cursor.getLong(idxDur) / 1000L).toInt() else 0,
                            size = if (idxSize >= 0) cursor.getLong(idxSize) else 0L,
                            uri = uri.toString(),
                            ext = ext.ifEmpty { "mp3" },
                            origin = "设备存储",
                        )
                    )
                }
            }
        } catch (e: Exception) {
            Logs.w("MediaStore 音频扫描失败：${e.message}")
        }

        // 2) SAF 自选目录（直接用 DocumentsContract，不引入 documentfile 依赖）
        val trees = folders(context)
        for ((index, tree) in trees.withIndex()) {
            if (result.size >= MAX_FILES) break
            report("正在扫描自选目录 ${index + 1}/${trees.size}", result.size, trees.size)
            val treeUri = runCatching { Uri.parse(tree) }.getOrNull() ?: continue
            val rootId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: continue
            val label = repair(rootId.substringAfterLast(':', rootId)).ifEmpty { "自选目录" }
            walkTree(context, treeUri, rootId, 0, label, result, seen, newUriMap) { scanned ->
                report("正在扫描自选目录 ${index + 1}/${trees.size}", result.size, scanned)
            }
        }

        uriById.clear()
        uriById.putAll(newUriMap)
        progress = ScanProgress(false, "扫描完成", result.size, result.size)
        Logs.i("本地扫描完成：${result.size} 首，耗时 ${System.currentTimeMillis() - started}ms")
        return result
        } finally {
            if (progress.running) progress = progress.copy(running = false)
        }
    }

    private fun walkTree(
        context: Context,
        treeUri: Uri,
        parentDocId: String,
        depth: Int,
        label: String,
        out: MutableList<Song>,
        seen: HashSet<String>,
        uriMap: ConcurrentHashMap<String, String>,
        report: (scanned: Int) -> Unit,
    ) {
        if (depth > 8 || out.size >= MAX_FILES) return
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        val rows = try {
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { c ->
                val list = ArrayList<Array<String?>>()
                while (c.moveToNext()) {
                    list.add(arrayOf(
                        c.getString(0), c.getString(1), c.getString(2), c.getString(3),
                    ))
                }
                list
            } ?: emptyList()
        } catch (e: Exception) {
            Logs.w("目录读取失败：$parentDocId（${e.message}）")
            return
        }
        for ((i, row) in rows.withIndex()) {
            if (out.size >= MAX_FILES) return
            if (i % 50 == 0) report(rows.size)
            val docId = row[0] ?: continue
            val name = repair(row[1])
            val mime = row[2] ?: ""
            if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                walkTree(context, treeUri, docId, depth + 1, label, out, seen, uriMap, report)
                continue
            }
            val ext = name.substringAfterLast('.', "").lowercase()
            if (ext !in AUDIO_EXT && !mime.startsWith("audio/")) continue
            val id = "f:$docId"
            if (!seen.add(id)) continue
            val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            uriMap[id] = uri.toString()
            out.add(
                Song(
                    id = id,
                    title = name.substringBeforeLast('.'),
                    artist = "",
                    album = "",
                    duration = 0,
                    size = row[3]?.toLongOrNull() ?: 0L,
                    uri = uri.toString(),
                    ext = ext.ifEmpty { "mp3" },
                    origin = label,
                )
            )
        }
    }

    /** 按 id 找 content:// URI；未命中时自动重新扫描一次（目录刚变化时）。 */
    fun uriFor(context: Context, id: String): String? {
        uriById[id]?.let { return it }
        if (id.startsWith("m:")) {
            val mediaId = id.removePrefix("m:").toLongOrNull() ?: return null
            return ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, mediaId).toString()
        }
        scan(context)
        return uriById[id]
    }

    /** Android WebView 的 <audio> 能稳定解码的格式；WMA/APE/AIFF 等 WebView 不支持，不扫进来 */
    /**
     * 修复部分机型 MediaStore / SAF 返回的文件名乱码。
     *
     * 典型成因：文件本身是 GBK/GB18030 编码的字节，被系统按 ISO-8859-1 或 UTF-8
     * 误解码后再以 Java String 返回，表现为「ÐÐ」「Ã…」「ï¿½」或大量替换字符。
     * 若字符串里没有高位字符，直接返回；否则把字符按 ISO-8859-1 还原成原始字节，
     * 分别用 GB18030 / UTF-8 重试，取替换字符最少且含中文的候选。
     */
    fun repair(raw: String?): String {
        val text = raw ?: return ""
        if (text.isEmpty()) return ""
        val bad = text.count { it == '\uFFFD' }
        val high = text.count { it.code in 0x0080..0x00FF }
        val cjk = text.count { it.code in 0x4E00..0x9FFF }
        // 已经是可读的中文或纯 ASCII
        if (bad == 0 && (cjk > 0 || high == 0)) return text

        val bytes = text.toByteArray(Charsets.ISO_8859_1)
        val candidates = listOf(
            runCatching { String(bytes, Charset.forName("GB18030")) }.getOrDefault(text),
            runCatching { String(bytes, Charsets.UTF_8) }.getOrDefault(text),
        )
        val best = candidates.minByOrNull { c ->
            c.count { it == '\uFFFD' } * 100 - c.count { it.code in 0x4E00..0x9FFF }
        } ?: text
        return if (best.count { it == '\uFFFD' } <= bad && best != text) best else text
    }

    private val AUDIO_EXT = setOf(
        "mp3", "flac", "m4a", "aac", "ogg", "opus", "wav",
    )
}
