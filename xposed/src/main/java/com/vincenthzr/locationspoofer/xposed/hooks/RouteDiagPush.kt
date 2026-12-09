package com.vincenthzr.locationspoofer.xposed.hooks

import com.vincenthzr.locationspoofer.xposed.LocationHooker
import com.vincenthzr.locationspoofer.xposed.utils.RouteDiagLog
import com.vincenthzr.locationspoofer.xposed.utils.SpoofedMotion
import org.json.JSONObject
import java.util.Locale

/**
 * 3.0.76：「红线」问题诊断埋点 —— 纯观测，不改变任何投递行为。
 *
 * 记录两件事，都写进 `/data/system/locationspoofer_loc_push.log`：
 *  1. `[loc-push]`  每次真正向目标 App 投递定位时，把这一帧的完整参数记一行
 *     （经纬度、速度、方向、精度、海拔、卫星数、沿路线累计距离、当前平滑段、路径点总数）。
 *  2. `[route-node]` 当累计距离跨过「用户手点的第 N 个路径点」时单独记一行，
 *     这样导出日志后可以直接对出「红线出现在第几个点、几点几分几秒到几秒」。
 *
 * 判定路径点用的是 [SpoofedMotion.nodeDistances]（原始折线的累计距离），
 * 不是平滑后点的距离 —— 平滑会切掉拐角，两者差几米，但对"第几个点"够用。
 */

private var diagLastNodeIndex = -1
private var diagPushSeq = 0L

internal fun LocationHooker.logLocPushDiag(
    config: JSONObject,
    motion: SpoofedMotion,
    altitude: Double,
    accuracy: Float
) {
    val seq = ++diagPushSeq
    val sats = config.optInt("satellite_count", 20)

    RouteDiagLog.append(
        "[loc-push] #$seq lat=${f6(motion.lat)} lng=${f6(motion.lng)} " +
            "spd=${f2(motion.speed.toDouble())} bear=${f1(motion.bearing.toDouble())} " +
            "acc=${f1(accuracy.toDouble())} alt=${f1(altitude)} sats=$sats " +
            "trav=${f1(motion.traveled)} seg=${motion.segment} total=${f1(motion.totalDistance)} " +
            "nodes=${motion.nodeCount} mode=${config.optString("sim_mode")} " +
            "interval=${config.optInt("location_report_interval_ms", 1000)} " +
            "jitter=${config.optBoolean("enable_jitter", true)} " +
            "lateral=${config.optBoolean("route_lateral_deviation", true)}"
    )

    val nd = motion.nodeDistances
    if (nd.isEmpty() || motion.traveled <= 0.0) return
    var idx = -1
    for (i in nd.indices) {
        if (motion.traveled >= nd[i] - 0.5) idx = i else break
    }
    if (idx != diagLastNodeIndex) {
        RouteDiagLog.append(
            "[route-node] node=$diagLastNodeIndex->$idx trav=${f1(motion.traveled)} " +
                "nodeDist=${f1(if (idx in nd.indices) nd[idx] else 0.0)} " +
                "total=${f1(motion.totalDistance)} spd=${f2(motion.speed.toDouble())} " +
                "bear=${f1(motion.bearing.toDouble())}"
        )
        diagLastNodeIndex = idx
    }
}

private fun f1(v: Double): String = String.format(Locale.US, "%.1f", v)
private fun f2(v: Double): String = String.format(Locale.US, "%.2f", v)
private fun f6(v: Double): String = String.format(Locale.US, "%.6f", v)
