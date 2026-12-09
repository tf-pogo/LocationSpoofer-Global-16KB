@file:Suppress(
    "UNUSED_PARAMETER",
    "UNUSED_VARIABLE",
    "UNNECESSARY_NOT_NULL_ASSERTION",
    "DEPRECATION",
    "NAME_SHADOWING",
    "FunctionName",
    "PrivatePropertyName",
    "SpellCheckingInspection",
    "RedundantUnitReturnType",
    "RemoveRedundantQualifierName",
    "OPT_IN_USAGE",
    "unused",
    "UnusedImport"
)

package com.vincenthzr.locationspoofer.xposed.hooks

import com.vincenthzr.locationspoofer.xposed.hooks.vendor.VendorRegistry
import android.os.IBinder
import android.os.IInterface
import android.util.Log
import com.vincenthzr.locationspoofer.xposed.LocationHooker
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.SystemComponent
import com.vincenthzr.locationspoofer.xposed.hooks.vendor.SystemClassLocator
import com.vincenthzr.locationspoofer.xposed.utils.*
import io.github.libxposed.api.*
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.Collections
import java.util.Timer
import java.util.TimerTask
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * system_server 系统级定位服务拦截与主动派发引擎
 *
 * 核心原理：
 * 全设备所有 App 的原生定位请求（LocationManager / FusedLocation）最终均通过 Binder IPC
 * 汇聚至 system_server 的 LocationManagerService。
 *
 * 本模块直接拦截 LocationManagerService，并在每次 IPC 入口处根据调用方 UID 与包名进行规则判定：
 * 1. 命中用户在 LocationSpoofer 中指定的应用白名单，或开启了【全局模拟模式】时，向该应用派发伪造的
 *    Location 对象、GNSS 20+ 卫星星座以及 NMEA-0183 报文流；
 * 2. 严禁污染 LocationSpoofer 自身与系统核心组件（SystemUI、电话、紧急呼叫）；
 * 3. 内置主动心跳推送定时器：当物理 GPS 芯片在室内无锁定时，主动向目标应用的 ILocationListener
 *    周期性推送平滑的伪造坐标序列，彻底杜绝目标应用无限期等待真实 GPS 回调的问题；
 * 4. 监听者通过 IBinder.linkToDeath 实现自动垃圾回收，客户端进程退出即刻清理，保证系统服务零内存泄露。
 */

private fun logLoc(msg: String) {
    XposedBridge.log(msg)
}

// 存储被标记为目标应用的 ILocationListener / ILocationCallback 实例
private val spoofedListenerInstances: MutableSet<Any> =
    Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

// 存储当前处于活跃状态的目标应用 ILocationListener 代理对象及其 Binder 映射（强引用避免 GC 导致失联）
private data class ListenerRegistrationInfo(
    val listener: Any,
    val packageName: String,
    val provider: String = android.location.LocationManager.GPS_PROVIDER,
    val registeredTime: Long = System.currentTimeMillis()
)

private val activeListenerBinders = ConcurrentHashMap<IBinder, ListenerRegistrationInfo>()

// 存储当前活跃的目标应用 IGnssStatusListener 映射
private data class GnssStatusRegistrationInfo(
    val listener: Any,
    val packageName: String,
    val registeredTime: Long = System.currentTimeMillis()
)
private val activeGnssStatusBinders = ConcurrentHashMap<IBinder, GnssStatusRegistrationInfo>()

// 存储当前活跃的目标应用 IGnssNmeaListener 映射
private data class GnssNmeaRegistrationInfo(
    val listener: Any,
    val packageName: String,
    val registeredTime: Long = System.currentTimeMillis()
)
private val activeGnssNmeaBinders = ConcurrentHashMap<IBinder, GnssNmeaRegistrationInfo>()

// 存储当前活跃的目标应用 ILocationCallback (单次定位) 映射
private data class CallbackRegistrationInfo(
    val callback: Any,
    val packageName: String,
    val registeredTime: Long = System.currentTimeMillis()
)
private val activeCallbackBinders = ConcurrentHashMap<IBinder, CallbackRegistrationInfo>()

// 存储当前活跃的目标应用 PendingIntent 映射
private val activePendingIntents = ConcurrentHashMap<android.app.PendingIntent, String>()

// 存储被标记抑制原始 GNSS 测量/导航电文的回调实例（Proxy 类全 App 共享，必须按实例判定）
private val suppressedMeasureInstances: MutableSet<Any> =
    Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

// 位置上报间隔门控（elapsedRealtime 域）：默认 1Hz 与真实 GPS 报告率一致；
// 可经 config.location_report_interval_ms 调大（卫星/NMEA 不受影响，仍 1Hz）
@Volatile
private var lastLocationPushElapsed = 0L

// 3.0.83：位置跳变保护。调速 / 配置刷新 / 会话切换的那一瞬间，模块端有可能算出一个和上一帧
// 完全不相邻的位置（典型场景：路线校验失败退回 base 坐标、或 base 本身就是真实定位）。
// 目标 App 看到"瞬移"就会把这一段判成异常（运动世界：掉速、红实线、甚至直接跳回真实定位）。
// 这里加一道确定性闸门：跳变超过「速度×间隔 + 余量」就拒绝本次位置、沿用上一帧，保证轨迹连续。
@Volatile private var jumpGuardKey = ""
@Volatile private var jumpGuardLat = 0.0
@Volatile private var jumpGuardLng = 0.0
@Volatile private var jumpGuardBearing = 0f
@Volatile private var jumpGuardSpeed = 0f
@Volatile private var jumpGuardElapsed = 0L

/** 等距近似（米）：十米~公里量级足够判断"是不是瞬移"，不引入 core-geo 依赖 */
private fun approxDistanceM(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
    val r = 6_371_000.0
    val dLat = Math.toRadians(lat2 - lat1)
    val dLng = Math.toRadians(lng2 - lng1)
    val midLat = Math.toRadians((lat1 + lat2) / 2.0)
    val x = dLng * Math.cos(midLat) * r
    val y = dLat * r
    return kotlin.math.hypot(x, y)
}

/**
 * 3.0.83：拒绝不连续的位置。
 *
 * 判据：与上一次真正投递的位置相比，位移超过 `期望速度 × 间隔 + 15 m` 即视为跳变。
 * 15 m 宽限覆盖 1 Hz 上报节流抖动、横向偏移（±0.6 m）、圆弧拐角与精度抖动；
 * 真实瞬移（几百米~几公里）必然超限。
 *
 * 会话切换（`start_timestamp` / `sim_mode` 变化，即重新开始或切换模式）时自动重置闸门，
 * 所以"用户主动换到另一个地点"不会被拦。
 */
private fun guardPositionJump(config: JSONObject, motion: SpoofedMotion): SpoofedMotion {
    val key = "${config.optLong("start_timestamp", 0L)}|${config.optString("sim_mode")}"
    val nowElapsed = android.os.SystemClock.elapsedRealtime()
    if (key != jumpGuardKey || jumpGuardElapsed == 0L) {
        jumpGuardKey = key
        jumpGuardLat = motion.lat
        jumpGuardLng = motion.lng
        jumpGuardBearing = motion.bearing
        jumpGuardSpeed = motion.speed
        jumpGuardElapsed = nowElapsed
        return motion
    }
    val dtSec = ((nowElapsed - jumpGuardElapsed).coerceAtLeast(0L)) / 1000.0
    val dist = approxDistanceM(jumpGuardLat, jumpGuardLng, motion.lat, motion.lng)
    val expected = maxOf(
        motion.speed.toDouble(),
        jumpGuardSpeed.toDouble(),
        config.optDouble("speed_m_s", 0.0)
    ).coerceAtLeast(0.1)
    val maxPlausible = expected * dtSec + 15.0
    if (dist <= maxPlausible) {
        jumpGuardLat = motion.lat
        jumpGuardLng = motion.lng
        jumpGuardBearing = motion.bearing
        jumpGuardSpeed = motion.speed
        jumpGuardElapsed = nowElapsed
        return motion
    }
    runCatching {
        RouteDiagLog.append(
            "[loc-guard] reject jump dist=%.1f max=%.1f dt=%.2f cur=%.6f,%.6f keep=%.6f,%.6f".format(
                java.util.Locale.US, dist, maxPlausible, dtSec,
                motion.lat, motion.lng, jumpGuardLat, jumpGuardLng
            )
        )
    }
    return SpoofedMotion(
        lat = jumpGuardLat,
        lng = jumpGuardLng,
        bearing = jumpGuardBearing,
        speed = jumpGuardSpeed,
        traveled = motion.traveled,
        segment = motion.segment,
        totalDistance = motion.totalDistance,
        nodeCount = motion.nodeCount,
        nodeDistances = motion.nodeDistances
    )
}

// 无 GNSS 硬件设备上经异常兜底捕获的 GPS PendingIntent 订阅（heartbeat 主动发送）
private val gpsFallbackPendingIntents = ConcurrentHashMap<android.app.PendingIntent, String>()

@Volatile
private var isHeartbeatTimerStarted = false

/** Flatten module-defined registrations into bootstrap arrays before handing them to new code. */
internal fun saveSystemLocationReloadState(): Array<Any> = arrayOf(
    activeListenerBinders.mapTo(java.util.ArrayList()) { (binder, info) ->
        arrayOf<Any>(binder, info.listener, info.packageName, info.provider, info.registeredTime)
    },
    activeGnssStatusBinders.mapTo(java.util.ArrayList()) { (binder, info) ->
        arrayOf<Any>(binder, info.listener, info.packageName, info.registeredTime)
    },
    activeGnssNmeaBinders.mapTo(java.util.ArrayList()) { (binder, info) ->
        arrayOf<Any>(binder, info.listener, info.packageName, info.registeredTime)
    },
    activeCallbackBinders.mapTo(java.util.ArrayList()) { (binder, info) ->
        arrayOf<Any>(binder, info.callback, info.packageName, info.registeredTime)
    },
    activePendingIntents.mapTo(java.util.ArrayList()) { (pendingIntent, packageName) ->
        arrayOf<Any>(pendingIntent, packageName)
    }
)

internal fun clearSystemLocationReloadState() {
    isHeartbeatTimerStarted = false
    activeListenerBinders.clear()
    activeGnssStatusBinders.clear()
    activeGnssNmeaBinders.clear()
    activeCallbackBinders.clear()
    activePendingIntents.clear()
    spoofedListenerInstances.clear()
}

