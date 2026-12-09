package com.vincenthzr.locationspoofer.utils

import java.io.File

/**
 * 3.0.88：读取内核 `boot_id`，用于区分「进程被系统回收后重启」与「手机真的重启过」。
 *
 * 语义需求（用户 m06410）：模拟要保活到「App 内主动关闭」或「手机重启」为止——进程被杀要
 * 自动恢复，手机重启则不该再自己爬起来。两者在 `START_STICKY` / `BOOT_COMPLETED` 上看起来
 * 一样（都是 intent == null / 开机广播），只有 boot_id 能分辨。
 *
 * 读不到（非常规内核、SELinux 拒绝）时返回空串，调用方按「无法判定」处理——宁可恢复也不
 * 静默丢会话。
 */
object BootId {

    @Volatile
    private var cached: String? = null

    fun current(): String {
        cached?.let { return it }
        val value = runCatching {
            File("/proc/sys/kernel/random/boot_id").readText().trim()
        }.getOrNull().orEmpty()
        if (value.isNotEmpty()) cached = value
        return value
    }
}