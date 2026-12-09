package com.vincenthzr.locationspoofer.data.motion

import com.vincenthzr.locationspoofer.data.model.RoutePoint
import com.vincenthzr.locationspoofer.data.repository.LocationRepository
import com.vincenthzr.locationspoofer.utils.ConfigManager
import org.json.JSONArray
import org.json.JSONObject

/** [MotionController] 的生产实现：只改配置里的运动字段，路线保存到"已保存路线" */
class ConfigMotionSink(
    private val locationRepository: LocationRepository,
    private val configManager: ConfigManager
) : MotionController.MotionSink {

    /** 非路线模式，Xposed 端在两次写入之间按方向和速度推算位置（见 RouteEngine 的 JOYSTICK 分支） */
    override suspend fun writeManual(lat: Double, lng: Double, bearing: Float, speedMs: Double, timestamp: Long) {
        locationRepository.patchConfig(cadenceSpeedOverride = speedMs) { json ->
            configManager.putPosition(json, lat, lng)
            json.put("is_route_mode", false)
            json.put("sim_mode", "JOYSTICK")
            json.put("sim_bearing", bearing.toDouble())
            json.put("speed_m_s", speedMs)
            // 3.0.81：摇杆速度同时也是步频依据。3.0.82 起通过 cadenceSpeedOverride 真正生效
            // （putPersistentSettings 会覆盖这个键，见 ConfigManager.patchConfig）。
            json.put("cadence_speed_m_s", speedMs)
            json.put("start_timestamp", timestamp)
        }
    }

    override suspend fun writeRoute(
        lat: Double,
        lng: Double,
        bearing: Float,
        preset: MotionController.SpeedPreset,
        points: List<RoutePoint>,
        startTimestamp: Long,
        distanceOffset: Double,
        stopAtDestination: Boolean,
        lateralDeviation: Boolean,
        lateralSeed: Long,
        skipRamp: Boolean
    ) {
        val routeArray = JSONArray().apply { points.forEach { put(JSONObject().put("lat", it.lat).put("lng", it.lng)) } }
        locationRepository.patchConfig(cadenceSpeedOverride = preset.speedMs) { json ->
            configManager.putPosition(json, lat, lng)
            json.put("is_route_mode", true)
            json.put("route_points", routeArray)
            json.put("sim_mode", preset.name)
            json.put("sim_bearing", bearing.toDouble())
            json.put("speed_m_s", preset.speedMs)
            // 3.0.60：步频专用速度通道（只喂 cadence，不参与位置计算）。路线模式下两者相等，
            // 定点模式只有这条会更新，从而让"自定义速度"在定点也决定步频。
            json.put("cadence_speed_m_s", preset.speedMs)
            json.put("start_timestamp", startTimestamp)
            json.put("route_distance_offset", distanceOffset)
            json.put("stop_at_destination", stopAtDestination)
            // 平滑路线：横向偏移开关 + 种子（Xposed 端 RouteEngine 按同一公式读这两个字段）
            json.put("route_lateral_deviation", lateralDeviation)
            json.put("route_lateral_seed", lateralSeed)
            // 3.0.78：调速时才置 true——Xposed 端据此跳过起步渐变，
            // 否则调速会让速度先掉到 0 再爬回来（暂停恢复仍走渐变，保持从静止平滑启动）。
            json.put("route_skip_ramp", skipRamp)
        }
    }

    override suspend fun saveRoute(name: String, points: List<RoutePoint>) {
        locationRepository.insertSavedRoute(name, points)
    }
}