internal fun LocationHooker.restoreSystemLocationReloadState(value: Any?) {
    val state = value as? Array<*> ?: return
    fun rows(index: Int): List<Array<*>> = (state.getOrNull(index) as? List<*>)?.filterIsInstance<Array<*>>() ?: emptyList()
    rows(0).forEach { row ->
        val binder = row[0] as IBinder
        if (!binder.isBinderAlive) return@forEach
        val listener = row[1]!!
        activeListenerBinders[binder] = ListenerRegistrationInfo(listener, row[2] as String, row[3] as String, row[4] as Long)
        spoofedListenerInstances.add(listener)
        ensureCallbackHooked(listener, "onLocationChanged")
        runCatching { ModuleBinderDeaths.watch(binder) { activeListenerBinders.remove(binder) } }
    }
    rows(1).forEach { row ->
        val binder = row[0] as IBinder
        if (!binder.isBinderAlive) return@forEach
        activeGnssStatusBinders[binder] = GnssStatusRegistrationInfo(row[1]!!, row[2] as String, row[3] as Long)
        runCatching { ModuleBinderDeaths.watch(binder) { activeGnssStatusBinders.remove(binder) } }
    }
    rows(2).forEach { row ->
        val binder = row[0] as IBinder
        if (!binder.isBinderAlive) return@forEach
        activeGnssNmeaBinders[binder] = GnssNmeaRegistrationInfo(row[1]!!, row[2] as String, row[3] as Long)
        runCatching { ModuleBinderDeaths.watch(binder) { activeGnssNmeaBinders.remove(binder) } }
    }
    rows(3).forEach { row ->
        val binder = row[0] as IBinder
        if (!binder.isBinderAlive) return@forEach
        val callback = row[1]!!
        activeCallbackBinders[binder] = CallbackRegistrationInfo(callback, row[2] as String, row[3] as Long)
        spoofedListenerInstances.add(callback)
        ensureCallbackHooked(callback, "onLocation")
        runCatching { ModuleBinderDeaths.watch(binder) { activeCallbackBinders.remove(binder) } }
    }
    rows(4).forEach { row -> activePendingIntents[row[0] as android.app.PendingIntent] = row[1] as String }
}

/** 在 args 里递归找出所有 android.location.Location（单个、List、或 LocationResult 形态）并就地改写 */
private fun rewriteLocationArgs(
    args: List<Any?>,
    motion: SpoofedMotion,
    altitude: Double,
    accuracy: Float
) {
    for (arg in args) {
        when {
            arg == null -> continue
            LocationHooker.hasTypeByName(arg.javaClass, "android.location.Location") -> {
                SystemHookUtils.applyFakeLocationFields(arg, motion, altitude, accuracy)
            }
            arg.javaClass.name.contains("LocationResult") -> {
                try {
                    val list = XposedHelpers.callMethod(arg, "asList") as? List<*>
                    list?.forEach { item ->
                        if (item != null && LocationHooker.hasTypeByName(
                                item.javaClass,
                                "android.location.Location"
                            )
                        ) {
                            SystemHookUtils.applyFakeLocationFields(item, motion, altitude, accuracy)
                        }
                    }
                } catch (_: Throwable) {}
            }
            arg is List<*> -> {
                arg.forEach { item ->
                    if (item != null && LocationHooker.hasTypeByName(
                            item.javaClass,
                            "android.location.Location"
                        )
                    ) {
                        SystemHookUtils.applyFakeLocationFields(item, motion, altitude, accuracy)
                    }
                }
            }
        }
    }
}

/** 找到目标监听者/回调对象类之后，Hook 一次，按实例身份决定要不要改写投递内容 */
private fun LocationHooker.ensureCallbackHooked(callback: Any, vararg deliveryMethodNames: String) {
    val clazz = callback.javaClass
    if (hookedCallbackClasses.putIfAbsent(clazz, true) != null) return
    for (methodName in deliveryMethodNames) {
        try {
            XposedHelpers.hookAllMethods(clazz, methodName) { innerChain, _ ->
                val binder = (innerChain.thisObject as? IInterface)?.asBinder() ?: (innerChain.thisObject as? IBinder)
                val config = readConfig()
                val isGlobal = config?.optBoolean("system_hook_global_mode", false) == true
                val isTracked = (binder != null && (activeListenerBinders.containsKey(binder) || activeCallbackBinders.containsKey(binder))) ||
                        spoofedListenerInstances.contains(innerChain.thisObject)
                val isTarget = isTracked || isGlobal
                if (isTarget && config != null && config.optBoolean("active", false)) {
                    val motion = getCurrentSpoofedMotion("WGS-84")
                    if (motion != null) {
                        rewriteLocationArgs(
                            innerChain.args,
                            motion,
                            RouteEngine.realisticAltitude(config),
                            getJitteredAccuracy()
                        )
                        logLoc("[SysLoc] Rewrote location in callback $methodName for target binder (lat=${motion.lat}, lng=${motion.lng}, isGlobal=$isGlobal)"
                        )
                    }
                }
                return@hookAllMethods innerChain.proceed(innerChain.args.toTypedArray())
            }
        } catch (_: Throwable) {}
    }
}

/**
 * 启动 system_server 内部的主动心跳推送定时器
 * 当目标应用处于活动状态时，此定时器主动向客户端 Binder 投递平滑的伪造坐标、
 * 20+ 真实多星座卫星（GnssStatus）以及标准 NMEA-0183 报文，彻底消除 GPS 状态测试工具卫星数为 0 的问题。
 */
private fun LocationHooker.startSystemLocationHeartbeat(classLoader: ClassLoader) {
    if (isHeartbeatTimerStarted) return
    synchronized(activeListenerBinders) {
        if (isHeartbeatTimerStarted) return
        isHeartbeatTimerStarted = true
    }

    val timer = ownReloadTimer(Timer("LocationSpoofer-SysHeartbeat", true))
    timer.scheduleAtFixedRate(object : TimerTask() {
        override fun run() {
            try {
                try {
                    tryHookPendingSystemServices(classLoader)
                } catch (_: Throwable) {}

                if (activeListenerBinders.isEmpty() && activeGnssStatusBinders.isEmpty() &&
                    activeGnssNmeaBinders.isEmpty() && gpsFallbackPendingIntents.isEmpty()) return
                val config = readConfig() ?: return
                if (!config.optBoolean("active", false)) return

                val rawMotion = getCurrentSpoofedMotion("WGS-84") ?: return
                // 3.0.83：跳变闸门——调速/刷新瞬间算出的不连续位置在这里被拦下，沿用上一帧，
                // 避免目标 App 看到瞬移（掉速 / 红实线 / 跳回真实定位）。
                val motion = guardPositionJump(config, rawMotion)
                val altitude = RouteEngine.realisticAltitude(config)
                val accuracy = getJitteredAccuracy()

                // 1. 推送定位坐标给目标应用 ILocationListener（按配置的上报间隔节流，
                //    默认 1000ms；卫星与 NMEA 不节流，保持真实 GPS 的 1Hz 节奏）
                val locationIntervalMs = config.optInt("location_report_interval_ms", 1000)
                    .coerceIn(1000, 10_000).toLong()
                // 3.0.84：Timer.scheduleAtFixedRate 有毫秒级抖动。若某一拍的实际间隔是 999 ms，
                // 严格 `>= 1000` 会把这一拍判掉，下一拍就变成 2 秒——目标 App 看到的就是"卡一下、
                // 然后位置跳一截、弯道被拉成直线"。留 200 ms 容差，把节拍钉稳在 1 Hz。
                val pushThresholdMs = (locationIntervalMs - 200L).coerceAtLeast(100L)
                val shouldPushLocation =
                    android.os.SystemClock.elapsedRealtime() - lastLocationPushElapsed >= pushThresholdMs
                if (shouldPushLocation) {
                    lastLocationPushElapsed = android.os.SystemClock.elapsedRealtime()
                    // 3.0.76 诊断：把这一次实际要投递的参数连续落盘（纯观测，不改投递行为）。
                    // 红线问题需要"经过路径点前后几秒发了什么"的连续记录，logcat 留不住。
                    try {
                        logLocPushDiag(config, motion, altitude, accuracy)
                    } catch (_: Throwable) {}
                }
                if (activeListenerBinders.isNotEmpty() && shouldPushLocation) {
                    for ((binder, info) in activeListenerBinders) {
                        if (!binder.isBinderAlive) {
                            activeListenerBinders.remove(binder)
                            continue
                        }
                        val fakeLoc = SystemHookUtils.buildFakeLocation(
                            classLoader,
                            info.provider,
                            motion,
                            altitude,
                            accuracy,
                            config.optInt("satellite_count", 20)
                        )
                        if (fakeLoc != null) {
                            val listener = info.listener
                            try {
                                dispatchFakeLocationToListener(listener, fakeLoc)
                            } catch (e: Throwable) {
                                if (!binder.isBinderAlive) {
                                    activeListenerBinders.remove(binder)
                                }
                            }
                        }
                    }
                }

                // 2. 推送 20+ 真实卫星星座给目标应用 IGnssStatusListener (GnssStatus / GpsStatus)
                if (activeGnssStatusBinders.isNotEmpty()) {
                    val satCount = config.optInt("satellite_count", 20)
                    val enableJitter = config.optBoolean("enable_jitter", true)
                    val gnssStatus = GnssFastMockEngine.getOrCreateSpoofedGnssStatus(
                        classLoader,
                        satCount,
                        enableJitter,
                        null
                    )
                    for ((binder, info) in activeGnssStatusBinders) {
                        if (!binder.isBinderAlive) {
                            activeGnssStatusBinders.remove(binder)
                            continue
                        }
                        val callback = info.listener
                        try {
                            dispatchGnssStatus(callback, gnssStatus, classLoader)
                        } catch (e: Throwable) {
                            if (!binder.isBinderAlive) {
                                activeGnssStatusBinders.remove(binder)
                            }
                        }
                    }
                }

                // 3. 推送标准 NMEA-0183 报文流给目标应用 IGnssNmeaListener
                if (activeGnssNmeaBinders.isNotEmpty()) {
                    val nmeas = buildMockNmeaSentences(motion, altitude, accuracy, config)
                    val nowMs = System.currentTimeMillis()
                    for ((binder, info) in activeGnssNmeaBinders) {
                        if (!binder.isBinderAlive) {
                            activeGnssNmeaBinders.remove(binder)
                            continue
                        }
                        val callback = info.listener
                        try {
                            for (line in nmeas) {
                                dispatchNmea(callback, nowMs, line)
                            }
                        } catch (e: Throwable) {
                            if (!binder.isBinderAlive) {
                                activeGnssNmeaBinders.remove(binder)
                            }
                        }
                    }
                }

                // 4. 无 GNSS 硬件兜底：向捕获的 GPS PendingIntent 订阅主动发送定位
                if (gpsFallbackPendingIntents.isNotEmpty() && shouldPushLocation) {
                    for ((pi, _) in gpsFallbackPendingIntents) {
                        try {
                            val fakeLoc = SystemHookUtils.buildFakeLocation(
                                classLoader, "gps", motion, altitude, accuracy,
                                config.optInt("satellite_count", 20)
                            ) ?: continue
                            val intent = android.content.Intent()
                            intent.putExtra(
                                android.location.LocationManager.KEY_LOCATION_CHANGED,
                                fakeLoc as android.os.Parcelable
                            )
                            pi.send(null, 0, intent, null, null)
                        } catch (_: Throwable) {}
                    }
                }
            } catch (_: Throwable) {}
        }
    }, 1000L, 1000L)
}

