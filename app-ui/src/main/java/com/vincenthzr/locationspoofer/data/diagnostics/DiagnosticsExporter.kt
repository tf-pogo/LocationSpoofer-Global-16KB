package com.vincenthzr.locationspoofer.data.diagnostics

import android.content.Context
import android.os.Build
import com.vincenthzr.locationspoofer.vendor.HookStatusFiles
import com.vincenthzr.locationspoofer.utils.RootManager
import com.vincenthzr.locationspoofer.utils.SettingsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 一键导出诊断日志：解决「用户找不到日志」的问题。
 *
 * 采集内容（单文本文件，按 section 组织）：
 *  - device / app / root：设备指纹、App 版本、flavor、root 可用性
 *  - hook-status-files：system_server / phone / bluetooth 进程的 Hook 运行状态 JSON
 *    （xposed 模块写、App root 读，见 HookStatusFiles）
 *  - logcat-filtered：按关键字过滤的完整 logcat 缓冲（LocationSpoofer/SysHook/ColorOS16/
 *    GlobalStepNative/Gnss/LSPosed/Xposed/AndroidRuntime…）
 *  - dumpsys-location-head：系统定位 provider 状态（判无 GPS 硬件/provider 缺失）
 *  - step-native-persisted：模块侧主动落盘的全局原生步频事件日志（3.0.61 起；跨开机保留，
 *    含上一份轮转文件，不依赖 logcat 环形缓冲，因此能抓到开机早期的安装决策与崩溃前最后几行）
 *  - lsposed-module-log-tail：LSPosed 模块日志（root）
 *
 * 有 root（本 App 的正常环境）：logcat/dumpsys/HookStatus 全量可读，并把产物复制到
 * /sdcard/Download 方便用户直接发回来；无 root：退化为自身 logcat + 可读的 HookStatus 文件。
 */
object DiagnosticsExporter {

    private val LOG_KEYWORDS = listOf(
        "locationspoofer", "syshook", "coloros16", "globalstepnative", "gnss",
        "lsposed", "xposed", "androidruntime", "fatal exception",
        "shadowhook", "locationspoofer-syshook",
        // 3.0.61：步频/传感器链路的补充关键字，便于在小程序「不显示定位」这类问题里看到投递细节
        "step-native", "step_native", "sensor",
        // 3.0.66：非全局（scoped）方案把步频运行遥测打在目标 App 进程里
        "scoped-step",
        // 3.0.69：自带运动/健康 App 若真走 SensorService，会打出 step_counter / health 相关行
        "step_counter", "stepcounter", "health", "sensorservice",
        // 3.0.91：Wi-Fi/基站伪造与位置跳变闸门的痕迹。
        // [SysWifi] 行虽然带 LocationSpoofer 标签能被采集，但部分 ROM 会改写 tag，
        // 显式加上这两个关键字，保证「谁被伪造了」「闸门拦了什么」不会漏。
        "syswifi", "loc-guard"
    )

    data class Output(val primaryFile: File, val copiedToDownload: Boolean)

    suspend fun export(
        context: Context,
        versionName: String,
        globalScheme: Boolean,
    ): Result<Output> = withContext(Dispatchers.IO) {
        runCatching {
            val versionCode = runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0).versionCode
            }.getOrDefault(0)
            val root = RootManager()
            val hasRoot = runCatching { root.checkRootAccess() }.getOrDefault(false)

