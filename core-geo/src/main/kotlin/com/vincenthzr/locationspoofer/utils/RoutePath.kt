package com.vincenthzr.locationspoofer.utils

import com.vincenthzr.locationspoofer.utils.CoordinateUtils.LatLng
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

object GeoMath {
    const val EARTH_RADIUS_M = 6378137.0

    fun distance(a: LatLng, b: LatLng): Double {
        val dLat = Math.toRadians(b.lat - a.lat)
        val dLng = Math.toRadians(b.lng - a.lng)
        val h = sin(dLat / 2).pow(2) + cos(Math.toRadians(a.lat)) * cos(Math.toRadians(b.lat)) * sin(dLng / 2).pow(2)
        return 2 * EARTH_RADIUS_M * atan2(sqrt(h), sqrt(1 - h))
    }

    /** 从 from 指向 to 的方位角（度，正北为 0，顺时针） */
    fun bearing(from: LatLng, to: LatLng): Float {
        val lat1 = Math.toRadians(from.lat)
        val lat2 = Math.toRadians(to.lat)
        val dLng = Math.toRadians(to.lng - from.lng)
        val y = sin(dLng) * cos(lat2)
        val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLng)
        return ((Math.toDegrees(atan2(y, x)) + 360.0) % 360.0).toFloat()
    }

    /** 从 start 沿 bearing 方向前进 meters 米后的位置 */
    fun destination(start: LatLng, bearingDeg: Double, meters: Double): LatLng {
        val angular = meters / EARTH_RADIUS_M
        val bearingRad = Math.toRadians(bearingDeg)
        val lat1 = Math.toRadians(start.lat)
        val lng1 = Math.toRadians(start.lng)
        val lat2 = asin(sin(lat1) * cos(angular) + cos(lat1) * sin(angular) * cos(bearingRad))
        val lng2 = lng1 + atan2(sin(bearingRad) * sin(angular) * cos(lat1), cos(angular) - sin(lat1) * sin(lat2))
        return LatLng(Math.toDegrees(lat2), Math.toDegrees(lng2))
    }
}

// ===== 顶点圆弧倒角（3.0.73）=====
// 折线路径在顶点处方向"瞬间跳变"（heading 角速度 ∞），App 的漂移/多径过滤器会把
// 这种瞬时突变判成弱信号，轨迹上显示为红线。这里把每个拐角替换成一段与两侧直线相切的
// 圆弧，让 heading 在拐角处连续变化；直线段保持笔直，起终点精确保留。
private const val CORNER_MIN_ANGLE_RAD = 0.02   // ~1.15°，小于此视为直线，跳过
private const val ARC_SAMPLE_ANGLE_RAD = 0.14   // ~8°，弧点之间最大方向角差
private const val CORNER_CUT_FRACTION = 0.4     // 切点最多吃掉短边的 40%
private const val CORNER_D_MAX_M = 3.0          // 圆弧顶点比拐角内缩的深度上限
private const val CORNER_R_MIN_M = 1.5
private const val CORNER_R_MAX_M = 8.0
private const val M_PER_DEG_LAT = 111_320.0

private fun smoothCorners(raw: List<LatLng>): List<LatLng> {
    if (raw.size < 3) return raw
    val out = ArrayList<LatLng>(raw.size + 16)
    out.add(raw[0])
    for (i in 1 until raw.size - 1) {
        appendCorner(out, raw[i - 1], raw[i], raw[i + 1])
    }
    out.add(raw.last())
    return out
}

private fun appendCorner(out: MutableList<LatLng>, prev: LatLng, corner: LatLng, next: LatLng) {
    // 以 corner 为原点的局部平面坐标（米）
    val mPerDegLng = M_PER_DEG_LAT * cos(Math.toRadians(corner.lat))
    fun toLocal(p: LatLng): DoubleArray = doubleArrayOf(
        (p.lng - corner.lng) * mPerDegLng,
        (p.lat - corner.lat) * M_PER_DEG_LAT
    )
    fun toLatLng(x: Double, y: Double): LatLng =
        LatLng(corner.lat + y / M_PER_DEG_LAT, corner.lng + x / mPerDegLng)

    val pPrev = toLocal(prev)
    val pNext = toLocal(next)

    // 入方向 dIn（prev → corner）、出方向 dOut（corner → next）
    val vInX = -pPrev[0]
    val vInY = -pPrev[1]
    val lenIn = sqrt(vInX * vInX + vInY * vInY)
    val vOutX = pNext[0]
    val vOutY = pNext[1]
    val lenOut = sqrt(vOutX * vOutX + vOutY * vOutY)
    if (lenIn < 1e-6 || lenOut < 1e-6) {
        out.add(corner)
        return
    }

    val dInX = vInX / lenIn
    val dInY = vInY / lenIn
    val dOutX = vOutX / lenOut
    val dOutY = vOutY / lenOut
    val theta = acos((dInX * dOutX + dInY * dOutY).coerceIn(-1.0, 1.0))
    val cross = dInX * dOutY - dInY * dOutX // >0 左转(CCW)，<0 右转(CW)

    if (theta < CORNER_MIN_ANGLE_RAD) {
        out.add(corner)
        return
    }

    val tanHalf = tan(theta / 2.0)
    val cosHalf = cos(theta / 2.0)
    val maxCut = minOf(lenIn, lenOut) * CORNER_CUT_FRACTION
    var radius = minOf(
        maxCut / tanHalf,                       // 切点不超出短边
        CORNER_D_MAX_M / (1.0 / cosHalf - 1.0), // 内缩深度 ≤ D_MAX
        CORNER_R_MAX_M
    )
    if (radius < CORNER_R_MIN_M) radius = CORNER_R_MIN_M
    var t = radius * tanHalf
    if (t > lenIn || t > lenOut) { // 极短边兜底
        t = minOf(lenIn, lenOut)
        radius = t / tanHalf
    }

    val tInX = -dInX * t
    val tInY = -dInY * t
    val sgn = if (cross >= 0.0) 1.0 else -1.0
    // nIn = rotate(dIn, sgn*90°) = (-sgn*dInY, sgn*dInX)，圆心 C = T_in + nIn*R
    val cX = tInX - sgn * dInY * radius
    val cY = tInY + sgn * dInX * radius
    val r0X = tInX - cX
    val r0Y = tInY - cY

    out.add(toLatLng(tInX, tInY))
    val segments = maxOf(1, ceil(theta / ARC_SAMPLE_ANGLE_RAD).toInt())
    for (k in 1..segments) {
        val phi = sgn * theta * k / segments
        val c = cos(phi)
        val s = sin(phi)
        out.add(toLatLng(cX + r0X * c - r0Y * s, cY + r0X * s + r0Y * c))
    }
}