/** 向 IGnssStatusListener 代理对象主动反射调用 onSvStatusChanged，支持 Android 11+ (GnssStatus) 与 Android 7~10 */
private fun LocationHooker.dispatchGnssStatus(listener: Any, gnssStatus: Any?, classLoader: ClassLoader) {
    val clazz = listener.javaClass

    // 确保 GNSS 引擎启动状态已告知客户端
    try {
        clazz.methods.firstOrNull { it.name == "onGnssStarted" && it.parameterCount == 0 }?.invoke(listener)
    } catch (_: Throwable) {}
    try {
        clazz.methods.firstOrNull { it.name == "onFirstFix" && it.parameterCount == 1 }?.invoke(listener, 1000)
    } catch (_: Throwable) {}

    val svMethod = clazz.methods.firstOrNull { it.name == "onSvStatusChanged" }
    if (svMethod != null) {
        try {
            if (svMethod.parameterCount == 1) {
                // Android 11+ 标准：GnssStatus 对象 (Parcelable 跨进程分发)
                val statusObj = gnssStatus ?: GnssFastMockEngine.getOrCreateSpoofedGnssStatus(
                    classLoader, 20, true, null
                )
                if (statusObj != null) {
                    svMethod.invoke(listener, statusObj)
                }
            } else if (svMethod.parameterCount == 6) {
                // Android 7~10 兼容：6 数组签名
                val svCount = 20
                val svidWithFlags = IntArray(svCount)
                val cn0DbHz = FloatArray(svCount)
                val elevations = FloatArray(svCount)
                val azimuths = FloatArray(svCount)
                val carrierFrequencies = FloatArray(svCount)
                val rng = java.util.Random()
                for (i in 0 until svCount) {
                    val svid = when {
                        i < 10 -> i + 1
                        i < 16 -> (i - 10) + 201
                        else -> (i - 16) + 65
                    }
                    svidWithFlags[i] = (svid shl 4) or 0x07
                    cn0DbHz[i] = 30f + rng.nextFloat() * 12f
                    elevations[i] = 20f + rng.nextFloat() * 65f
                    azimuths[i] = rng.nextFloat() * 360f
                    carrierFrequencies[i] = 1575420000f
                }
                svMethod.invoke(listener, svCount, svidWithFlags, cn0DbHz, elevations, azimuths, carrierFrequencies)
            }
        } catch (e: Throwable) {
            logLoc("[SysLoc] dispatch onSvStatusChanged error: $e")
        }
    }
}

/** 向 IGnssNmeaListener 反射分发 NMEA 语句 */
private fun dispatchNmea(listener: Any, timestamp: Long, sentence: String) {
    val clazz = listener.javaClass
    val method = clazz.methods.firstOrNull { it.name == "onNmeaReceived" }
        ?: clazz.methods.firstOrNull { it.name == "onNmeaMessage" }
    if (method != null) {
        try {
            if (method.parameterTypes.size == 2) {
                if (method.parameterTypes[0] == Long::class.javaPrimitiveType || method.parameterTypes[0] == Long::class.java) {
                    method.invoke(listener, timestamp, sentence)
                } else {
                    method.invoke(listener, sentence, timestamp)
                }
            } else if (method.parameterTypes.size == 1 && method.parameterTypes[0] == String::class.java) {
                method.invoke(listener, sentence)
            }
        } catch (_: Throwable) {}
    }
}

/** 动态构造符合当前运动轨迹与坐标的标准 NMEA-0183 报文序列 */
private fun LocationHooker.buildMockNmeaSentences(
    motion: SpoofedMotion,
    altitude: Double,
    accuracy: Float,
    config: JSONObject
): List<String> {
    val sentences = mutableListOf<String>()
    val now = System.currentTimeMillis()
    val calendar = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
    calendar.timeInMillis = now
    val timeUtc = String.format(
        java.util.Locale.US,
        "%02d%02d%02d.00",
        calendar.get(java.util.Calendar.HOUR_OF_DAY),
        calendar.get(java.util.Calendar.MINUTE),
        calendar.get(java.util.Calendar.SECOND)
    )
    val dateUtc = String.format(
        java.util.Locale.US,
        "%02d%02d%02d",
        calendar.get(java.util.Calendar.DAY_OF_MONTH),
        calendar.get(java.util.Calendar.MONTH) + 1,
        calendar.get(java.util.Calendar.YEAR) % 100
    )

    val lat = motion.lat
    val lng = motion.lng
    val absLat = kotlin.math.abs(lat)
    val latDeg = absLat.toInt()
    val latMin = (absLat - latDeg) * 60.0
    val latStr = String.format(java.util.Locale.US, "%02d%07.4f", latDeg, latMin)
    val latHem = if (lat >= 0) "N" else "S"

    val absLng = kotlin.math.abs(lng)
    val lngDeg = absLng.toInt()
    val lngMin = (absLng - lngDeg) * 60.0
    val lngStr = String.format(java.util.Locale.US, "%03d%07.4f", lngDeg, lngMin)
    val lngHem = if (lng >= 0) "E" else "W"

    val speedKnots = (motion.speed * 1.943844).coerceAtLeast(0.0)
    val speedStr = String.format(java.util.Locale.US, "%.2f", speedKnots)
    val bearingStr = String.format(java.util.Locale.US, "%.1f", motion.bearing)
    val altStr = String.format(java.util.Locale.US, "%.1f", altitude)
    val satCount = config.optInt("satellite_count", 20)

    // $GPRMC
    val rmc = "GPRMC,$timeUtc,A,$latStr,$latHem,$lngStr,$lngHem,$speedStr,$bearingStr,$dateUtc,,,A"
    sentences.add("$$rmc*${calculateNmeaChecksum(rmc)}")

    // $GPGGA
    val gga = "GPGGA,$timeUtc,$latStr,$latHem,$lngStr,$lngHem,1,$satCount,0.8,$altStr,M,0.0,M,,"
    sentences.add("$$gga*${calculateNmeaChecksum(gga)}")

    // $GPGSA
    val gsa = "GPGSA,A,3,01,02,03,04,05,06,07,08,09,10,,,1.2,0.8,0.9"
    sentences.add("$$gsa*${calculateNmeaChecksum(gsa)}")

    // $GPGSV (GPS 10颗)
    val gsv1 = "GPGSV,3,1,10,01,65,045,41,02,55,120,38,03,45,210,36,04,38,090,39"
    sentences.add("$$gsv1*${calculateNmeaChecksum(gsv1)}")
    val gsv2 = "GPGSV,3,2,10,05,32,315,35,06,28,180,37,07,22,270,33,08,18,045,34"
    sentences.add("$$gsv2*${calculateNmeaChecksum(gsv2)}")
    val gsv3 = "GPGSV,3,3,10,09,15,135,32,10,12,300,31"
    sentences.add("$$gsv3*${calculateNmeaChecksum(gsv3)}")

    // $BDGSV (北斗 6颗)
    val bdgsv1 = "BDGSV,2,1,06,201,70,060,42,202,60,150,40,203,52,240,39,204,45,320,38"
    sentences.add("$$bdgsv1*${calculateNmeaChecksum(bdgsv1)}")
    val bdgsv2 = "BDGSV,2,2,06,205,35,110,36,206,25,200,35"
    sentences.add("$$bdgsv2*${calculateNmeaChecksum(bdgsv2)}")

    return sentences
}

/** 向 ILocationListener 代理对象主动反射调用 onLocationChanged */
private fun dispatchFakeLocationToListener(listener: Any, fakeLoc: Any) {
    val clazz = listener.javaClass
    val methods = clazz.methods

    // 优先尝试 onLocationChanged(Location)
    val singleLocMethod = methods.firstOrNull {
        it.name == "onLocationChanged" && it.parameterTypes.size == 1 &&
                LocationHooker.hasTypeByName(it.parameterTypes[0], "android.location.Location")
    }
    if (singleLocMethod != null) {
        singleLocMethod.invoke(listener, fakeLoc)
        return
    }

    // Android 12+ 批量位置接口: onLocationChanged(List<Location>, IRemoteCallback)
    val batchMethod = methods.firstOrNull {
        it.name == "onLocationChanged" && it.parameterTypes.isNotEmpty() &&
                List::class.java.isAssignableFrom(it.parameterTypes[0])
    }
    if (batchMethod != null) {
        val args = arrayOfNulls<Any>(batchMethod.parameterTypes.size)
        args[0] = listOf(fakeLoc)
        if (args.size > 1) {
            args[1] = createDummyRemoteCallback()
        }
        try {
            batchMethod.invoke(listener, *args)
        } catch (_: Throwable) {
            if (args.size > 1) {
                args[1] = null
                try { batchMethod.invoke(listener, *args) } catch (_: Throwable) {}
            }
        }
    }
}

private fun createDummyRemoteCallback(): Any {
    return object : android.os.Binder(), android.os.IInterface {
        override fun asBinder(): android.os.IBinder = this
        override fun onTransact(code: Int, data: android.os.Parcel, reply: android.os.Parcel?, flags: Int): Boolean {
            reply?.writeNoException()
            return true
        }
    }
}

private fun createDummyCancellationSignal(): Any {
    return object : android.os.Binder(), android.os.IInterface {
        override fun asBinder(): android.os.IBinder = this
        override fun onTransact(code: Int, data: android.os.Parcel, reply: android.os.Parcel?, flags: Int): Boolean {
            reply?.writeNoException()
            return true
        }
    }
}

