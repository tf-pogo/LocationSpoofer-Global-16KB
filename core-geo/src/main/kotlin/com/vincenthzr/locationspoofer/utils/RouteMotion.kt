package com.vincenthzr.locationspoofer.utils

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor

/**
 * 路线运动的平滑包络：起步加速、终点减速、横向自然偏移。
 *
 * 全部是从 (seed, 速度, 距离/时间) 到结果的确定性闭式函数——system_server 与每个被 Hook 的
 * App 进程各自独立计算也得到相同位置，这是跨进程一致性的硬约束（同 [MotionRealism]）。
 *
 * 加减速的时长/距离不固定，而是由设定速度按物理规律推导：
 * - 起步：恒定加速度 [RAMP_ACCEL_MS2]，T = v/a（步行 ≈1.8s、跑步 3 m/s ≈3.8s、骑行 8 m/s ≈10s）；
 * - 收尾：恒定减速度 [DECEL_MS2] 对应的制动距离 D = v²/(2b)（跑步 3 m/s ≈5m、骑行 8 m/s ≈36m）。
 */
object RouteMotion {

    /** 起步加速度（m/s²）：接近人自然起步（步态启动研究里舒适起步峰值约 0.9–1.2） */
    const val RAMP_ACCEL_MS2 = 0.8

    /** 收尾减速度（m/s²）：略高于起步（人停止比起步更果断） */
    const val DECEL_MS2 = 0.9

    /** 起步时长的上下限（秒）：极低速不瞬启，极高速（车载）也不拖太久 */
    const val RAMP_SEC_MIN = 1.5
    const val RAMP_SEC_MAX = 12.0

    /** 制动距离的上下限（米） */
    const val DECEL_ZONE_MIN_M = 3.0
    const val DECEL_ZONE_MAX_M = 60.0

    /** 起步渐变时长：T = v/a，按设定速度推导 */
    fun rampSecFor(speedMs: Double): Double =
        (speedMs / RAMP_ACCEL_MS2).coerceIn(RAMP_SEC_MIN, RAMP_SEC_MAX)

    /** 收尾减速距离：D = v²/(2b)，按设定速度推导 */
    fun decelZoneM(speedMs: Double): Double =
        (speedMs * speedMs / (2.0 * DECEL_MS2)).coerceIn(DECEL_ZONE_MIN_M, DECEL_ZONE_MAX_M)

