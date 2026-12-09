package com.vincenthzr.locationspoofer.service

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.vincenthzr.locationspoofer.data.state.SpoofingState
import com.vincenthzr.locationspoofer.utils.BootId
import com.vincenthzr.locationspoofer.utils.ConfigManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

class SpoofingService : Service(), KoinComponent {

    private val configManager: ConfigManager by inject()

    private lateinit var locationManager: LocationManager
    private var wakeLock: PowerManager.WakeLock? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    companion object {
        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
        const val EXTRA_LAT = "EXTRA_LAT"
        const val EXTRA_LNG = "EXTRA_LNG"
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "SpoofingServiceChannel"

        var isRunning = false
            private set
    }

    override fun onCreate() {
        super.onCreate()
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val lat = intent.getDoubleExtra(EXTRA_LAT, 0.0)
                val lng = intent.getDoubleExtra(EXTRA_LNG, 0.0)
                startSpoofing(lat, lng)
            }

            ACTION_STOP -> stopSpoofing()

            // 3.0.88：START_STICKY 在本进程被系统回收后会以 intent == null 重新拉起本服务。
            // 之前这里什么都不做 —— 服务活着、通知没了、SpoofingState.isActive 仍是 false，
            // 于是 ConfigManager 的租约心跳一直 continue，5 分钟后模块侧 lease=false 冻结步数
            // （就是「多人反馈跑一会儿没有步频」的真凶）。现在改为在这里自恢复。
            else -> restoreSession()
        }
        return START_STICKY
    }

    /**
     * 3.0.88：进程被系统回收后由 `START_STICKY` 重新拉起（`intent == null`）。
     *
     * 恢复条件（全满足才继续）：
     *   1. 持久化配置里 `active == true` —— 用户没有在 App 内主动关闭模拟；
     *   2. `session_boot_id` 与当前 `boot_id` 一致 —— 同一开机周期内（手机重启后不再自恢复）。
     *
     * 恢复动作：把配置里那份会话灌回 `SpoofingState`（`ConfigManager` 的租约心跳靠它判断能否
     * 续租），然后复用 `startSpoofing` 重发前台通知 + 申请 WakeLock。**不重写配置**，避免打断
     * 模块正在使用的 `route_distance_offset` / `start_timestamp`。
     */
    private fun restoreSession() {
        val config = runCatching { configManager.desiredConfigSnapshot() }.getOrNull()
        if (config == null || !config.optBoolean("active", false)) {
            stopSelf()
            return
        }

        val savedBoot = config.optString("session_boot_id", "")
        val currentBoot = BootId.current()
        if (savedBoot.isNotEmpty() && currentBoot.isNotEmpty() && savedBoot != currentBoot) {
            // 手机重启过：按用户语义不再自动模拟，只清掉会话。
            runCatching { configManager.clearActiveSession() }
            stopSelf()
            return
        }

        SpoofingState.isActive = true
        SpoofingState.latitude = config.optDouble("lat", SpoofingState.latitude)
        SpoofingState.longitude = config.optDouble("lng", SpoofingState.longitude)
        SpoofingState.simMode = config.optString("sim_mode", SpoofingState.simMode)
        SpoofingState.simBearing =
            config.optDouble("sim_bearing", SpoofingState.simBearing.toDouble()).toFloat()
        SpoofingState.isRouteMode = config.optBoolean("is_route_mode", SpoofingState.isRouteMode)
        SpoofingState.startTimestamp = config.optLong("start_timestamp", SpoofingState.startTimestamp)
        SpoofingState.routeDistanceOffset =
            config.optDouble("route_distance_offset", SpoofingState.routeDistanceOffset)

        android.util.Log.i(
            "LocationSpoofer",
            "SpoofingService: restoreSession boot=${savedBoot.take(8)} " +
                "mode=${SpoofingState.simMode} route=${SpoofingState.isRouteMode} " +
                "offset=${SpoofingState.routeDistanceOffset}"
        )
        startSpoofing(SpoofingState.latitude, SpoofingState.longitude)
    }

    @SuppressLint("WakelockTimeout")
    private fun startSpoofing(lat: Double, lng: Double) {
        acquireWakeLock()

        val launchIntent = packageManager.getLaunchIntentForPackage(packageName) ?: Intent()
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent.apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.spoofing_service_title))
            .setContentText(
                getString(
                    R.string.spoofing_service_content,
                    String.format(java.util.Locale.US, "%.6f", lat),
                    String.format(java.util.Locale.US, "%.6f", lng)
                )
            )
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Throwable) {
            e.printStackTrace()
        }
        isRunning = true
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "LocationSpoofer:BackgroundSpoofingWakeLock"
                ).apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(24 * 60 * 60 * 1000L) // 保持 24 小时唤醒，防止后台系统冻结
            }
        } catch (e: Throwable) {
            e.printStackTrace()
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Throwable) {
        }
        wakeLock = null
    }

    private fun stopSpoofing() {
        isRunning = false
        releaseWakeLock()
        cleanupLegacyTestProviders()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanupLegacyTestProviders() {
        val providers =
            mutableListOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            providers.add(LocationManager.FUSED_PROVIDER)
        }
        for (provider in providers) {
            try {
                locationManager.setTestProviderEnabled(provider, false)
            } catch (_: Throwable) {
            }
            try {
                locationManager.removeTestProvider(provider)
            } catch (_: Throwable) {
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.spoofing_service_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.spoofing_bg_notification_title)
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // 用户在多任务卡片划掉 Activity 时，如果正在模拟，继续在后台保持运行
        if (isRunning) {
            acquireWakeLock()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        releaseWakeLock()
        serviceScope.cancel()
        cleanupLegacyTestProviders()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
