package com.ruic.musicdock.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * JSON 取值的便捷扩展。
 *
 * 上游 Python 里到处是 `int(item.get("x") or 0)`、`str(item.get("y") or "")`，
 * 这些扩展让 Kotlin 侧的翻译保持同样的简洁度，同时把类型兜底集中在一处。
 */

/** 等价于 Python 的 `int(float(value or 0))`，对 "320.5" 这类字符串也成立。 */
fun Any?.asInt(): Int = when (this) {
    null, JSONObject.NULL -> 0
    is Int -> this
    is Long -> toInt()
    is Double -> toInt()
    is Float -> toInt()
    is Number -> toInt()
    is Boolean -> if (this) 1 else 0
    is String -> toIntOrNull() ?: toDoubleOrNull()?.toInt() ?: 0
    else -> 0
}

fun Any?.asLong(): Long = when (this) {
    null, JSONObject.NULL -> 0L
    is Long -> this
    is Number -> toLong()
    is Boolean -> if (this) 1L else 0L
    is String -> toLongOrNull() ?: toDoubleOrNull()?.toLong() ?: 0L
    else -> 0L
}

/** 等价于 Python 的 `str(value or "")`；JSON 的 null 一律当空串。 */
fun Any?.asStr(): String = when (this) {
    null, JSONObject.NULL -> ""
    is String -> this
    else -> toString()
}

fun Any?.asJsonObject(): JSONObject? = this as? JSONObject

fun Any?.asJsonArray(): JSONArray? = this as? JSONArray

/** JSONArray 的安全遍历，跳过非对象元素。 */
inline fun JSONArray.forEachObject(action: (JSONObject) -> Unit) {
    for (i in 0 until length()) {
        val item = optJSONObject(i) ?: continue
        action(item)
    }
}

/** 等价于 Python 的 `payload.get(key) or fallback`。 */
fun JSONObject.stringOr(key: String, fallback: String = ""): String {
    val value = opt(key)
    return if (value == null || value == JSONObject.NULL) fallback else value.toString().ifEmpty { fallback }
}