internal fun LocationHooker.hookSystemLocationService(classLoader: ClassLoader) {
    val serviceClazz = SystemClassLocator.locate(SystemComponent.LOCATION_MANAGER_SERVICE, classLoader)

    if (serviceClazz == null) {
        logLoc("[SysHook] LocationManagerService not found, skip system-level location hook")
        return
    }
    logLoc("[SysHook] hookSystemLocationService invoked on ${serviceClazz.name}")
    if (hookedCallbackClasses.putIfAbsent(serviceClazz, true) != null) {
        return
    }

    startSystemLocationHeartbeat(classLoader)

    logLoc("[SysHook] location delivery=${frameworkLocationDeliveryActive} (false => install base LocationManager hooks as fallback)")
    if (!frameworkLocationDeliveryActive) {
    // =========================================================================
    // 1. getLastLocation：同步返回，命中目标应用直接替换为伪造 Location
    // =========================================================================
    try {
        XposedHelpers.hookAllMethods(serviceClazz, "getLastLocation") { chain, _ ->
            val config = readConfig() ?: return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
            val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
            val isTarget = SystemHookUtils.isTargetCaller(chain.thisObject, explicitPkg, config, overrideUid)

            if (!isTarget) {
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }

            val motion = getCurrentSpoofedMotion("WGS-84")
                ?: return@hookAllMethods chain.proceed(chain.args.toTypedArray())

            val provider = SystemHookUtils.extractProvider(chain.args)

            val fakeLoc = SystemHookUtils.buildFakeLocation(
                classLoader,
                provider,
                motion,
                RouteEngine.realisticAltitude(config),
                getJitteredAccuracy(),
                config.optInt("satellite_count", 20)
            )

            if (fakeLoc != null) {
                logLoc(
                    "[SysHook] Injected fake location for ${explicitPkg ?: "caller"} (getLastLocation): lat=${motion.lat}, lng=${motion.lng}, provider=$provider"
                )
                return@hookAllMethods fakeLoc
            }

            return@hookAllMethods chain.proceed(chain.args.toTypedArray())
        }
        logLoc("[SysHook] LocationManagerService.getLastLocation hooked")
    } catch (e: Throwable) {
        logLoc("[SysHook] hook getLastLocation failed: $e")
    }

    // =========================================================================
    // 2. registerLocationListener (Android 12+), requestLocationUpdates & registerLocationPendingIntent
    // =========================================================================
    val listenerRegisterMethodNames = arrayOf("registerLocationListener", "requestLocationUpdates", "registerLocationPendingIntent")
    for (methodName in listenerRegisterMethodNames) {
        try {
            XposedHelpers.hookAllMethods(serviceClazz, methodName) { chain, _ ->
                try {
                    val config = readConfig()
                    if (config != null) {
                        val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
                        val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
                        val isTarget = SystemHookUtils.isTargetCaller(chain.thisObject, explicitPkg, config, overrideUid)

                        if (isTarget) {
                            val listener = chain.args.firstOrNull { arg ->
                                arg != null && LocationHooker.hasTypeByName(
                                    arg.javaClass,
                                    "android.location.ILocationListener"
                                )
                            }
                            val provider = SystemHookUtils.extractProvider(chain.args)
                            if (listener != null) {
                                val binder = (listener as? IInterface)?.asBinder() ?: (listener as? IBinder)
                                val pkgName = explicitPkg ?: "unknown"
                                if (binder != null) {
                                    activeListenerBinders[binder] = ListenerRegistrationInfo(
                                        listener = listener,
                                        packageName = pkgName,
                                        provider = provider
                                    )
                                    try {
                                        ModuleBinderDeaths.watch(binder) {
                                            activeListenerBinders.remove(binder)
                                            logLoc("[SysHook] Listener died and removed for $pkgName")
                                        }
                                    } catch (_: Throwable) {}
                                }
                                spoofedListenerInstances.add(listener)
                                ensureCallbackHooked(listener, "onLocationChanged")

                                logLoc("[SysHook] Registered target location listener for ${explicitPkg ?: "caller"} (total active: ${activeListenerBinders.size})"
                                )

                                // ★ 核心修复: 注册瞬间立即主动同步派发首帧伪造位置，实现 0ms 瞬间定位，
                                // 彻底消除等待 1 秒心跳导致的定位重试与真实位置闪现
                                val motion = getCurrentSpoofedMotion("WGS-84")
                                if (motion != null) {
                                    val fakeLoc = SystemHookUtils.buildFakeLocation(
                                        classLoader,
                                        provider,
                                        motion,
                                        RouteEngine.realisticAltitude(config),
                                        getJitteredAccuracy(),
                                        config.optInt("satellite_count", 20)
                                    )
                                    if (fakeLoc != null) {
                                        try {
                                            dispatchFakeLocationToListener(listener, fakeLoc)
                                            logLoc("[SysHook] Proactively dispatched instant fake location to listener for ${explicitPkg ?: "caller"} (provider=$provider)"
                                            )
                                        } catch (t: Throwable) {
                                            logLoc("[SysHook] instant proactive dispatch failed: $t")
                                        }
                                    }
                                }
                            }

                            val pendingIntent = chain.args.firstOrNull { it is android.app.PendingIntent } as? android.app.PendingIntent
                            if (pendingIntent != null) {
                                val pkgName = explicitPkg ?: pendingIntent.creatorPackage ?: "unknown"
                                activePendingIntents[pendingIntent] = pkgName
                                logLoc("[SysHook] Registered target location PendingIntent for $pkgName (total active: ${activePendingIntents.size})")
                            }
                        }
                    }
                } catch (e: Throwable) {
                    logLoc("[SysHook] $methodName pre-hook error: $e")
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
            logLoc("[SysHook] LocationManagerService.$methodName hooked")
        } catch (e: Throwable) {
            logLoc("[SysHook] hook $methodName failed: $e")
        }
    }

    // =========================================================================
    // 3. unregisterLocationListener (Android 12+) & removeUpdates (Android 8-11)
    // =========================================================================
    val unregisterMethodNames = arrayOf("unregisterLocationListener", "removeUpdates")
    for (methodName in unregisterMethodNames) {
        try {
            XposedHelpers.hookAllMethods(serviceClazz, methodName) { chain, _ ->
                try {
                    val listener = chain.args.firstOrNull { arg ->
                        arg != null && LocationHooker.hasTypeByName(
                            arg.javaClass,
                            "android.location.ILocationListener"
                        )
                    }
                    if (listener != null) {
                        val binder = (listener as? IInterface)?.asBinder() ?: (listener as? IBinder)
                        if (binder != null) {
                            activeListenerBinders.remove(binder)
                        }
                        spoofedListenerInstances.remove(listener)
                    }
                    val pendingIntent = chain.args.firstOrNull { it is android.app.PendingIntent } as? android.app.PendingIntent
                    if (pendingIntent != null) {
                        activePendingIntents.remove(pendingIntent)
                    }
                } catch (_: Throwable) {}
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
        } catch (_: Throwable) {}
    }

    // =========================================================================
    // 4. getCurrentLocation：单次定位回调拦截与主动投递
    // =========================================================================
    try {
        XposedHelpers.hookAllMethods(serviceClazz, "getCurrentLocation") { chain, _ ->
            try {
                val config = readConfig()
                if (config != null) {
                    val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
                    val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
                    val isTarget = SystemHookUtils.isTargetCaller(chain.thisObject, explicitPkg, config, overrideUid)

                    if (isTarget) {
                        val callback = chain.args.firstOrNull { arg ->
                            arg != null && LocationHooker.hasTypeByName(
                                arg.javaClass,
                                "android.location.ILocationCallback"
                            )
                        }
                        if (callback != null) {
                            val binder = (callback as? IInterface)?.asBinder() ?: (callback as? IBinder)
                            val pkgName = explicitPkg ?: "caller"
                            if (binder != null) {
                                activeCallbackBinders[binder] = CallbackRegistrationInfo(
                                    callback = callback,
                                    packageName = pkgName
                                )
                                try {
                                    ModuleBinderDeaths.watch(binder) {
                                        activeCallbackBinders.remove(binder)
                                        logLoc("[SysLoc] Callback binder died: $pkgName")
                                    }
                                } catch (_: Throwable) {}
                            }

                            spoofedListenerInstances.add(callback)
                            ensureCallbackHooked(callback, "onLocation")
                            logLoc("[SysLoc] Registered getCurrentLocation callback for $pkgName (active callbacks: ${activeCallbackBinders.size})"
                            )

                            // 主动推送单次定位结果，防止在室内真实 GPS 未锁定导致目标 App 持续等待超时
                            val motion = getCurrentSpoofedMotion("WGS-84")
                            if (motion != null) {
                                val provider = SystemHookUtils.extractProvider(chain.args)
                                val fakeLoc = SystemHookUtils.buildFakeLocation(
                                    classLoader,
                                    provider,
                                    motion,
                                    RouteEngine.realisticAltitude(config),
                                    getJitteredAccuracy()
                                )
                                if (fakeLoc != null) {
                                    val onLocationMethod = callback.javaClass.methods.firstOrNull {
                                        it.name == "onLocation" && it.parameterTypes.size == 1
                                    }
                                    if (onLocationMethod != null) {
                                        try {
                                            onLocationMethod.invoke(callback, fakeLoc)
                                            logLoc("[SysLoc] Proactively dispatched fake location to getCurrentLocation callback for $pkgName (lat=${motion.lat}, lng=${motion.lng}, provider=$provider)"
                                            )
                                            return@hookAllMethods createDummyCancellationSignal()
                                        } catch (t: Throwable) {
                                            logLoc("[SysLoc] proactive callback invoke failed: $t")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                logLoc("[SysLoc] getCurrentLocation pre-hook failed: $e")
            }
            return@hookAllMethods chain.proceed(chain.args.toTypedArray())
        }
        logLoc("[SysLoc] LocationManagerService.getCurrentLocation hooked")
    } catch (e: Throwable) {
        logLoc("[SysLoc] hook getCurrentLocation failed: $e")
    }

    }

    // =========================================================================
    // 5. isProviderEnabled & isProviderEnabledForUser：对目标应用强制汇报 GPS 可用
    // =========================================================================
    val providerEnabledMethods = arrayOf("isProviderEnabled", "isProviderEnabledForUser")
    for (methodName in providerEnabledMethods) {
        try {
            XposedHelpers.hookAllMethods(serviceClazz, methodName) { chain, _ ->
                val config = readConfig()
                if (config != null && config.optBoolean("active", false) &&
                    (!com.vincenthzr.locationspoofer.xposed.hooks.vendor.VendorRegistry.active.requiresVirtualLocationOptIn ||
                        config.optBoolean("force_location_enabled", false))) {
                    val providerArg = SystemHookUtils.extractProvider(chain.args)
                    if (providerArg == "gps" || providerArg == "network" || providerArg == "passive" || providerArg == "fused") {
                        val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
                        val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
                        if (SystemHookUtils.isTargetCaller(chain.thisObject, explicitPkg, config, overrideUid)) {
                            return@hookAllMethods true
                        }
                    }
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
        } catch (_: Throwable) {}
    }

    // =========================================================================
    // 5b. Provider 列表与 GNSS 硬件元数据补全：无 GPS 硬件的设备（平板等）上
    // "gps" provider 在系统里根本不存在，getProviders/getAllProviders 返回的真实列表
    // 不含 gps —— 目标应用据此判定"无GPS信号"（位置投递本身正常）。对目标调用方
    // 补全 "gps" 进列表，并伪造 GNSS 硬件型号，使其与手机上的表现一致。
    // =========================================================================
    val providerListMethods = arrayOf("getAllProviders", "getProviders")
    for (mName in providerListMethods) {
        try {
            XposedHelpers.hookAllMethods(serviceClazz, mName) { chain, _ ->
                val result = chain.proceed(chain.args.toTypedArray())
                try {
                    val config = readConfig()
                    if (config != null && config.optBoolean("active", false)) {
                        val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
                        val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
                        if (SystemHookUtils.isTargetCaller(chain.thisObject, explicitPkg, config, overrideUid)) {
                            // 防御性拷贝：绝不原地修改系统返回的列表对象（ROM 可能返回共享/缓存列表）
                            val list = result as? List<String>
                            if (list != null && !list.contains("gps")) {
                                val patched = ArrayList(list)
                                patched.add("gps")
                                logLoc("[SysLoc] Added missing 'gps' provider to list for ${explicitPkg ?: "caller"} (no-GNSS-hardware device)")
                                return@hookAllMethods patched
                            }
                        }
                    }
                } catch (_: Throwable) {}
                return@hookAllMethods result
            }
            logLoc("[SysLoc] LocationManagerService.$mName hooked (provider list completion)")
        } catch (_: Throwable) {}
    }

    try {
        XposedHelpers.hookAllMethods(serviceClazz, "getGnssHardwareModelName") { chain, _ ->
            val result = chain.proceed(chain.args.toTypedArray())
            val config = readConfig()
            if (config != null && config.optBoolean("active", false)) {
                val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
                if (SystemHookUtils.isTargetCaller(chain.thisObject, explicitPkg, config)) {
                    // 无 GNSS 硬件的设备返回 null，应用可能以"无GPS模块"判定信号无效
                    if (result == null || (result as? String).isNullOrBlank()) {
                        return@hookAllMethods "Qualcomm Technologies, Inc"
                    }
                }
            }
            return@hookAllMethods result
        }
    } catch (_: Throwable) {}

    try {
        XposedHelpers.hookAllMethods(serviceClazz, "getProviderProperties") { chain, _ ->
            val result = chain.proceed(chain.args.toTypedArray())
            val config = readConfig()
            if (config != null && config.optBoolean("active", false)) {
                val providerArg = SystemHookUtils.extractProvider(chain.args)
                if (providerArg == "gps" && result == null) {
                    val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
                    if (SystemHookUtils.isTargetCaller(chain.thisObject, explicitPkg, config)) {
                        val fake = buildGpsProviderProperties(classLoader)
                        if (fake != null) {
                            logLoc("[SysLoc] Synthesized GPS provider properties for ${explicitPkg ?: "caller"}")
                            return@hookAllMethods fake
                        }
                    }
                }
            }
            return@hookAllMethods result
        }
    } catch (_: Throwable) {}

    // =========================================================================
    // 5c. 无 GNSS 硬件设备的 GPS 兜底接管（关键修复：Y700 等平板）。
    // 这类设备上 "gps" provider 没有 LocationProviderManager 实例：App 订阅 gps /
    // 单次定位在服务层抛 IllegalArgumentException，getLastLocation 返回 null，
    // vendor 投递路径也因没有 gps manager 而无法送达——表现为"系统未缓存位置，
    // 正在等待GPS信号"，位置几乎不动。本节异常驱动兜底：仅当真实调用失败且
    // 请求 gps 且为目标时，捕获回调交给通用心跳投递伪造 GPS。有 GNSS 的设备
    // proceed() 成功，本节零介入，不会与 vendor 投递重复。
    // =========================================================================
    val gpsFallbackRegisterMethods = arrayOf("registerLocationListener", "requestLocationUpdates", "registerLocationPendingIntent")
    for (mName in gpsFallbackRegisterMethods) {
        try {
            XposedHelpers.hookAllMethods(serviceClazz, mName) { chain, _ ->
                try {
                    return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                } catch (e: Throwable) {
                    val config = readConfig()
                    if (config == null || !config.optBoolean("active", false)) throw e
                    if (SystemHookUtils.extractProvider(chain.args) != "gps") throw e
                    val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
                    val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
                    if (!SystemHookUtils.isTargetCaller(chain.thisObject, explicitPkg, config, overrideUid)) throw e

                    val listener = chain.args.firstOrNull { arg ->
                        arg != null && LocationHooker.hasTypeByName(arg.javaClass, "android.location.ILocationListener")
                    }
                    if (listener != null) {
                        val binder = (listener as? IInterface)?.asBinder() ?: (listener as? IBinder)
                        if (binder != null) {
                            activeListenerBinders[binder] = ListenerRegistrationInfo(
                                listener = listener,
                                packageName = explicitPkg ?: "gps-fallback",
                                provider = "gps"
                            )
                            runCatching { ModuleBinderDeaths.watch(binder) { activeListenerBinders.remove(binder) } }
                        }
                        spoofedListenerInstances.add(listener)
                        ensureCallbackHooked(listener, "onLocationChanged")
                        val motion = getCurrentSpoofedMotion("WGS-84")
                        if (motion != null) {
                            val fakeLoc = SystemHookUtils.buildFakeLocation(
                                classLoader, "gps", motion,
                                RouteEngine.realisticAltitude(config), getJitteredAccuracy(),
                                config.optInt("satellite_count", 20)
                            )
                            if (fakeLoc != null) {
                                runCatching { dispatchFakeLocationToListener(listener, fakeLoc) }
                            }
                        }
                        logLoc("[SysLoc] GPS fallback: captured listener for ${explicitPkg ?: "caller"} (no-GNSS device), heartbeat takes over")
                        return@hookAllMethods null
                    }
                    val pendingIntent = chain.args.firstOrNull { it is android.app.PendingIntent } as? android.app.PendingIntent
                    if (pendingIntent != null) {
                        gpsFallbackPendingIntents[pendingIntent] = explicitPkg ?: "gps-fallback"
                        logLoc("[SysLoc] GPS fallback: captured PendingIntent for ${explicitPkg ?: "caller"}")
                        return@hookAllMethods null
                    }
                    throw e
                }
            }
            logLoc("[SysLoc] GPS fallback register hooks installed for $mName")
        } catch (_: Throwable) {}
    }

    // 取消订阅同样可能因 provider 不存在而抛异常：兜底清理并静默成功
    val gpsFallbackUnregisterMethods = arrayOf("unregisterLocationListener", "removeUpdates")
    for (mName in gpsFallbackUnregisterMethods) {
        try {
            XposedHelpers.hookAllMethods(serviceClazz, mName) { chain, _ ->
                try {
                    return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                } catch (e: Throwable) {
                    for (arg in chain.args) {
                        if (arg == null) continue
                        val binder = (arg as? IInterface)?.asBinder() ?: (arg as? IBinder)
                        if (binder != null) activeListenerBinders.remove(binder)
                        spoofedListenerInstances.remove(arg)
                        if (arg is android.app.PendingIntent) {
                            activePendingIntents.remove(arg)
                            gpsFallbackPendingIntents.remove(arg)
                        }
                    }
                    logLoc("[SysLoc] GPS fallback: cleaned up unregistration for missing provider")
                    return@hookAllMethods null
                }
            }
        } catch (_: Throwable) {}
    }

    try {
        XposedHelpers.hookAllMethods(serviceClazz, "getCurrentLocation") { chain, _ ->
            try {
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            } catch (e: Throwable) {
                val config = readConfig()
                if (config == null || !config.optBoolean("active", false)) throw e
                if (SystemHookUtils.extractProvider(chain.args) != "gps") throw e
                val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
                val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
                if (!SystemHookUtils.isTargetCaller(chain.thisObject, explicitPkg, config, overrideUid)) throw e

                val callback = chain.args.firstOrNull { arg ->
                    arg != null && LocationHooker.hasTypeByName(arg.javaClass, "android.location.ILocationCallback")
                }
                if (callback != null) {
                    val motion = getCurrentSpoofedMotion("WGS-84")
                    if (motion != null) {
                        val fakeLoc = SystemHookUtils.buildFakeLocation(
                            classLoader, "gps", motion,
                            RouteEngine.realisticAltitude(config), getJitteredAccuracy(),
                            config.optInt("satellite_count", 20)
                        )
                        if (fakeLoc != null) {
                            val onLoc = callback.javaClass.methods.firstOrNull {
                                it.name == "onLocation" && it.parameterTypes.size == 1
                            }
                            if (onLoc != null) {
                                runCatching { onLoc.invoke(callback, fakeLoc) }
                                logLoc("[SysLoc] GPS fallback: dispatched one-shot location to ${explicitPkg ?: "caller"}")
                                return@hookAllMethods createDummyCancellationSignal()
                            }
                        }
                    }
                }
                throw e
            }
        }
    } catch (_: Throwable) {}

    // "系统未缓存位置"的直接根因：无 gps manager 时 getLastLocation 返回 null。
    // 空结果兜底（正常手机有真实缓存，本钩子透传不介入）
    for (mName in arrayOf("getLastLocation", "getLastLocationUnsafe")) {
        try {
            XposedHelpers.hookAllMethods(serviceClazz, mName) { chain, _ ->
                val result = chain.proceed(chain.args.toTypedArray())
                if (result == null) {
                    val config = readConfig()
                    if (config != null && config.optBoolean("active", false) &&
                        SystemHookUtils.extractProvider(chain.args) == "gps") {
                        val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
                        val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
                        if (SystemHookUtils.isTargetCaller(chain.thisObject, explicitPkg, config, overrideUid)) {
                            val motion = getCurrentSpoofedMotion("WGS-84")
                            if (motion != null) {
                                val fakeLoc = SystemHookUtils.buildFakeLocation(
                                    classLoader, "gps", motion,
                                    RouteEngine.realisticAltitude(config), getJitteredAccuracy(),
                                    config.optInt("satellite_count", 20)
                                )
                                if (fakeLoc != null) {
                                    logLoc("[SysLoc] GPS fallback: cached getLastLocation synthesized for ${explicitPkg ?: "caller"}")
                                    return@hookAllMethods fakeLoc
                                }
                            }
                        }
                    }
                }
                return@hookAllMethods result
            }
        } catch (_: Throwable) {}
    }

    // =========================================================================
    // 6. GNSS 卫星与 NMEA 拦截与注册 (registerGnssStatusCallback / registerGnssNmeaCallback)
    // =========================================================================
    val registerGnssMethods = arrayOf("registerGnssStatusCallback", "addGpsStatusListener")
    for (mName in registerGnssMethods) {
        try {
            XposedHelpers.hookAllMethods(serviceClazz, mName) { chain, _ ->
                try {
                    val config = readConfig()
                    if (config != null && config.optBoolean("active", false)) {
                        val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
                        val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
                        val isTarget = SystemHookUtils.isTargetCaller(chain.thisObject, explicitPkg, config, overrideUid)
                        if (isTarget) {
                            val callback = chain.args.firstOrNull { arg ->
                                arg != null && (arg is IInterface || arg is IBinder ||
                                        LocationHooker.hasTypeByName(arg.javaClass, "android.location.IGnssStatusListener") ||
                                        LocationHooker.hasTypeByName(arg.javaClass, "android.location.IGnssStatusCallback") ||
                                        LocationHooker.hasTypeByName(arg.javaClass, "android.location.IGpsStatusListener") ||
                                        arg.javaClass.name.contains("Gnss") || arg.javaClass.name.contains("Gps"))
                            }
                            if (callback != null) {
                                val binder = (callback as? IInterface)?.asBinder() ?: (callback as? IBinder)
                                if (binder != null) {
                                    val pkgName = explicitPkg ?: "unknown"
                                    activeGnssStatusBinders[binder] = GnssStatusRegistrationInfo(
                                        listener = callback,
                                        packageName = pkgName
                                    )
                                    try {
                                        ModuleBinderDeaths.watch(binder) {
                                            activeGnssStatusBinders.remove(binder)
                                            logLoc("[SysLoc] GNSS status listener died: $pkgName")
                                        }
                                    } catch (_: Throwable) {}

                                    // 立即向新注册的监听器派发一次卫星数据，避免等待心跳周期
                                    val gnssStatus = GnssFastMockEngine.getOrCreateSpoofedGnssStatus(
                                        classLoader,
                                        config.optInt("satellite_count", 20),
                                        config.optBoolean("enable_jitter", true),
                                        null
                                    )
                                    dispatchGnssStatus(callback, gnssStatus, classLoader)
                                    hookGnssStatusListenerCallback(callback)

                                    logLoc("[SysLoc] Registered & dispatched target GNSS status callback for $pkgName (active: ${activeGnssStatusBinders.size})"
                                    )
                                }
                            }
                        }
                    }
                } catch (e: Throwable) {
                    logLoc("[SysLoc] $mName pre-hook failed: $e")
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
            logLoc("[SysLoc] LocationManagerService.$mName hooked")
        } catch (e: Throwable) {
            logLoc("[SysLoc] hook $mName failed: $e")
        }
    }

    val unregisterGnssMethods = arrayOf("unregisterGnssStatusCallback", "removeGpsStatusListener")
    for (mName in unregisterGnssMethods) {
        try {
            XposedHelpers.hookAllMethods(serviceClazz, mName) { chain, _ ->
                val callback = chain.args.firstOrNull { arg ->
                    arg != null && (arg is IInterface || arg is IBinder)
                }
                if (callback != null) {
                    val binder = (callback as? IInterface)?.asBinder() ?: (callback as? IBinder)
                    if (binder != null) {
                        activeGnssStatusBinders.remove(binder)
                    }
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
        } catch (_: Throwable) {}
    }

    val registerNmeaMethods = arrayOf("registerGnssNmeaCallback", "addGnssBatchingCallback", "addNmeaListener")
    for (mName in registerNmeaMethods) {
        try {
            XposedHelpers.hookAllMethods(serviceClazz, mName) { chain, _ ->
                try {
                    val config = readConfig()
                    if (config != null && config.optBoolean("active", false)) {
                        val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
                        val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
                        val isTarget = SystemHookUtils.isTargetCaller(chain.thisObject, explicitPkg, config, overrideUid)
                        if (isTarget) {
                            val callback = chain.args.firstOrNull { arg ->
                                arg != null && (arg is IInterface || arg is IBinder || arg.javaClass.name.contains("Nmea"))
                            }
                            if (callback != null) {
                                val binder = (callback as? IInterface)?.asBinder() ?: (callback as? IBinder)
                                if (binder != null) {
                                    val pkgName = explicitPkg ?: "unknown"
                                    activeGnssNmeaBinders[binder] = GnssNmeaRegistrationInfo(
                                        listener = callback,
                                        packageName = pkgName
                                    )
                                    try {
                                        ModuleBinderDeaths.watch(binder) {
                                            activeGnssNmeaBinders.remove(binder)
                                            logLoc("[SysLoc] NMEA listener died: $pkgName")
                                        }
                                    } catch (_: Throwable) {}

                                    if (mName == "addGnssBatchingCallback") {
                                        // FLP 硬件批处理走 onBatching(List<Location>) 成批投递真实轨迹，
                                        // 之前只当 NMEA 处理（等于没拦）。纳入实例跟踪后由
                                        // ensureCallbackHooked 的既有门控统一改写 List 中的每个 Location
                                        spoofedListenerInstances.add(callback)
                                        ensureCallbackHooked(callback, "onBatching")
                                    }

                                    val motion = getCurrentSpoofedMotion("WGS-84")
                                    if (motion != null) {
                                        val sentences = buildMockNmeaSentences(motion, RouteEngine.realisticAltitude(config), getJitteredAccuracy(), config)
                                        val nowMs = System.currentTimeMillis()
                                        for (line in sentences) {
                                            dispatchNmea(callback, nowMs, line)
                                        }
                                    }
                                    logLoc("[SysLoc] Registered & dispatched NMEA callback for $pkgName (active: ${activeGnssNmeaBinders.size})")
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {}
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
        } catch (_: Throwable) {}
    }

    val unregisterNmeaMethods = arrayOf("unregisterGnssNmeaCallback", "removeNmeaListener")
    for (mName in unregisterNmeaMethods) {
        try {
            XposedHelpers.hookAllMethods(serviceClazz, mName) { chain, _ ->
                val callback = chain.args.firstOrNull { arg ->
                    arg != null && (arg is IInterface || arg is IBinder)
                }
                if (callback != null) {
                    val binder = (callback as? IInterface)?.asBinder() ?: (callback as? IBinder)
                    if (binder != null) {
                        activeGnssNmeaBinders.remove(binder)
                    }
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
        } catch (_: Throwable) {}
    }

    try {
        XposedHelpers.hookAllMethods(serviceClazz, "getGnssYearOfHardware") { chain, _ ->
            // 仅在模拟激活且调用方为目标时伪造；此前无条件全设备改写，关掉模拟后仍残留 2024
            val config = readConfig()
            if (config != null && config.optBoolean("active", false)) {
                val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
                if (SystemHookUtils.isTargetCaller(chain.thisObject, explicitPkg, config)) {
                    val result = chain.proceed(chain.args.toTypedArray()) as? Int
                    if (result == null || result < 2020) {
                        return@hookAllMethods 2024
                    }
                    return@hookAllMethods result
                }
            }
            return@hookAllMethods chain.proceed(chain.args.toTypedArray())
        }
    } catch (_: Throwable) {}

    // 拦截 Geofence 注册（含 addProximityAlert 的底层实现）：系统围栏管理器订阅的是真实位置流，
    // 若放任注册，目标应用会收到基于真实位置的 enter/exit 过渡事件，与模拟坐标直接矛盾。
    // 参考 XposedFakeLocation 的做法：对目标调用方直接不注册（返回 AIDL void 默认值），围栏
    // 静默失效——比投递伪造过渡事件安全得多（后者需要完整模拟 GeofenceEvent 语义，风险高）。
    try {
        XposedHelpers.hookAllMethods(serviceClazz, "requestGeofence") { chain, _ ->
            try {
                val config = readConfig()
                if (config != null && config.optBoolean("active", false)) {
                    val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
                    val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
                    if (SystemHookUtils.isTargetCaller(chain.thisObject, explicitPkg, config, overrideUid)) {
                        logLoc("[SysLoc] Blocked geofence registration for ${explicitPkg ?: "caller"} while spoofing")
                        return@hookAllMethods null
                    }
                }
            } catch (_: Throwable) {}
            return@hookAllMethods chain.proceed(chain.args.toTypedArray())
        }
        logLoc("[SysLoc] LocationManagerService.requestGeofence hooked")
    } catch (e: Throwable) {
        logLoc("[SysLoc] hook requestGeofence failed: $e")
    }

    // 屏蔽目标应用的底层伪距与导航电文回调，防止泄露真实原始测量特征
    val suppressCallbackMethods = arrayOf("registerGnssMeasurementsCallback", "registerGnssNavigationMessageCallback")
    for (mName in suppressCallbackMethods) {
        try {
            XposedHelpers.hookAllMethods(serviceClazz, mName) { chain, _ ->
                val config = readConfig()
                if (config != null && config.optBoolean("active", false)) {
                    val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
                    if (SystemHookUtils.isTargetCaller(chain.thisObject, explicitPkg, config)) {
                        val cb = chain.args.firstOrNull { arg ->
                            arg != null && arg !is String && arg !is Int
                        }
                        if (cb != null) {
                            suppressCallbackMethods(cb, "onGnssMeasurementsReceived", "onGnssNavigationMessageReceived")
                        }
                    }
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
        } catch (_: Throwable) {}
    }

    if (!frameworkLocationDeliveryActive) {
    // =========================================================================
    // 7. LocationProviderManager 底层引擎挂载 (Android 12+)
    // 直接在 providerManager 层拦截 getLastLocation 与 getCurrentLocation，
    // 全面覆盖所有原生与定制 provider ("gps", "network", "fused", "passive")
    // =========================================================================
    val providerManagerClazz = SystemClassLocator.locate(SystemComponent.LOCATION_PROVIDER_MANAGER, classLoader)
    if (providerManagerClazz != null && hookedCallbackClasses.putIfAbsent(providerManagerClazz, true) == null) {
        try {
            val getLastLocationMethods = arrayOf("getLastLocation", "getLastLocationUnsafe")
            for (mName in getLastLocationMethods) {
                XposedHelpers.hookAllMethods(providerManagerClazz, mName) { chain, _ ->
                    val config = readConfig() ?: return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                    val pkgName = SystemHookUtils.extractPackageName(chain.args)
                    val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
                    val isTarget = SystemHookUtils.isTargetCaller(chain.thisObject, pkgName, config, overrideUid)
                    if (isTarget) {
                        val motion = getCurrentSpoofedMotion("WGS-84")
                        if (motion != null) {
                            val provider = try {
                                XposedHelpers.getObjectField(chain.thisObject, "mName") as? String
                            } catch (_: Throwable) { null } ?: SystemHookUtils.extractProvider(chain.args)
                            val fakeLoc = SystemHookUtils.buildFakeLocation(
                                classLoader,
                                provider,
                                motion,
                                RouteEngine.realisticAltitude(config),
                                getJitteredAccuracy()
                            )
                            if (fakeLoc != null) {
                                logLoc("[SysLoc] LocationProviderManager.$mName intercepted for $pkgName (lat=${motion.lat}, lng=${motion.lng}, provider=$provider)")
                                return@hookAllMethods fakeLoc
                            }
                        }
                    }
                    return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                }
            }
            logLoc("[SysLoc] LocationProviderManager.getLastLocation hooked")
        } catch (e: Throwable) {
            logLoc("[SysLoc] hook LocationProviderManager.getLastLocation failed: $e")
        }

        try {
            XposedHelpers.hookAllMethods(providerManagerClazz, "getCurrentLocation") { chain, _ ->
                try {
                    val config = readConfig()
                    if (config != null) {
                        val pkgName = SystemHookUtils.extractPackageName(chain.args)
                        val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
                        val isTarget = SystemHookUtils.isTargetCaller(chain.thisObject, pkgName, config, overrideUid)
                        if (isTarget) {
                            val callback = chain.args.firstOrNull { arg ->
                                arg != null && LocationHooker.hasTypeByName(
                                    arg.javaClass,
                                    "android.location.ILocationCallback"
                                )
                            }
                            if (callback != null) {
                                val binder = (callback as? IInterface)?.asBinder() ?: (callback as? IBinder)
                                val targetPkg = pkgName ?: "caller"
                                if (binder != null) {
                                    activeCallbackBinders[binder] = CallbackRegistrationInfo(
                                        callback = callback,
                                        packageName = targetPkg
                                    )
                                    try {
                                        ModuleBinderDeaths.watch(binder) { activeCallbackBinders.remove(binder) }
                                    } catch (_: Throwable) {}
                                }
                                spoofedListenerInstances.add(callback)
                                ensureCallbackHooked(callback, "onLocation")
                                val motion = getCurrentSpoofedMotion("WGS-84")
                                if (motion != null) {
                                    val provider = try {
                                        XposedHelpers.getObjectField(chain.thisObject, "mName") as? String
                                    } catch (_: Throwable) { null } ?: SystemHookUtils.extractProvider(chain.args)
                                    val fakeLoc = SystemHookUtils.buildFakeLocation(
                                        classLoader,
                                        provider,
                                        motion,
                                        RouteEngine.realisticAltitude(config),
                                        getJitteredAccuracy()
                                    )
                                    if (fakeLoc != null) {
                                        val onLocMethod = callback.javaClass.methods.firstOrNull {
                                            it.name == "onLocation" && it.parameterTypes.size == 1
                                        }
                                        onLocMethod?.invoke(callback, fakeLoc)
                                        logLoc("[SysLoc] LocationProviderManager.getCurrentLocation proactive dispatch for $targetPkg (lat=${motion.lat}, lng=${motion.lng}, provider=$provider)")
                                        return@hookAllMethods createDummyCancellationSignal()
                                    }
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {}
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
            logLoc("[SysLoc] LocationProviderManager.getCurrentLocation hooked")
        } catch (e: Throwable) {
            logLoc("[SysLoc] hook LocationProviderManager.getCurrentLocation failed: $e")
        }

        val registerMethodNames = arrayOf("registerLocationRequest", "registerLocationListener", "registerLocationPendingIntent")
        for (mName in registerMethodNames) {
            try {
                XposedHelpers.hookAllMethods(providerManagerClazz, mName) { chain, _ ->
                    val config = readConfig()
                    if (config != null) {
                        val pkgName = SystemHookUtils.extractPackageName(chain.args)
                        val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
                        val isTarget = SystemHookUtils.isTargetCaller(chain.thisObject, pkgName, config, overrideUid)
                        if (isTarget) {
                            var listener = chain.args.firstOrNull { arg ->
                                arg != null && (LocationHooker.hasTypeByName(arg.javaClass, "android.location.ILocationListener") ||
                                        arg.javaClass.simpleName.contains("Listener"))
                            }
                            if (listener == null) {
                                for (arg in chain.args) {
                                    if (arg != null && arg.javaClass.simpleName.contains("Registration")) {
                                        try {
                                            listener = XposedHelpers.getObjectField(arg, "mListener")
                                            if (listener != null) break
                                        } catch (_: Throwable) {}
                                        try {
                                            listener = XposedHelpers.callMethod(arg, "getListener")
                                            if (listener != null) break
                                        } catch (_: Throwable) {}
                                    }
                                }
                            }
                            val providerName = try {
                                XposedHelpers.getObjectField(chain.thisObject, "mName") as? String
                            } catch (_: Throwable) { null } ?: SystemHookUtils.extractProvider(chain.args)

                            if (listener != null) {
                                val binder = (listener as? IInterface)?.asBinder() ?: (listener as? IBinder)
                                if (binder != null) {
                                    activeListenerBinders[binder] = ListenerRegistrationInfo(
                                        listener = listener,
                                        packageName = pkgName ?: "target",
                                        provider = providerName
                                    )
                                    try { ModuleBinderDeaths.watch(binder) { activeListenerBinders.remove(binder) } } catch (_: Throwable) {}
                                }
                                spoofedListenerInstances.add(listener)
                                ensureCallbackHooked(listener, "onLocationChanged")

                                // 立即主动投递首帧伪造位置
                                val motion = getCurrentSpoofedMotion("WGS-84")
                                if (motion != null) {
                                    val fakeLoc = SystemHookUtils.buildFakeLocation(
                                        classLoader,
                                        providerName,
                                        motion,
                                        RouteEngine.realisticAltitude(config),
                                        getJitteredAccuracy()
                                    )
                                    if (fakeLoc != null) {
                                        try {
                                            dispatchFakeLocationToListener(listener, fakeLoc)
                                            logLoc("[SysLoc] LocationProviderManager.$mName proactive dispatch for $pkgName (lat=${motion.lat}, lng=${motion.lng}, provider=$providerName)")
                                        } catch (t: Throwable) {
                                            logLoc("[SysLoc] proactive dispatch error: $t")
                                        }
                                    }
                                }
                                logLoc("[SysLoc] LocationProviderManager.$mName captured for $pkgName (active listeners: ${activeListenerBinders.size})")
                            }

                            val pi = chain.args.firstOrNull { it is android.app.PendingIntent } as? android.app.PendingIntent
                            if (pi != null) {
                                val targetPkg = pkgName ?: pi.creatorPackage ?: "target"
                                activePendingIntents[pi] = targetPkg
                                logLoc("[SysLoc] LocationProviderManager.$mName PendingIntent captured for $targetPkg")
                            }
                        }
                    }
                    return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                }
                logLoc("[SysLoc] LocationProviderManager.$mName hooked")
            } catch (e: Throwable) {
                logLoc("[SysLoc] hook LocationProviderManager.$mName failed: $e")
            }
        }

        val unregisterMethods = arrayOf("unregisterLocationRequest", "unregisterLocationListener")
        for (mName in unregisterMethods) {
            try {
                XposedHelpers.hookAllMethods(providerManagerClazz, mName) { chain, _ ->
                    try {
                        for (arg in chain.args) {
                            if (arg != null) {
                                val binder = (arg as? IInterface)?.asBinder() ?: (arg as? IBinder)
                                if (binder != null) {
                                    activeListenerBinders.remove(binder)
                                }
                                spoofedListenerInstances.remove(arg)
                            }
                        }
                    } catch (_: Throwable) {}
                    return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                }
            } catch (_: Throwable) {}
        }

        // 核心修复: 拦截底层 Provider 上报真实位置 (onReportLocation)
        // 在全局模拟模式下，直接就地改写 LocationResult，防止 MetokNLP/GPS 真实数据污染系统内部缓存
        try {
            XposedHelpers.hookAllMethods(providerManagerClazz, "onReportLocation") { chain, _ ->
                val config = readConfig()
                if (config != null && config.optBoolean("active", false)) {
                    val isGlobal = config.optBoolean("system_hook_global_mode", false)
                    if (isGlobal) {
                        val motion = getCurrentSpoofedMotion("WGS-84")
                        if (motion != null) {
                            rewriteLocationArgs(chain.args, motion, RouteEngine.realisticAltitude(config), getJitteredAccuracy())
                            logLoc("[SysLoc] LocationProviderManager.onReportLocation rewrote location globally")
                        }
                    }
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
            logLoc("[SysLoc] LocationProviderManager.onReportLocation hooked")
        } catch (e: Throwable) {
            logLoc("[SysLoc] hook LocationProviderManager.onReportLocation failed: $e")
        }

        // 核心修复: 拦截向目标注册客户端 (Registration) 分发真实位置的关键节点 acceptLocationChange
        // 彻底解决抖音/淘宝两边跳：当 MetokNLP 或真实 GPS 产生定位推向目标 App 时，在 Registration 处直接改写为模拟坐标
        val regClasses = listOfNotNull(
            XposedHelpers.findClassIfExists("com.android.server.location.provider.LocationProviderManager\$Registration", classLoader),
            XposedHelpers.findClassIfExists("com.android.server.location.provider.LocationProviderManager\$LocationRegistration", classLoader),
            XposedHelpers.findClassIfExists("com.android.server.location.provider.LocationProviderManager\$LocationListenerRegistration", classLoader)
        )
        for (regClazz in regClasses) {
            if (hookedCallbackClasses.putIfAbsent(regClazz, true) != null) continue
            try {
                XposedHelpers.hookAllMethods(regClazz, "acceptLocationChange") { chain, _ ->
                    val config = readConfig()
                    if (config != null && config.optBoolean("active", false)) {
                        val identity = try {
                            XposedHelpers.getObjectField(chain.thisObject, "mIdentity")
                        } catch (_: Throwable) {
                            try { XposedHelpers.callMethod(chain.thisObject, "getIdentity") } catch (_: Throwable) { null }
                        }
                        val pkg = identity?.let {
                            try { XposedHelpers.callMethod(it, "getPackageName") as? String } catch (_: Throwable) {
                                try { XposedHelpers.getObjectField(it, "mPackageName") as? String } catch (_: Throwable) { null }
                            }
                        }
                        val uid = identity?.let {
                            try { XposedHelpers.callMethod(it, "getUid") as? Int } catch (_: Throwable) {
                                try { XposedHelpers.getIntField(it, "mUid") } catch (_: Throwable) { null }
                            }
                        }
                        val isTarget = SystemHookUtils.isTargetCaller(chain.thisObject, pkg, config, uid)
                        if (isTarget) {
                            val motion = getCurrentSpoofedMotion("WGS-84")
                            if (motion != null) {
                                rewriteLocationArgs(chain.args, motion, RouteEngine.realisticAltitude(config), getJitteredAccuracy())
                                logLoc("[SysLoc] Registration.acceptLocationChange rewrote location for $pkg (lat=${motion.lat}, lng=${motion.lng})")
                            }
                        }
                    }
                    return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                }
                logLoc("[SysLoc] ${regClazz.name}.acceptLocationChange hooked")
            } catch (e: Throwable) {
                logLoc("[SysLoc] hook ${regClazz.name}.acceptLocationChange failed: $e")
            }
        }

        // 核心修复: 拦截向目标 Binder 派发位置的 ProviderTransport
        val transportClasses = listOfNotNull(
            XposedHelpers.findClassIfExists("com.android.server.location.provider.LocationProviderManager\$LocationListenerTransport", classLoader),
            XposedHelpers.findClassIfExists("com.android.server.location.provider.LocationProviderManager\$LocationPendingIntentTransport", classLoader),
            XposedHelpers.findClassIfExists("com.android.server.location.provider.LocationProviderManager\$GetCurrentLocationTransport", classLoader)
        )
        for (tClazz in transportClasses) {
            if (hookedCallbackClasses.putIfAbsent(tClazz, true) != null) continue
            try {
                XposedHelpers.hookAllMethods(tClazz, "deliverOnLocationChanged") { chain, _ ->
                    val config = readConfig()
                    if (config != null && config.optBoolean("active", false)) {
                        val isGlobal = config.optBoolean("system_hook_global_mode", false)
                        var isTarget = isGlobal
                        if (!isTarget) {
                            val listener = try { XposedHelpers.getObjectField(chain.thisObject, "mListener") } catch (_: Throwable) { null }
                            val binder = (listener as? IInterface)?.asBinder() ?: (listener as? IBinder)
                            if (binder != null && activeListenerBinders.containsKey(binder)) {
                                isTarget = true
                            } else if (listener != null && spoofedListenerInstances.contains(listener)) {
                                isTarget = true
                            }
                            if (!isTarget) {
                                val pi = try { XposedHelpers.getObjectField(chain.thisObject, "mPendingIntent") as? android.app.PendingIntent } catch (_: Throwable) { null }
                                if (pi != null && activePendingIntents.containsKey(pi)) {
                                    isTarget = true
                                }
                            }
                            if (!isTarget) {
                                val cb = try { XposedHelpers.getObjectField(chain.thisObject, "mCallback") } catch (_: Throwable) { null }
                                val cbBinder = (cb as? IInterface)?.asBinder() ?: (cb as? IBinder)
                                if (cbBinder != null && activeCallbackBinders.containsKey(cbBinder)) {
                                    isTarget = true
                                } else if (cb != null && spoofedListenerInstances.contains(cb)) {
                                    isTarget = true
                                }
                            }
                        }
                        if (isTarget) {
                            val motion = getCurrentSpoofedMotion("WGS-84")
                            if (motion != null) {
                                rewriteLocationArgs(chain.args, motion, RouteEngine.realisticAltitude(config), getJitteredAccuracy())
                                logLoc("[SysLoc] ${tClazz.simpleName}.deliverOnLocationChanged rewrote location (lat=${motion.lat}, lng=${motion.lng})")
                            }
                        }
                    }
                    return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                }
                logLoc("[SysLoc] ${tClazz.name}.deliverOnLocationChanged hooked")
            } catch (e: Throwable) {
                logLoc("[SysLoc] hook ${tClazz.name}.deliverOnLocationChanged failed: $e")
            }
        }
    }

    }

    // =========================================================================
    // 8. 逆地理编码 Geocoder 拦截 (reverseGeocode / getFromLocation)
    // 防止系统 Geocoder（如小米 MetokGeocodeService / MetokNLP）返回真实住址
    // =========================================================================
    val geocodeMethods = arrayOf("reverseGeocode", "forwardGeocode", "getFromLocation")
    for (mName in geocodeMethods) {
        try {
            XposedHelpers.hookAllMethods(serviceClazz, mName) { chain, _ ->
                val config = readConfig()
                if (config != null && config.optBoolean("active", false)) {
                    val explicitPkg = SystemHookUtils.extractPackageName(chain.args)
                    val overrideUid = SystemHookUtils.extractCallerUid(chain.args)
                    val isTarget = SystemHookUtils.isTargetCaller(chain.thisObject, explicitPkg, config, overrideUid)
                    if (isTarget) {
                        val motion = getCurrentSpoofedMotion("GCJ-02")
                        if (motion != null) {
                            try {
                                val addressClass = XposedHelpers.findClass("android.location.Address", classLoader)
                                val addressObj = XposedHelpers.newInstance(addressClass, java.util.Locale.getDefault())
                                XposedHelpers.callMethod(addressObj, "setLatitude", motion.lat)
                                XposedHelpers.callMethod(addressObj, "setLongitude", motion.lng)
                                val province = cachedProvince.ifEmpty { "北京市" }
                                val city = cachedCity.ifEmpty { "北京市" }
                                val district = cachedDistrict.ifEmpty { "东城区" }
                                val street = cachedStreet.ifEmpty { "南长街" }
                                val fullAddr = cachedAddress.ifEmpty { "$province$city$district$street" }
                                XposedHelpers.callMethod(addressObj, "setAdminArea", province)
                                XposedHelpers.callMethod(addressObj, "setLocality", city)
                                XposedHelpers.callMethod(addressObj, "setSubLocality", district)
                                XposedHelpers.callMethod(addressObj, "setThoroughfare", street)
                                XposedHelpers.callMethod(addressObj, "setAddressLine", 0, fullAddr)

                                // 1. 回调式接口 (Android 13+ IGeocodeListener)
                                val listener = chain.args.firstOrNull { arg ->
                                    arg != null && (arg is IInterface || arg is IBinder ||
                                            arg.javaClass.simpleName.contains("Listener") ||
                                            arg.javaClass.simpleName.contains("Callback"))
                                }
                                if (listener != null) {
                                    val onResultsMethod = listener.javaClass.methods.firstOrNull {
                                        it.name == "onResults" || it.name == "onGeocode" || it.name == "onLocation"
                                    }
                                    if (onResultsMethod != null) {
                                        val params = arrayOfNulls<Any>(onResultsMethod.parameterTypes.size)
                                        for (i in params.indices) {
                                            val pType = onResultsMethod.parameterTypes[i]
                                            if (List::class.java.isAssignableFrom(pType)) {
                                                params[i] = listOf(addressObj)
                                            } else if (pType == addressClass) {
                                                params[i] = addressObj
                                            }
                                        }
                                        onResultsMethod.invoke(listener, *params)
                                        logLoc("[SysLoc] Intercepted $mName (callback) for ${explicitPkg ?: "caller"}, returned: $fullAddr")
                                        return@hookAllMethods null
                                    }
                                }

                                // 2. 入参集合修改 (Android 11-12 inout List<Address>)
                                @Suppress("UNCHECKED_CAST")
                                val addrs = chain.args.firstOrNull { it is List<*> } as? MutableList<Any>
                                if (addrs != null) {
                                    addrs.clear()
                                    addrs.add(addressObj)
                                    logLoc("[SysLoc] Intercepted $mName (inout list) for ${explicitPkg ?: "caller"}, returned: $fullAddr")
                                    return@hookAllMethods null
                                }

                                logLoc("[SysLoc] Intercepted $mName for ${explicitPkg ?: "caller"}, returned: $fullAddr")
                                return@hookAllMethods listOf(addressObj)
                            } catch (e: Throwable) {
                                logLoc("[SysLoc] mock Geocoder Address failed: $e")
                            }
                        }
                    }
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
            logLoc("[SysLoc] LocationManagerService.$mName hooked")
        } catch (e: Throwable) {
            logLoc("[SysLoc] hook $mName failed: $e")
        }
    }

    if (!frameworkLocationDeliveryActive) hookPendingIntentDelivery(classLoader)
}

/** 拦截 PendingIntent.send(...) 改写通过 PendingIntent 投递给目标应用的 Location 广播与服务 Intent */
private fun LocationHooker.hookPendingIntentDelivery(classLoader: ClassLoader) {
    val piClass = XposedHelpers.findClassIfExists("android.app.PendingIntent", classLoader) ?: return
    if (hookedCallbackClasses.putIfAbsent(piClass, true) != null) return

    XposedHelpers.hookAllMethods(piClass, "send") { chain, _ ->
        val config = readConfig()
        if (config != null && config.optBoolean("active", false)) {
            val pi = chain.thisObject as? android.app.PendingIntent
            val isTarget = if (pi != null && activePendingIntents.containsKey(pi)) {
                true
            } else {
                val pkg = pi?.creatorPackage
                pkg != null && SystemHookUtils.isTargetCaller(chain.thisObject, pkg, config)
            }
            if (isTarget) {
                val motion = getCurrentSpoofedMotion("WGS-84")
                if (motion != null) {
                    val altitude = RouteEngine.realisticAltitude(config)
                    val accuracy = getJitteredAccuracy()
                    for (arg in chain.args) {
                        if (arg is android.content.Intent) {
                            @Suppress("DEPRECATION")
                            val loc = arg.getParcelableExtra<android.location.Location>(android.location.LocationManager.KEY_LOCATION_CHANGED)
                                ?: arg.getParcelableExtra<android.location.Location>("location")
                            if (loc != null) {
                                SystemHookUtils.applyFakeLocationFields(loc, motion, altitude, accuracy)
                            }
                            try {
                                @Suppress("DEPRECATION")
                                val locList = arg.getParcelableArrayListExtra<android.location.Location>("locations")
                                locList?.forEach { SystemHookUtils.applyFakeLocationFields(it, motion, altitude, accuracy) }
                            } catch (_: Throwable) {}
                        }
                    }
                }
            }
        }
        return@hookAllMethods chain.proceed(chain.args.toTypedArray())
    }
    logLoc("[SysLoc] PendingIntent.send hooked for location intent rewrite")
}

/** Hook IGnssStatusListener 实例的 onSvStatusChanged 回调，注入 20+ 真实卫星矩阵 */
private fun LocationHooker.hookGnssStatusListenerCallback(listener: Any) {
    val clazz = listener.javaClass
    if (hookedCallbackClasses.putIfAbsent(clazz, true) != null) return

    try {
        XposedHelpers.hookAllMethods(clazz, "onSvStatusChanged") { chain, _ ->
            val config = readConfig()
            if (config != null && config.optBoolean("active", false)) {
                // Proxy 类全 App 共享：仅改写目标应用实例（全局模式或已跟踪的注册 Binder），
                // 否则白名单模式下会污染非目标应用的卫星状态
                val svBinder = (chain.thisObject as? IInterface)?.asBinder() ?: (chain.thisObject as? IBinder)
                val isTarget = config.optBoolean("system_hook_global_mode", false) ||
                        (svBinder != null && activeGnssStatusBinders.containsKey(svBinder)) ||
                        suppressedMeasureInstances.contains(chain.thisObject)
                if (isTarget) {
                    val args = chain.args
                val satCount = config.optInt("satellite_count", 20)
                val enableJitter = config.optBoolean("enable_jitter", true)

                if (args.size == 1) {
                    // Android 11+ 标准：GnssStatus 单参数
                    val fakeStatus = GnssFastMockEngine.getOrCreateSpoofedGnssStatus(
                        clazz.classLoader ?: ClassLoader.getSystemClassLoader(),
                        satCount,
                        enableJitter,
                        args[0]
                    )
                    if (fakeStatus != null) {
                        return@hookAllMethods chain.proceed(arrayOf(fakeStatus))
                    }
                } else if (args.size >= 6) {
                    // Android 7~10 兼容：6 个数组参数 (svCount, svidWithFlags, cn0DbHz, elevations, azimuths, carrierFrequencies)
                    val svCount = satCount.coerceIn(4, 32)
                    val svidWithFlags = IntArray(svCount)
                    val cn0DbHz = FloatArray(svCount)
                    val elevations = FloatArray(svCount)
                    val azimuths = FloatArray(svCount)
                    val carrierFrequencies = FloatArray(svCount)

                    val rng = java.util.Random()
                    for (i in 0 until svCount) {
                        val svid = when {
                            i < 10 -> i + 1
                            i < 16 -> (i - 10) + 201
                            else -> (i - 16) + 65
                        }
                        svidWithFlags[i] = (svid shl 4) or 0x07
                        cn0DbHz[i] = 30f + rng.nextFloat() * 12f
                        elevations[i] = 20f + rng.nextFloat() * 65f
                        azimuths[i] = rng.nextFloat() * 360f
                        carrierFrequencies[i] = 1575420000f
                    }

                    val newArgs = args.toMutableList()
                    newArgs[0] = svCount
                    newArgs[1] = svidWithFlags
                    newArgs[2] = cn0DbHz
                    newArgs[3] = elevations
                    newArgs[4] = azimuths
                    newArgs[5] = carrierFrequencies
                    return@hookAllMethods chain.proceed(newArgs.toTypedArray())
                }
                }
            }
            return@hookAllMethods chain.proceed(chain.args.toTypedArray())
        }
    } catch (_: Throwable) {}
}

/** 吞掉真实 GNSS 测量回调（仅限被标记的目标实例、且模拟激活时） */
private fun LocationHooker.suppressCallbackMethods(callback: Any, vararg methodNames: String) {
    suppressedMeasureInstances.add(callback)
    val clazz = callback.javaClass
    if (hookedCallbackClasses.putIfAbsent(clazz, true) != null) return
    for (mName in methodNames) {
        try {
            XposedHelpers.hookAllMethods(clazz, mName) { innerChain, _ ->
                // 旧实现类级无条件吞掉：Proxy 类在 system_server 内全 App 共享，
                // 白名单模式会误伤非目标应用的测量回调，且关闭模拟后仍永久失效
                val config = readConfig()
                if (config != null && config.optBoolean("active", false) &&
                    suppressedMeasureInstances.contains(innerChain.thisObject)
                ) {
                    return@hookAllMethods null
                }
                return@hookAllMethods innerChain.proceed(innerChain.args.toTypedArray())
            }
        } catch (_: Throwable) {}
    }
}

/**
 * 无 GNSS 硬件设备上合成一个 gps 的 ProviderProperties。构造器签名随 API 变动
 * （boolean×N + int×2，API 34+ 的 int 换成了枚举），按参数类型逐个填合理值，
 * 任何一步失败都返回 null（应用本来就须容忍 properties 为 null）。
 */
private fun buildGpsProviderProperties(classLoader: ClassLoader): Any? {
    return try {
        val clazz = Class.forName("android.location.ProviderProperties", false, classLoader)
        val ctor = clazz.constructors.firstOrNull() ?: return null
        val params = arrayOfNulls<Any>(ctor.parameterCount)
        // 已知 AOSP 签名：旧版 (boolean×7, int powerUsage, int accuracy)，API 31+ 用 POWER_USAGE/ACCURACY 枚举
        var lastIntIndex = -1
        for (i in params.indices) if (ctor.parameterTypes[i] == java.lang.Integer.TYPE) lastIntIndex = i
        for (i in params.indices) {
            val t = ctor.parameterTypes[i]
            params[i] = when {
                t == java.lang.Boolean.TYPE -> true
                t == java.lang.Integer.TYPE -> if (i == lastIntIndex) 1 else 3  // accuracy=FINE(1)，power=HIGH(3)
                t == java.lang.String::class.java -> ""
                t.isEnum -> t.enumConstants.lastOrNull()  // POWER_USAGE→HIGH、ACCURACY→FINE 均为末位常量
                else -> null
            }
        }
        ctor.newInstance(*params)
    } catch (_: Throwable) {
        null
    }
}
