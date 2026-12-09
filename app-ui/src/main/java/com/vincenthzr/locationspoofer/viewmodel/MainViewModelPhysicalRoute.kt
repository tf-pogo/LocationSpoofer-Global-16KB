package com.vincenthzr.locationspoofer.viewmodel

import androidx.lifecycle.viewModelScope
import com.vincenthzr.locationspoofer.data.recording.PhysicalRouteCommand
import com.vincenthzr.locationspoofer.data.recording.PhysicalRouteRecordingState
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * 实际路线录制（3.0.20 新增功能）的界面入口。
 *
 * 录制状态由 [com.vincenthzr.locationspoofer.data.recording.PhysicalRouteRecorder] 持有，
 * 它同时被前台录制 Service 使用，所以状态机是 Koin single；这里只做转发。
 */

/** 录制状态（录制 Service 与界面共享同一实例） */
val MainViewModel.physicalRouteState: StateFlow<PhysicalRouteRecordingState>
    get() = physicalRouteRecorder.state

/** 开始录制真实 GPS 轨迹（有草稿/正在模拟/未就绪时会被状态机拒绝） */
internal fun MainViewModel.startPhysicalRouteRecording() =
    physicalRouteRecorder.request(PhysicalRouteCommand.START)

internal fun MainViewModel.pausePhysicalRouteRecording() =
    physicalRouteRecorder.request(PhysicalRouteCommand.PAUSE)

internal fun MainViewModel.resumePhysicalRouteRecording() =
    physicalRouteRecorder.request(PhysicalRouteCommand.RESUME)

internal fun MainViewModel.finishPhysicalRouteRecording() =
    physicalRouteRecorder.request(PhysicalRouteCommand.FINISH)

/** 保存录制草稿为收藏路线（WGS84 -> GCJ-02 转换、写库、同步收藏列表都在仓库层完成） */
internal fun MainViewModel.savePhysicalRouteRecording(name: String) {
    viewModelScope.launch { physicalRouteRecorder.save(name) }
}

/** 丢弃未保存的录制草稿 */
internal fun MainViewModel.discardPhysicalRouteDraft() {
    viewModelScope.launch { physicalRouteRecorder.discard() }
}
