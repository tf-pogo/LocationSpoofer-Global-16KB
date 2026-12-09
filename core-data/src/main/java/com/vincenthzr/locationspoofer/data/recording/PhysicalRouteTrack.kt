package com.vincenthzr.locationspoofer.data.recording

import com.vincenthzr.locationspoofer.data.model.RoutePoint
import com.vincenthzr.locationspoofer.utils.CoordinateUtils
import com.vincenthzr.locationspoofer.utils.GeoMath
import kotlin.math.max
import kotlin.math.min

/**
 * 录制轨迹的内存模型：负责"哪些原始定位值得落点"。
 *
 * 纯内存、无副作用；所有阈值来自 3.0.20 的 `PhysicalRouteTrack`，
 * 目的只有两个：滤掉不可信点、避免在原地抖动时把点数耗光（上限 [MAX_POINTS]）。
 *
 * 坐标始终是 WGS-84（真实 GPS 原始值），不做任何坐标系转换。
 */
class PhysicalRouteTrack(points: List<RoutePoint> = emptyList()) {

    /** 实际落盘的点（去重/过滤后的轨迹） */
    private val recorded: MutableList<RoutePoint> = ArrayList(points)

    /** 对外展示用快照：每次 append 都生成新列表，方便 Compose 观察到变化 */
    private var mapped: List<RoutePoint> = points.toList()

    /** 上一个被接受点的时间戳（elapsedRealtimeNanos）；[resume] 后清空 */
    private var lastFixNanos: Long? = null

    /** 已累计里程（米） */
    var distanceM: Double = 0.0
        private set

    init {
        var total = 0.0
        for (index in 1 until recorded.size) {
            total += distance(recorded[index - 1], recorded[index])
        }
        distanceM = total
    }

    /** 对外展示点（Compose 侧直接渲染） */
    fun businessPoints(): List<RoutePoint> = mapped

    /** 已落点快照（落盘用，避免持有内部可变列表） */
    fun points(): List<RoutePoint> = recorded.toList()

    /** 恢复录制时断开时间连续性判定，避免把"暂停期间的时间差"当成断档/跳点 */
    fun resume() {
        lastFixNanos = null
    }

    /**
     * 尝试把一个定位样本并入轨迹。
     *
     * @param fix 原始定位（WGS-84）
     * @param nowNanos 当前 `SystemClock.elapsedRealtimeNanos()`，用于识别过期定位
     * @return 采样结果；除 [PhysicalRouteIssue.NONE] 外的返回值都表示该点**没有**被落点
     */
    fun append(fix: PhysicalRouteFix, nowNanos: Long): PhysicalRouteIssue {
        if (fix.mock) return PhysicalRouteIssue.MOCK_LOCATION

        val accuracy = fix.accuracyM
        val coordinatesValid = fix.lat.isFinite() &&
            fix.lng.isFinite() &&
            fix.lat >= -90.0 && fix.lat <= 90.0 &&
            fix.lng >= -180.0 && fix.lng <= 180.0
        if (!coordinatesValid) return PhysicalRouteIssue.POOR_ACCURACY
        if (accuracy.isNaN() || accuracy <= 0f || accuracy > MAX_ACCURACY_M) {
            return PhysicalRouteIssue.POOR_ACCURACY
        }

        // 过期/未来定位、时间回退一律丢弃
        val elapsedNanos = fix.elapsedNanos
        if (elapsedNanos <= 0L) return PhysicalRouteIssue.STALE
        if (elapsedNanos > nowNanos) return PhysicalRouteIssue.STALE
        if (nowNanos - elapsedNanos > MAX_FIX_AGE_NANOS) return PhysicalRouteIssue.STALE
        val previousNanos = lastFixNanos
        if (previousNanos != null && elapsedNanos <= previousNanos) return PhysicalRouteIssue.STALE

        val point = RoutePoint(fix.lat, fix.lng)
        val previousPoint = recorded.lastOrNull()
        val segmentMeters = if (previousPoint != null) distance(previousPoint, point) else 0.0

        // 断档：走远了而且中间断了很久，继续连会画出一条假直线
        if (previousPoint != null && segmentMeters > GAP_DISTANCE_M) {
            if (previousNanos == null || elapsedNanos - previousNanos > GAP_TIME_NANOS) {
                return PhysicalRouteIssue.GAP
            }
        }

        // 跳点：位移超过"最大合理速度"，判定为定位漂移
        if (previousNanos != null) {
            val maxReasonable = max(
                MAX_REASONABLE_SPEED_MPS * ((elapsedNanos - previousNanos) / 1e9),
                MIN_SEGMENT_DISTANCE_M,
            )
            if (segmentMeters > maxReasonable) return PhysicalRouteIssue.JUMP
        }

        lastFixNanos = elapsedNanos

        // 原地抖动抽稀：位移小于"精度的一半（且至少 3m、最多 10m）"就不落点
        if (previousPoint != null) {
            val threshold = max(MIN_SEGMENT_DISTANCE_M, min(accuracy.toDouble(), MAX_DEDUPE_ACCURACY_M) * 0.5)
            if (segmentMeters < threshold) return PhysicalRouteIssue.NONE
        }

        if (recorded.size >= MAX_POINTS) return PhysicalRouteIssue.LIMIT

        recorded.add(point)
        mapped = mapped + point
        distanceM += segmentMeters
        return PhysicalRouteIssue.NONE
    }

    private fun distance(from: RoutePoint, to: RoutePoint): Double =
        GeoMath.distance(
            CoordinateUtils.LatLng(from.lat, from.lng),
            CoordinateUtils.LatLng(to.lat, to.lng),
        )

    companion object {
        /** 单条轨迹点数上限（10000 点 ≈ 2.7 小时 @1Hz 且不停留） */
        const val MAX_POINTS: Int = PhysicalRouteDraft.MAX_POINTS

        /** 精度差于 35m 的定位一律丢弃 */
        const val MAX_ACCURACY_M: Float = 35.0f

        /** 抽稀时参与计算的精度上限（精度再好也不会让抽稀阈值低于 3m） */
        private const val MAX_DEDUPE_ACCURACY_M = 10.0

        /** 最小落点间距（米） */
        private const val MIN_SEGMENT_DISTANCE_M = 3.0

        /** 断档判定：单段位移超过 30m ... */
        private const val GAP_DISTANCE_M = 30.0

        /** ... 且两次定位间隔超过 15s 才算断档 */
        private const val GAP_TIME_NANOS = 15_000_000_000L

        /** 最大合理速度 80m/s（288km/h），超过即判跳点 */
        private const val MAX_REASONABLE_SPEED_MPS = 80.0

        /** 定位缓存最大有效期 10s，更旧的定位视为过期 */
        private const val MAX_FIX_AGE_NANOS = 10_000_000_000L
    }
}
