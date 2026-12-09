package com.vincenthzr.locationspoofer

import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 原生/系统层崩溃取证。
 *
 * 我们自己的 Java 崩溃处理只能抓 App 进程里的未捕获异常；以下情况不会留下任何日志：
 * - native 崩溃（AMap/Baidu SDK 的 .so、libshadowhook 等）→ 只有 tombstone 和 crash buffer；
 * - system_server / 其它被注入进程的崩溃（LSPosed 模块异常）→ 不在我们进程里；
 * - 被系统 OOM/LMK 杀进程 → 没有 Java 异常。
 *
 * 因此 App 每次启动时（主进程、后台线程）用 root 抓一次：
 * - `logcat -b crash` 中与本包 / system_server 相关的记录；
 * - `/data/tombstones` 最新的 1~2 个原生崩溃墓碑；
 * 写到公共下载目录 `LocationSpoofer-diagnostics-<时间戳>.txt`，方便测试者直接发回。
 * 没有 root 时静默跳过，不影响正常使用。
 */
object CrashDiagnostics {

    private const val TAG = "CrashDiagnostics"
    private const val COLLECT_INTERVAL_MS = 10 * 60 * 1000L

    /** 在 Application.onCreate 里调用；内部自建线程，不阻塞启动。 */
    fun collectPreviousCrash(context: Context) {
        Thread {
            runCatching { collect(context.applicationContext) }
                .onFailure { Log.w(TAG, "collect failed", it) }
        }.apply { name = "crash-diagnostics"; isDaemon = true }.start()
    }

    private fun collect(context: Context) {
        if (!isMainProcess(context)) return

        val baseDir = context.getExternalFilesDir(null) ?: context.filesDir
        val stateFile = File(baseDir, "crash-diagnostics-state.txt")
        val state = runCatching { stateFile.readLines() }.getOrDefault(emptyList())
        val lastAt = state.getOrNull(0)?.toLongOrNull() ?: 0L
        val lastTombstone = state.getOrNull(1).orEmpty()
        val now = System.currentTimeMillis()
        if (now - lastAt < COLLECT_INTERVAL_MS) return

        val report = StringBuilder()
        report.appendLine("==== LocationSpoofer diagnostics ====")
        report.appendLine("time=${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date(now))}")
        report.appendLine("device=${Build.MANUFACTURER}/${Build.MODEL} android=${Build.VERSION.RELEASE} sdk=${Build.VERSION.SDK_INT}")
        report.appendLine("app=${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        report.appendLine("pid=${android.os.Process.myPid()}")

        // crash buffer：不能只保留关键字行，否则 Java 堆栈里大量 "\tat ..." 会被丢掉。
        // 这里以“FATAL EXCEPTION / Fatal signal / DEBUG”为锚点，把同一 pid 的后续行整体带出。
        val crashBuffer = runRoot("logcat -b crash -d -t 4000")
        val crashLines = extractCrashBlocks(crashBuffer)
        if (crashLines.isNotBlank()) {
            report.appendLine("\n==== crash buffer ====\n")
            report.appendLine(crashLines.take(400_000))
        }

        // 崩溃前后的主日志：AMap/Baidu SDK、osmdroid、LSPosed、我们自己的 hook 日志
        val mainBuffer = runRoot("logcat -b main -d -t 3000")
        val mainRelevant = mainBuffer.lineSequence()
            .filter { line ->
                line.contains(context.packageName) ||
                    line.contains("AMap") || line.contains("Baidu") ||
                    line.contains("osmdroid") || line.contains("OpenMap") ||
                    line.contains("LSPosed") || line.contains("xposed") ||
                    line.contains("SysHook") || line.contains("SysLoc") ||
                    line.contains("ColorOS16") || line.contains("Vendor") ||
                    line.contains("AndroidRuntime") || line.contains("ActivityManager")
            }
            .joinToString("\n")
        if (mainRelevant.isNotBlank()) {
            report.appendLine("\n==== main log (filtered) ====\n")
            report.appendLine(mainRelevant.take(250_000))
        }

        var newestTombstone = lastTombstone
        val tombstoneList = runRoot("ls -t /data/tombstones 2>/dev/null | head -2")
        tombstoneList.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != lastTombstone }
            .forEach { name ->
                val content = runRoot("cat /data/tombstones/$name 2>/dev/null")
                if (content.isNotBlank()) {
                    report.appendLine("\n==== tombstone /data/tombstones/$name ====")
                    report.appendLine(content.take(200_000))
                    newestTombstone = name
                }
            }

        if (report.length > 500) {
            val fileName = "LocationSpoofer-diagnostics-$now.txt"
            writeToDownloads(context, fileName, report.toString())
            runCatching { stateFile.writeText("$now\n$newestTombstone") }
        } else {
            // 没有可收集内容也更新时间戳，避免频繁调用 su
            runCatching { stateFile.writeText("$now\n$newestTombstone") }
        }
    }

    /**
     * 从 threadtime 格式的 crash buffer 中抽取完整崩溃块：
     * 命中 FATAL EXCEPTION / Fatal signal / DEBUG 时记录 pid，随后把同 pid 的连续行一起保留，
     * 这样堆栈、"Caused by"、native backtrace 都不会丢。
     */
    private fun extractCrashBlocks(buffer: String): String {
        if (buffer.isBlank()) return ""
        val out = StringBuilder()
        var activePid: String? = null
        var remaining = 0
        for (line in buffer.lineSequence()) {
            val pid = threadtimePid(line)
            val isAnchor = line.contains("FATAL EXCEPTION") ||
                line.contains("Fatal signal") ||
                line.contains("DEBUG   :") ||
                line.contains("signal 11 (SIGSEGV)") ||
                line.contains("signal 6 (SIGABRT)")
            if (isAnchor) {
                activePid = pid
                remaining = 400
                out.appendLine(line)
                continue
            }
            if (activePid != null && remaining > 0 && (pid == null || pid == activePid)) {
                out.appendLine(line)
                remaining--
                continue
            }
            // 非堆栈行：如果包含本包名/系统关键词也保留（例如 Process: 行）
            if (line.contains("system_server") || line.contains(">>> /") ||
                line.contains("backtrace:") || line.contains("pid: ")) {
                out.appendLine(line)
            }
        }
        return out.toString()
    }

    /** 解析 threadtime 行里的 pid：`MM-dd HH:mm:ss.SSS  PID  TID L TAG: msg` */
    private fun threadtimePid(line: String): String? {
        val parts = line.trimStart().split(' ', limit = 7)
        if (parts.size < 4) return null
        // parts: [date, time, pid, tid, ...]
        return if (parts[2].all { it.isDigit() }) parts[2] else null
    }

    private fun isMainProcess(context: Context): Boolean {
        val processName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { Application.getProcessName() }.getOrNull().orEmpty()
        } else {
            runCatching {
                File("/proc/self/cmdline").readText().trim('\u0000', ' ', '\n')
            }.getOrDefault("")
        }
        return processName.isEmpty() || processName == context.packageName
    }

    private fun runRoot(command: String): String = runCatching {
        val process = ProcessBuilder("su", "-c", command)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            runCatching { process.destroy() }
        }
        output
    }.getOrDefault("")

    private fun writeToDownloads(context: Context, fileName: String, text: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = context.contentResolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                ) ?: return@runCatching
                context.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) }
            }
        } else {
            runCatching {
                val dir = context.getExternalFilesDir(null) ?: context.filesDir
                File(dir, fileName).writeText(text)
            }
        }
    }
}
