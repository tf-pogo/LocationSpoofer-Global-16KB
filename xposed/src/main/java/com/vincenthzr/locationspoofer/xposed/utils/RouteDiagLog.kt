package com.vincenthzr.locationspoofer.xposed.utils

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 3.0.76：位置投递诊断日志（纯观测，绝不改变投递行为）。
 *
 * 为什么落盘而不是只打 logcat：
 * 「红线」问题需要看「经过某个路径点的前后几秒，我们到底往目标 App 发了什么」——
 * 这是精确到秒的连续记录（位置/速度/方向/精度/累计距离/第几个路径点）。logcat 是
 * 环形缓冲，诊断导出时这些行往往已经被冲掉；而模块运行在 system_server 里，
 * 有权限直接写 /data/system，跨开机保留，随诊断一起导出。
 *
 * 与 `locationspoofer_step_native.log`（步频引擎日志）分开成两个文件，避免两处
 * writer 抢同一份轮转。
 */
object RouteDiagLog {

    /** system_server 进程（LSPosed 模块）可写；和步频守卫/标记文件同一个目录。 */
    private const val FILE_PATH = "/data/system/locationspoofer_loc_push.log"

    /** 超过就轮转一次，只保留「当前 + 上一份」，约 4000 行 ≈ 1 小时 1Hz 记录。 */
    private const val MAX_BYTES = 512L * 1024L

    private val lock = Any()

    /** SimpleDateFormat 非线程安全，但所有写入都在 [lock] 内，安全。 */
    private val stamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    /**
     * 追加一行。前缀固定为 `<epochMillis> <MM-dd HH:mm:ss.SSS> `，方便用时间戳和
     * App 自己的 logcat 行对齐。
     */
    fun append(message: String) {
        try {
            synchronized(lock) {
                val file = File(FILE_PATH)
                if (file.exists() && file.length() > MAX_BYTES) {
                    val prev = File("$FILE_PATH.1")
                    if (prev.exists()) prev.delete()
                    file.renameTo(prev)
                }
                file.appendText("${System.currentTimeMillis()} ${stamp.format(Date())} $message\n")
            }
        } catch (_: Throwable) {
            // 诊断日志写失败（只读 /data、空间满）绝不能影响定位投递主流程
        }
    }
}
