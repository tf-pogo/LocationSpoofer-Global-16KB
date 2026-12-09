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

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.vincenthzr.locationspoofer.utils.GaitTemplate
import com.vincenthzr.locationspoofer.xposed.LocationHooker
import com.vincenthzr.locationspoofer.xposed.utils.RouteEngine
import com.vincenthzr.locationspoofer.xposed.utils.XposedBridge
import com.vincenthzr.locationspoofer.xposed.utils.XposedHelpers
import org.json.JSONObject
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

object SensorStepHooker {

    data class CapturedSensorListener(
        val listener: Any,
        val sensor: Sensor?,
        val handler: Handler?
    )

    val capturedListeners = CopyOnWriteArrayList<CapturedSensorListener>()
    private val hookedListenerClasses = ConcurrentHashMap<Class<*>, Boolean>()

    // 真实计步器自开机以来单调递增：换会话 / 摇杆每次写配置导致 start_timestamp 变化时，
    // 把已累计的步数接续为新的起点，而不是回到初始值
    private const val INITIAL_BOOT_STEPS = 2350.0
    @Volatile private var stepBase: Double = INITIAL_BOOT_STEPS
    @Volatile private var lastStepsFloat: Double = INITIAL_BOOT_STEPS
    @Volatile private var lastStepInitTime: Long = 0L

    // B1 锚定（2026-10-25 审计修正）：首次改写 STEP_COUNTER 时记录"真实计数器值 ↔ 仿真值"的
    // 基准对，此后显示值 = 仿真值 + (真实基准 - 仿真基准)。设备今日真实 9000+ 步时开模拟，
    // App 看到的计数器从真实值继续增长而不是跳回 2350（计数器倒退是一票识破的行为指纹）。
    // 锚点只在 dispatchSensorEvent（native 真实事件路径）采集；无计步硬件的机型永远采不到锚，
    // 偏移保持 0 = 行为与旧版完全一致。
    @Volatile private var counterAnchorSim: Double = Double.NaN
    @Volatile private var counterAnchorReal: Double = Double.NaN

    // B2 配速（同审计修正）：检步 beat 与仿真步的整数边界对齐——每 tick 补发本秒越过的整数步数，
    // 使 detector 节奏与 counter 增速严格同源（同一条 stepsAt 曲线的取整边界）。
    @Volatile private var detectorFloor: Long = Long.MIN_VALUE

    // 3.0.66：非全局（scoped）方案的运行遥测。scoped 模式下步频 hook 跑在目标 App 进程里，
    // 之前完全静默——用户报「步频不对」时只能靠猜。这里每 60 秒（以及状态变化时）打一行
    // `[scoped-step] …`，经 XposedBridge 同时进 logcat 与 LSPosed 模块日志，
    // 两者都会被「导出诊断日志」采集。
    private const val SCOPED_LOG_INTERVAL_MS = 60_000L
    @Volatile private var lastScopedLogAt = 0L
    @Volatile private var lastScopedLogActive: Boolean? = null
    @Volatile private var scopedEventCount = 0L
    @Volatile private var scopedRewrittenCount = 0L

    // B4 检步节流（3.0.63）：设备侧真实 STEP_DETECTOR 事件原来被无条件改写成 1.0，
    // 于是「App 观测到的步频」= 设备自己的检步事件速率，而不是我们设定的步频：
    // 真机静止（几乎无事件）时偏慢，模拟器/虚拟机（虚拟传感器持续出事件）时能到 300+ 步/分。
    // 改成按仿真步频节流——一个步间隔内只放行一个 beat，其余给 0（检步语义就是「这一步发生了吗」）。
    @Volatile private var lastDetectorBeatNs: Long = -1L

    // 3.0.70：检步 beat 改成「仿真步整数边界认领制」，彻底去掉时间容差带来的超发。
    //
    // 3.0.63 的实现按时间窗节流：`now - last >= period * 8/10` 才放行一个 beat。
    // 那个 80% 容差等于默许 1/0.8 = **1.25 倍**超发——用户设 240 步/分，App 数出来正好
    // 300 步/分（真机反馈「步频 300+」）。时间容差还会随 tick 抖动累积，越跑越偏。
    //
    // 现在改为记录「上次放行到第几步」：只有当 floor(仿真步数) 大于它时才放行，
    // 于是 beat 数严格等于仿真步的整数边界个数 = 设定步频，不可能超发。
    // 「真实事件改写路径」与「本进程主动补发路径」共用这个认领位，避免两条路径各发一次（2 倍）。
    @Volatile private var lastDetectorStepIdx: Long = Long.MIN_VALUE
    private val beatClaimLock = Any()

    private val noiseRng = java.util.Random()
    @Volatile private var cachedTemplateSource: String? = null
    @Volatile private var cachedTemplate: GaitTemplate? = null

    // 缓存虚拟 Sensor 实例
    private var mockStepCounterSensor: Sensor? = null
    private var mockStepDetectorSensor: Sensor? = null
    private var mockAccelerometerSensor: Sensor? = null

    // 跟踪 handle 到 sensor type 的映射
    private val handleToTypeMap = ConcurrentHashMap<Int, Int>()

