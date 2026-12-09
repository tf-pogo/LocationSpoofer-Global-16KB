package com.vincenthzr.locationspoofer.service

import android.content.Context
import android.content.Intent
import com.vincenthzr.locationspoofer.data.recording.PhysicalRouteCommand
import com.vincenthzr.locationspoofer.data.recording.PhysicalRouteServiceController

/**
 * [PhysicalRouteServiceController] 的实现：把命令变成启动 [PhysicalRouteRecordingService] 的 Intent。
 *
 * `START`/`RESUME` 必须走 `startForegroundService`（服务内部会立刻 `startForeground`），
 * 其余命令用普通 `startService`，避免把"暂停/结束"也升级成前台服务启动限制。
 */
class PhysicalRouteServiceControllerImpl : PhysicalRouteServiceController {

    override fun send(context: Context, command: PhysicalRouteCommand) {
        val intent = Intent(context, PhysicalRouteRecordingService::class.java)
            .setAction(command.name)
        if (command == PhysicalRouteCommand.START || command == PhysicalRouteCommand.RESUME) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }
}
