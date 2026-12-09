package com.vincenthzr.locationspoofer.xposed.utils

import com.vincenthzr.locationspoofer.utils.AltitudeModel
import com.vincenthzr.locationspoofer.utils.CoordinateUtils.LatLng
import com.vincenthzr.locationspoofer.utils.GeoMath
import com.vincenthzr.locationspoofer.utils.MotionRealism
import com.vincenthzr.locationspoofer.utils.RouteMotion
import com.vincenthzr.locationspoofer.utils.RoutePath
import org.json.JSONArray
import org.json.JSONObject

private val EMPTY_DOUBLE_ARRAY = DoubleArray(0)

data class SpoofedMotion(
    val lat: Double,
    val lng: Double,
    val bearing: Float,
    val speed: Float,
    /** 沿路线的累计行进距离（米）；非路线模式恒为 0。 */
    val traveled: Double = 0.0,
    /** 当前所处的平滑段索引；-1 = 非路线模式。 */
    val segment: Int = -1,
    /** 路线总长（米）；非路线模式恒为 0。 */
    val totalDistance: Double = 0.0,
    /** 用户设置的路径点个数；非路线模式恒为 0。 */
    val nodeCount: Int = 0,
    /** 原始路径点的累计距离（诊断用）；非路线模式为空数组。 */
    val nodeDistances: DoubleArray = EMPTY_DOUBLE_ARRAY
)

/**
 * 根据配置和当前时间推导模拟位置：路线模式沿路线插值，摇杆模式按方向和速度推算，其余返回配置里的固定坐标。
 * 路线几何与 App 端共用 [RoutePath]，保证两端对同一时刻算出同一位置。
 */
object RouteEngine {

    /**
     * 摇杆模式：App 约每秒写一次"当前位置 + 方向 + 速度"，两次写入之间在这里按方向和速度往前推算，
     * 让被 Hook 的 App 看到连续移动而不是每秒跳一下。推算时长有上限，防止 App 被杀后位置一直漂走。
     */
    private const val JOYSTICK_MAX_EXTRAPOLATION_MS = 3000L

    // 配置 JSON 只在文件变化时才重新解析，同一个 JSONArray 实例对应同一条路线，按实例缓存即可
    @Volatile private var cachedRouteArray: JSONArray? = null
    @Volatile private var cachedPath: RoutePath? = null

    private fun routePath(routeArray: JSONArray): RoutePath {
        val cached = cachedPath
        if (routeArray === cachedRouteArray && cached != null) return cached
        val points = ArrayList<LatLng>(routeArray.length())
        for (i in 0 until routeArray.length()) {
            val obj = routeArray.optJSONObject(i) ?: continue
            points += LatLng(obj.optDouble("lat", 0.0), obj.optDouble("lng", 0.0))
        }
        return RoutePath(points).also {
            cachedPath = it
            cachedRouteArray = routeArray
        }
    }

    private fun extrapolateJoystick(config: JSONObject, now: Long, base: LatLng, bearing: Float): SpoofedMotion {
        val speed = config.optDouble("speed_m_s", 0.0)
        val startTime = config.optLong("start_timestamp", 0L)
        if (speed <= 0.0 || startTime <= 0L) return SpoofedMotion(base.lat, base.lng, bearing, 0f)

        val elapsedSec = (now - startTime).coerceIn(0L, JOYSTICK_MAX_EXTRAPOLATION_MS) / 1000.0
        val pos = GeoMath.destination(base, bearing.toDouble(), speed * elapsedSec)
        return SpoofedMotion(pos.lat, pos.lng, bearing, speed.toFloat())
    }