    fun hookSensorStepSimulation(classLoader: ClassLoader) {
        val targetClasses = listOf(
            "android.hardware.SensorManager",
            "android.hardware.SystemSensorManager"
        )

        for (className in targetClasses) {
            val managerClass = XposedHelpers.findClassIfExists(className, classLoader) ?: continue

            // 1. Hook getDefaultSensor: 当设备无物理计步传感器时注入虚拟 Sensor
            try {
                XposedHelpers.hookAllMethods(managerClass, "getDefaultSensor") { chain, _ ->
                    val result = chain.proceed(chain.args.toTypedArray())
                    val type = (chain.args.firstOrNull() as? Int) ?: return@hookAllMethods result
                    if (result == null && (type == Sensor.TYPE_STEP_COUNTER || type == Sensor.TYPE_STEP_DETECTOR)) {
                        return@hookAllMethods getOrCreateMockSensor(type, classLoader)
                    }
                    return@hookAllMethods result
                }
            } catch (_: Throwable) {}

            // 2. Hook getSensorList
            try {
                XposedHelpers.hookAllMethods(managerClass, "getSensorList") { chain, _ ->
                    val result = chain.proceed(chain.args.toTypedArray())
                    val type = (chain.args.firstOrNull() as? Int) ?: return@hookAllMethods result
                    if (type == Sensor.TYPE_STEP_COUNTER || type == Sensor.TYPE_STEP_DETECTOR) {
                        if (result is List<*> && result.isEmpty()) {
                            val mock = getOrCreateMockSensor(type, classLoader)
                            if (mock != null) return@hookAllMethods listOf(mock)
                        }
                    }
                    return@hookAllMethods result
                }
            } catch (_: Throwable) {}

            // 3. Hook registerListener / registerListenerImpl
            val regMethods = listOf("registerListener", "registerListenerImpl")
            for (methodName in regMethods) {
                try {
                    XposedHelpers.hookAllMethods(managerClass, methodName) { chain, _ ->
                        val args = chain.args
                        var listener: Any? = null
                        var sensor: Sensor? = null
                        var handler: Handler? = null

                        for (arg in args) {
                            if (arg != null) {
                                if (arg is SensorEventListener || LocationHooker.hasTypeByName(arg.javaClass, "android.hardware.SensorEventListener")) {
                                    listener = arg
                                } else if (arg is Sensor) {
                                    sensor = arg
                                } else if (arg is Handler) {
                                    handler = arg
                                }
                            }
                        }

                        if (listener != null) {
                            val targetSensor = sensor ?: getOrCreateMockSensor(Sensor.TYPE_STEP_COUNTER, classLoader)
                            if (targetSensor != null && (targetSensor.type == Sensor.TYPE_STEP_COUNTER || targetSensor.type == Sensor.TYPE_STEP_DETECTOR || targetSensor.type == Sensor.TYPE_ACCELEROMETER)) {
                                val entry = CapturedSensorListener(listener, targetSensor, handler)
                                if (!capturedListeners.any { it.listener === listener && it.sensor?.type == targetSensor.type }) {
                                    capturedListeners.add(entry)
                                }

                                val handle = getSensorHandle(targetSensor)
                                if (handle != null) {
                                    handleToTypeMap[handle] = targetSensor.type
                                }

                                // 动态 Hook 该 Listener 的具体实现类中的 onSensorChanged 方法
                                hookConcreteListenerClass(listener.javaClass, classLoader)
                            }
                        }

                        return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                    }
                } catch (_: Throwable) {}
            }

            // 4. Hook unregisterListener / unregisterListenerImpl
            val unregMethods = listOf("unregisterListener", "unregisterListenerImpl")
            for (methodName in unregMethods) {
                try {
                    XposedHelpers.hookAllMethods(managerClass, methodName) { chain, _ ->
                        val args = chain.args
                        val listener = args.firstOrNull { it != null && (it is SensorEventListener || LocationHooker.hasTypeByName(it.javaClass, "android.hardware.SensorEventListener")) }
                        if (listener != null) {
                            capturedListeners.removeAll { it.listener === listener }
                            accelPumps.remove(listener)?.stop()
                        }
                        return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                    }
                } catch (_: Throwable) {}
            }
        }

        // 5. Hook SystemSensorManager$SensorEventQueue.dispatchSensorEvent 底层原生分发接口
        hookSensorEventQueue(classLoader)
    }

