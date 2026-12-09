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

import com.vincenthzr.locationspoofer.xposed.LocationHooker
import com.vincenthzr.locationspoofer.xposed.utils.*
import com.vincenthzr.locationspoofer.xposed.hooks.*
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.lang.reflect.*
import kotlin.math.*
import io.github.libxposed.api.*

/**
 * android.location.Location 对象各字段 getter 的伪造（坐标/精度/速度/航向/海拔/时间戳/mock 标志位等）。
 */
internal fun LocationHooker.hookLocationGetters(classLoader: ClassLoader, currentPkg: String) {
    try {
        // android.location.Location 标准接口: 框架 Location 恒为 WGS-84（国内地图/考勤 SDK 需要的
        // GCJ-02/BD-09 由对应地图 SDK Hooker 完成换算，按对象的类名/provider 自动识别坐标系）。
        XposedHelpers.hookMethod(
            "android.location.Location",
            classLoader,
            "getLatitude"
        ) { chain, method ->
            var result = chain.proceed(chain.args.toTypedArray())

            if (currentPkg.substringBefore(":") == "com.vincenthzr.locationspoofer") return@hookMethod result
            val thisObj = chain.thisObject
            val defaultSys = when {
                thisObj != null && (thisObj.javaClass.name.contains("amap", ignoreCase = true) || thisObj.javaClass.name.contains("autonavi", ignoreCase = true)) -> "GCJ-02"
                thisObj != null && thisObj.javaClass.name.contains("baidu", ignoreCase = true) -> "BD-09"
                thisObj != null && thisObj.javaClass.name.contains("tencent", ignoreCase = true) -> "GCJ-02"
                else -> {
                    val provider = try { (thisObj as? android.location.Location)?.provider } catch (_: Throwable) { null }
                    when (provider?.lowercase()) {
                        "baidu" -> "BD-09"
                        else -> "WGS-84"
                    }
                }
            }
            val readout = frozenReadoutFor(thisObj, defaultSys)
            if (readout != null) {
                result = readout.lat
            }

            return@hookMethod result
        }

        XposedHelpers.hookMethod(
            "android.location.Location",
            classLoader,
            "getLongitude"
        ) { chain, method ->
            var result = chain.proceed(chain.args.toTypedArray())

            if (currentPkg.substringBefore(":") == "com.vincenthzr.locationspoofer") return@hookMethod result
            val thisObj = chain.thisObject
            val defaultSys = when {
                thisObj != null && (thisObj.javaClass.name.contains("amap", ignoreCase = true) || thisObj.javaClass.name.contains("autonavi", ignoreCase = true)) -> "GCJ-02"
                thisObj != null && thisObj.javaClass.name.contains("baidu", ignoreCase = true) -> "BD-09"
                thisObj != null && thisObj.javaClass.name.contains("tencent", ignoreCase = true) -> "GCJ-02"
                else -> {
                    val provider = try { (thisObj as? android.location.Location)?.provider } catch (_: Throwable) { null }
                    when (provider?.lowercase()) {
                        "baidu" -> "BD-09"
                        else -> "WGS-84"
                    }
                }
            }
            val readout = frozenReadoutFor(thisObj, defaultSys)
            if (readout != null) {
                result = readout.lng
            }

            return@hookMethod result
        }

        XposedHelpers.hookMethod(
            "android.location.Location",
            classLoader,
            "getAccuracy"
        ) { chain, method ->
            var result = chain.proceed(chain.args.toTypedArray())

            if (currentPkg.substringBefore(":") == "com.vincenthzr.locationspoofer") return@hookMethod result
            val readout = frozenReadoutFor(chain.thisObject, "WGS-84")
            if (readout != null) {
                result = readout.accuracy
            }

            return@hookMethod result
        }

        XposedHelpers.hookMethod(
            "android.location.Location",
            classLoader,
            "hasAccuracy"
        ) { chain, method ->
            var result = chain.proceed(chain.args.toTypedArray())
            if (currentPkg.substringBefore(":") == "com.vincenthzr.locationspoofer") return@hookMethod result
            val config = readConfig()
            if (config != null && config.optBoolean("active", false)) {
                result = true
            }
            return@hookMethod result
        }

        XposedHelpers.hookMethod(
            "android.location.Location",
            classLoader,
            "getSpeed"
        ) { chain, method ->
            var result = chain.proceed(chain.args.toTypedArray())

            if (currentPkg.substringBefore(":") == "com.vincenthzr.locationspoofer") return@hookMethod result
            val readout = frozenReadoutFor(chain.thisObject, "WGS-84")
            if (readout != null) {
                result = readout.speed
            }

            return@hookMethod result
        }

        XposedHelpers.hookMethod(
            "android.location.Location",
            classLoader,
            "hasSpeed"
        ) { chain, method ->
            var result = chain.proceed(chain.args.toTypedArray())
            if (currentPkg.substringBefore(":") == "com.vincenthzr.locationspoofer") return@hookMethod result
            val config = readConfig()
            if (config != null && config.optBoolean("active", false)) {
                result = true
            }
            return@hookMethod result
        }

        XposedHelpers.hookMethod(
            "android.location.Location",
            classLoader,
            "getBearing"
        ) { chain, method ->
            var result = chain.proceed(chain.args.toTypedArray())

            if (currentPkg.substringBefore(":") == "com.vincenthzr.locationspoofer") return@hookMethod result
            val readout = frozenReadoutFor(chain.thisObject, "WGS-84")
            if (readout != null) {
                result = readout.bearing
            }

            return@hookMethod result
        }

        XposedHelpers.hookMethod(
            "android.location.Location",
            classLoader,
            "hasBearing"
        ) { chain, method ->
            var result = chain.proceed(chain.args.toTypedArray())
            if (currentPkg.substringBefore(":") == "com.vincenthzr.locationspoofer") return@hookMethod result
            val config = readConfig()
            if (config != null && config.optBoolean("active", false)) {
                result = true
            }
            return@hookMethod result
        }

        XposedHelpers.hookMethod(
            "android.location.Location",
            classLoader,
            "getAltitude"
        ) { chain, method ->
            var result = chain.proceed(chain.args.toTypedArray())

            val readout = frozenReadoutFor(chain.thisObject, "WGS-84")
            if (readout != null) {
                // 每对象冻结一次 ±0.5m 气压起伏；真实气压计在同一个 fix 对象上读数是恒定的
                result = readout.altitude
            }

            return@hookMethod result
        }

        XposedHelpers.hookMethod(
            "android.location.Location",
            classLoader,
            "hasAltitude"
        ) { chain, method ->
            var result = chain.proceed(chain.args.toTypedArray())
            if (currentPkg.substringBefore(":") == "com.vincenthzr.locationspoofer") return@hookMethod result
            val config = readConfig()
            if (config != null && config.optBoolean("active", false)) {
                result = true
            }
            return@hookMethod result
        }

        // Android 8.0+ 速度、航向、垂直精度扩展接口
        // 全部改为每对象冻结的抖动值（区间与 SystemHookUtils.applyFakeLocationFields 一致），
        // 恒定值（0.1f/1.5f/1.2f）是零方差统计指纹，且逐调用抖动会被同对象二次读取比对识破
        try {
            XposedHelpers.hookMethod("android.location.Location", classLoader, "getSpeedAccuracyMetersPerSecond") { chain, _ ->
                val readout = frozenReadoutFor(chain.thisObject, "WGS-84")
                if (readout != null) readout.speedAccuracy else chain.proceed(chain.args.toTypedArray())
            }
            XposedHelpers.hookMethod("android.location.Location", classLoader, "hasSpeedAccuracy") { chain, _ ->
                val config = readConfig()
                if (config != null && config.optBoolean("active", false) && currentPkg.substringBefore(":") != "com.vincenthzr.locationspoofer") true else chain.proceed(chain.args.toTypedArray())
            }
            XposedHelpers.hookMethod("android.location.Location", classLoader, "getBearingAccuracyDegrees") { chain, _ ->
                val readout = frozenReadoutFor(chain.thisObject, "WGS-84")
                if (readout != null) readout.bearingAccuracy else chain.proceed(chain.args.toTypedArray())
            }
            XposedHelpers.hookMethod("android.location.Location", classLoader, "hasBearingAccuracy") { chain, _ ->
                val config = readConfig()
                if (config != null && config.optBoolean("active", false) && currentPkg.substringBefore(":") != "com.vincenthzr.locationspoofer") true else chain.proceed(chain.args.toTypedArray())
            }
            XposedHelpers.hookMethod("android.location.Location", classLoader, "getVerticalAccuracyMeters") { chain, _ ->
                val readout = frozenReadoutFor(chain.thisObject, "WGS-84")
                if (readout != null) readout.verticalAccuracy else chain.proceed(chain.args.toTypedArray())
            }
            XposedHelpers.hookMethod("android.location.Location", classLoader, "hasVerticalAccuracy") { chain, _ ->
                val config = readConfig()
                if (config != null && config.optBoolean("active", false) && currentPkg.substringBefore(":") != "com.vincenthzr.locationspoofer") true else chain.proceed(chain.args.toTypedArray())
            }
        } catch (_: Throwable) {}

        // 动态注入最新时间戳，防止运动软件（Keep/悦跑圈/高德等）因时间戳陈旧判定为丢弃点。
        // 时间戳与坐标一样按对象冻结：真实 Location 不可变，同对象二次读取时间必须相同
        XposedHelpers.hookMethod(
            "android.location.Location",
            classLoader,
            "getTime"
        ) { chain, method ->
            var result = chain.proceed(chain.args.toTypedArray())
            if (currentPkg.substringBefore(":") != "com.vincenthzr.locationspoofer") {
                val readout = frozenReadoutFor(chain.thisObject, "WGS-84")
                if (readout != null) {
                    result = readout.timeMs
                }
            }
            return@hookMethod result
        }

        try {
            XposedHelpers.hookMethod(
                "android.location.Location",
                classLoader,
                "getElapsedRealtimeNanos"
            ) { chain, method ->
                var result = chain.proceed(chain.args.toTypedArray())
                if (currentPkg.substringBefore(":") != "com.vincenthzr.locationspoofer") {
                    val readout = frozenReadoutFor(chain.thisObject, "WGS-84")
                    if (readout != null) {
                        result = readout.elapsedRealtimeNs
                    }
                }
                return@hookMethod result
            }
        } catch (_: Throwable) {}

        try {
            XposedHelpers.hookMethod(
                "android.location.Location",
                classLoader,
                "getElapsedRealtimeMillis"
            ) { chain, method ->
                var result = chain.proceed(chain.args.toTypedArray())
                if (currentPkg.substringBefore(":") != "com.vincenthzr.locationspoofer") {
                    val readout = frozenReadoutFor(chain.thisObject, "WGS-84")
                    if (readout != null) {
                        result = readout.elapsedRealtimeNs / 1_000_000L
                    }
                }
                return@hookMethod result
            }
        } catch (_: Throwable) {}

        try {
            XposedHelpers.hookMethod(
                "android.location.Location",
                classLoader,
                "getElapsedRealtimeAgeMillis"
            ) { chain, method ->
                val config = readConfig()
                if (config != null && config.optBoolean("active", false) && currentPkg.substringBefore(":") != "com.vincenthzr.locationspoofer") 0L else chain.proceed(chain.args.toTypedArray())
            }
        } catch (_: Throwable) {}

        // ★ 拦截 getExtras：注入真实形态的卫星数元数据，防止百度/高德因卫星数为0判定为无定位信号丢弃坐标。
        // 只保留 AOSP GnssLocationProvider 真实写过的 "satellites" 键（每对象冻结一次抖动），
        // 移除真实设备不存在的 satellites_in_view/used_in_fix/visible 与 mockLocation 键
        try {
            XposedHelpers.hookMethod(
                "android.location.Location",
                classLoader,
                "getExtras"
            ) { chain, method ->
                var result = chain.proceed(chain.args.toTypedArray())
                if (currentPkg.substringBefore(":") != "com.vincenthzr.locationspoofer") {
                    val readout = frozenReadoutFor(chain.thisObject, "WGS-84")
                    if (readout != null) {
                        val bundle = (result as? android.os.Bundle) ?: android.os.Bundle()
                        bundle.remove("mockLocation")
                        bundle.remove("satellites_in_view")
                        bundle.remove("satellites_used_in_fix")
                        bundle.remove("satellites_visible")
                        bundle.putInt("satellites", readout.satellites)
                        result = bundle
                    }
                }
                return@hookMethod result
            }
        } catch (_: Throwable) {}

        // 抹除 isFromMockProvider 标志位（strategy:100 的根本来源）

        // Android 6~11: isFromMockProvider()
        XposedHelpers.hookMethod(
            "android.location.Location",
            classLoader,
            "isFromMockProvider"
        ) { chain, method ->
            var result = chain.proceed(chain.args.toTypedArray())

            val config = readConfig()
            if (config != null && config.optBoolean("active", false)) {
                result = false
            }

            return@hookMethod result
        }
        // Android 12+: isMock()
        try {
            XposedHelpers.hookMethod(
                "android.location.Location",
                classLoader,
                "isMock"
            ) { chain, method ->
                var result = chain.proceed(chain.args.toTypedArray())

                val config = readConfig()
                if (config != null && config.optBoolean("active", false)) {
                    result = false
                }

                return@hookMethod result
            }
        } catch (e: Throwable) { /* API < 31 的系统没有此方法 */
        }


        // ★ 拦截 getProvider：将 "mock" / "test" 提供者名隐藏，换成 "gps"
        XposedHelpers.hookMethod(
            "android.location.Location", classLoader, "getProvider"
        ) { chain, method ->
            var result = chain.proceed(chain.args.toTypedArray())

            val config = readConfig()
            if (config != null && config.optBoolean("active", false)) {
                val provider = result as? String ?: return@hookMethod result
                if (provider.contains("mock", ignoreCase = true) ||
                    provider.contains("test", ignoreCase = true) ||
                    provider.contains("fake", ignoreCase = true)
                ) {
                    result = android.location.LocationManager.GPS_PROVIDER
                }
            }
            return@hookMethod result
        }
    } catch (e: Throwable) {
        XposedBridge.log(e)
    }
}
