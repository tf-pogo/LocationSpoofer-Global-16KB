package com.vincenthzr.locationspoofer.utils

import android.content.Context
import android.location.Geocoder
import com.vincenthzr.locationspoofer.data.model.RoutePoint
import com.vincenthzr.locationspoofer.data.state.SpoofingState
import com.vincenthzr.locationspoofer.utils.CoordinateUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class ConfigManager(private val context: Context, private val rootManager: RootManager) {

    private companion object {
        /**
         * 3.0.62：活动租约有效期。
         *
         * `active` 是持久化状态：App 被系统清理/用户从最近任务划掉/崩溃之后，配置里的 active 仍然是
         * true，模块（system_server 内的原生步频引擎）就会一直认为还在模拟，按步频无限推进步数
         * ——真机反馈的「模块一直在后台刷微信步数不停」有一半来自这里。
         * 现在给 active 附一个截止时间，App 存活期间每 [LEASE_REFRESH_MS] 续期一次；
         * App 不在 → 5 分钟内自然过期 → 模块侧自动冻结。
         *
         * 为什么不是更短的 90 秒：模拟进程在息屏/Doze/省电模式下协程调度会被拖慢，
         * 租约太短会把「还活着但暂时被压制」误判成「App 已死」，用户息屏走路时步数就断了。
         * 5 分钟足够扛住调度抖动，代价是 App 被杀后最多多涨约 5 分钟的步数（~475 步，可接受）。
         */
        const val ACTIVE_LEASE_MS = 300_000L
        /** 租约续期节奏（必须明显小于有效期，留出若干次失败的余量） */
        const val LEASE_REFRESH_MS = 60_000L
    }

    // system_hook_packages 是独立于每次模拟会话的常驻勾选项（在"系统级模拟应用"页面里配置），
    // 不随 lat/lng/active 这类瞬时状态一起在调用方逐层透传，这里每次发布时直接读取最新值即可。
    private val settingsManager = SettingsManager(context)

    private var lastGeocodedLat = -999.0
    private var lastGeocodedLng = -999.0
    private var cachedProvince = ""
    private var cachedCity = ""
    private var cachedDistrict = ""
    private var cachedStreet = ""
    private var cachedStreetNum = ""
    private var cachedAddressText = ""
    private var cachedCountry = ""
    private var cachedPoiName = ""

    suspend fun saveConfig(
        lat: Double,
        lng: Double,
        active: Boolean,
        simMode: String = "STILL",
        simBearing: Float = 0f,
        startTimestamp: Long = System.currentTimeMillis(),
        routePoints: List<RoutePoint> = emptyList(),
        isRouteMode: Boolean = false,
        wifiJson: String = "[]",
        appCoordinateSystems: Map<String, String> = emptyMap(),
        cellJson: String = "[]",
        bluetoothJson: String = "[]",
        mockWifi: Boolean = true,
        mockCell: Boolean = true,
        mockBluetooth: Boolean = true,
        enableJitter: Boolean = true,
        altitude: Double = 0.0,
        satelliteCount: Int = 20,
        speedMs: Double = 0.0,
        stopAtDestination: Boolean = false,
        enableStepSimulation: Boolean = true,
        stepCadenceSpm: Int = 165,
        isAutoCadence: Boolean = true,
        enableGlobalNativeSteps: Boolean = true
    ): Boolean = withContext(Dispatchers.IO) {
        val routeArray = JSONArray()
        routePoints.forEach { p ->
            val obj = JSONObject()
            obj.put("lat", p.lat)
            obj.put("lng", p.lng)
            routeArray.put(obj)
        }


        val json = JSONObject().apply {
            putPosition(this, lat, lng)
            put("active", active)
            put("sim_mode", simMode)
            put("sim_bearing", simBearing.toDouble())
            put("speed_m_s", speedMs)
            put("start_timestamp", startTimestamp)
            put("route_points", routeArray)
            put("is_route_mode", isRouteMode)
            put("stop_at_destination", stopAtDestination)
            putEnvironment(this, wifiJson, cellJson, bluetoothJson)
            put("mock_wifi", mockWifi)
            put("mock_cell", mockCell)
            put("mock_bluetooth", mockBluetooth)
            put("enable_jitter", enableJitter)
            put("altitude", altitude)
            put("satellite_count", satelliteCount)
            put("enable_step_simulation", enableStepSimulation)
            put("step_cadence_spm", stepCadenceSpm)
            put("is_auto_cadence", isAutoCadence)
            put("enable_global_native_steps", enableGlobalNativeSteps)

            val coordSysObj = JSONObject()
            appCoordinateSystems.forEach { (pkg, sys) -> coordSysObj.put(pkg, sys) }
            put("app_coordinate_systems", coordSysObj)

            put("route_distance_offset", SpoofingState.routeDistanceOffset)
            // 3.0.79：整份写入代表「从这里重新开始」，必须清掉调速留下的跳过渐变标记。
            // 否则：调速一次（skipRamp=true）→ 停止 → 开新路线时 route_skip_ramp 仍是 true，
            // 模块端会跳过起步渐变直接从满速开始，位置/速度在头 1~2 秒出现突变。
            put("route_skip_ramp", false)
            putPersistentSettings(this)
        }
        write(json)
    }

    private val _writeFailures = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** 框架配置发布失败时发出，界面据此提示用户（core-data 没有字符串资源，不在这里直接弹提示） */
    val writeFailures: SharedFlow<Unit> = _writeFailures

    /**
     * 在上一次写入的配置基础上只改动部分字段，其余字段原样保留；常驻设置项每次都刷新为最新值。
     * 暂停、摇杆、周边环境数据、开关设置等局部更新都走这里，避免某个调用方用自己手里过时的整份状态
     * 覆盖掉别人刚写入的字段（例如悬浮窗刚把路线暂停，界面的周边数据刷新又把路线模式写回去）。
     * 还没有配置（未开始模拟）或发布失败时返回 false；未发布的最新状态会在框架重连后重试。
     */
    suspend fun patchConfig(
        cadenceSpeedOverride: Double? = null,
        mutate: (JSONObject) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        // 读取、修改、写入整体放在锁内：并发的局部更新若各自基于同一份旧配置修改，后写的会冲掉先写的改动
        writeMutex.withLock {
            val base = lastJson ?: return@withLock false
            val json = JSONObject(base.toString())
            mutate(json)
            putPersistentSettings(json)
            // 3.0.82：putPersistentSettings 无条件把 cadence_speed_m_s 写成
            // settingsManager.lastEffectiveSpeedMs（用户设定速度），会把路线每帧/摇杆实际速度冲掉。
            // 于是「调速过渡期间步频跟随」和「摇杆速度决定自动步频」都只是写了个寂寞。
            // 调用方显式给出当前实际速度时，以它为准（它只喂 cadence，不参与位置计算）。
            if (cadenceSpeedOverride != null) json.put("cadence_speed_m_s", cadenceSpeedOverride)
            writeLocked(json)
        }
    }

    /** 写入坐标及其派生字段（WGS-84 / BD-09 坐标、逆地理编码地址）；移动超过 500 米才重新逆地理编码。需在 IO 线程调用 */
    fun putPosition(json: JSONObject, lat: Double, lng: Double) {
        refreshGeocodeIfMoved(lat, lng)
        json.put("province", cachedProvince)
        json.put("city", cachedCity)
        json.put("district", cachedDistrict)
        json.put("street", cachedStreet)
        json.put("streetNum", cachedStreetNum)
        json.put("address", cachedAddressText)
        json.put("country", cachedCountry)
        json.put("poiName", cachedPoiName)

        val wgs = CoordinateUtils.gcj02ToWgs84(lat, lng)
        val bd = CoordinateUtils.gcj02ToBd09(lat, lng)
        json.put("wgs84_lat", wgs.lat)
        json.put("wgs84_lng", wgs.lng)
        json.put("bd09_lat", bd.lat)
        json.put("bd09_lng", bd.lng)
        json.put("lat", lat)
        json.put("lng", lng)
    }

    fun putEnvironment(json: JSONObject, wifiJson: String, cellJson: String, bluetoothJson: String) {
        val wifiObj = try {
            JSONObject(wifiJson)
        } catch (e: Exception) {
            JSONObject().apply {
                put("isConnected", false)
                put("connectedWifi", JSONObject.NULL)
                put("nearbyWifi", JSONArray())
            }
        }
        json.put("wifi_json", wifiObj)
        json.put("cell_json", JSONArray(cellJson))
        json.put("bluetooth_json", JSONArray(bluetoothJson))
    }

    /** 独立于每次模拟会话的常驻设置项，调用方不逐层透传，每次发布时直接读取最新值 */
    private fun putPersistentSettings(json: JSONObject) {
        val systemHookPackagesArr = JSONArray()
        settingsManager.getSystemHookPackages().forEach { systemHookPackagesArr.put(it) }
        json.put("system_hook_packages", systemHookPackagesArr)
        json.put("system_hook_global_mode", settingsManager.isSystemHookGlobalMode)
        json.put("vendor_override", settingsManager.vendorOverride)
        json.put("force_location_enabled", settingsManager.forceLocationEnabled)
        json.put("debug_dump_system_services", settingsManager.debugDumpSystemServices)
        // 运动真实度：Xposed 端据此给速度、步频、海拔、加速度加起伏；随机强度与速度浮动在会话内取开始时的快照
        json.put("realism_level", SpoofingState.realismLevel.takeIf { it >= 0 } ?: settingsManager.realismLevel)
        json.put("speed_fluctuation_pct", SpoofingState.speedFluctuationPct.takeIf { it >= 0 } ?: settingsManager.speedFluctuationPct)
        json.put("gait_template", if (settingsManager.useGaitTemplate) settingsManager.gaitTemplate else "")
        json.put("altitude_variation_m", settingsManager.altitudeVariationM)
        // 3.0.60：全局原生步频「单开关」。
        // 持久化设置为准（覆盖 saveConfig 传参，避免某个调用方传过时值把用户刚打开的开关写回 false）；
        // step_native_mode 由 SettingsManager 随总开关联动（开=rewrite/关=off），模块侧另有兜底解析。
        json.put("enable_global_native_steps", settingsManager.enableGlobalNativeSteps)
        json.put("step_native_mode", settingsManager.stepNativeMode)
        // 3.0.60：步频专用速度通道。定点模式 speed_m_s 恒 0（否则位置会漂），但用户要求
        // 「自定义速度决定步频」，所以单独一条字段只喂给 cadence，不参与位置计算。
        json.put("cadence_speed_m_s", settingsManager.lastEffectiveSpeedMs)
        // 3.0.62：静止/定点是否也涨步数。3.0.60 是强制涨（模块侧把名义速度抬到 0.1），
        // 结果蹲着不动也一直涨，改成默认关、需要的人显式打开。
        json.put("step_grow_when_still", settingsManager.stepGrowWhenStill)
        // 3.0.62：活动租约。active=true 时附上截止时间，App 存活期间由下面的心跳续期；
        // active=false 或 App 已不在 → 模块侧看到过期租约即冻结步数（治「后台一直涨」）。
        json.put(
            "active_lease_until",
            if (json.optBoolean("active", false)) System.currentTimeMillis() + ACTIVE_LEASE_MS else 0L
        )
        // 3.0.88：记录本条会话所属的开机周期。SpoofingService 被 START_STICKY 拉起时用它
        // 区分「进程被杀」（boot_id 相同 → 恢复模拟）与「手机重启」（boot_id 变了 → 不再恢复）。
        json.put("session_boot_id", BootId.current())
        // 崩溃保护一键复位是一次性指令：取到即清掉本地标记，避免每个 system_server 重启都重复复位守卫文件
        json.put("step_native_guard_reset", settingsManager.stepNativeGuardReset)
        if (settingsManager.stepNativeGuardReset) settingsManager.stepNativeGuardReset = false
    }

    private fun refreshGeocodeIfMoved(lat: Double, lng: Double) {
        val dist = FloatArray(1)
        if (lastGeocodedLat != -999.0) {
            android.location.Location.distanceBetween(lastGeocodedLat, lastGeocodedLng, lat, lng, dist)
        }
        if (lastGeocodedLat != -999.0 && dist[0] <= 500f) return
        lastGeocodedLat = lat
        lastGeocodedLng = lng
        try {
            val geocoder = android.location.Geocoder(context, java.util.Locale.CHINA)
            // lat/lng 是 GCJ-02，而 Geocoder 按 Android 规范接收 WGS-84；直接传 GCJ-02 会被后端再加密一次，
            // 偏出数百米、反查到错误的街道（issue #62：广州塔 → 赏湖街）
            val wgs = CoordinateUtils.gcj02ToWgs84(lat, lng)

            @Suppress("DEPRECATION")
            val addresses = geocoder.getFromLocation(wgs.lat, wgs.lng, 1)
            if (!addresses.isNullOrEmpty()) {
                val addr = addresses[0]
                cachedProvince = addr.adminArea ?: ""
                cachedCity = addr.locality ?: addr.subAdminArea ?: ""
                cachedDistrict = addr.subLocality ?: ""
                cachedStreet = addr.thoroughfare ?: ""
                cachedStreetNum = addr.subThoroughfare ?: ""
                cachedAddressText = addr.getAddressLine(0) ?: ""
                cachedCountry = addr.countryName ?: "中国"
                cachedPoiName = addr.featureName ?: ""
            }
        } catch (e: Exception) {
            // 逆地理编码失败时静默降级
        }
    }

    private val writeMutex = Mutex()

    private val transportPrefs = context.getSharedPreferences("framework_config_state", Context.MODE_PRIVATE)
    private val publisher = FrameworkConfigPublisher()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var lastJson: JSONObject? = transportPrefs.getString("desired_config", null)?.let {
        runCatching { JSONObject(it) }.getOrNull()
    }
    @Volatile private var publicationPending = lastJson != null
    private var nextCleanupAttemptAt = 0L

    init {
        // 3.0.68：进程刚起来时清掉上一进程残留的 active。
        //
        // lastJson 在进程重启时是从 desired_config 恢复的，里面可能还写着 active=true
        // （上次会话没有走 stopSpoofing 就进程死了）。这样 App 一启动就会"自己继承"上一次的模拟：
        // 心跳续租 → 模块认为还在模拟 → 用户没点任何东西，步数却一直在涨。
        // SpoofingState.isActive 只在真正 startSimulation() 里置 true，所以进程刚起来时它一定是 false，
        // 此刻把陈旧 active 作废是安全的；真有会话在进行时（热重启 service）也不会误清。
        scope.launch {
            writeMutex.withLock {
                val stale = lastJson
                if (stale != null && stale.optBoolean("active", false) && !SpoofingState.isActive) {
                    val cleared = JSONObject(stale.toString())
                    cleared.put("active", false)
                    putPersistentSettings(cleared)
                    writeLocked(cleared)
                }
            }
        }
        // StateFlow delivers an already-connected service too, so initialization order is harmless.
        scope.launch {
            XposedModuleStatus.service.collect { service ->
                if (service != null) writeMutex.withLock {
                    publisher.onReconnect()
                    lastJson?.let { publishLocked(it, service) }
                }
            }
        }
        scope.launch {
            while (isActive) {
                delay(3_000)
                if (publicationPending) writeMutex.withLock {
                    val service = XposedModuleStatus.mService
                    if (publicationPending && service != null) lastJson?.let {
                        publishLocked(it, service, notifyFailure = false)
                    }
                }
            }
        }
        // 3.0.62：活动租约心跳。
        // 模拟进行中（active=true）时每 LEASE_REFRESH_MS 续期一次并重新发布，让模块知道「App 还活着」；
        // 一旦本进程被系统清理/用户划掉，本循环随之消失，最后一次发布的租约 5 分钟后过期，
        // 模块侧看到过期租约就冻结步数——不需要模块去猜 App 是否还在运行。
        // 特意不写 desired_config：租约是「活着才有」的凭据，不该跨进程重启被复用。
        //
        // 另外必须用 SpoofingState.isActive 兜一层：lastJson 在进程重启时会从 desired_config 恢复，
        // 若上次会话被系统杀掉时留下 active=true，单看 JSON 会把「没人开着的旧会话」当成活的，
        // 于是续租并把 active 重新推给模块 —— 用户没开模拟却在涨步数。isActive 只在真正
        // startSimulation() 里置 true，它才是「本进程此刻真的在模拟」的唯一凭据。
        scope.launch {
            while (isActive) {
                delay(LEASE_REFRESH_MS)
                if (!SpoofingState.isActive) continue
                writeMutex.withLock {
                    val base = lastJson ?: return@withLock
                    if (!base.optBoolean("active", false)) return@withLock
                    if (!SpoofingState.isActive) return@withLock
                    val refreshed = JSONObject(base.toString())
                    putPersistentSettings(refreshed)
                    lastJson = refreshed
                    val service = XposedModuleStatus.mService
                    if (service != null) publishLocked(refreshed, service, notifyFailure = false)
                }
            }
        }
    }

    /**
     * 3.0.88：给需要在进程重启后自恢复的调用方（`SpoofingService.restoreSession`）读一份当前
     * 配置快照。返回副本，调用方改它不会污染心跳正在续租的那份 `lastJson`。
     */
    fun desiredConfigSnapshot(): JSONObject? =
        lastJson?.let { runCatching { JSONObject(it.toString()) }.getOrNull() }

    /**
     * 3.0.88：清掉持久化会话（`active=false`）。手机重启后不自动恢复时用，也用于用户主动
     * 关闭后确保配置不再被判成"仍在模拟"。
     */
    fun clearActiveSession() {
        scope.launch {
            writeMutex.withLock {
                val base = lastJson ?: return@withLock
                if (!base.optBoolean("active", false)) return@withLock
                val cleared = JSONObject(base.toString())
                cleared.put("active", false)
                putPersistentSettings(cleared)
                writeLocked(cleared)
            }
        }
    }

    private suspend fun write(json: JSONObject): Boolean = writeMutex.withLock { writeLocked(json) }

    private fun writeLocked(json: JSONObject): Boolean {
        // Remember the desired state even if a stop/pause happens while the service is disconnected.
        // Reconnection must never replay an older active session over a newer stop request.
        if (!transportPrefs.edit().putString("desired_config", json.toString()).commit()) {
            _writeFailures.tryEmit(Unit)
            return false
        }
        lastJson = json
        publicationPending = true
        val service = XposedModuleStatus.mService
        if (service == null) {
            android.util.Log.w("LocationSpoofer", "Framework disconnected; latest configuration queued")
            _writeFailures.tryEmit(Unit)
            return false
        }
        return publishLocked(json, service)
    }

    private fun publishLocked(
        json: JSONObject,
        service: io.github.libxposed.service.XposedService,
        notifyFailure: Boolean = true
    ): Boolean {
        return try {
            val prefs = service.getRemotePreferences(FrameworkConfigChannel.GROUP)
            publisher.publish(json.toString(), object : FrameworkConfigStore {
                override fun commit(snapshot: String): Boolean =
                    prefs.edit().putString(FrameworkConfigChannel.SNAPSHOT_KEY, snapshot).commit()

                override fun writeFile(name: String, payload: ByteArray) {
                    ParcelFileDescriptor.AutoCloseOutputStream(service.openRemoteFile(name)).use { it.write(payload) }
                }

                override fun listFiles(): List<String> = service.listRemoteFiles().toList()
                override fun deleteFile(name: String) { service.deleteRemoteFile(name) }
            })
            publicationPending = false
            // Migration runs only after the replacement channel accepted a complete snapshot.
            val now = System.currentTimeMillis()
            if (!transportPrefs.getBoolean("legacy_files_removed", false) && now >= nextCleanupAttemptAt) {
                nextCleanupAttemptAt = now + 60_000
                // Root authorization/cleanup must not delay subsequent stop or coordinate updates.
                scope.launch {
                    if (rootManager.executeCommand(SystemFileCommands.removeLegacyConfigs()) != "ERROR") {
                        transportPrefs.edit().putBoolean("legacy_files_removed", true).apply()
                    }
                }
            }
            true
        } catch (error: Exception) {
            android.util.Log.e("LocationSpoofer", "Framework config publication failed", error)
            publicationPending = true
            if (notifyFailure) _writeFailures.tryEmit(Unit)
            false
        }
    }
}