    private fun hookSensorEventQueue(classLoader: ClassLoader) {
        try {
            val eventQueueClass = XposedHelpers.findClassIfExists("android.hardware.SystemSensorManager\$SensorEventQueue", classLoader)
                ?: XposedHelpers.findClassIfExists("android.hardware.SystemSensorManager\$BaseEventQueue", classLoader)
                ?: return

            XposedHelpers.hookAllMethods(eventQueueClass, "dispatchSensorEvent") { chain, _ ->
                val config = (XposedHelpers.module as? LocationHooker)?.readConfig()
                val handle = chain.args.firstOrNull() as? Int
                val values = chain.args.getOrNull(1) as? FloatArray
                val sensorType = handle?.let { handleToTypeMap[it] }
                val stepRelevant = sensorType == Sensor.TYPE_STEP_COUNTER || sensorType == Sensor.TYPE_STEP_DETECTOR
                if (stepRelevant) {
                    scopedEventCount++
                    if (config != null && isSessionActive(config)) scopedRewrittenCount++
                }
                if (config != null && isSessionActive(config)) {
                    if (handle != null && values != null) {
                        val speed = config.optDouble("speed_m_s", 0.0)

                        if (sensorType == Sensor.TYPE_STEP_COUNTER) {
                            // 仅对明确判定的计步器传感器进行步数计算，严禁误判光感/距离传感器。
                            // B1：先读真实原值锚定，再写显示值——绝不让计数器倒退。
                            val sim = calculateCurrentStepsFloat(config)
                            if (counterAnchorReal.isNaN()) {
                                counterAnchorSim = sim
                                counterAnchorReal = values[0].toDouble()
                            }
                            values[0] = (sim - counterAnchorSim + counterAnchorReal).toFloat()
                        } else if (sensorType == Sensor.TYPE_STEP_DETECTOR) {
                            // 3.0.67：冻结期（speed≤0.1）也要把真实检步压成 0，
                            // 否则手机真实走动产生的 beat 会原样透传给目标 App（现象：不按步频涨了但还在慢慢涨）。
                            values[0] = if (speed > 0.1 && stepDetectorBeatAllowed(config)) 1.0f else 0.0f
                        } else if (sensorType == Sensor.TYPE_ACCELEROMETER && values.size >= 3) {
                            // 加速度计传感器：仅在运动中(speed > 0.1)叠加生理跑步/步行震动特征，静态时绝不篡改
                            if (speed > 0.1) {
                                applySyntheticVibration(values, config, speed)
                            }
                        }
                    }
                }
                // 3.0.66：无论激活与否都做节流遥测（状态翻转时立即输出）
                if (stepRelevant || config == null) {
                    logScopedStep(config, sensorType, chain.args.firstOrNull() as? Int)
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
        } catch (_: Throwable) {}
    }

    internal fun saveReloadState(): Array<Any?> = arrayOf(
        capturedListeners.map { arrayOf<Any?>(it.listener, it.sensor, it.handler) }.toTypedArray(),
        stepBase, lastStepsFloat, lastStepInitTime,
        mockStepCounterSensor, mockStepDetectorSensor, mockAccelerometerSensor,
        handleToTypeMap.map { arrayOf(it.key, it.value) }.toTypedArray()
    )

    internal fun clearReloadState() { capturedListeners.clear(); hookedListenerClasses.clear() }

    internal fun restoreReloadState(value: Any?) {
        val state = value as? Array<*> ?: return
        (state.getOrNull(0) as? Array<*>)?.filterIsInstance<Array<*>>()?.forEach {
            capturedListeners.add(CapturedSensorListener(it[0]!!, it[1] as? Sensor, it[2] as? Handler))
            hookConcreteListenerClass(it[0]!!.javaClass, it[0]!!.javaClass.classLoader ?: ClassLoader.getSystemClassLoader())
        }
        stepBase = state[1] as Double
        lastStepsFloat = state[2] as Double
        lastStepInitTime = state[3] as Long
        mockStepCounterSensor = state[4] as? Sensor
        mockStepDetectorSensor = state[5] as? Sensor
        mockAccelerometerSensor = state[6] as? Sensor
        (state[7] as? Array<*>)?.filterIsInstance<Array<*>>()?.forEach {
            handleToTypeMap[it[0] as Int] = it[1] as Int
        }
    }

    /**
     * 动态 Hook 具体的 Listener 实现类（如 Keep 的 StepListener）
     */
    private fun hookConcreteListenerClass(clazz: Class<*>, classLoader: ClassLoader) {
        if (hookedListenerClasses.putIfAbsent(clazz, true) == null) {
            try {
                XposedHelpers.hookAllMethods(clazz, "onSensorChanged") { chain, _ ->
                    val event = chain.args.firstOrNull() as? SensorEvent
                    if (event != null && event.sensor != null) {
                        val config = (XposedHelpers.module as? LocationHooker)?.readConfig()
                        if (config != null && isSessionActive(config)) {
                            val speed = config.optDouble("speed_m_s", 0.0)
                            if (event.sensor.type == Sensor.TYPE_STEP_COUNTER && event.values.isNotEmpty()) {
                                // B1：用同一锚定偏移改写（对已锚定的合成事件幂等，不会二次漂移）
                                val sim = calculateCurrentStepsFloat(config)
                                val offset = if (counterAnchorReal.isNaN()) 0.0 else counterAnchorReal - counterAnchorSim
                                event.values[0] = (sim + offset).toFloat()
                                event.timestamp = SystemClock.elapsedRealtimeNanos()
                            } else if (event.sensor.type == Sensor.TYPE_STEP_DETECTOR && event.values.isNotEmpty()) {
                                // 3.0.67：冻结期（speed≤0.1）也要把真实检步压成 0，
                                // 否则手机真实走动产生的 beat 会原样透传给目标 App。
                                event.values[0] =
                                    if (speed > 0.1 && stepDetectorBeatAllowed(config)) 1.0f else 0.0f
                                event.timestamp = SystemClock.elapsedRealtimeNanos()
                            } else if (event.sensor.type == Sensor.TYPE_ACCELEROMETER && event.values.size >= 3 && speed > 0.1) {
                                applySyntheticVibration(event.values, config, speed)
                                event.timestamp = SystemClock.elapsedRealtimeNanos()
                            }
                        }
                    }
                    return@hookAllMethods chain.proceed(chain.args.toTypedArray())
                }
            } catch (_: Throwable) {}
        }
    }

    private fun applySyntheticVibration(values: FloatArray, config: JSONObject, speed: Double) {
        val now = System.currentTimeMillis()
        val stepsFloat = calculateCurrentStepsFloat(config, now)
        val motionSpeed = RouteEngine.calculateCurrentPosition(config, now).speed.toDouble().takeIf { it > 0.0 } ?: speed
        val synthetic = RouteEngine.realismSession(config).accelerometer(stepsFloat, motionSpeed, gaitTemplate(config), noiseRng)
        values[0] = synthetic[0]
        values[1] = synthetic[1]
        values[2] = synthetic[2]
    }

    /** 用户录制的步态模板（配置里的编码字符串），按字符串内容缓存解码结果 */
    private fun gaitTemplate(config: JSONObject): GaitTemplate? {
        val source = config.optString("gait_template", "")
        if (source != cachedTemplateSource) {
            cachedTemplate = GaitTemplate.decode(source)
            cachedTemplateSource = source
        }
        return cachedTemplate
    }

    /**
     * 计算当前仿真总步数
     */
    fun calculateCurrentSteps(config: JSONObject, now: Long = System.currentTimeMillis()): Long =
        calculateCurrentStepsFloat(config, now).toLong()

    /**
     * 3.0.62：模拟会话是否真的还「活着」。
     *
     * `active` 是持久化状态：App 被系统清理 / 被用户从最近任务划掉之后它仍然是 true，
     * 于是目标 App 进程里的 hook 会一直按步频伪造步数——真机反馈的
     * 「模块一直在后台刷微信步数不停」的另一半原因。
     * App 存活期间每 60 秒续期一次 `active_lease_until`（见 ConfigManager 心跳），
     * 租约过期即视为 App 已不在，本进程立刻停止伪造。
     * 兼容：老配置没有该字段（0）时按「未过期」处理，避免升级瞬间误冻结。
     */
    fun isSessionActive(config: JSONObject): Boolean {
        if (!config.optBoolean("active", false)) return false
        if (!config.optBoolean("enable_step_simulation", true)) return false
        val leaseUntil = config.optLong("active_lease_until", 0L)
        return leaseUntil <= 0L || leaseUntil > System.currentTimeMillis()
    }

    /**
     * 3.0.66：非全局（scoped）方案的运行遥测。
     *
     * scoped 模式下步频 hook 跑在**目标 App 进程内**，模块侧看不到它是否在工作；
     * 用户报「步频不对/没效果」时只能靠猜。这里每 60 秒（以及 active 翻转时立即）
     * 输出一行 `[scoped-step] …`，经 XposedBridge 同时写入 logcat（tag=LocationSpoofer）
     * 与 LSPosed 模块日志，两者都会被「导出诊断日志」采集。
     */
    private fun logScopedStep(config: JSONObject?, sensorType: Int?, handle: Int?) {
        val now = SystemClock.elapsedRealtime()
        val active = config != null && isSessionActive(config)
        val transition = lastScopedLogActive != active
        if (!transition && now - lastScopedLogAt < SCOPED_LOG_INTERVAL_MS) return
        lastScopedLogAt = now
        lastScopedLogActive = active
        val speed = if (config != null) effectiveStepSpeed(config) else 0.0
        val cadenceSpeed = config?.optDouble("cadence_speed_m_s", speed) ?: speed
        val cadence = when {
            config == null -> 0
            config.optBoolean("is_auto_cadence", true) -> calculateAutoCadence(cadenceSpeed)
            else -> config.optInt("step_cadence_spm", 165).coerceIn(60, 240)
        }
        val steps = if (config == null) Double.NaN else runCatching { calculateCurrentStepsFloat(config) }.getOrNull() ?: Double.NaN
        val round2 = { v: Double -> (v * 100).toInt() / 100.0 }
        XposedBridge.log(
            "[scoped-step] active=$active handle=${handle ?: -1} type=${sensorType ?: -1} " +
                "speed=${round2(speed)} cadence=${cadence.toInt()} steps=${(steps * 10).toInt() / 10.0} " +
                "growWhenStill=${config?.optBoolean("step_grow_when_still", false) ?: false} " +
                "events=$scopedEventCount rewritten=$scopedRewrittenCount"
        )
    }

    /**
     * 3.0.77：步频热更新的锚点。
     *
     * 旧算法 `steps = stepBase + cadence × (now - startTime)` 是「步频 × 从会话开始到现在的全部时长」，
     * 步频一变整条曲线就整体重算：例如已经跑了 10 分钟、165 SPM（约 1650 步），把步频拖到 120
     * 会瞬间变成约 1200 步——目标 App 看到的是「步数倒退」，不是「变慢」。所以步频变化时把当前
     * 累计步数钉成锚点，之后只按新步频推进增量，总步数连续、只改变速率。
     */
    private var lastCadence = -1
    private var cadenceAnchorSteps = 0.0
    private var cadenceAnchorTs = 0L

    /** 连续的累计步数：整数部分是步数，小数部分是当前这一步的相位，供加速度波形对齐 */
    private fun calculateCurrentStepsFloat(config: JSONObject, now: Long = System.currentTimeMillis()): Double {
        val startTime = config.optLong("start_timestamp", now)
        if (lastStepInitTime != startTime) {
            lastStepInitTime = startTime
            stepBase = lastStepsFloat
            counterAnchorSim = Double.NaN
            counterAnchorReal = Double.NaN
            detectorFloor = Long.MIN_VALUE
            lastDetectorBeatNs = -1L
            synchronized(beatClaimLock) { lastDetectorStepIdx = Long.MIN_VALUE }
            lastCadence = -1
            cadenceAnchorSteps = stepBase
            cadenceAnchorTs = startTime
        }

        val speed = effectiveStepSpeed(config, now)
        // 3.0.60：步频专用速度通道（与 SystemStepNativeHooker 保持一致）。定点模式下 speed_m_s 为 0，
        // 但「自定义速度决定步频」要成立，所以优先读 cadence_speed_m_s；缺省回落到 speed_m_s。
        val cadenceSpeed = config.optDouble("cadence_speed_m_s", speed)
        // 3.0.62：默认只有真正在移动（speed_m_s > 0.05）才推进步数。
        // 3.0.60 起 cadenceSpeed 缺省是 3.0（「自定义速度决定步频」），导致定点模式即使站着不动
        // 也满足旧判据 → 步数按步频无限涨。需要「静止也涨」的用户要在 App 里显式打开
        // step_grow_when_still（默认关）。
        val growWhenStill = config.optBoolean("step_grow_when_still", false)
        if (!growWhenStill && speed <= 0.05) return lastStepsFloat
        if (speed <= 0.05 && cadenceSpeed <= 0.05) return lastStepsFloat

        val isAutoCadence = config.optBoolean("is_auto_cadence", true)
        val baseCadence = if (isAutoCadence) {
            calculateAutoCadence(cadenceSpeed)
        } else {
            config.optInt("step_cadence_spm", 165).coerceIn(60, 240)
        }

        // 3.0.77：模拟中热调步频。首次进入用会话起点做锚（保持原有行为），
        // 之后每次步频变化都把「已累计步数」钉住，只按新步频推进增量 → 总步数连续、不跳。
        if (baseCadence != lastCadence) {
            if (lastCadence < 0) {
                cadenceAnchorSteps = stepBase
                cadenceAnchorTs = startTime
            } else {
                // 3.0.80：换挡前先把「上一锚点 → now」这一段按**旧步频**结算掉，再以 now 为新锚。
                // 原来直接用 lastStepsFloat 当新锚，会把「上次采样 → 本次换挡」之间的步数丢掉；
                // 3.0.80 起 App 每 150ms 换一档（5 步过渡），丢步会累积成肉眼可见的步频偏低。
                val settledSec = ((now - cadenceAnchorTs).coerceAtLeast(0L)) / 1000.0
                cadenceAnchorSteps += RouteEngine.realismSession(config, startTime)
                    .steps(lastCadence.toDouble(), settledSec)
                cadenceAnchorTs = now
            }
            lastCadence = baseCadence
        }
        val elapsedSec = ((now - cadenceAnchorTs).coerceAtLeast(0L)) / 1000.0

        val steps = cadenceAnchorSteps + RouteEngine.realismSession(config, startTime).steps(baseCadence.toDouble(), elapsedSec)
        lastStepsFloat = steps
        return steps
    }

    /**
     * 智能根据速度自动计算匹配的生理步频 (SPM, 步/分钟)
     */
    fun calculateAutoCadence(speedMs: Double): Int {
        // 3.0.71：整条曲线下调 ~5-8%。真机反馈「自适应步频偏高」——原曲线在步行段
        // （1.0-1.5 m/s）给到 107-125 SPM，比真实步频（约 100-115）高出一截；
        // 现在步行 92-118、慢跑 132-158、匀速跑 158-178、快跑 178-193，仍在生理范围内但不再偏高。
        return when {
            speedMs <= 0.8 -> 92 // 慢走
            speedMs <= 1.5 -> (92 + (speedMs - 0.8) / 0.7 * 26).toInt() // 快走 92~118 SPM
            speedMs <= 2.8 -> (132 + (speedMs - 1.5) / 1.3 * 26).toInt() // 慢跑 132~158 SPM
            speedMs <= 4.0 -> (158 + (speedMs - 2.8) / 1.2 * 20).toInt() // 匀速跑 158~178 SPM
            speedMs <= 5.5 -> (178 + (speedMs - 4.0) / 1.5 * 15).toInt() // 快跑 178~193 SPM
            else -> 196 // 冲刺 196 SPM
        }
    }

    /**
     * 3.0.70：检步 beat 认领——只有「仿真步数的整数边界又前进了一步」才放行一个 beat。
     *
     * 为什么不用时间窗（3.0.63 的做法）：`period * 8/10` 的容差等于默许 1.25 倍超发，
     * 用户设 240 → App 数出 300（真机反馈「步频 300+，正常应该 100-200」）；
     * 而且 tick 抖动会把超发比例越推越高。整数边界认领与步频设置是严格等价的映射：
     * 60 秒里跨过的边界个数 == 步频值，不可能多也不会少。
     *
     * @param stepIdxNow 当前 floor(仿真步数)
     * @return true 表示这一步可以放行一个 beat（并已认领）
     */
    private fun claimBeatAt(stepIdxNow: Long): Boolean {
        synchronized(beatClaimLock) {
            val last = lastDetectorStepIdx
            if (last == Long.MIN_VALUE) {
                lastDetectorStepIdx = stepIdxNow
                return true
            }
            if (stepIdxNow > last) {
                lastDetectorStepIdx = stepIdxNow
                return true
            }
            return false
        }
    }

    /** 真实事件路径：按当前仿真步数认领 beat。 */
    private fun stepDetectorBeatAllowed(config: JSONObject): Boolean {
        val now = System.currentTimeMillis()
        val sim = runCatching { calculateCurrentStepsFloat(config, now) }.getOrNull() ?: return false
        return claimBeatAt(kotlin.math.floor(sim).toLong())
    }

    /**
     * 由 ConfigPoller 每秒主动向监听器推送计步事件（仅在运动路线模拟中生效）。
     *
     * 2026-10-25 审计修正：
     * - counter 用锚定偏移（B1），与 dispatchSensorEvent 改写路径读到同一个值；
     * - detector 按仿真步整数边界补发 beat（B2）：节奏 = counter 增速，由同一条 stepsAt 曲线导出；
     * - accel 改为 50Hz 常驻泵（B3）：真实加速度计 50-200Hz，1Hz 推送会让采样率骤降两个数量级，
     *   App 的计步算法直接失效。泵在目标进程的原 Handler 上自循环，任何异常/条件不满足即自停。
     */
    fun dispatchStepEvents(config: JSONObject, classLoader: ClassLoader) {
        if (!isSessionActive(config)) return

        val speed = effectiveStepSpeed(config)
        // 默认静态定位时绝不主动推送步频和加速度事件，保证主线程和人脸识别传感器纯净；
        // 3.0.62 起「静止也涨步数」开启时保留推送（用户显式要静止也涨）。
        if (speed <= 0.05 && !config.optBoolean("step_grow_when_still", false)) {
            stopAllAccelPumps()
            return
        }

        val now = System.currentTimeMillis()
        val simFloat = calculateCurrentStepsFloat(config, now)
        val totalSteps = (simFloat + counterDisplayOffset()).toFloat()

        val listeners = capturedListeners.toList()
        if (listeners.isEmpty()) {
            stopAllAccelPumps()
            return
        }

        // B2 + 3.0.70：本 tick 越过的整数步边界 —— 逐边界向共享认领位申请，只发被批准的那几步。
        // 真实事件改写路径（dispatchSensorEvent）用的是同一个认领位，所以两条路径不会对同一步
        // 各发一个 beat（那会正好翻倍：设 150 步/分、App 数出 300）。
        val beatIndices = run {
            val floorNow = kotlin.math.floor(simFloat).toLong()
            if (detectorFloor == Long.MIN_VALUE) {
                detectorFloor = floorNow
                emptyList()
            } else {
                val from = detectorFloor
                val span = (floorNow - from).coerceIn(0L, 10L) // 时钟异常保护，防突发
                detectorFloor = maxOf(detectorFloor, floorNow)
                (1..span).map { from + it }.filter { claimBeatAt(it) }
            }
        }

        for (entry in listeners) {
            val listener = entry.listener
            val sensor = entry.sensor ?: continue
            val targetHandler = entry.handler ?: Handler(Looper.getMainLooper())

            when (sensor.type) {
                Sensor.TYPE_STEP_COUNTER -> {
                    val event = createSensorEvent(sensor, floatArrayOf(totalSteps))
                    if (event != null) {
                        targetHandler.post {
                            try {
                                if (listener is SensorEventListener) {
                                    listener.onSensorChanged(event)
                                } else {
                                    XposedHelpers.callMethod(listener, "onSensorChanged", event)
                                }
                            } catch (_: Throwable) {}
                        }
                    }
                }
                Sensor.TYPE_STEP_DETECTOR -> {
                    if (speed > 0.1 && beatIndices.isNotEmpty()) {
                        val spacing = (1000L / beatIndices.size).coerceAtLeast(40L)
                        for (i in beatIndices.indices) {
                            val event = createSensorEvent(sensor, floatArrayOf(1.0f))
                            if (event != null) {
                                targetHandler.postDelayed({
                                    try {
                                        if (listener is SensorEventListener) {
                                            listener.onSensorChanged(event)
                                        } else {
                                            XposedHelpers.callMethod(listener, "onSensorChanged", event)
                                        }
                                    } catch (_: Throwable) {}
                                }, i * spacing)
                            }
                        }
                    }
                }
                Sensor.TYPE_ACCELEROMETER -> {
                    if (speed > 0.1) {
                        obtainAccelPump(listener, sensor, targetHandler)?.start()
                    }
                }
            }
        }

        // 泵回收：监听者已注销或不再是加速计的，停泵
        val activeAccelListeners = listeners.filter { it.sensor?.type == Sensor.TYPE_ACCELEROMETER }
            .map { it.listener }.toSet()
        accelPumps.keys.filter { it !in activeAccelListeners }.forEach {
            accelPumps.remove(it)?.stop()
        }
        if (speed <= 0.1) stopAllAccelPumps()
    }

    private fun counterDisplayOffset(): Double =
        if (counterAnchorReal.isNaN()) 0.0 else counterAnchorReal - counterAnchorSim

    /** 50Hz 步态加速度泵：挂在目标进程原 Handler 上自循环，条件不满足/异常即自停（B3） */
    private class AccelPump(
        private val listener: Any,
        private val sensor: Sensor,
        private val handler: Handler
    ) {
        @Volatile var running = false
        private val tick = object : Runnable {
            override fun run() {
                if (!running) return
                try {
                    val config = (XposedHelpers.module as? LocationHooker)?.readConfig()
                    val speed = if (config != null) effectiveStepSpeed(config) else 0.0
                    if (config == null || !isSessionActive(config) ||
                        (speed <= 0.1 && !config.optBoolean("step_grow_when_still", false))
                    ) {
                        running = false
                        return
                    }
                    val values = floatArrayOf(0f, 0f, 9.8f)
                    applySyntheticVibration(values, config, speed)
                    val event = createSensorEvent(sensor, values)
                    if (event != null) {
                        if (listener is SensorEventListener) {
                            listener.onSensorChanged(event)
                        } else {
                            XposedHelpers.callMethod(listener, "onSensorChanged", event)
                        }
                    }
                } catch (_: Throwable) {
                    running = false
                    return
                }
                handler.postDelayed(this, 20L) // 50Hz
            }
        }

        fun start() {
            if (!running) {
                running = true
                handler.post(tick)
            }
        }

        fun stop() {
            running = false
            handler.removeCallbacks(tick)
        }
    }

    private val accelPumps = ConcurrentHashMap<Any, AccelPump>()

    private fun obtainAccelPump(listener: Any, sensor: Sensor, handler: Handler): AccelPump? {
        accelPumps[listener]?.let { return it }
        if (accelPumps.size >= 6) return null // 上限保护，避免目标进程被高频回调淹没
        val pump = AccelPump(listener, sensor, handler)
        accelPumps[listener] = pump
        return pump
    }

    private fun stopAllAccelPumps() {
        accelPumps.values.forEach { it.stop() }
        accelPumps.clear()
    }

    private fun getSensorHandle(sensor: Sensor): Int? {
        return try {
            val handleField = Sensor::class.java.getDeclaredField("mHandle")
            handleField.isAccessible = true
            handleField.getInt(sensor)
        } catch (_: Throwable) {
            null
        }
    }

    private fun getOrCreateMockSensor(type: Int, classLoader: ClassLoader): Sensor? {
        if (type == Sensor.TYPE_STEP_COUNTER && mockStepCounterSensor != null) return mockStepCounterSensor
        if (type == Sensor.TYPE_STEP_DETECTOR && mockStepDetectorSensor != null) return mockStepDetectorSensor
        if (type == Sensor.TYPE_ACCELEROMETER && mockAccelerometerSensor != null) return mockAccelerometerSensor

        try {
            val sensorClass = Class.forName("android.hardware.Sensor", false, classLoader)
            val constructor: Constructor<*> = sensorClass.getDeclaredConstructor()
            constructor.isAccessible = true
            val sensor = constructor.newInstance() as Sensor

            setSensorField(sensor, "mType", type)
            // B4（审计修正）：vendor="Android" 的实体传感器在真机上不存在，遍历即穿帮。
            // 用常见真实厂牌组合；name 保持通用形态（不同机型命名各异，通用名不构成指纹）。
            setSensorField(sensor, "mName", when(type) {
                Sensor.TYPE_STEP_COUNTER -> "Step Counter Sensor"
                Sensor.TYPE_STEP_DETECTOR -> "Step Detector Sensor"
                else -> "Accelerometer Sensor"
            })
            setSensorField(sensor, "mVendor", when(type) {
                Sensor.TYPE_ACCELEROMETER -> "Bosch Sensortec GmbH"
                else -> "Qualcomm Technologies, Inc."
            })
            setSensorField(sensor, "mVersion", 1)
            setSensorField(sensor, "mResolution", if (type == Sensor.TYPE_ACCELEROMETER) 0.01f else 1.0f)
            setSensorField(sensor, "mPower", if (type == Sensor.TYPE_ACCELEROMETER) 0.12f else 0.18f)

            when (type) {
                Sensor.TYPE_STEP_COUNTER -> mockStepCounterSensor = sensor
                Sensor.TYPE_STEP_DETECTOR -> mockStepDetectorSensor = sensor
                Sensor.TYPE_ACCELEROMETER -> mockAccelerometerSensor = sensor
            }
            return sensor
        } catch (_: Throwable) {
            return null
        }
    }

    private fun setSensorField(sensor: Sensor, fieldName: String, value: Any) {
        try {
            val field: Field = Sensor::class.java.getDeclaredField(fieldName)
            field.isAccessible = true
            field.set(sensor, value)
        } catch (_: Throwable) {}
    }

    private fun createSensorEvent(sensor: Sensor, values: FloatArray): SensorEvent? {
        try {
            val eventConstructor = SensorEvent::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType)
            eventConstructor.isAccessible = true
            val event = eventConstructor.newInstance(values.size) as SensorEvent
            System.arraycopy(values, 0, event.values, 0, values.size)

            val sensorField = SensorEvent::class.java.getDeclaredField("sensor")
            sensorField.isAccessible = true
            sensorField.set(event, sensor)

            val timestampField = SensorEvent::class.java.getDeclaredField("timestamp")
            timestampField.isAccessible = true
            timestampField.setLong(event, SystemClock.elapsedRealtimeNanos())

            val accuracyField = SensorEvent::class.java.getDeclaredField("accuracy")
            accuracyField.isAccessible = true
            accuracyField.setInt(event, if (noiseRng.nextInt(10) == 0) 2 else 3) // 以 3 为主、偶发 2（恒 3 是指纹）

            return event
        } catch (_: Throwable) {
            try {
                // Fallback 1: search any constructors
                val constructors = SensorEvent::class.java.declaredConstructors
                for (ctor in constructors) {
                    ctor.isAccessible = true
                    val paramTypes = ctor.parameterTypes
                    val args = arrayOfNulls<Any>(paramTypes.size)
                    for (i in args.indices) {
                        if (paramTypes[i] == Int::class.javaPrimitiveType) args[i] = values.size
                    }
                    val event = ctor.newInstance(*args) as SensorEvent
                    System.arraycopy(values, 0, event.values, 0, values.size)
                    try {
                        val sf = SensorEvent::class.java.getDeclaredField("sensor")
                        sf.isAccessible = true
                        sf.set(event, sensor)
                        val tf = SensorEvent::class.java.getDeclaredField("timestamp")
                        tf.isAccessible = true
                        tf.setLong(event, SystemClock.elapsedRealtimeNanos())
                        val af = SensorEvent::class.java.getDeclaredField("accuracy")
                        af.isAccessible = true
                        af.setInt(event, 3)
                    } catch (_: Throwable) {}
                    return event
                }
            } catch (_: Throwable) {}

            try {
                // Fallback 2: sun.misc.Unsafe.allocateInstance
                val unsafeClass = Class.forName("sun.misc.Unsafe")
                val theUnsafeField = unsafeClass.getDeclaredField("theUnsafe")
                theUnsafeField.isAccessible = true
                val unsafe = theUnsafeField.get(null)
                val allocateMethod = unsafeClass.getMethod("allocateInstance", Class::class.java)
                val event = allocateMethod.invoke(unsafe, SensorEvent::class.java) as SensorEvent

                val valuesField = SensorEvent::class.java.getDeclaredField("values")
                valuesField.isAccessible = true
                val arr = FloatArray(values.size)
                System.arraycopy(values, 0, arr, 0, values.size)
                valuesField.set(event, arr)

                val sf = SensorEvent::class.java.getDeclaredField("sensor")
                sf.isAccessible = true
                sf.set(event, sensor)

                val tf = SensorEvent::class.java.getDeclaredField("timestamp")
                tf.isAccessible = true
                tf.setLong(event, SystemClock.elapsedRealtimeNanos())

                val af = SensorEvent::class.java.getDeclaredField("accuracy")
                af.isAccessible = true
                af.setInt(event, 3)
                return event
            } catch (_: Throwable) {}

            return null
        }
    }
}


/**
 * 3.0.71：步频推进用的「有效移动速度」。
 *
 * 为什么不能只读 `speed_m_s`：那是 ConfigManager.saveConfig 的一个瞬时入参，默认值 0.0。
 * 任何一次不带速度的局部重发（改设置项、刷环境数据、切前后台、目标 App 扫脸导致的重发布）
 * 都会把 speed_m_s 写成 0，而持久化的 cadence_speed_m_s 仍是 3.0。
 * 真机表现就是「扫脸之后步频定死不动」：native 引擎还在 rewrite，但 moving=false 一直 holding，
 * 步数永远停在冻结值上；只有重启或重新开始模拟才恢复。
 *
 * 路线模式下改用 [RouteEngine.calculateCurrentPosition] 自己算出来的瞬时速度：
 * 它只依赖 (route_points, start_timestamp, speed_m_s, route_distance_offset) 每分钟/每秒重算，
 * 与配置发布频率无关；起步加速、终点减速、已到达（speed=0）都能正确表达。
 * 定点/摇杆模式仍走 speed_m_s，保持 3.0.62「定点不涨」的语义不变。
 */
internal fun effectiveStepSpeed(config: JSONObject, now: Long = System.currentTimeMillis()): Double {
    val configSpeed = config.optDouble("speed_m_s", 0.0)
    if (!config.optBoolean("is_route_mode", false)) return configSpeed
    val routeArray = config.optJSONArray("route_points") ?: return configSpeed
    if (routeArray.length() < 2) return configSpeed
    val engineSpeed = runCatching {
        RouteEngine.calculateCurrentPosition(config, now).speed.toDouble()
    }.getOrNull() ?: return configSpeed
    return if (engineSpeed >= 0.0) engineSpeed else configSpeed
}
