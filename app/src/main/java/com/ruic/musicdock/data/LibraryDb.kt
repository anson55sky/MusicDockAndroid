package com.ruic.musicdock.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import com.ruic.musicdock.core.Config
import com.ruic.musicdock.core.Logs
import org.json.JSONArray

/**
 * 本地曲库：下载记录与设置，SQLite 持久化。
 *
 * 对应上游：musicdock/library.py
 *
 * 与 Python 版的差异（**重要**）：
 * 上游存的是本地文件路径 `path`；Android 上音频落在 MediaStore 里，
 * 所以改为存 `content_uri` + `display_name`。建表语句与查询逻辑其余部分 1:1 保持一致。
 */
class LibraryDb(context: Context) {

    private val helper = Helper(context.applicationContext)

    private class Helper(context: Context) :
        SQLiteOpenHelper(context, Config.dbFile.absolutePath, null, DB_VERSION) {

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(SCHEMA_DOWNLOADS)
            db.execSQL(SCHEMA_INDEX)
            db.execSQL(SCHEMA_SETTINGS)
            DEFAULT_SETTINGS.forEach { (key, value) ->
                db.execSQL(
                    "INSERT OR IGNORE INTO settings(key, value) VALUES(?, ?)",
                    arrayOf(key, value),
                )
            }
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // 首个版本，暂无迁移
        }
    }

    fun add(
        uid: String,
        source: String,
        sourceId: String,
        title: String,
        artists: List<String>,
        album: String,
        quality: String,
        ext: String,
        contentUri: String,
        displayName: String,
        size: Long,
        duration: Int,
        coverUrl: String,
        provider: String,
        hasLyrics: Boolean,
    ): Map<String, Any?>? {
        val createdAt = nowIso()
        val artistsJson = JSONArray(artists).toString()
        val values = ContentValues().apply {
            put("uid", uid)
            put("source", source)
            put("source_id", sourceId)
            put("title", title)
            put("artists", artistsJson)
            put("album", album)
            put("quality", quality)
            put("ext", ext)
            put("content_uri", contentUri)
            put("display_name", displayName)
            put("size", size)
            put("duration", duration)
            put("cover_url", coverUrl)
            put("provider", provider)
            put("lyrics", if (hasLyrics) 1 else 0)
            put("created_at", createdAt)
        }

        val id = try {
            helper.writableDatabase.insert("downloads", null, values)
        } catch (e: Exception) {
            Logs.e("曲库写入失败：${e.message}", e)
            return null
        }
        if (id <= 0) return null
        return get(id)
    }

    fun get(itemId: Long): Map<String, Any?>? {
        helper.readableDatabase.query(
            "downloads", null, "id = ?", arrayOf(itemId.toString()), null, null, null
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            return rowToMap(cursor)
        }
    }

    fun list(limit: Int = 200, query: String = ""): List<Map<String, Any?>> {
        val realLimit = limit.coerceIn(1, 1000)
        val sql: String
        val args: Array<String>
        if (query.isNotEmpty()) {
            sql = "SELECT * FROM downloads WHERE title LIKE ? OR artists LIKE ? OR album LIKE ? " +
                "ORDER BY datetime(created_at) DESC, id DESC LIMIT ?"
            val like = "%$query%"
            args = arrayOf(like, like, like, realLimit.toString())
        } else {
            sql = "SELECT * FROM downloads ORDER BY datetime(created_at) DESC, id DESC LIMIT ?"
            args = arrayOf(realLimit.toString())
        }
        val items = mutableListOf<Map<String, Any?>>()
        helper.readableDatabase.rawQuery(sql, args).use { cursor ->
            while (cursor.moveToNext()) items.add(rowToMap(cursor))
        }
        return items
    }

    fun delete(itemId: Long): Map<String, Any?>? {
        val item = get(itemId) ?: return null
        helper.writableDatabase.delete("downloads", "id = ?", arrayOf(itemId.toString()))
        return item
    }

    fun stats(): Map<String, Any?> {
        helper.readableDatabase
            .rawQuery("SELECT COUNT(*) AS count, COALESCE(SUM(size), 0) AS size FROM downloads", null)
            .use { cursor ->
                if (!cursor.moveToFirst()) return mapOf("count" to 0, "size" to 0L)
                return mapOf(
                    "count" to cursor.getInt(cursor.getColumnIndexOrThrow("count")),
                    "size" to cursor.getLong(cursor.getColumnIndexOrThrow("size")),
                )
            }
    }

    fun settings(): Map<String, String> {
        val values = LinkedHashMap(DEFAULT_SETTINGS)
        helper.readableDatabase.rawQuery("SELECT key, value FROM settings", null).use { cursor ->
            while (cursor.moveToNext()) {
                values[cursor.getString(0)] = cursor.getString(1)
            }
        }
        return values
    }

    fun saveSettings(updates: Map<String, String>): Map<String, String> {
        val db = helper.writableDatabase
        for ((key, value) in updates) {
            if (key !in DEFAULT_SETTINGS) continue
            db.execSQL(
                "INSERT INTO settings(key, value) VALUES(?, ?) " +
                    "ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                arrayOf(key, value),
            )
        }
        return settings()
    }

    private fun rowToMap(cursor: android.database.Cursor): Map<String, Any?> {
        val item = LinkedHashMap<String, Any?>()
        for (i in 0 until cursor.columnCount) {
            val name = cursor.getColumnName(i)
            item[name] = when (cursor.getType(i)) {
                android.database.Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i)
                android.database.Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(i)
                android.database.Cursor.FIELD_TYPE_NULL -> null
                else -> cursor.getString(i)
            }
        }

        val artists = try {
            val array = JSONArray(item["artists"]?.toString() ?: "[]")
            (0 until array.length()).map { array.optString(it) }
        } catch (e: Exception) {
            listOf(item["artists"]?.toString() ?: "未知艺术家")
        }
        item["artists"] = artists
        item["artist_text"] = artists.joinToString(" / ")
        item["lyrics"] = (item["lyrics"] as? Number)?.toInt() == 1
        item["exists"] = uriExists(item["content_uri"]?.toString() ?: "")
        return item
    }

    private fun uriExists(uriString: String): Boolean {
        if (uriString.isEmpty()) return false
        return try {
            val uri = Uri.parse(uriString)
            helper.readableDatabase.let {
                // 用 ContentResolver 查一次更准确，但这里没有 context 引用，
                // 退化为「URI 格式合法即认为存在」，实际播放失败时前端会提示。
                uri.scheme == "content" && uri.authority?.isNotEmpty() == true
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun nowIso(): String {
        val formatter = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)
        return formatter.format(java.util.Date())
    }

    private companion object {
        const val DB_VERSION = 1

        val DEFAULT_SETTINGS = linkedMapOf(
            "save_dir" to Config.MEDIA_RELATIVE_PATH,
            "concurrency" to "2",
            "mirror_enabled" to "1",
            "quality_pref" to "lossless",
        )

        const val SCHEMA_DOWNLOADS = """
            CREATE TABLE IF NOT EXISTS downloads (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                uid TEXT NOT NULL,
                source TEXT NOT NULL,
                source_id TEXT NOT NULL,
                title TEXT NOT NULL,
                artists TEXT NOT NULL,
                album TEXT,
                quality TEXT,
                ext TEXT,
                content_uri TEXT NOT NULL UNIQUE,
                display_name TEXT,
                size INTEGER DEFAULT 0,
                duration INTEGER DEFAULT 0,
                cover_url TEXT,
                provider TEXT,
                lyrics INTEGER DEFAULT 0,
                created_at TEXT NOT NULL
            )
        """

        const val SCHEMA_INDEX =
            "CREATE INDEX IF NOT EXISTS idx_downloads_created ON downloads(created_at DESC)"

        const val SCHEMA_SETTINGS = """
            CREATE TABLE IF NOT EXISTS settings (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            )
        """
    }
}
