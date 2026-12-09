package com.vincenthzr.locationspoofer.xposed.hooks

import android.os.SystemClock
import android.util.Log
import com.vincenthzr.locationspoofer.xposed.LocationHooker
import com.vincenthzr.locationspoofer.xposed.diagnostics.HookStatus
import io.github.libxposed.api.XposedModule
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * B 方案：全局原生步频 + 步态加速度合成。
 *
 * 运行位置：system_server（global flavor）。native 侧内联 hook
 * libsensorservice.so 的 SensorService::SensorEventConnection::sendEvents——
 * 所有 App 传感器事件写入 BitTube 前的唯一汇聚点，改写后对全部应用生效。
 *
 * 覆盖：STEP_COUNTER/STEP_DETECTOR 全局改写；ACCELEROMETER/LINEAR_ACCELERATION
 * 步态合成（仅「路线模拟开启且 speed>0.05」期间，用户决策：开启期间全局改写不妨碍使用）。
 * 关闭/静止时事件完全直通。
 *
 * 一致性：native 侧所有通道由 stepsAt(ts) = baseSteps + cadence/60×(ts−start) 单一标量导出
 * （镜像 verify_sim.py 的 18 项检验）；cadence 公式与 SensorStepHooker.calculateAutoCadence 逐字一致。
 * 换挡重锚契约：每个 config tick 以 (lastSteps, now) 重锚，native 一秒内外推，天然连续。
 *
 * ── 3.0.59「全局原生步频安全化」──────────────────────────────────────────────
 * 3.0.58 的真机事故：global flavor 下本引擎"无开关、开机无条件安装"，而安装发生在
 * system_server 的 handleLoadPackage 同步栈里——System.load → LSPosed 回调 native_init →
 * 立刻用 Dobby 内联 patch sendEvents 的函数序言。sendEvents 是传感器分发每秒上百次的热路径，
 * 内联改写序言时若正有线程执行该函数就会执行到撕裂指令 → SIGILL/SIGSEGV → system_server 死 →
 * zygote 软重启 → 下次开机照旧无条件再装 → 开机崩溃循环。
 *
 * 因此本类改为「默认关闭 + 显式开启 + 延迟安装 + 分级探测 + 崩溃自动回滚」：
 *  1) 门控只看配置：总开关 enable_global_native_steps（3.0.90 起默认 true）+ 三档 step_native_mode
 *     （off / probe / rewrite），不再有 GLOBAL_SCHEME_BUILD 编译期强开；
 *  2) [attach] 只登记模块引用并起守护线程立即返回，真正的安装在 system_server 启动 15 秒后、
 *     且按当时配置决定，绝不占用 handleLoadPackage 的同步栈；
 *  3) 安装前在 /data/system/locationspoofer_step_native_guard 写 "armed <epochMillis>" 守卫，
 *     装好后 120 秒无异常才删；若下次启动发现守卫仍新鲜（5 分钟内），判定"上次装完就崩了"，
 *     本次直接跳过安装（崩溃自动回滚），用户可在 App 里点「重置崩溃保护」一键复位；
 *  4) probe 模式只挂 hook 永不 push 改写配置（native active 恒 false，纯透传 + 统计），
 *     用于先验证「钩子 + 转发」在当前 ROM 上安全，稳定后再切 rewrite。
 *
 * 所有异常只 logcat + 落盘标记（统一前缀 `step-native:`），绝不向 system_server 抛。
 */
object SystemStepNativeHooker {

    private const val TAG = "LocationSpoofer"

    /** 与 SensorStepHooker.INITIAL_BOOT_STEPS 一致 */
    private const val INITIAL_BOOT_STEPS = 2350.0

    // ── 模式（来自 config.step_native_mode）──────────────────────────────────
    const val MODE_OFF = "off"        // 不加载 .so、不安装 hook
    const val MODE_PROBE = "probe"    // 装 hook 但永不改写（纯透传 + 统计），验证安全性
    const val MODE_REWRITE = "rewrite"// probe 稳定后才允许：真正下发 active 改写配置

    // ── 崩溃自保护参数 ──────────────────────────────────────────────────────
    /** 守卫文件：system_server 对 /data/system 有读写权限（不能用 Context.filesDir） */
    private const val GUARD_FILE = "/data/system/locationspoofer_step_native_guard"
    /** 守卫"新鲜"窗口：上次装完 5 分钟内就崩 → 判定崩溃回滚 */
    private const val GUARD_TRIP_WINDOW_MS = 5 * 60 * 1000L
    /** 装好后稳定观察期：120 秒无异常才认为安全并删除守卫 */
    private const val GUARD_STABLE_MS = 120 * 1000L

    /**
     * 3.0.65：守卫里记「开机标识」，用来区分「设备重启」和「system_server 崩溃」。
     *
     * 装完模块重启手机是**正常操作**（LSPosed 明确要求重启才生效），但旧版守卫只认 pid+时间：
     * 重启后新 pid 看到 5 分钟内的旧守卫，就当成"上次装完就崩了"，把状态报成 crash-guard-tripped
     * 并且本次开机永不安装 —— 用户看到的就是「stepnative 挂载不上」。
     * 现在只有**同一次开机**内换 pid 才算崩溃；跨开机一律视为重启，只累计 streak 防真·开机崩溃循环。
     */
    private const val GUARD_MAX_BOOT_STREAK = 2

    /** 已挂钩标记：`boot=<bootId> pid=<pid> apk=<apkPath>`，用于识别"模块被热重载成新 APK" */
    private const val HOOK_MARKER = "/data/system/locationspoofer_step_native_hooked"
    /** 延迟安装：等 system_server / boot 关键服务稳定后再做内联 patch */
    private const val INSTALL_DELAY_MS = 15_000L

    // ── 3.0.61 事件落盘（自动抓日志）────────────────────────────────────────
    /**
     * 事件日志文件：system_server 直接追加写（与守卫文件同一目录，权限已验证可用），
     * App 侧用 root 读出来随「导出诊断」一起打包。
     * 超限后轮转成 `.log.1`，因此最多保留两份 = 跨一次开机仍有据可查。
     */
    private const val DIAG_FILE = "/data/system/locationspoofer_step_native.log"
    private const val DIAG_MAX_BYTES = 256L * 1024L

    @Volatile private var diagWriteWarned = false

    @Volatile private var moduleRef: XposedModule? = null
    @Volatile private var initialized = false

