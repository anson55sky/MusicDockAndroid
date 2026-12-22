package com.ruic.musicdock.core

import android.util.Log

/**
 * 统一日志出口。
 *
 * 上游项目有一条硬规矩：禁止裸 print，一律走统一日志组件。
 * Android 侧的等价物就是这里——不要在其他文件里直接调 Log.x。
 */
object Logs {

    private const val TAG = "MusicDock"

    fun d(message: String) {
        Log.d(TAG, message)
    }

    fun i(message: String) {
        Log.i(TAG, message)
    }

    fun w(message: String, throwable: Throwable? = null) {
        if (throwable != null) Log.w(TAG, message, throwable) else Log.w(TAG, message)
    }

    fun e(message: String, throwable: Throwable? = null) {
        if (throwable != null) Log.e(TAG, message, throwable) else Log.e(TAG, message)
    }
}