    fun calculateCurrentPosition(config: JSONObject, now: Long = System.currentTimeMillis()): SpoofedMotion {
        val base = LatLng(config.optDouble("lat", 0.0), config.optDouble("lng", 0.0))
        val baseBearing = config.optDouble("sim_bearing", 0.0).toFloat()
        val routeArray = config.optJSONArray("route_points")

        if (!config.optBoolean("is_route_mode", false) || routeArray == null || routeArray.length() < 2) {
            if (config.optString("sim_mode") == "JOYSTICK") {
                return extrapolateJoystick(config, now, base, baseBearing)
            }
            return SpoofedMotion(base.lat, base.lng, baseBearing, 0f)
        }

        val path = routePath(routeArray)
        if (!path.isValid) return SpoofedMotion(base.lat, base.lng, baseBearing, 0f)

        val speed = config.optDouble("speed_m_s", 3.0).coerceAtLeast(0.1)
        val rawStartTime = config.optLong("start_timestamp", 0L)
        val startTime = if (rawStartTime > 0L) rawStartTime else now
        val elapsedSec = (now - startTime).coerceAtLeast(0L) / 1000.0
        val realism = realismSession(config, startTime)
        // 暂停后继续时，路线从暂停处的累计距离接着走（start_timestamp 重置为继续的时刻）
        val offset = config.optDouble("route_distance_offset", 0.0).coerceAtLeast(0.0)
        val stopAtDest = config.optBoolean("stop_at_destination", false)
        val total = path.totalDistance

        // 平滑路线：起步按 v/a 渐变加速 + 终点按制动距离 v²/(2b) 渐变减速（"到达后停下"模式），
        // 配速曲线全程连续，不再有起步全速/急停的配速红线。
        // 3.0.78：是否走起步渐变由 route_skip_ramp 显式决定，而不是靠 offset 猜：
        //   - 首次开始 / 暂停恢复 → false：仍走 rampUpFactor，从静止平滑起步（物理正确）
        //   - 运行中调速 → true：跳过 ramp。否则 start_timestamp 被重置、elapsedSec 归零，
        //     速度会先掉到 0 再在 T=v/a（3 m/s ≈3.8 s、5 m/s ≈6.3 s）内爬回，
        //     观感是"急停再起步"，还容易被目标 App 判成"疑似暂停"（红实线）
        val rampUp = !config.optBoolean("route_skip_ramp", false)
        val baseTraveled = if (rampUp) {
            realism.distanceRamped(speed, elapsedSec)
        } else {
            realism.distance(speed, elapsedSec)
        }
        val natural = config.optInt("speed_fluctuation_pct", 0) > 0
        // 3.0.72：疲劳 + 中途停顿的慢配速包络（秒~分钟级，远慢于起步渐变 1.8~12s）。
        // 用「名义里程」破循环（真实距离依赖速度、速度又依赖疲劳）；把包络当缓变乘法因子，
        // 到一阶满足 speed≈d(distance)/dt，且跨进程一致（一阶近似误差<1%）。
        val pace = if (natural) {
            val nominalKm = (offset + baseTraveled) / 1000.0
            val durSec = total / speed
            RouteMotion.paceEnvelope(
                elapsedSec,
                config.optLong("route_lateral_seed", rawStartTime),
                durSec,
                nominalKm
            )
        } else 1.0
        val traveledRaw = offset + baseTraveled * pace
        val traveled = RouteMotion.decelTraveled(traveledRaw, total, stopAtDest, speed)
        val pos = path.positionAt(traveled, stopAtDest)

        // 横向自然偏移（原版 3.0.18+ 的"平滑路线"）：位置围绕路线做平滑摆动，
        // 消除轨迹完美贴线的机器特征；起终点仍精确落在路线上。
        // 3.0.71：幅度 1.8m → 0.6m（1.8m 的航向摆动达 ±35°，被运动 App 当 GPS 漂移判成弱信号，
        // 真机表现为轨迹"红绿相间"；见 RouteMotion.DEFAULT_LATERAL_AMPLITUDE_M）。
        val latLng = if (config.optBoolean("route_lateral_deviation", true) && !pos.arrived) {
            RouteMotion.applyLateral(
                pos.lat, pos.lng, pos.bearing.toDouble(),
                config.optLong("route_lateral_seed", rawStartTime),
                traveled, total
            )
        } else {
            LatLng(pos.lat, pos.lng)
        }

        // 3.0.78：与 baseTraveled 同源的 rampUp 判定，调速时不重新触发起步 ramp。
        val effectiveSpeed = if (rampUp) {
            realism.speedRamped(speed, elapsedSec)
        } else {
            realism.speed(speed, elapsedSec)
        }
        val currentSpeed = if (pos.arrived) 0f else (
            effectiveSpeed *
                RouteMotion.decelSpeedFactor(traveledRaw, total, stopAtDest, speed) *
                pace
            ).toFloat()
        // 3.0.72：上报的方位角叠加确定性摆动（低速摆大、高速摆小），几何仍用切线；
        // speed_fluctuation_pct=0 时 bearing() 内部退化回精确切线（3.0.71 行为）。
        val reportBearing = realism.bearing(pos.bearing.toDouble(), speed, elapsedSec)
        return SpoofedMotion(
            lat = latLng.lat,
            lng = latLng.lng,
            bearing = reportBearing,
            speed = currentSpeed,
            traveled = traveled,
            segment = pos.segment,
            totalDistance = total,
            nodeCount = path.points.size,
            nodeDistances = path.nodeDistances
        )
    }

    /**
     * 当前位置的海拔：基准海拔 ± 变化范围内随地形起伏，叠加随机强度对应的缓慢漂移（见 [AltitudeModel]），
     * 各进程对同一时刻给出一致的值。旧版配置没有变化范围字段时，按随机强度的漂移幅度处理。
     */
    fun realisticAltitude(config: JSONObject, now: Long = System.currentTimeMillis()): Double {
        val base = config.optDouble("altitude", 25.0)
        val drift = MotionRealism.Level.fromId(config.optInt("realism_level", MotionRealism.Level.OFF.id)).altitudeAmplitudeM
        val variation = config.optDouble("altitude_variation_m", drift)
        if (variation <= 0.0) return base
        val pos = calculateCurrentPosition(config, now)
        return AltitudeModel.altitude(base, variation, drift, pos.lat, pos.lng, now)
    }

    /** 配置里缺少真实度字段（旧版 App 写的配置）时按"关闭 + 不浮动"处理，行为与旧版一致 */
    fun realismSession(config: JSONObject, startTimestamp: Long = config.optLong("start_timestamp", 0L)): MotionRealism.Session =
        MotionRealism.session(
            startTimestamp,
            config.optInt("realism_level", MotionRealism.Level.OFF.id),
            config.optInt("speed_fluctuation_pct", 0)
        )
}