    /**
     * 3.0.84：native 库是否真的可调用（JNI 符号已解析）。
     *
     * 与 [initialized] 分开的原因：热重载（用户装新版 → LSPosed 复用 system_server 进程）时，
     * 进程里仍是**旧 APK** 的 `libstep_global.so`，而 Java 侧已经是**新 APK** 的类。
     * 只要 JNI 签名变了（3.0.68 给 nativeConfigure 加了 leaseDeadlineNs），每次调用就是
     * `UnsatisfiedLinkError` —— 旧 hook 仍按旧配置生效，但每 500ms 往 logcat/LSPosed 刷一次异常，
     * 白耗 system_server 的时间片。置 false 后 observeConfig 直接跳过 JNI 调用。
     */
    @Volatile private var nativeReady = false
    @Volatile private var permanentlyFailed = false

    // ── 幂等 / 自保护状态（全部 @Volatile，被 installer 线程与 configWorker 共同访问）──
    @Volatile private var attachStarted = false        // attach 幂等：重复 attach 不再起线程
    @Volatile private var installInProgress = false    // doInstall 互斥（延迟线程 vs 30s 重试）
    @Volatile private var guardSkipForever = false     // 本进程被守卫拦下 → 本次开机永不安装
    @Volatile private var guardResetApplied = false    // 一次性复位键在本进程只消费一次
    @Volatile private var guardArmedByUsAt = 0L        // 本进程写守卫的时刻（0 = 守卫不是本进程写的）
    @Volatile private var pendingStreak = 0            // 3.0.65：跨开机计数，armGuard 写进守卫文件
    @Volatile private var mode = MODE_OFF
    @Volatile private var lastStatus = "idle"

    // 会话积分状态（与 native 的重锚契约配套）
    @Volatile private var lastSteps = INITIAL_BOOT_STEPS
    @Volatile private var lastTickNs = 0L
    @Volatile private var lastPushUptimeMs = 0L
    @Volatile private var lastInstallRetryMs = 0L
    @Volatile private var lastReportedStatus: String? = null
    @Volatile private var stepHandle = -1
    @Volatile private var probeStatsLoggedAt = 0L
    // 3.0.63：上一行运行日志的采样点，用来算「引擎自己实际产出的步频」。
    // 真机/虚拟机对比时这是唯一可信的基准——它绕开目标 App 的计步算法。
    @Volatile private var lastLoggedStepsAt = 0L
    @Volatile private var lastLoggedSteps = 0.0

