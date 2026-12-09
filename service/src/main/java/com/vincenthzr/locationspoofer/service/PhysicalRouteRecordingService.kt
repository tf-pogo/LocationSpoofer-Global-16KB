package com.vincenthzr.locationspoofer.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.vincenthzr.locationspoofer.data.recording.PhysicalRouteCommand
import com.vincenthzr.locationspoofer.data.recording.PhysicalRouteFix
import com.vincenthzr.locationspoofer.data.recording.PhysicalRouteIssue
import com.vincenthzr.locationspoofer.data.recording.PhysicalRouteRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * 实际路线录制的前台服务。
 *
 * 职责边界：
 * - 持有真实 GPS 采样（`LocationManager("gps")`，1s/次）与 `PARTIAL_WAKE_LOCK`；
 * - 把命令转交给单例 [PhysicalRouteRecorder] 执行（状态机在 core-data，服务不存状态）；
 * - 维持前台通知（实时里程/点数 + 暂停/结束快捷操作）；
 * - 服务被杀时通知状态机降级为"中断暂停"，草稿保留。
 *
 * 命令通过 `Intent.action = PhysicalRouteCommand.name` 下发，由
 * [PhysicalRouteServiceControllerImpl] 构造。
 */
class PhysicalRouteRecordingService : Service(), LocationListener, KoinComponent {

    private val recorder: PhysicalRouteRecorder by inject()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** 服务实例身份令牌；`serviceLost` 用它丢弃过期服务的回调 */
    private val owner = Any()

    private lateinit var locationManager: LocationManager

    private var sessionId: String? = null
    private var latestStartId: Int = 0
    private var listening = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeRenewedAt = 0L
    private var loop: Job? = null

    override fun onCreate() {
        super.onCreate()
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId

        val command = PhysicalRouteCommand.entries.firstOrNull { it.name == intent?.action }
        if (command == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        // START/RESUME 必须立刻进前台，否则 5s 内会被系统判定 ANR 并杀掉
        if (command == PhysicalRouteCommand.START || command == PhysicalRouteCommand.RESUME) {
            try {
                startForegroundCompat(buildNotification())
            } catch (t: Throwable) {
                // 前台失败（缺权限/后台限制）：不要留下半启动的会话
                scope.launch {
                    recorder.signal(PhysicalRouteIssue.PERMISSION)
                    recorder.pause(PhysicalRouteIssue.PERMISSION)
                    close(startId)
                }
                return START_NOT_STICKY
            }
        }

        handleCommand(command, startId)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopListening()
        scope.cancel()
        // 只有"同一个服务实例 + 同一会话"才会被降级为中断暂停，避免误伤后续会话
        recorder.serviceLost(sessionId, owner)
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 命令处理

    private fun handleCommand(command: PhysicalRouteCommand, startId: Int) {
        scope.launch {
            when (command) {
                PhysicalRouteCommand.START, PhysicalRouteCommand.RESUME -> startSession(
                    resume = command == PhysicalRouteCommand.RESUME,
                    startId = startId,
                )

                PhysicalRouteCommand.PAUSE -> {
                    recorder.pause()
                    close(startId)
                }

                PhysicalRouteCommand.FINISH -> {
                    recorder.finish()
                    close(startId)
                }
            }
        }
    }

    private suspend fun startSession(resume: Boolean, startId: Int) {
        val current = recorder.state.value
        // 重复 START/RESUME（例如通知按钮被连点）不重开会话
        if (current.recording && sessionId == current.id) return

        if (!recorder.begin(resume, owner)) {
            close(startId)
            return
        }
        sessionId = recorder.state.value.id

        val fineGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        if (!fineGranted) {
            recorder.pause(PhysicalRouteIssue.PERMISSION)
            close(startId)
            return
        }

        try {
            listen()
        } catch (t: Throwable) {
            recorder.pause(PhysicalRouteIssue.PERMISSION)
            close(startId)
            return
        }

        loop?.cancel()
        loop = scope.launch { runTickLoop() }
    }

    /** 1s 心跳：推进时长/等待判定、续 WakeLock、刷新通知，退出前等待落盘完成。 */
    private suspend fun runTickLoop() {
        while (currentCoroutineContext().isActive) {
            val current = recorder.state.value
            if (!current.recording || current.id != sessionId) break

            recorder.tick()
            renewWakeLock()
            notifyProgress()
            delay(SAMPLE_INTERVAL_MILLIS)
        }
        recorder.awaitCheckpoint()
        close(latestStartId)
    }

    private fun close(startId: Int) {
        // 迟到的 stop 不能把新会话的前台状态一起收掉
        if (startId != latestStartId) return
        stopListening()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelfResult(startId)
    }

    // ------------------------------------------------------------------ GPS / WakeLock

    @SuppressLint("MissingPermission")
    private suspend fun listen() {
        if (!listening) {
            locationManager.requestLocationUpdates(
                LocationManager.GPS_PROVIDER,
                SAMPLE_INTERVAL_MILLIS,
                0f,
                this,
                Looper.getMainLooper(),
            )
            listening = true

            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "$packageName:physical-route",
            ).apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MILLIS)
            }
            wakeRenewedAt = SystemClock.elapsedRealtime()
        }

