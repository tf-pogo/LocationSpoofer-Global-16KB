package com.vincenthzr.locationspoofer.data.recording

import android.content.Context

/**
 * 把录制命令变成跨进程动作的抽象。
 *
 * 录制状态机常驻宿主进程，而前台采样必须由 `Service` 持有（Android 后台定位限制）。
 * 界面/仓库只依赖这个接口下发命令，不直接持有 `Intent`，便于测试时替换成假实现。
 */
interface PhysicalRouteServiceController {

    /**
     * 下发一条录制命令。
     *
     * `START`/`RESUME` 应以 `startForegroundService` 启动（服务会立刻 `startForeground`），
     * 其余命令用 `startService` 即可。
     */
    fun send(context: Context, command: PhysicalRouteCommand)
}