    /** 守卫清理定时器（只在安装成功后用一次，daemon 线程） */
    private val guardScheduler: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "StepNativeGuard").apply { isDaemon = true }
        }
    }

    /** system_server 内解析 STEP_COUNTER 的真实句柄（注入引擎用；无硬件返回 -1 持续重试） */
    private fun resolveStepCounterHandle(): Int = runCatching {
        val at = Class.forName("android.app.ActivityThread").getMethod("systemMain").invoke(null)
        val ctx = at.javaClass.methods.firstOrNull { it.name == "getSystemContext" }?.invoke(at)
                as? android.content.Context
        val sm = ctx?.getSystemService(android.content.Context.SENSOR_SERVICE)
                as? android.hardware.SensorManager
        val sensor = sm?.getDefaultSensor(android.hardware.Sensor.TYPE_STEP_COUNTER, false)
        sensor?.let { runCatching { return it.javaClass.getMethod("getHandle").invoke(it) as Int }.getOrDefault(-1) } ?: -1
    }.getOrDefault(-1)

    /**
     * system_server 的 handleLoadPackage 同步栈里调用：**只登记模块引用 + 起守护线程，立即返回**。
     *
     * 为什么不在同步栈里装：3.0.58 就是在 system_server 启动早期直接 System.load + 内联 patch
     * sendEvents 序言，撕裂指令窗口撞上热路径执行线程 → SIGILL → system_server 死 → 开机循环。
     * 现在这里只花几微秒，真正的装卸决策交给 [INSTALL_DELAY_MS] 之后的后台线程 [installIfAllowed]。
     *
     * 幂等：重复 attach（同进程多次 handleLoadPackage）不会再起第二个线程。
     */
    fun attach(module: XposedModule) {
        moduleRef = module
        if (attachStarted) return
        attachStarted = true
        try {
            Thread({
                try {
                    Thread.sleep(INSTALL_DELAY_MS)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                try {
                    installIfAllowed(readPersistedConfig(), "delayed")
                } catch (t: Throwable) {
                    // 绝不向 system_server 抛：只 logcat + 落盘标记
                    // 3.0.62：这里不再写守卫——覆盖 armed 记录会把「装完就崩」的计时冲掉，
                    // 崩溃与否已经由守卫文件本身的存留判断，异常只进日志。
                    log("step-native: installer thread error: ${t.javaClass.simpleName}: ${t.message}")
                    setStatus("installer-exception")
                }
            }, "StepNativeInstaller").apply { isDaemon = true }.start()
            log("attach: installer scheduled in ${INSTALL_DELAY_MS}ms, mode decision deferred to config")
        } catch (t: Throwable) {
            log("attach error: $t")
        }
    }

    /**
     * 延迟安装线程用的配置来源。
     *
     * LocationHooker 是 class（LSPosed 每个进程实例化一个），这里必须走实例方法：
     * readConfig() 读的是该实例里由框架配置接收器（RemotePreferences）原子换入的只读快照，
     * 所以哪怕 App 没在前台、configWorker 一次都没调用过 observeConfig，15 秒后也能拿到
     * 开机时持久化的 enable_global_native_steps / step_native_mode 做安装决策。
     */
    private fun readPersistedConfig(): JSONObject? = runCatching {
        (moduleRef as? LocationHooker)?.readConfig()
    }
        .onFailure { log("readPersistedConfig error: $it") }
        .getOrNull()

    // ── 门控 ────────────────────────────────────────────────────────────────

    /**
     * 3.0.60：单开关解析。界面上现在只有一个「全局原生步频」开关：
     *  - 总开关关闭 → off（不加载 .so、不安装 hook）；
     *  - 总开关打开 → rewrite（直接改写）；
     *  - "probe" 只作为内部诊断逃生门保留（只有显式把 step_native_mode 写成 probe 才进），
     *    普通界面不再产生这个值。
     *
     * 为什么改：3.0.59 是「总开关 + 三档模式」两个开关，且模式默认 off，用户只打开总开关时引擎
     * 根本不加载——真机反馈的「探测还没步频 / 开了没用」就是这个原因。现在只要总开关为 true，
     * 即使配置里残留旧的 step_native_mode="off" 也会按 rewrite 生效。
     */
    private fun resolveMode(config: JSONObject): String {
        if (!config.optBoolean("enable_global_native_steps", true)) return MODE_OFF
        val raw = config.optString("step_native_mode", MODE_REWRITE)
        return if (raw == MODE_PROBE) MODE_PROBE else MODE_REWRITE
    }

    /**
     * 安装总入口：门控 + 守卫协议 + 幂等，只有全部通过才真正 [doInstall]。
     * 由 attach 的延迟线程、observeConfig 的 30 秒重试共同调用；任何情况下不抛出。
     */
    private fun installIfAllowed(config: JSONObject?, reason: String): Boolean {
        if (initialized) return true
        if (permanentlyFailed || guardSkipForever) return false
        if (config == null) {
            // 配置还没到（框架配置接收器尚未加载持久化快照）→ 留给 observeConfig 的下一次重试
            log("step-native: $reason: config not ready, install deferred")
            return false
        }
        applyGuardResetIfRequested(config)

        val resolved = resolveMode(config)
        mode = resolved
        if (resolved == MODE_OFF) {
            setStatus("off")
            log("step-native: $reason: mode=off, native engine stays unloaded")
            return false
        }
        if (!passGuard()) return false

        // 3.0.65：模块被热重载成新 APK（用户装新版 App）时，旧映射的内联 hook 还在且无法安全卸载。
        // 再装一次会把 libsensorservice.sendEvents 的函数头二次 patch —— 3.0.64 的真机日志里就是这样：
        // 21:58:07 热重载 → native init -> lsp-hook-failed → 20 秒后 system_server 换 pid（崩了）。
        if (isHotReloadOverExistingHook()) {
            setStatus("reload-needs-reboot")
            log(
                "step-native: $reason: module reloaded with a different APK inside a process that already " +
                    "has an inline hook from the previous mapping; skip re-install (double hook corrupts " +
                    "libsensorservice) — old hook keeps working, reboot to apply the new APK"
            )
            // 旧 hook 仍在生效：标记为已安装，让配置继续下发，步频不断。
            // 3.0.84：但不能往 native 层下发——Java 侧是新 APK 的类，进程里是旧 APK 的 .so，
            // JNI 签名不匹配 → 每次调用 UnsatisfiedLinkError（真机日志里每 500ms 刷一次）。
            initialized = true
            nativeReady = false
            lastReportedStatus = null
            HookStatus.methodHooked("GlobalStepNative", "libsensorservice.sendEvents", 1)
            return true
        }

        synchronized(this) {
            if (initialized || permanentlyFailed || guardSkipForever) return initialized
            if (installInProgress) return false
            installInProgress = true
        }
        val ok = try {
            doInstall(resolved)
        } finally {
            installInProgress = false
        }
        if (ok) {
            // 装好之后 120 秒无异常 → 删守卫、状态 ok；期间若崩溃，守卫留着，下次开机被判"上次装完就崩了"
            scheduleGuardClear(success = true)
        } else {
            // 初始化失败：hook 可能没装上，但仍按 120 秒观察期收尾（失败原因已上报），守卫不长期滞留
            scheduleGuardClear(success = false)
        }
        return ok
    }

    // ── 崩溃自保护：守卫文件协议 ─────────────────────────────────────────────

    /**
     * 守卫检查。返回 true 表示允许本次安装。
     *
     * 3.0.62 修复：守卫必须能区分「真的换了个进程（上次装完就崩）」和「同一个 system_server 里
     * 模块被 LSPosed 重新 attach（热重载）」。后者会新建类加载器、静态状态清零，但进程从没死过；
     * 3.0.61 及以前会因为守卫文件是几秒前写的而误判成崩溃：既把状态报成 crash-guard-tripped
     * （用户诊断里那条 GlobalStepNative 假错误就是这么来的），又让新一代实例 guardSkipForever
     * 永远不装 hook。现在守卫里记 pid，同 pid 一律放行并重新计龄。
     *
     * 判定规则：
     *  - 守卫文件不存在 → 允许；
     *  - 守卫是本实例刚写的（30 秒重试路径）→ 允许，不算"上次崩溃"；
     *  - 守卫记录的 pid == 本进程 pid → 同进程内重入（热重载/重复 attach）→ 允许；
     *  - 其它情况且时间戳在 5 分钟内 → 判定"上次装完就崩了" → 本次开机永不安装（崩溃回滚）；
     *  - 守卫超过 5 分钟仍存在（设备正常跑着但没清掉，例如用户手动杀进程）→ 视为陈旧，覆盖继续。
     */
    private fun passGuard(): Boolean {
        val file = File(GUARD_FILE)
        if (!file.exists()) return true
        val armedAt = readGuardArmedAt(file)
        val guardPid = readGuardPid(file)
        val ours = guardArmedByUsAt
        if (ours != 0L && armedAt == ours) {
            log("step-native: guard armed by this process, retry continues")
            return true
        }
        if (guardPid > 0 && guardPid == android.os.Process.myPid()) {
            log("step-native: guard from same pid=$guardPid (module re-attach), treat as not-crashed")
            armGuard()
            return true
        }
        // 3.0.65：先判断是不是换了一次开机。跨开机的旧守卫不是崩溃证据（重启是正常安装流程），
        // 只有同一次开机内 pid 变了才算崩。连续多轮开机都没跑满 120 秒才判定"装它就开不了机"。
        val guardBoot = readGuardBoot(file)
        val bootId = currentBootId()
        if (guardBoot.isNotEmpty() && bootId.isNotEmpty() && guardBoot != bootId) {
            val streak = readGuardStreak(file) + 1
            if (streak > GUARD_MAX_BOOT_STREAK) {
                guardSkipForever = true
                setStatus("crash-guard-boot-loop")
                log(
                    "step-native: guard from previous boot and streak=$streak > $GUARD_MAX_BOOT_STREAK, " +
                        "assume boot loop caused by this module, skip this boot " +
                        "(raw=${readGuardRaw(file)})"
                )
                return false
            }
            pendingStreak = streak
            armGuard()
            log(
                "step-native: guard from previous boot ($guardBoot -> $bootId): reboot is not a crash, " +
                    "continue install (streak=$streak)"
            )
            return true
        }
        val age = if (armedAt > 0L) System.currentTimeMillis() - armedAt
        else System.currentTimeMillis() - file.lastModified()
        return if (age in 0..GUARD_TRIP_WINDOW_MS) {
            guardSkipForever = true
            setStatus("crash-guard-tripped")
            // 不要覆盖守卫内容：覆盖会把 armed 时间戳冲掉，下次解析不出时间，反而更难判断。
            log(
                "step-native: crash guard tripped, skip install " +
                    "(guard age=${age / 1000}s, pid=$guardPid, boot=$guardBoot, raw=${readGuardRaw(file)})"
            )
            false
        } else {
            log("step-native: stale guard (age=${age / 1000}s, raw=${readGuardRaw(file)}), overwrite and continue")
            true
        }
    }

    /** 当前开机标识（`/proc/sys/kernel/random/boot_id`，system_server 可读）；读不到返回空串 */
    private fun currentBootId(): String = runCatching {
        File("/proc/sys/kernel/random/boot_id").readText().trim()
    }.getOrDefault("")

    /** 守卫内容：`armed <epochMillis> pid=<pid>`；解析失败返回 -1（调用方退化为看文件 mtime） */
    private fun readGuardArmedAt(file: File): Long = runCatching {
        val text = file.readText().trim()
        text.substringAfter("armed", "").trim().split(' ').firstOrNull()?.toLongOrNull() ?: -1L
    }.getOrDefault(-1L)

    /** 守卫里记录的 pid（3.0.62 起写入；旧版守卫没有该字段 → -1） */
    private fun readGuardPid(file: File): Int = runCatching {
        file.readText().trim().split(' ')
            .firstOrNull { it.startsWith("pid=") }
            ?.substringAfter("pid=")?.toIntOrNull() ?: -1
    }.getOrDefault(-1)

    /** 守卫里记录的开机标识（3.0.65 起写入；旧版守卫没有该字段 → 空串） */
    private fun readGuardBoot(file: File): String = runCatching {
        file.readText().trim().split(' ')
            .firstOrNull { it.startsWith("boot=") }
            ?.substringAfter("boot=")?.trim() ?: ""
    }.getOrDefault("")

    /** 守卫里记录的跨开机 streak（3.0.65 起写入；旧版 → 0） */
    private fun readGuardStreak(file: File): Int = runCatching {
        file.readText().trim().split(' ')
            .firstOrNull { it.startsWith("streak=") }
            ?.substringAfter("streak=")?.toIntOrNull() ?: 0
    }.getOrDefault(0)

    private fun readGuardRaw(file: File): String = runCatching { file.readText().trim() }.getOrDefault("<unreadable>")

    // ── 热重载保护：已挂钩标记 ────────────────────────────────────────────────

    private data class HookMarker(val boot: String, val pid: Int, val apk: String)

    /**
     * 3.0.65：判断「本次 attach 是不是在同一个进程里、把模块换成了另一个 APK」。
     *
     * LSPosed 在模块 App 被更新后会就地重载模块（新建类加载器、静态清空，进程不重启）。
     * 旧映射里的内联 hook 仍然指向旧 .so 的 trampoline，既不能卸也没法重新 hook——
     * 二次 hook 会把目标函数头写坏，随后 system_server 在下一次传感器事件里崩掉。
     * 所以这里靠「开机标识 + 进程 pid + APK 路径」三元组识别：前两项相同、第三项不同 = 热重载。
     */
    private fun isHotReloadOverExistingHook(): Boolean {
        val marker = readHookMarker() ?: return false
        val bootId = currentBootId()
        if (marker.boot.isEmpty() || bootId.isEmpty() || marker.boot != bootId) return false
        if (marker.pid != android.os.Process.myPid()) return false
        val apk = moduleApkPath() ?: return false
        return marker.apk.isNotEmpty() && marker.apk != apk
    }

    private fun readHookMarker(): HookMarker? = runCatching {
        val parts = File(HOOK_MARKER).readText().trim().split(' ')
        HookMarker(
            boot = parts.firstOrNull { it.startsWith("boot=") }?.substringAfter("boot=").orEmpty(),
            pid = parts.firstOrNull { it.startsWith("pid=") }?.substringAfter("pid=")?.toIntOrNull() ?: -1,
            apk = parts.firstOrNull { it.startsWith("apk=") }?.substringAfter("apk=").orEmpty(),
        )
    }.getOrNull()

    /** hook 装好后写下标记；失败不影响功能，只是下次热重载时识别不出来 */
    private fun writeHookMarker() {
        runCatching {
            val boot = currentBootId()
            val apk = moduleApkPath().orEmpty()
            if (boot.isEmpty() || apk.isEmpty()) return@runCatching
            File(HOOK_MARKER).writeText("boot=$boot pid=${android.os.Process.myPid()} apk=$apk")
            log("step-native: hook marker written (pid=${android.os.Process.myPid()})")
        }.onFailure {
            log("step-native: hook marker write failed: ${it.javaClass.simpleName}: ${it.message}")
        }
    }

    /**
     * 武装守卫（安装前调用）：`armed <epochMillis> pid=<pid>`。
     *
     * 3.0.62 起带 pid：只有"另一个进程"看到新守卫才算"上次装完就崩"；同进程重入直接放行。
     * 失败只记日志并降级为 guard-write-failed：3.0.58 连守卫都没有也在跑，
     * 这里不因写失败而阻断功能，但状态会明示"守卫不可用"。
     */
    private fun armGuard(): Boolean = try {
        val file = File(GUARD_FILE)
        val token = System.currentTimeMillis()
        val boot = currentBootId()
        val body = buildString {
            append("armed ").append(token)
            append(" pid=").append(android.os.Process.myPid())
            if (boot.isNotEmpty()) append(" boot=").append(boot)
            append(" streak=").append(pendingStreak)
        }
        file.writeText(body)
        runCatching { file.setReadable(true, false) }
        guardArmedByUsAt = token
        true
    } catch (t: Throwable) {
        log("step-native: guard write failed: ${t.javaClass.simpleName}: ${t.message}")
        setStatus("guard-write-failed")
        false
    }

    /** 安装成功后 120 秒清守卫；成功=ok，失败=install-failed（都属于"本次没有崩"） */
    private fun scheduleGuardClear(success: Boolean) {
        try {
            guardScheduler.schedule({
                try {
                    val file = File(GUARD_FILE)
                    val ours = guardArmedByUsAt
                    val armedAt = readGuardArmedAt(file)
                    val removable = file.exists() && (ours == 0L || armedAt == ours)
                    val deleted = !removable || runCatching { file.delete() }.getOrDefault(false)
                    if (success) {
                        if (deleted) {
                            setStatus("ok")
                            log("step-native: stable 120s, guard cleared")
                        } else {
                            // 删不掉就如实上报：下次开机会把这份陈旧守卫当"上次崩溃"，但超过 5 分钟会被判陈旧放行
                            setStatus("guard-clear-failed")
                            log("step-native: stable 120s but guard delete failed, file left in place")
                        }
                    } else {
                        log("step-native: 120s after failed install, guard cleared=$deleted")
                    }
                } catch (t: Throwable) {
                    log("step-native: guard clear error: $t")
                }
            }, GUARD_STABLE_MS, TimeUnit.MILLISECONDS)
        } catch (t: Throwable) {
            log("step-native: guard schedule error: $t")
        }
    }

    /**
     * 一键复位：config.step_native_guard_reset 为 true 时删守卫、清掉内存里的"被拦下"标记。
     * 本进程只消费一次（guardResetApplied），避免持续为 true 的键把崩溃保护永久废掉。
     * 模式不做任何降级——用户明确要求的是"清掉这次崩溃的拦截"，不是关功能。
     */
    private fun applyGuardResetIfRequested(config: JSONObject) {
        if (guardResetApplied) return
        if (!config.optBoolean("step_native_guard_reset", false)) return
        guardResetApplied = true
        val file = File(GUARD_FILE)
        val existed = file.exists()
        val deleted = !existed || runCatching { file.delete() }.getOrDefault(false)
        guardArmedByUsAt = 0L
        guardSkipForever = false
        setStatus("reset-by-user")
        log("step-native: guard reset by user (existed=$existed, deleted=$deleted)")
    }

    // ── 真正的安装 ───────────────────────────────────────────────────────────

    /** 真正加载 native 库并挂 hook（只在门控 / 守卫通过后调用）。返回是否初始化成功。 */
    private fun doInstall(resolvedMode: String): Boolean {
        if (initialized || permanentlyFailed) return initialized
        if (!android.os.Process.is64Bit()) {
            log("32-bit system_server, native global steps unsupported")
            permanentlyFailed = true
            setStatus("unsupported-32bit")
            return false
        }
        if (moduleRef == null) return false
        // 先武装守卫再碰 native：崩溃发生在 native_init 里也能被下次开机识别
        armGuard()
        return try {
            loadLibs()
            // 3.0.84：库已成功加载 → JNI 符号可用，observeConfig 可以下配置了
            nativeReady = true
            // 3.0.65：加载后立刻把本库钉住（RTLD_NODELETE），否则模块热重载后旧映射可能被卸载，
            // 而 libsensorservice 里还留着指向它的内联 hook → system_server 崩。
            runCatching { nativePinSelf() }
            val status = nativeInit()
            log("native init -> $status")
            if (status.startsWith("ok")) {
                initialized = true
                lastReportedStatus = null
                writeHookMarker()
                HookStatus.methodHooked("GlobalStepNative", "libsensorservice.sendEvents", 1)
                setStatus("installed-$resolvedMode")
                true
            } else {
                if (status != lastReportedStatus) {
                    // 重试期间同一失败原因只上报一次，避免 HookStatus 错误列表被 30s 重试刷屏
                    lastReportedStatus = status
                    HookStatus.error("GlobalStepNative", RuntimeException(status))
                }
                setStatus("init-failed")
                false
            }
        } catch (t: Throwable) {
            log("install error: $t")
            val key = "exception:${t.message}"
            if (key != lastReportedStatus) {
                lastReportedStatus = key
                HookStatus.error("GlobalStepNative", t)
            }
            setStatus("init-exception")
            false
        }
    }

    /**
     * configWorker 每个 tick 调用（节流 500ms）。读取 config 组装参数并重锚推送。
     * 任何情况下不抛出——调用方在 system_server 的分发线程上。
     */
    fun observeConfig(config: JSONObject) {
        val resolved = resolveMode(config)
        mode = resolved
        if (!initialized) {
            // 未安装：只有开启（probe/rewrite）时才低频重试；off 模式连 .so 都不碰
            if (resolved == MODE_OFF) return
            maybeRetryInstall(config)
            if (!initialized) return
        }
        try {
            val nowUptime = SystemClock.uptimeMillis()
            if (nowUptime - lastPushUptimeMs < 500) return
            lastPushUptimeMs = nowUptime

            // 只有 rewrite 模式才允许真正改写传感器事件；probe 模式恒下发 active=false（纯透传 + 统计）
            //
            // 3.0.62：再叠加活动租约。`active` 是持久化的，App 被系统清理/被用户从最近任务划掉/
            // 崩溃之后它仍然是 true，模块就会一直认为还在模拟并继续按步频推进步数
            // ——这就是「模块一直在后台刷微信步数不停」的另一半原因。
            // App 存活期间每 60 秒续期一次 active_lease_until（见 ConfigManager 心跳）；
            // 租约过期即视为 App 已不在，本 tick 起停止改写（native 收到 active=false 就纯透传）。
            // 兼容：老配置没有该字段（0）时不当作过期，避免升级瞬间误冻结。
            val leaseUntil = config.optLong("active_lease_until", 0L)
            val leaseOk = leaseUntil <= 0L || leaseUntil > System.currentTimeMillis()
            // 3.0.68：会话（configured）与租约（leaseOk）分开，租约过期不再「关引擎」，而是「holding」。
            //
            // 3.0.62 把租约并进 active：App 一旦失联就 active=false，native 纯透传 →
            // 真实计步器增量漏出去（真机表现为「重启后不模拟不涨，但模拟过一次就一直在涨」的反面：
            // 引擎被关掉后真步数照涨）。现在：只要配置说在模拟（configured），引擎保持改写，
            // 只是 speed 置 0 让计数器 holding；只有用户真正停止（active=false）才透传。
            val configured = resolved == MODE_REWRITE &&
                    config.optBoolean("active", false) &&
                    config.optBoolean("enable_step_simulation", true)
            val active = configured
            // 3.0.71：不再直接读 speed_m_s —— 它是每次发布配置的一个瞬时入参（默认 0.0），
            // 任何一次不带速度的局部重发（改设置、刷环境、切前后台、目标 App 扫脸）都会把
            // speed_m_s 写成 0，而持久化的 cadence_speed_m_s 仍是 3.0，于是引擎还在 rewrite
            // 但 moving 恒为 false → 步数定死在冻结值上（真机反馈「扫脸后步频定死不动」）。
            // 路线模式改用 RouteEngine 按 (route_points, start_timestamp) 自算的瞬时速度，
            // 与发布频率无关；定点/摇杆仍走 speed_m_s，保持「定点不涨」语义。
            val speed = effectiveStepSpeed(config)
            // 3.0.60：步频专用速度通道。定点模式没有位移（speed_m_s 恒 0），但「自定义速度决定步频」
            // 必须成立，所以 App 侧另写 cadence_speed_m_s（只喂 cadence，完全不参与位置计算，
            // 不会让定点模式"跑走"）。缺省时回落到 speed_m_s，保持旧行为。
            val cadenceSpeed = config.optDouble("cadence_speed_m_s", speed)
            val cadence = if (config.optBoolean("is_auto_cadence", true)) {
                autoCadence(cadenceSpeed).toDouble()
            } else {
                config.optInt("step_cadence_spm", 165).coerceIn(60, 240).toDouble()
            }

            // 3.0.62：步数只在实际移动时推进。
            //
            // 3.0.60 为了让「定点模式也涨步数」，无条件把送给 native 的名义速度抬到 0.1 m/s，
            // 结果只要模拟开着（蹲着不动、停在收藏点不动）步数就按步频无限增长：
            // 静止按 95 spm 算也是一小时 ~5700 步、一天十几万步，真机上就是"微信步数自己一直涨"。
            // 现在默认只跟随真实位移（speed_m_s > 0.05 表示在走/在跑）；
            // 确实需要"静止也涨"的用户在 App 里显式打开 step_grow_when_still（默认关）。
            val growWhenStill = config.optBoolean("step_grow_when_still", false)
            val moving = speed > 0.05
            // 3.0.67：把「引擎开关」和「步数推进」拆开，修「涨步数只是变慢了」。
            //
            // 3.0.62 用 stepActive 当 native 的 active：静止/定点时整个引擎被关掉，
            // native 于是纯透传 —— 真实计步器的增量原样流进微信/健康，
            // 用户看到的就是「不按仿真步频涨了，但还在慢慢涨」（那是他自己走出来的真步数）。
            // 正确语义：会话在跑（active + 租约有效）就必须保持改写，只是把 speed 置 0，
            // 让 native 把计数器「holding」在冻结值上（step_global.cpp currentStepsAt 的 !walkingNow 分支）。
            // 3.0.68：进度推进额外要求「租约有效」——App 失联后我们是 holding（冻结），不是继续涨。
            val engineOn = active && cadence > 0
            val stepActive = engineOn && leaseOk && (moving || growWhenStill)
            val speedNative = if (stepActive) maxOf(speed, 0.1) else 0.0

            // 3.0.68：把租约截止时刻（BOOTTIME 纳秒域）也交给 native。
            // 这样即使本 Kotlin 侧再也不会被调用（App 被杀、模块热重载、配置线程挂了），
            // native 也会在租约到期的那一刻停在冻结值上，不会一直按旧 speed 无限涨。
            val leaseDeadlineNs = if (leaseUntil <= 0L) 0L else {
                val remainMs = leaseUntil - System.currentTimeMillis()
                if (remainMs <= 0L) 1L else SystemClock.elapsedRealtimeNanos() + remainMs * 1_000_000L
            }

            // 惰性解析 STEP_COUNTER 句柄（system_server 的 SensorManager；HAL 晚启动时重试）
            // 冻结 holding 同样需要句柄改写，所以条件用 engineOn 而不是 stepActive。
            if (engineOn && stepHandle < 0) {
                val h = resolveStepCounterHandle()
                if (h > 0) {
                    stepHandle = h
                    nativeSetStepHandle(h)
                    log("step counter handle=$h")
                }
            }

            // 会话积分：只在 stepActive 时按 cadence 积分；停下（或租约过期）就冻结，不再累积。
            val nowNs = SystemClock.elapsedRealtimeNanos()
            if (stepActive && lastTickNs != 0L) {
                val dtSec = (nowNs - lastTickNs) / 1e9
                if (dtSec in 0.0..5.0) {  // 时钟异常保护：跳变过大时不积分，直接重锚
                    lastSteps += cadence / 60.0 * dtSec
                }
            }
            lastTickNs = nowNs

            // 换挡重锚：每 tick 以 (lastSteps, nowNs) 重锚。
            // active 传 engineOn（会话级）：冻结期也要保持改写，只是 speed=0 → 计数器 holding。
            // 3.0.84：nativeReady=false（热重载后 so 与 Java 侧不匹配）时跳过 JNI，避免每秒抛
            // UnsatisfiedLinkError 刷屏；旧 hook 仍按旧配置工作，重启后自动恢复。
            if (nativeReady) {
                nativeConfigure(engineOn, lastSteps, nowNs, cadence, speedNative, leaseDeadlineNs)
                logRuntimeStats(engineOn, active, stepActive, cadence, cadenceSpeed, leaseOk, moving)
            }
        } catch (t: Throwable) {
            log("observeConfig error: $t")
        }
    }

    /**
     * 每 60 秒打一行运行状态（probe 与 rewrite 都打，probe 额外标记 mode=probe）。
     * 作用是让"没生效"能被 logcat / 落盘日志直接分辨，而不用猜：
     *   - 完全没有这行 → .so 没装上 / hook 没装（看 status -> installed-*）；
     *   - `mode=rewrite active=false` → 装上了但没改写（模拟未开始、或总开关被关）；
     *   - `mode=rewrite active=true stepActive=false` → 3.0.62 的新语义：模拟在跑但没在移动
     *     （定点/静止且未打开「静止也涨步数」）→ 步数冻结，这是预期行为；
     *   - `lease=false` → App 已经不在（进程被杀/租约过期）→ 引擎自动冻结；
     *   - `mode=rewrite active=true stepActive=true` 但目标 App 步数不涨 → ROM 侧不接受改写，需要换 hook 点。
     */
    private fun logRuntimeStats(
        engineOn: Boolean,
        active: Boolean,
        stepActive: Boolean,
        cadence: Double,
        cadenceSpeed: Double,
        leaseOk: Boolean,
        moving: Boolean,
    ) {
        val now = SystemClock.uptimeMillis()
        if (now - probeStatsLoggedAt < 60_000L) return
        probeStatsLoggedAt = now
        val d = runCatching { nativeDiagnostics() }.getOrNull()
        val stats = if (d != null && d.size >= 15) {
            // 3.0.63：带字段名的可读格式。
            // spm = 引擎自己这条曲线的实际产出步频（相邻两行日志之间 steps 的增量 / 时间），
            // 它是判断「App 显示步频偏高」到底怪引擎还是怪投递通道的分界线：
            // spm≈设定步频但 App 步频高 → 目标 App 在别处重复计数（检步通道，看 detRe/detPass）；
            // spm 本身就高 → 配置/时钟问题。
            // seen*（3.0.63 新增）回答的是另一个问题：「目标 App 那段时间到底读没读传感器」：
            // seenCnt/seenAcc/seenOth 全 0 → 它没读（或没在前台跑）；seenOth 大 → 读的类型不在改写范围。
            val nowUptime = SystemClock.uptimeMillis()
            val simSteps = d[6] / 1_000_000.0
            val dtMin = if (lastLoggedStepsAt != 0L) (nowUptime - lastLoggedStepsAt) / 60_000.0 else 0.0
            val measuredSpm = if (dtMin > 0.05) (simSteps - lastLoggedSteps) / dtMin else Double.NaN
            lastLoggedStepsAt = nowUptime
            lastLoggedSteps = simSteps
            fun d1(v: Double): String = (Math.round(v * 10.0) / 10.0).toString()
            "hook=${d[0]} events=${d[1]} ticks=${d[14]} stepRe=${d[2]} accelRe=${d[3]} " +
                "cadence=${d1(d[4] / 1_000_000.0)} speed=${d1(d[5] / 1_000_000.0)} " +
                "steps=${d1(simSteps)} spm=${if (measuredSpm.isNaN()) "n/a" else d1(measuredSpm)} " +
                "gravInit=${d[8]} detRe=${d[9]} detPass=${d[10]} " +
                "seenCnt=${d[11]} seenAcc=${d[12]} seenOth=${d[13]}" +
                // 3.0.87：pedo_minute（OPPO 私有每分钟步数）改写次数。
                // 旧 .so 只返回 15 项，用 getOrNull 兜底，不因版本错位打崩日志。
                (if (d.size >= 16) " pedoRe=${d[15]}" else "")
        } else if (d != null && d.size >= 11) {
            val simSteps = d[6] / 1_000_000.0
            fun d1(v: Double): String = (Math.round(v * 10.0) / 10.0).toString()
            "hook=${d[0]} events=${d[1]} stepRe=${d[2]} accelRe=${d[3]} " +
                "cadence=${d1(d[4] / 1_000_000.0)} speed=${d1(d[5] / 1_000_000.0)} " +
                "steps=${d1(simSteps)} gravInit=${d[8]} detRe=${d[9]} detPass=${d[10]}"
        } else if (d != null) {
            d.joinToString(",")
        } else {
            "n/a"
        }
        log(
            "step-native: mode=$mode engine=$engineOn active=$active stepActive=$stepActive lease=$leaseOk " +
                "moving=$moving cadence=${cadence.toInt()} cadenceSpeed=$cadenceSpeed " +
                "stepHandle=$stepHandle stats=$stats"
        )
    }

    /** 与 SensorStepHooker.calculateAutoCadence 逐字一致（3.0.71 起整条曲线下调 ~5-8%） */
    private fun autoCadence(speedMs: Double): Int = when {
        speedMs <= 0.8 -> 92                                          // 慢走
        speedMs <= 1.5 -> (92 + (speedMs - 0.8) / 0.7 * 26).toInt()   // 快走 92~118
        speedMs <= 2.8 -> (132 + (speedMs - 1.5) / 1.3 * 26).toInt()  // 慢跑 132~158
        speedMs <= 4.0 -> (158 + (speedMs - 2.8) / 1.2 * 20).toInt()  // 匀速跑 158~178
        speedMs <= 5.5 -> (178 + (speedMs - 4.0) / 1.5 * 15).toInt()  // 快跑 178~193
        else -> 196                                                   // 冲刺
    }

    private fun loadLibs() {
        // step_global 必装：装载时 LSPosed 按 META-INF/xposed/native_init.list 登记回调 native_init，
        // 下发官方 hook_func（主引擎——shadowhook 的 linker 模块不支持 ColorOS16，errno=12）
        loadOne("step_global")
        // 备用引擎尽力装载：失败不阻断（其它 ROM 上仍可能走通）
        runCatching { loadOne("shadowhook_nothing") }
            .onFailure { log("optional shadowhook_nothing skipped: $it") }
        runCatching { loadOne("shadowhook") }
            .onFailure { log("optional shadowhook skipped: $it") }
        log("native libs loaded (step_global mandatory, shadowhook optional)")
    }

    /**
     * 多策略加载（2026-10-25 修复：真机 PKG110 上 loadLibrary 抛 UnsatisfiedLinkError、
     * 单一反射回退读 path 字段得 null 直接 NPE → GlobalStepNative 永久失败）：
     *   1. System.loadLibrary —— LSPosed 类加载器带库搜索路径时直接命中；
     *   2. System.load("<apk>!/lib/arm64-v8a/…") —— APK 内 STORED 未压缩条目（linker 支持）；
     *   3. 解压目录 <apk 同级>/lib/arm64/… —— useLegacyPackaging=true 时安装器解压的实体库；
     * 每步成败都打日志，诊断文件里可直接看到走到哪层。
     */
    private fun loadOne(name: String) {
        val reasons = mutableListOf<String>()
        try {
            System.loadLibrary(name)
            log("load $name: loadLibrary ok")
            return
        } catch (t: Throwable) {
            val reason = "loadLibrary: ${t.javaClass.simpleName}: ${t.message}"
            reasons += reason
            log("load $name: $reason")
        }
        val apk = moduleApkPath()
        if (apk == null) {
            log("load $name: cannot resolve module apk path")
            throw IllegalStateException("cannot load $name: module apk path unresolved")
        }
        val inApk = "$apk!/lib/arm64-v8a/lib$name.so"
        try {
            System.load(inApk)
            log("load $name: apk entry ok ($inApk)")
            return
        } catch (t: Throwable) {
            val reason = "apk-entry: ${t.message}"
            reasons += reason
            log("load $name: $reason")
        }
        val extracted = File(apk).parentFile?.resolve("lib/arm64/lib$name.so")
        if (extracted?.exists() == true) {
            try {
                System.load(extracted.absolutePath)
                log("load $name: extracted dir ok (${extracted.absolutePath})")
                return
            } catch (t: Throwable) {
                val reason = "extracted(${extracted.absolutePath}): ${t.message}"
                reasons += reason
                log("load $name: $reason")
            }
        } else {
            val reason = "no extracted lib at ${extracted?.absolutePath}"
            reasons += reason
            log("load $name: $reason")
        }
        // 每一步的失败原因都带上：诊断文件里直接看到卡在哪层（linker 命名空间 / SELinux / 解压缺失）
        throw IllegalStateException(
            "cannot load $name: all strategies failed (apk=$apk):\n- ${reasons.joinToString("\n- ")}"
        )
    }

    /**
     * 加载失败后的低频重试（30 秒一次），详细原因持续留在日志与 HookStatus 里。
     * 重试同样走 installIfAllowed：模式为 off / 守卫已拦下 / 已初始化时直接返回，不会二次安装。
     */
    private fun maybeRetryInstall(config: JSONObject) {
        if (moduleRef == null) return
        if (permanentlyFailed || guardSkipForever || initialized) return
        val now = SystemClock.uptimeMillis()
        if (now - lastInstallRetryMs < 30_000L) return
        lastInstallRetryMs = now
        runCatching { installIfAllowed(config, "config-retry") }
            .onFailure { log("retry install error: $it") }
    }

    /** 模块 APK 路径解析：优先 LSPosed 类加载器的 getModulePath()，再从 DexPathList 元素多字段名取，最后解析 toString。 */
    private fun moduleApkPath(): String? {
        val cl = javaClass.classLoader ?: return null
        // a) LSPosed LSPModuleClassLoader.getModulePath()
        runCatching {
            val m = cl.javaClass.methods.firstOrNull { it.name == "getModulePath" }
            @Suppress("USELESS_CAST")
            val p = m?.invoke(cl) as? String
            if (!p.isNullOrBlank() && p.endsWith(".apk")) {
                log("module apk via getModulePath: $p")
                return p
            }
        }
        // b) DexPathList.dexElements 各元素的 path/zip/file 字段（不同 ART 版本字段名不同，null 要跳过）
        runCatching {
            val pathList = dalvik.system.BaseDexClassLoader::class.java.getDeclaredField("pathList")
                .apply { isAccessible = true }.get(cl)
            val elements = pathList.javaClass.getDeclaredField("dexElements")
                .apply { isAccessible = true }.get(pathList) as Array<*>
            for (element in elements) {
                if (element == null) continue
                for (fieldName in listOf("path", "zip", "file")) {
                    val v = runCatching {
                        element.javaClass.getDeclaredField(fieldName)
                            .apply { isAccessible = true }.get(element)
                    }.getOrNull() ?: continue
                    val s = (v as? String) ?: v.toString()
                    if (s.endsWith(".apk")) {
                        log("module apk via dexElements.$fieldName: $s")
                        return s.substringBefore("!")
                    }
                }
            }
        }
        // c) 类加载器 toString 里截 /data/app/….apk
        runCatching {
            val s = cl.toString()
            val m = Regex("(/data/app/[^;\\]]*?\\.apk)").find(s)?.value
            if (m != null) {
                log("module apk via toString: $m")
                return m
            }
        }
        return null
    }

    /**
     * 统一状态上报：logcat 统一前缀 `step-native:`（方便从 LocationSpoofer-diagnostics 里 grep），
     * 同时写进既有 HookStatus 通道（App 的"系统适配 → Hook 运行状态"页可见）。
     * 只在状态变化时上报，避免 30s 重试把错误列表刷满。
     */
    private fun setStatus(state: String) {
        if (state == lastStatus) return
        lastStatus = state
        log("step-native: status -> $state")
        runCatching { HookStatus.error("GlobalStepNative", RuntimeException("step-native: $state")) }
    }

    /** 最近一次状态（诊断用；也是"状态持久化"在进程内的载体，跨进程靠 HookStatus 落盘） */
    fun lastState(): String = lastStatus

    private fun log(msg: String) {
        Log.e(TAG, "[GlobalStepNative] $msg")
        try {
            moduleRef?.log(Log.ERROR, TAG, "[GlobalStepNative] $msg")
        } catch (_: Throwable) {
        }
        persistDiag(msg)
    }

    /**
     * 3.0.61：把关键事件持久化到 [DIAG_FILE]。
     *
     * 为什么需要它：logcat 是环形缓冲，开机早期的 attach/install 决策、以及崩溃前最后几行都会被
     * 后续日志冲掉——这正是之前"用户导出的诊断文件里 step-native 一条都没有"的主因。
     * 落盘后与 logcat 缓冲无关了，App 用 root 读出来随「导出诊断」一起打包。
     *
     * 频率很低（状态变化 + 每 60 秒一行统计 + 安装决策），每次单独 open/append/close，
     * 不持有句柄；任何异常只记一次告警，绝不向 system_server 抛。
     */
    private fun persistDiag(msg: String) {
        runCatching {
            val file = File(DIAG_FILE)
            if (file.length() > DIAG_MAX_BYTES) {
                val prev = File("$DIAG_FILE.1")
                if (prev.exists()) prev.delete()
                file.renameTo(prev)
            }
            val line = "${System.currentTimeMillis()} pid=${android.os.Process.myPid()} $msg\n"
            java.io.FileOutputStream(file, true).use { it.write(line.toByteArray()); it.flush() }
        }.onFailure {
            if (!diagWriteWarned) {
                diagWriteWarned = true
                Log.e(TAG, "[GlobalStepNative] diag file unavailable: $it")
            }
        }
    }

    external fun nativeInit(): String
    external fun nativePinSelf()
    external fun nativeSetStepHandle(handle: Int)
    external fun nativeConfigure(
        active: Boolean,
        baseSteps: Double,
        startTimestampNs: Long,
        cadenceSpm: Double,
        speedMs: Double,
        leaseDeadlineNs: Long,
    )
    external fun nativeDiagnostics(): LongArray
}
