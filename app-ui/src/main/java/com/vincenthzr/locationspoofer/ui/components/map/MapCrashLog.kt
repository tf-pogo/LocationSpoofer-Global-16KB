package com.vincenthzr.locationspoofer.ui.components.map

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 地图层轻量崩溃/异常持久化记录。
 *
 * 目的：真机反馈“选收藏路线闪退”时，用户往往抓不到 logcat。这里把地图控制器每一层
 * 被 guardedMapOp 捕获的异常，以及关键绘制步骤的开始/失败，落盘到
 * `Android/data/<pkg>/files/map-crash-<日期>.log`，便于用户直接取回。
 * 仅记录异常与非正常路径，不记录每次正常调用，避免刷盘。
 */
object MapCrashLog {

    private const val TAG = "MapCrash"
    @Volatile private var dir: File? = null
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    fun init(context: Context) {
        if (dir != null) return
        dir = runCatching { context.applicationContext.getExternalFilesDir(null) }
            .getOrNull() ?: context.applicationContext.filesDir
    }

    fun record(t: Throwable, where: String) {
        Log.e(TAG, "[$where] failed", t)
        write(where, Log.getStackTraceString(t))
    }

    fun mark(where: String, detail: String = "") {
        write(where, detail)
    }

    private fun write(where: String, body: String) {
        val d = dir ?: return
        runCatching {
            val day = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
            val f = File(d, "map-crash-$day.log")
            val line = "${fmt.format(Date())} [$where] $body\n"
            f.appendText(line)
        }
    }
}