        // GPS 关着时先给界面一个明确原因，避免用户以为"没反应"
        val providerEnabled = locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)
        recorder.signal(
            if (providerEnabled) PhysicalRouteIssue.WAITING else PhysicalRouteIssue.GPS_OFF
        )
    }

    private fun stopListening() {
        if (listening) {
            try {
                locationManager.removeUpdates(this)
            } catch (t: Throwable) {
                // 定位服务已不可用时忽略
            }
        }
        listening = false
        wakeLock?.let { lock ->
            if (lock.isHeld) lock.release()
        }
        wakeLock = null
    }

    /** WakeLock 有 60s 超时，录制期间每 30s 续一次。 */
    private fun renewWakeLock() {
        val lock = wakeLock ?: return
        val now = SystemClock.elapsedRealtime()
        if (lock.isHeld && now - wakeRenewedAt < WAKE_LOCK_RENEW_INTERVAL_MILLIS) return
        lock.acquire(WAKE_LOCK_TIMEOUT_MILLIS)
        wakeRenewedAt = now
    }

    // ------------------------------------------------------------------ LocationListener

    override fun onLocationChanged(location: Location) {
        if (!location.hasAccuracy()) return
        val fix = PhysicalRouteFix(
            lat = location.latitude,
            lng = location.longitude,
            accuracyM = location.accuracy,
            elapsedNanos = location.elapsedRealtimeNanos,
            mock = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                location.isMock
            } else {
                @Suppress("DEPRECATION")
                location.isFromMockProvider
            },
        )
        scope.launch { recorder.sample(fix) }
    }

    override fun onProviderEnabled(provider: String) {
        scope.launch { recorder.signal(PhysicalRouteIssue.WAITING) }
    }

    override fun onProviderDisabled(provider: String) {
        scope.launch { recorder.signal(PhysicalRouteIssue.GPS_OFF) }
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

    // ------------------------------------------------------------------ 通知

    private fun createNotificationChannel() {
        val notificationManager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.physical_route_channel),
            NotificationManager.IMPORTANCE_LOW,
        )
        notificationManager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val state = recorder.state.value

        val launchIntent = packageManager.getLaunchIntentForPackage(packageName) ?: Intent()
        val contentIntent = PendingIntent.getActivity(
            this,
            NOTIFICATION_ID,
            launchIntent.apply { flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle(getString(R.string.physical_route_notification))
            .setContentText(
                getString(
                    R.string.physical_route_notification_content,
                    state.distanceM.toInt(),
                    state.points.size,
                )
            )
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(
                0,
                getString(R.string.physical_route_pause),
                commandPendingIntent(PhysicalRouteCommand.PAUSE, REQUEST_CODE_PAUSE),
            )
            .addAction(
                0,
                getString(R.string.physical_route_finish),
                commandPendingIntent(PhysicalRouteCommand.FINISH, REQUEST_CODE_FINISH),
            )
            .build()
    }

    private fun commandPendingIntent(
        command: PhysicalRouteCommand,
        requestCode: Int,
    ): PendingIntent {
        val intent = Intent(this, PhysicalRouteRecordingService::class.java)
            .setAction(command.name)
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun notifyProgress() {
        try {
            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.notify(NOTIFICATION_ID, buildNotification())
        } catch (t: Throwable) {
            // 通知刷新失败不影响录制本身
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        /** 通知 / 渠道 */
        const val NOTIFICATION_ID: Int = 4210
        const val CHANNEL_ID: String = "physical-route-recording"

        /** 采样间隔 1s（`minDistance` 为 0，完全由时间驱动） */
        private const val SAMPLE_INTERVAL_MILLIS = 1_000L

        private const val REQUEST_CODE_PAUSE = 4211
        private const val REQUEST_CODE_FINISH = 4212

        /** WakeLock 60s 超时，30s 续期 */
        private const val WAKE_LOCK_TIMEOUT_MILLIS = 60_000L
        private const val WAKE_LOCK_RENEW_INTERVAL_MILLIS = 30_000L
    }
}
