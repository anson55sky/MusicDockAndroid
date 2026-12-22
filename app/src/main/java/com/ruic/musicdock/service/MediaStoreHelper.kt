package com.ruic.musicdock.service

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.ruic.musicdock.core.Config
import com.ruic.musicdock.core.Logs
import java.io.File
import java.io.OutputStream

/**
 * MediaStore 落盘。
 *
 * 这是 Android 移植里**改动最大**的一块，上游直接写 `~/Music/MusicDock`，
 * 而 Android 10+ 的 Scoped Storage 不允许应用随意写公共目录。
 *
 * 策略：
 * - API 29+：走 MediaStore + RELATIVE_PATH，写入期间置 IS_PENDING=1，
 *   写完再置 0，避免半截文件被系统扫描进音乐库。
 * - API 26–28：走 DATA 列写绝对路径（需要 WRITE_EXTERNAL_STORAGE）。
 *
 * 两条路径最终都返回一个 content:// URI，曲库只存这个 URI，不存路径。
 */
object MediaStoreHelper {

    private fun collectionUri(): Uri =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        }

    private fun legacyDir(): File =
        File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
            Config.MEDIA_RELATIVE_PATH.substringAfterLast('/'),
        )

    /**
     * 在 MediaStore 里登记一条音频，返回可写入的 URI。
     * 调用方负责在写完后调 [finishPending]。
     */
    fun insertAudio(context: Context, displayName: String, mimeType: String): Uri? {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Audio.Media.MIME_TYPE, mimeType)
            put(MediaStore.Audio.Media.TITLE, displayName.substringBeforeLast('.'))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Audio.Media.RELATIVE_PATH, Config.MEDIA_RELATIVE_PATH)
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            } else {
                val dir = legacyDir()
                if (!dir.exists() && !dir.mkdirs()) {
                    Logs.e("无法创建下载目录：${dir.absolutePath}")
                    return null
                }
                put(MediaStore.Audio.Media.DATA, File(dir, displayName).absolutePath)
            }
        }

        return try {
            resolver.insert(collectionUri(), values)
        } catch (e: Exception) {
            Logs.e("MediaStore 登记失败：${e.message}", e)
            null
        }
    }

    /** 写入完成后解除 pending 状态，让其他应用能看到这个文件。 */
    fun finishPending(context: Context, uri: Uri) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        try {
            val values = ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }
            context.contentResolver.update(uri, values, null, null)
        } catch (e: Exception) {
            Logs.w("解除 pending 失败：${e.message}")
        }
    }

    fun openOutput(context: Context, uri: Uri): OutputStream? = try {
        context.contentResolver.openOutputStream(uri)
    } catch (e: Exception) {
        Logs.e("打开输出流失败：${e.message}", e)
        null
    }

    fun delete(context: Context, uri: Uri): Boolean = try {
        context.contentResolver.delete(uri, null, null) > 0
    } catch (e: Exception) {
        Logs.w("删除媒体失败：${e.message}")
        false
    }

    fun exists(context: Context, uri: Uri): Boolean = try {
        context.contentResolver.openInputStream(uri)?.use { true } ?: false
    } catch (e: Exception) {
        false
    }

    /** 从 content:// URI 反查显示名，用于删除时提示。 */
    fun displayNameOf(context: Context, uri: Uri): String {
        return try {
            context.contentResolver.query(
                uri, arrayOf(MediaStore.Audio.Media.DISPLAY_NAME), null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) ?: "" else ""
            } ?: ""
        } catch (e: Exception) {
            ""
        }
    }

    /** 封面图落盘到 Pictures/MusicDock。 */
    fun insertImage(context: Context, displayName: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, imageMime(displayName))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, Config.COVER_RELATIVE_PATH)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            } else {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    Config.COVER_RELATIVE_PATH.substringAfterLast('/'),
                )
                if (!dir.exists() && !dir.mkdirs()) {
                    Logs.e("无法创建封面目录：${dir.absolutePath}")
                    return null
                }
                put(MediaStore.Images.Media.DATA, File(dir, displayName).absolutePath)
            }
        }

        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        return try {
            context.contentResolver.insert(collection, values)
        } catch (e: Exception) {
            Logs.e("封面登记失败：${e.message}", e)
            null
        }
    }

    /**
     * .lrc 歌词文件落盘。
     *
     * API 29+ 走 MediaStore.Downloads（公共下载区，用户能在文件管理器里看到）；
     * API 26–28 没有 Downloads 集合，直接写文件并返回 file:// URI。
     */
    fun insertDocument(context: Context, displayName: String): Uri? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, Config.MEDIA_RELATIVE_PATH)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            return try {
                context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            } catch (e: Exception) {
                Logs.e("歌词文件登记失败：${e.message}", e)
                null
            }
        }

        val dir = legacyDir()
        if (!dir.exists() && !dir.mkdirs()) return null
        return try {
            Uri.fromFile(File(dir, displayName))
        } catch (e: Exception) {
            Logs.e("歌词文件路径生成失败：${e.message}", e)
            null
        }
    }

    private fun imageMime(displayName: String): String =
        when (displayName.substringAfterLast('.', "").lowercase()) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            else -> "image/jpeg"
        }

    fun uriForId(id: Long): Uri =
        ContentUris.withAppendedId(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            id,
        )
}