    /**
     * 起步渐变因子：smoothstep(t / T)，0→1，导数在两端为 0。
     * t<=0 返回 0，t>=T 返回 1。
     */
    fun rampUpFactor(elapsedSec: Double, speedMs: Double): Double {
        val t = (elapsedSec / rampSecFor(speedMs)).coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    /**
     * ∫₀ᵗ rampUpFactor(τ) dτ 的闭式解（用于累计距离）。
     * smoothstep 的积分：T·(u³ − u⁴/2)，t 超过 T 后为 T/2 + (t − T)。
     */
    fun rampUpIntegral(elapsedSec: Double, speedMs: Double): Double {
        val t = elapsedSec.coerceAtLeast(0.0)
        val T = rampSecFor(speedMs)
        return if (t >= T) {
            T / 2.0 + (t - T)
        } else {
            val u = t / T
            T * (u * u * u - u * u * u * u / 2.0)
        }
    }

    /**
     * 收尾减速：把"原始已走距离"映射为"减速后已走距离"。
     * 距终点 [decelZoneM] 米内：traveled_final = total − D·(2s² − s³)，s = 剩余/D。
     * 性质：入口速度连续（斜率 1）、到达时速度为 0（斜率 0）、单调、有限时间精确到达终点。
     */
    fun decelTraveled(traveledRaw: Double, total: Double, stopAtDestination: Boolean, speedMs: Double): Double {
        if (!stopAtDestination) return traveledRaw
        val d = decelZoneM(speedMs)
        val rem = total - traveledRaw
        if (rem >= d) return traveledRaw
        if (rem <= 0.0) return total
        val s = rem / d
        return total - d * (2.0 * s * s - s * s * s)
    }

    /** 收尾减速对报告速度的乘法因子：f′(s) = 4s − 3s²，入口 1 → 到达 0 */
    fun decelSpeedFactor(traveledRaw: Double, total: Double, stopAtDestination: Boolean, speedMs: Double): Double {
        if (!stopAtDestination) return 1.0
        val d = decelZoneM(speedMs)
        val rem = total - traveledRaw
        if (rem >= d) return 1.0
        if (rem <= 0.0) return 0.0
        val s = rem / d
        return (4.0 * s - 3.0 * s * s).coerceIn(0.0, 1.0)
    }

    /**
     * 疲劳衰减因子：跑得越久越慢（借鉴 NekoSportsWorldTool `generator.rs:96`）。
     * ≤0.5km 恒 1.03（起步略快），之后每公里 −0.06，下限 0.80；约 4.33km 后触底。
     *
     * 入参是「名义里程」而非真实已走距离：真实已走距离依赖速度、速度又依赖疲劳，会互相递归。
     * 名义里程 = elapsedSec × speed / 1000（假设匀速下的里程），只依赖时间，打破循环。
     */
    fun fatigueFactor(nominalKm: Double): Double {
        return if (nominalKm <= 0.5) 1.03
        else (1.03 - 0.06 * (nominalKm - 0.5)).coerceAtLeast(0.80)
    }

    /**
     * 中途停顿/减速（等红灯、喘气、系鞋带）：1~2 个余弦凹陷（借鉴 `generator.rs:65-82`）。
     * 中心在 [0.15, 0.75]·durSec、半宽 25~55s、深 8~16%，全部由 (seed) 确定性生成；
     * 凹陷形状 `1 − depth·0.5·(1 + cos(π(t−c)/hw))`，两侧连续、峰值处最慢。
     * 多个凹陷相乘，故同一时刻最多叠加；窗口外因子恒 1（不影响其它段）。
     */
    fun dipFactor(tSec: Double, seed: Long, durSec: Double): Double {
        if (durSec <= 0.0) return 1.0
        val n = if (hash01(seed, 0x0D10L) < 0.5) 1 else 2
        var f = 1.0
        for (i in 0 until n) {
            val center = (0.15 + 0.60 * hash01(seed, 0x50A0L + i)) * durSec
            val halfWidth = 25.0 + 30.0 * hash01(seed, 0x81D0L + i)   // 25~55s
            val depth = 0.08 + 0.08 * hash01(seed, 0xAE11L + i)        // 8~16%
            if (abs(tSec - center) < halfWidth) {
                f *= 1.0 - depth * 0.5 * (1.0 + cos(PI * (tSec - center) / halfWidth))
            }
        }
        return f
    }

    /**
     * 配速慢包络 = 疲劳 × 中途停顿。二者都是「慢变量」（秒级到分钟级，远慢于起步渐变 1.8~12s），
     * 所以把整个包络当成一个随时间缓变的乘法因子，同时乘进速度与累计距离，保证
     * `speed ≈ d(distance)/dt` 到一阶成立，且各进程对同一时刻算出同一结果（一阶近似，误差 <1%）。
     */
    fun paceEnvelope(tSec: Double, seed: Long, durSec: Double, nominalKm: Double): Double =
        fatigueFactor(nominalKm) * dipFactor(tSec, seed, durSec)

    /**
     * 横向自然偏移（移植自原版 3.0.18+ 的"平滑路线"）：位置不精确贴在折线上，
     * 而是围绕路线做 ±[amplitudeM] 的平滑摆动；路线首尾 [TAPER_M] 米内偏移收敛为 0，
     * 保证起点/终点仍精确落在路线上。
     *
     * 3.0.75：用确定性伪随机平滑噪声替代旧的三正弦叠加。
     * 旧版三正弦（波长 47/21/9m）是「严格周期相关噪声」——运动 App 的多径/漂移过滤器会把
     * 正弦峰谷判成弱信号并按周期画出红段（真机"红绿相间、近等间隔"）。3.0.71 只把幅度
     * 1.8m→0.6m（航向摆动 ±35°→±14°），但 0.6m 真机仍红，说明 App 抓的是「周期」而非
     * 「幅度」。真实 GPS 的横向噪声是随机游走而非固定波长正弦。这里改成按 [LATERAL_CELL_M]
     * 米分桶的确定性伪随机值 + Catmull-Rom 平滑插值（C1 连续，无固定周期），航向摆动
     * 降到 ~±4°（随机非周期），同时保留「不完美贴线」的自然感。
     */
    fun lateralOffsetM(seed: Long, traveledM: Double, totalM: Double, amplitudeM: Double = DEFAULT_LATERAL_AMPLITUDE_M): Double {
        if (amplitudeM <= 0.0 || totalM <= 0.0) return 0.0
        val cell = traveledM / LATERAL_CELL_M
        val i = floor(cell).toLong()
        val frac = cell - i
        // 4 个相邻桶的确定性伪随机值（同 seed 跨进程一致），Catmull-Rom 平滑插值
        val v0 = hash01(seed, LATERAL_SALT + i - 1)
        val v1 = hash01(seed, LATERAL_SALT + i)
        val v2 = hash01(seed, LATERAL_SALT + i + 1)
        val v3 = hash01(seed, LATERAL_SALT + i + 2)
        // Catmull-Rom 在节点间会过冲（本身是三次插值，不保证落在 v0..v3 的极值内），
        // 3.0.79：这里夹到 [-1,1]，保证 |offset| 严格不超过 amplitudeM。
        val n = (catmullRom(v0, v1, v2, v3, frac) * 2.0 - 1.0).coerceIn(-1.0, 1.0)
        val taper = (minOf(traveledM, totalM - traveledM, TAPER_M) / TAPER_M).coerceIn(0.0, 1.0)
        return amplitudeM * n * taper
    }

    /** 把横向偏移施加到沿线位置：沿 bearing + 90° 方向平移 offsetM 米 */
    fun applyLateral(
        lat: Double,
        lng: Double,
        bearingDeg: Double,
        seed: Long,
        traveledM: Double,
        totalM: Double,
        amplitudeM: Double = DEFAULT_LATERAL_AMPLITUDE_M
    ): CoordinateUtils.LatLng {
        val off = lateralOffsetM(seed, traveledM, totalM, amplitudeM)
        if (off == 0.0) return CoordinateUtils.LatLng(lat, lng)
        return GeoMath.destination(CoordinateUtils.LatLng(lat, lng), bearingDeg + 90.0, off)
    }

    /** 端部渐隐距离（米） */
    private const val TAPER_M = 4.0

    /** 横向偏移分桶长度（米）：每 [LATERAL_CELL_M] 米采一个确定性伪随机值，桶间 Catmull-Rom 插值。
     *  3.0.79：原来是 4m，Catmull-Rom 的过冲让每米横向变化可达 0.35m（航向摆动 ~19°/m），
     *  比"自然摆动"抖得多，容易让目标 App 的漂移过滤器把它判成 GPS 漂移。拉到 15m 后
     *  每米变化 <0.12m（航向 <5°），观感仍是"贴线但不完美"。 */
    private const val LATERAL_CELL_M = 15.0

    /** 横向偏移伪随机盐值（避免与 dipFactor/phase 的盐冲突） */
    private const val LATERAL_SALT = 0x2E7A5A17L

    /**
     * 横向偏移默认峰值（米）。3.0.71：1.8 → 0.6。
     * 1.8m 会把航向摆动到 ±35°，被运动 App 的漂移过滤判成弱信号（轨迹红段）。
     * 3.0.75：从「固定波长正弦」改成「确定性伪随机 + Catmull-Rom」，去掉周期后航向摆动
     * ~±4°（随机非周期），0.6m 幅度保留自然感。
     */
    const val DEFAULT_LATERAL_AMPLITUDE_M = 0.6

    private fun phase(seed: Long, salt: Long): Double {
        var x = seed xor (salt * -0x61c8864680b583ebL)
        x = (x xor (x ushr 33)) * -0xae502812aa7333L
        x = (x xor (x ushr 33)) * -0x3b314601e57a13adL
        x = (x xor (x ushr 33))
        return ((x ushr 11).toDouble() / (1L shl 53).toDouble()) * 2 * PI
    }

    /** 确定性伪随机：把 (seed, salt) 散列到 [0, 1)。与 [phase] 同源，但省掉 ×2π。 */
    private fun hash01(seed: Long, salt: Long): Double {
        var x = seed xor (salt * -0x61c8864680b583ebL)
        x = (x xor (x ushr 33)) * -0xae502812aa7333L
        x = (x xor (x ushr 33)) * -0x3b314601e57a13adL
        x = (x xor (x ushr 33))
        return (x ushr 11).toDouble() / (1L shl 53).toDouble()
    }

    /** Catmull-Rom 样条插值（C1 连续）：在 p1→p2 之间平滑过渡，用 p0/p3 作切线控制。 */
    private fun catmullRom(p0: Double, p1: Double, p2: Double, p3: Double, t: Double): Double {
        val t2 = t * t
        val t3 = t2 * t
        return 0.5 * (
            (2.0 * p1) +
                (-p0 + p2) * t +
                (2.0 * p0 - 5.0 * p1 + 4.0 * p2 - p3) * t2 +
                (-p0 + 3.0 * p1 - 3.0 * p2 + p3) * t3
        )
    }
}
