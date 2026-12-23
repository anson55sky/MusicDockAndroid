package com.sky.shiyin.service

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.sky.shiyin.core.Logs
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

    /** 全量扫描；返回最多 MAX_FILES 首，按标题排序。 */
    fun scan(context: Context): List<Song> {
        val result = ArrayList<Song>()
        uriById.clear()
        val seen = HashSet<String>()

        // 1) MediaStore 全盘音频
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DISPLAY_NAME,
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
                while (cursor.moveToNext() && result.size < MAX_FILES) {
                    if (idxId < 0) continue
                    val mediaId = cursor.getLong(idxId)
                    val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, mediaId)
                    val name = if (idxName >= 0) cursor.getString(idxName) ?: "" else ""
                    val ext = name.substringAfterLast('.', "").lowercase()
                    if (ext.isNotEmpty() && !AUDIO_EXT.contains(ext)) continue
                    val id = "m:$mediaId"
                    if (!seen.add(id)) continue
                    uriById[id] = uri.toString()
                    val title = if (idxTitle >= 0) cursor.getString(idxTitle)?.takeIf { it.isNotBlank() }
                        ?: name.substringBeforeLast('.') else name.substringBeforeLast('.')
                    result.add(
                        Song(
                            id = id,
                            title = title,
                            artist = if (idxArtist >= 0) cursor.getString(idxArtist) ?: "" else "",
                            album = if (idxAlbum >= 0) cursor.getString(idxAlbum) ?: "" else "",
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
        for (tree in folders(context)) {
            if (result.size >= MAX_FILES) break
            val treeUri = runCatching { Uri.parse(tree) }.getOrNull() ?: continue
            val rootId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: continue
            val label = rootId.substringAfterLast(':', rootId).ifEmpty { "自选目录" }
            walkTree(context, treeUri, rootId, 0, label, result, seen)
        }

        return result
    }

    private fun walkTree(
        context: Context,
        treeUri: Uri,
        parentDocId: String,
        depth: Int,
        label: String,
        out: MutableList<Song>,
        seen: HashSet<String>,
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
        for (row in rows) {
            if (out.size >= MAX_FILES) return
            val docId = row[0] ?: continue
            val name = row[1] ?: continue
            val mime = row[2] ?: ""
            if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                walkTree(context, treeUri, docId, depth + 1, label, out, seen)
                continue
            }
            val ext = name.substringAfterLast('.', "").lowercase()
            if (ext !in AUDIO_EXT && !mime.startsWith("audio/")) continue
            val id = "f:$docId"
            if (!seen.add(id)) continue
            val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            uriById[id] = uri.toString()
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
    private val AUDIO_EXT = setOf(
        "mp3", "flac", "m4a", "aac", "ogg", "opus", "wav",
    )
}