            val sb = StringBuilder()
            fun section(title: String, content: () -> String) {
                sb.append("\n===== ").append(title).append(" =====\n")
                sb.append(runCatching(content).getOrElse { "（采集失败: $it）" }.ifBlank { "（空）" })
                sb.append('\n')
            }

            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            section("device") {
                "model=${Build.MODEL}\nmanufacturer=${Build.MANUFACTURER}\ndevice=${Build.DEVICE}\n" +
                    "brand=${Build.BRAND}\nproduct=${Build.PRODUCT}\nsdk=${Build.VERSION.SDK_INT}\n" +
                    "release=${Build.VERSION.RELEASE}\ndisplay=${Build.DISPLAY}\n" +
                    "fingerprint=${Build.FINGERPRINT}\n" +
                    "uptimeMs=${android.os.SystemClock.elapsedRealtime()}"
            }
            section("app") {
                "package=${context.packageName}\nversion=$versionName($versionCode)\n" +
                    "globalScheme=$globalScheme\ncaptured=$stamp"
            }
            section("root") { "rootAvailable=$hasRoot" }
            // 3.0.89：把 native 步频引擎的「门控输入」直接写进诊断文件。
            //
            // 背景：3.0.87 的一加 15（Android 17 / ColorOS 17）诊断里，logcat 一条
            // [GlobalStepNative] 都没有、/data/system/locationspoofer_step_native.log 也不存在，
            // 于是完全看不出引擎到底有没有加载——只能靠猜。而真正决定加载与否的就这两项：
            //   enable_global_native_steps（界面唯一开关，默认 false）
            //   step_native_mode（派生值，非 probe 一律按 rewrite）
            // 总开关为 false 时 resolveMode() 返回 off，.so 根本不加载，目标 App 读到的
            // 就是真实硬件传感器——静止/手持时每分钟二十几步，看起来像「步频锁死」。
            section("native-step-gate") {
                val sm = SettingsManager(context)
                val enabled = sm.enableGlobalNativeSteps
                val rawMode = sm.stepNativeMode
                val effective = when {
                    !enabled -> "off"
                    rawMode == "probe" -> "probe"
                    else -> "rewrite"
                }
                buildString {
                    append("enable_global_native_steps=").append(enabled).append('\n')
                    append("step_native_mode_raw=").append(rawMode).append('\n')
                    append("effective_mode=").append(effective).append('\n')
                    append("native_lib_loaded=").append("[由 system_server 侧 HookStatus 记录]").append('\n')
                    append(
                        when (effective) {
                            "off" -> "结论：native 引擎不会加载 —— 步频完全来自真实硬件传感器。"
                            "probe" -> "结论：已加载但只透传不改写（诊断模式）。"
                            else -> "结论：已按 rewrite 加载；若步频仍不对，看 hook-status-files 的 GlobalStepNative 条目。"
                        }
                    )
                }
            }
            // 3.0.91：把模块实际拿到的那份配置原样摊开。
            //
            // 背景：一加 13T（PKX110）反馈「Keep 是模拟位置、高德偏差大、百度直接没网」，
            // 但三份诊断里一条 app_coordinate_systems 都没有，于是无法判断到底是
            // 「用户给高德单独配了 WGS-84」还是「配置里根本没这一项」，只能靠猜。
            // 目标 App 列表、mock_wifi、横向偏移、步频开关同样是解释现象的必需输入，一并落盘。
            // 这里直接读传输层 SharedPreferences（与模块同源），不构造 ConfigManager，避免副作用。
            section("effective-config") {
                val prefs = context.getSharedPreferences("framework_config_state", Context.MODE_PRIVATE)
                val raw = prefs.getString("desired_config", null)
                if (raw.isNullOrBlank()) {
                    "（framework_config_state/desired_config 为空：模块从未收到配置，或本机从未开始过模拟）"
                } else {
                    val cfg = JSONObject(raw)
                    val pkgs = cfg.optJSONArray("system_hook_packages")
                    val pkgList = buildList {
                        if (pkgs != null) for (i in 0 until pkgs.length()) add(pkgs.optString(i))
                    }
                    val coords = cfg.optJSONObject("app_coordinate_systems")
                    val coordList = buildList {
                        if (coords != null) {
                            for (k in coords.keys()) add("$k->${coords.optString(k, "AUTO")}")
                        }
                    }
                    buildString {
                        append("active=").append(cfg.optBoolean("active", false))
                        append(" sim_mode=").append(cfg.optString("sim_mode", "?"))
                        append(" lat=").append(cfg.optDouble("lat", 0.0))
                        append(" lng=").append(cfg.optDouble("lng", 0.0)).append('\n')
                        append("system_hook_global_mode=").append(cfg.optBoolean("system_hook_global_mode", false))
                        append(" system_hook_packages=").append(pkgList.size).append(" 个")
                        if (pkgList.isNotEmpty()) append(" -> ").append(pkgList.joinToString(", "))
                        append('\n')
                        append("app_coordinate_systems=").append(coordList.size).append(" 项")
                        if (coordList.isNotEmpty()) append(" -> ").append(coordList.joinToString(", "))
                        append('\n')
                        append("mock_wifi=").append(cfg.optBoolean("mock_wifi", true))
                        append(" mock_cell=").append(cfg.optBoolean("mock_cell", true))
                        append(" mock_bluetooth=").append(cfg.optBoolean("mock_bluetooth", true)).append('\n')
                        append("enable_jitter=").append(cfg.optBoolean("enable_jitter", true))
                        append(" route_lateral_deviation=").append(cfg.optBoolean("route_lateral_deviation", true))
                        append(" route_lateral_seed=").append(cfg.optLong("route_lateral_seed", 0L)).append('\n')
                        append("speed_m_s=").append(cfg.optDouble("speed_m_s", 0.0))
                        append(" speed_fluctuation_pct=").append(cfg.optInt("speed_fluctuation_pct", 0))
                        append(" realism_level=").append(cfg.optInt("realism_level", -1)).append('\n')
                        append("enable_step_simulation=").append(cfg.optBoolean("enable_step_simulation", true))
                        append(" step_cadence_spm=").append(cfg.optInt("step_cadence_spm", 165))
                        append(" is_auto_cadence=").append(cfg.optBoolean("is_auto_cadence", true))
                        append(" step_grow_when_still=").append(cfg.optBoolean("step_grow_when_still", false)).append('\n')
                        append("enable_global_native_steps=").append(cfg.optBoolean("enable_global_native_steps", true))
                        append(" active_lease_until=").append(cfg.optLong("active_lease_until", 0L))
                        append(" session_boot_id=").append(cfg.optString("session_boot_id", "")).append('\n')
                        append("route_skip_ramp=").append(cfg.optBoolean("route_skip_ramp", false))
                        append(" start_timestamp=").append(cfg.optLong("start_timestamp", 0L))
                        append(" route_distance_offset=").append(cfg.optDouble("route_distance_offset", 0.0))
                        append(" route_points=").append(cfg.optJSONArray("route_points")?.length() ?: 0).append(" 个")
                    }
                }
            }
            section("hook-status-files") {
                if (!globalScheme) {
                    "（非全局方案不适用：hook 状态记录在目标 App 进程里，看下面的 logcat-filtered / scoped-step-log）"
                } else {
                    HookStatusFiles.PATHS.entries.joinToString("\n\n") { (proc, paths) ->
                        val body = paths.firstNotNullOfOrNull { p ->
                            val text = if (hasRoot) {
                                root.executeCommand("cat '$p' 2>/dev/null")
                                    .takeIf { it.isNotBlank() && !it.startsWith("ERROR") }
                            } else {
                                runCatching { File(p).takeIf { it.exists() }?.readText() }.getOrNull()
                            }
                            text?.takeIf { it.isNotBlank() }
                        } ?: "（未找到；候选路径 ${paths.joinToString(" , ")}）"
                        "-- $proc --\n$body"
                    }
                }
            }
            // 3.0.91：logcat 只读一次，供下面多个 section 复用。
            // 原来每个 section 各跑一次 `logcat -d`，2 MB 的缓冲被反复读取、反复切行。
            val fullLogcat: String = if (hasRoot) {
                root.executeCommand("logcat -d -v time 2>/dev/null")
            } else {
                runCatching {
                    val p = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "time"))
                    p.inputStream.readBytes().toString(Charsets.UTF_8)
                }.getOrDefault("")
            }.takeIf { it.isNotBlank() && !it.startsWith("ERROR") } ?: ""

            section("logcat-filtered") {
                fullLogcat.lineSequence()
                    .filter { line -> LOG_KEYWORDS.any { line.contains(it, ignoreCase = true) } }
                    .toList()
                    .takeLast(4000)
                    .joinToString("\n")
            }
            // 3.0.91：谁的网络信息被我们伪造了、谁没有。
            //
            // 这是「Keep 对、高德偏差大、百度没网」这类多应用现象最快的定性依据：
            // 如果目标 App 根本没出现在 by-package 里，说明它没走我们 hook 的 API，
            // 拿到的是真实 WiFi/基站，与假 GPS 自相矛盾——高德/百度的云端融合会把
            // 位置拉回真实地点，看起来就是「偏差大」，而不是我们算错了坐标。
            section("syswifi-summary") {
                val lines = fullLogcat.lineSequence().filter { it.contains("[SysWifi]") }.toList()
                if (lines.isEmpty()) {
                    "（logcat 缓冲里没有 [SysWifi] 行：要么日志被 3.0.91 的节流压掉了，要么这次会话没跑到 active=true）"
                } else {
                    val byKind = lines.mapNotNull { l ->
                        Regex("""\[SysWifi\] ([A-Za-z0-9_.]+)""").find(l)?.groupValues?.get(1)
                    }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }
                    val byPkg = lines.mapNotNull { l ->
                        Regex("""for ([A-Za-z0-9_.]+)""").find(l)?.groupValues?.get(1)
                    }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }
                    val globalMatches = fullLogcat.lineSequence()
                        .filter { it.contains("GlobalMode match") }
                        .map { it.substringAfter("GlobalMode match").trim().take(150) }
                        .take(30)
                        .toList()
                    buildString {
                        append("total_log_lines=").append(lines.size).append('\n')
                        append("-- by kind --\n")
                        byKind.forEach { append("  ").append(it.key).append('=').append(it.value).append('\n') }
                        append("-- by package --\n")
                        if (byPkg.isEmpty()) append("  （无包名可解析）\n")
                        byPkg.forEach { append("  ").append(it.key).append('=').append(it.value).append('\n') }
                        append("-- global-mode matches (最多 30 条) --\n")
                        if (globalMatches.isEmpty()) append("  （无）\n")
                        globalMatches.forEach { append("  ").append(it).append('\n') }
                        append("-- 判定提示 --\n")
                        append("  目标 App 未出现在 by-package 中 → 它没走我们 hook 的网络 API，拿到真实 WiFi/基站\n")
                    }
                }
            }
            section("dumpsys-location-head") {
                if (hasRoot) {
                    root.executeCommand("dumpsys location 2>/dev/null")
                        .lineSequence().take(160).joinToString("\n")
                } else "（需要 root）"
            }
            // 3.0.69：谁在读计步传感器？—— ColorOS 自带运动/健康 App 有可能根本不走 SensorService
            // （直接读 sensor hub / 厂商服务），那就解释了「微信修好了、自带 App 还在涨」。
            // dumpsys sensorservice 的 connection 列表能一次看清：哪个包、订阅了哪些 handle。
            // 3.0.85：原来只抓前 140 行，正好把 client 归属段切掉（只剩传感器清单）。
            // 现在分四段抓：总行数、传感器类型表、client 归属行、步数相关行。
            section("sensorservice-clients") {
                if (!hasRoot) {
                    "（需要 root）"
                } else {
                    val totalLines = root.executeCommand("dumpsys sensorservice 2>/dev/null | wc -l")
                    val head = root.executeCommand("dumpsys sensorservice 2>/dev/null | sed -n '1,140p'")
                    val types = root.executeCommand(
                        "dumpsys sensorservice 2>/dev/null | grep -E 'type: android\\.sensor' | head -n 120"
                    )
                    val clients = root.executeCommand(
                        "dumpsys sensorservice 2>/dev/null " +
                            "| grep -nEi 'package|uid|connection number|owner|pid=|0x[0-9a-f]{8}\\)' " +
                            "| head -n 300"
                    )
                    val step = root.executeCommand(
                        "dumpsys sensorservice 2>/dev/null | grep -Ei 'step|pedometer' | head -n 120"
                    )
                    buildString {
                        append("-- total-lines --\n").append(totalLines.ifBlank { "（无输出）" }).append('\n')
                        append("-- sensor-types --\n").append(types.ifBlank { "（无输出）" }).append('\n')
                        append("-- clients --\n").append(clients.ifBlank { "（无输出）" }).append('\n')
                        // 3.0.86：dumpsys 打的是「回调类名」（多数被混淆成 o00OoOO0.xxx），不是包名，
                        // 只有 uid 可用。这里把 client 段里出现的 uid 反查成包名，才能判断是哪个 App。
                        val uidPkgs = run {
                            val uids = Regex("""uid[ =](\d+)""").findAll(clients)
                                .map { it.groupValues[1] }.toSortedSet().take(40)
                            if (uids.isEmpty()) {
                                "（client 段未解析出 uid）"
                            } else {
                                val pattern = uids.joinToString("|")
                                root.executeCommand(
                                    "pm list packages -U 2>/dev/null | grep -E \"uid:(\$pattern)\$\""
                                ).ifBlank { "（uid 未匹配到包名：$pattern）" }
                            }
                        }
                        append("-- uid-packages --\n").append(uidPkgs).append('\n')
                        append("-- step --\n").append(step.ifBlank { "（无输出）" }).append('\n')
                        append("-- head --\n").append(head.ifBlank { "（无输出）" }).append('\n')
                    }
                }
            }
            // 3.0.69：把设备上「运动/健康」相关包列出来，避免靠用户口头描述猜是哪个 App。
            section("health-packages") {
                if (!hasRoot) {
                    "（需要 root）"
                } else {
                    val installed = root.executeCommand(
                        "pm list packages 2>/dev/null | grep -Ei 'health|sport|fitness|step|oplus.sensor|coloros.health'"
                    )
                    val running = root.executeCommand(
                        "ps -A 2>/dev/null | grep -Ei 'health|sport|fitness|step'"
                    )
                    buildString {
                        append("-- installed --\n").append(installed.ifBlank { "（无）" }).append('\n')
                        append("-- running --\n").append(running.ifBlank { "（无）" }).append('\n')
                    }
                }
            }
            // 3.0.61：模块侧主动落盘的事件日志（跨开机保留，不依赖 logcat 环形缓冲）
            section("step-native-persisted") {
                if (!globalScheme) {
                    "（非全局方案不适用于全局原生引擎；scoped 步频遥测见 scoped-step-log）"
                } else if (!hasRoot) {
                    "（需要 root）"
                } else {
                    val listing = root.executeCommand(
                        "ls -l /data/system/locationspoofer_step_native* 2>&1 || echo 'no such file'"
                    )
                    val prev = root.executeCommand(
                        "cat '/data/system/locationspoofer_step_native.log.1' 2>/dev/null"
                    ).takeIf { it.isNotBlank() && !it.startsWith("ERROR") }
                    val cur = root.executeCommand(
                        "cat '/data/system/locationspoofer_step_native.log' 2>/dev/null"
                    ).takeIf { it.isNotBlank() && !it.startsWith("ERROR") }
                    buildString {
                        append("-- files --\n").append(listing).append('\n')
                        append("-- previous boot (log.1) --\n").append(prev ?: "（无）").append('\n')
                        append("-- current (log) --\n").append(cur ?: "（无）").append('\n')
                    }
                }
            }
            // 3.0.76：「红线」问题诊断。模块在 system_server 里逐帧把实际投递给目标 App 的
            // 定位参数落盘（含跨过第几个路径点），用来定位红线到底发生在哪一帧、前后差什么。
            section("loc-push-log") {
                if (!hasRoot) {
                    "（需要 root 才能读 /data/system/locationspoofer_loc_push.log）"
                } else {
                    val listing = root.executeCommand(
                        "ls -l /data/system/locationspoofer_loc_push* 2>&1 || echo 'no such file'"
                    )
                    val prev = root.executeCommand(
                        "cat '/data/system/locationspoofer_loc_push.log.1' 2>/dev/null"
                    ).takeIf { it.isNotBlank() && !it.startsWith("ERROR") }
                    val cur = root.executeCommand(
                        "cat '/data/system/locationspoofer_loc_push.log' 2>/dev/null"
                    ).takeIf { it.isNotBlank() && !it.startsWith("ERROR") }
                    buildString {
                        append("-- files --\n").append(listing).append('\n')
                        append("-- previous (log.1) --\n").append(prev ?: "（无）").append('\n')
                        append("-- current (log) --\n").append(cur ?: "（无）").append('\n')
                    }
                }
            }
            if (hasRoot) {
                section("lsposed-module-log-tail") {
                    root.executeCommand("tail -n 600 /data/adb/lspd/log/modules.log 2>/dev/null")
                        .takeIf { it.isNotBlank() && !it.startsWith("ERROR") }
                        ?: "（未找到 /data/adb/lspd/log/modules.log）"
                }
            }
            // 3.0.66：非全局（scoped）步频遥测。scoped 模式把 hook 装进目标 App 进程，
            // 模块侧只有通过 XposedBridge 打到 LSPosed 模块日志的 [scoped-step] 行可见。
            section("scoped-step-log") {
                if (!hasRoot) {
                    "（需要 root 才能读 LSPosed 模块日志；无 root 时看上面 logcat-filtered 里的 [scoped-step] 行）"
                } else {
                    root.executeCommand(
                        "grep -F '[scoped-step]' /data/adb/lspd/log/modules.log 2>/dev/null | tail -n 200"
                    ).takeIf { it.isNotBlank() && !it.startsWith("ERROR") }
                        ?: "（没有 [scoped-step] 行：目标 App 没被注入，或注入后没收到步频传感器事件）"
                }
            }

            val name = "LocationSpoofer-diag-$stamp.txt"
            val dir = context.getExternalFilesDir(null) ?: context.filesDir
            val out = File(dir, name)
            out.writeText(sb.toString())

            var copiedToDownload = false
            if (hasRoot) {
                val r = root.executeCommand(
                    "cat '${out.absolutePath}' > '/sdcard/Download/$name' && chmod 644 '/sdcard/Download/$name'"
                )
                copiedToDownload = r != "ERROR"
            }
            Output(if (copiedToDownload) File("/sdcard/Download/$name") else out, copiedToDownload)
        }
    }
}