/**
 * 一条路线上"已行进距离 → 位置"的映射，App 和 Xposed 两端共用，保证两边对同一距离算出同一位置。
 *
 * 规则：首尾相距 5 米以内视为闭环，走到终点后从起点继续；否则走到终点后原路折返，来回往复。
 * stopAtDestination 为真时走到终点就停下。
 *
 * 内部先对折线顶点做圆弧倒角（smoothCorners），消除拐角处的瞬时转向；
 * 公开的 points 仍暴露原始点，positionAt/totalDistance 基于平滑后的点。
 */
class RoutePath(val points: List<LatLng>) {

    data class Position(
        val lat: Double,
        val lng: Double,
        val bearing: Float,
        val arrived: Boolean,
        /** 当前所处的平滑段索引（3.0.76 诊断用；-1 = 未计算）。 */
        val segment: Int = -1
    )

    private val smoothed: List<LatLng> = smoothCorners(points)

    /**
     * 原始折线每个顶点沿「原始折线」的累计距离（米）。
     *
     * 3.0.76 诊断用：平滑会切掉拐角，`cumulative` 是平滑后点的距离，和用户实际打出来的
     * 路径点对不上。这里单独保留原始累计距离，用于把 `traveled` 对回「第几个路径点」。
     */
    val nodeDistances: DoubleArray = DoubleArray(points.size).also { nd ->
        for (i in 1 until points.size) nd[i] = nd[i - 1] + GeoMath.distance(points[i - 1], points[i])
    }

    private val cumulative: DoubleArray = DoubleArray(smoothed.size).also { cum ->
        for (i in 1 until smoothed.size) cum[i] = cum[i - 1] + GeoMath.distance(smoothed[i - 1], smoothed[i])
    }

    val totalDistance: Double = if (smoothed.isEmpty()) 0.0 else cumulative.last()
    val isClosedLoop: Boolean = points.size >= 2 && GeoMath.distance(points.first(), points.last()) <= 5.0
    val isValid: Boolean get() = smoothed.size >= 2 && totalDistance > 0.0

    fun positionAt(distanceTraveled: Double, stopAtDestination: Boolean): Position {
        require(isValid) { "route needs at least two distinct points" }
        val traveled = distanceTraveled.coerceAtLeast(0.0)

        if (stopAtDestination && traveled >= totalDistance) {
            val last = smoothed.last()
            return Position(
                last.lat, last.lng,
                GeoMath.bearing(smoothed[smoothed.size - 2], last),
                arrived = true,
                segment = smoothed.size - 2
            )
        }

        val forward: Boolean
        val along: Double
        if (isClosedLoop) {
            forward = true
            along = traveled % totalDistance
        } else {
            val cycle = totalDistance * 2
            val inCycle = traveled % cycle
            forward = inCycle <= totalDistance
            along = if (forward) inCycle else cycle - inCycle
        }

        var seg = 0
        while (seg < smoothed.size - 2 && cumulative[seg + 1] < along) seg++
        val from = smoothed[seg]
        val to = smoothed[seg + 1]
        val segLen = (cumulative[seg + 1] - cumulative[seg]).coerceAtLeast(0.0001)
        val ratio = ((along - cumulative[seg]) / segLen).coerceIn(0.0, 1.0)
        val bearing = if (forward) GeoMath.bearing(from, to) else GeoMath.bearing(to, from)
        return Position(
            from.lat + (to.lat - from.lat) * ratio,
            from.lng + (to.lng - from.lng) * ratio,
            bearing,
            arrived = false,
            segment = seg
        )
    }
}
